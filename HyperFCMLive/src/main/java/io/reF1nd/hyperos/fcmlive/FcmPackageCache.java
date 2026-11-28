package io.reF1nd.hyperos.fcmlive;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.os.UserHandle;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * In-memory cache of per-user FCM package facts for JobScheduler hot paths.
 * PackageManager queries and BroadcastReceiver registration run strictly outside system locks.
 */
final class FcmPackageCache {
    private static final String ACTION_REMOTE_INTENT = "com.google.android.c2dm.intent.RECEIVE";

    static final long POSITIVE_TTL_MS = 5 * 60_000L;
    static final long NEGATIVE_TTL_MS = 60_000L;
    static final long ERROR_BACKOFF_MS = 10_000L;
    static final int MAX_CACHE_ENTRIES = 512;
    static final int MAX_IN_FLIGHT = 64;

    enum LookupStatus {
        EXEMPT,
        NOT_EXEMPT,
        PENDING
    }

    record PackageKey(int userId, String packageName, int uid) { }

    record PackageFacts(boolean installed, boolean fcmApp, boolean systemApp, boolean error) {
        static PackageFacts missing() {
            return new PackageFacts(false, false, false, false);
        }

        static PackageFacts transientError() {
            return new PackageFacts(false, false, false, true);
        }
    }

    private record CacheEntry(PackageFacts facts, long expiresAtMs) { }

    @FunctionalInterface
    interface PackageInspector {
        PackageFacts inspect(int userId, String packageName, int uid) throws Exception;
    }

    @FunctionalInterface
    interface Clock {
        long elapsedRealtime();
    }

    @FunctionalInterface
    interface Reevaluator {
        void reevaluateUid(int uid);
    }

    @FunctionalInterface
    interface ErrorLogger {
        void log(String message, Throwable error);
    }

    private final PackageInspector inspector;
    private final Clock clock;
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final Supplier<Hooker.PushPolicy> policySupplier;
    private final Reevaluator reevaluator;
    private final ErrorLogger errorLogger;
    private final Supplier<Context> contextSupplier;
    private final boolean registerReceivers;

    // Guards cache, inFlight, and generation counters for in-memory map operations only.
    // Never held during PackageManager IPC, BroadcastReceiver calls, or reevaluator callbacks.
    private final Object stateLock = new Object();
    private final Map<PackageKey, CacheEntry> cache = new HashMap<>();
    private final Set<PackageKey> inFlight = new HashSet<>();
    private long globalGeneration;
    private final Map<String, Long> packageGenerations = new HashMap<>();
    private final Map<Integer, Long> userGenerations = new HashMap<>();

    private volatile boolean closed;
    private volatile boolean receiverAttempted;
    private Context registeredContext;
    private BroadcastReceiver packageReceiver;
    private BroadcastReceiver userReceiver;

    FcmPackageCache(Supplier<Context> contextSupplier, Supplier<Hooker.PushPolicy> policySupplier,
            Reevaluator reevaluator, ErrorLogger errorLogger) {
        this.contextSupplier = contextSupplier;
        this.policySupplier = policySupplier;
        this.reevaluator = reevaluator;
        this.errorLogger = errorLogger;
        this.clock = SystemClock::elapsedRealtime;
        this.inspector = this::inspectAndroidPackage;
        this.ownedExecutor = Executors.newSingleThreadExecutor(r -> {
            var thread = new Thread(r, "HyperFCMLive-PkgCache");
            thread.setDaemon(true);
            return thread;
        });
        this.executor = this.ownedExecutor;
        this.registerReceivers = true;
    }

    FcmPackageCache(PackageInspector inspector, Clock clock, Executor executor,
            Supplier<Hooker.PushPolicy> policySupplier, Reevaluator reevaluator, ErrorLogger errorLogger) {
        this.contextSupplier = () -> null;
        this.inspector = inspector;
        this.clock = clock;
        this.executor = executor;
        this.ownedExecutor = null;
        this.policySupplier = policySupplier;
        this.reevaluator = reevaluator;
        this.errorLogger = errorLogger;
        this.registerReceivers = false;
    }

    LookupStatus checkPushExemption(Hooker.PushPolicy policy, int userId, String packageName, int uid) {
        if (closed || policy == null || packageName == null || packageName.isEmpty() || userId < 0 || uid < 0) {
            return LookupStatus.NOT_EXEMPT;
        }
        var key = new PackageKey(userId, packageName, uid);
        long now = clock.elapsedRealtime();

        long startGlobalGen;
        long startUserGen;
        long startPkgGen;
        synchronized (stateLock) {
            if (closed) return LookupStatus.NOT_EXEMPT;
            var entry = cache.get(key);
            if (entry != null && now < entry.expiresAtMs()) {
                return evaluateEntry(policy, packageName, entry.facts());
            }
            if (inFlight.contains(key) || inFlight.size() >= MAX_IN_FLIGHT) {
                return LookupStatus.PENDING;
            }
            inFlight.add(key);
            startGlobalGen = globalGeneration;
            startUserGen = userGenerationLocked(userId);
            startPkgGen = packageGenerationLocked(userId, packageName);
        }

        try {
            executor.execute(() -> runLookup(key, startGlobalGen, startUserGen, startPkgGen));
        } catch (RuntimeException error) {
            synchronized (stateLock) {
                inFlight.remove(key);
            }
            if (!closed) {
                errorLogger.log("Failed to enqueue package lookup for " + key.packageName(), error);
            }
        }
        return LookupStatus.PENDING;
    }

    private static LookupStatus evaluateEntry(Hooker.PushPolicy policy, String packageName, PackageFacts facts) {
        if (policy == null || !facts.installed()) return LookupStatus.NOT_EXEMPT;
        boolean exempt = ExemptConfig.shouldExempt(policy.mode(), policy.packages(),
                packageName, facts.fcmApp(), facts.systemApp());
        return exempt ? LookupStatus.EXEMPT : LookupStatus.NOT_EXEMPT;
    }

    private void runLookup(PackageKey key, long startGlobalGen, long startUserGen, long startPkgGen) {
        PackageFacts facts = null;
        boolean reevaluate = false;
        try {
            if (closed) return;
            if (registerReceivers && !receiverAttempted) {
                tryRegisterReceivers();
            }
            try {
                facts = inspector.inspect(key.userId(), key.packageName(), key.uid());
                if (facts == null) facts = PackageFacts.transientError();
            } catch (Exception error) {
                errorLogger.log("Failed to inspect package " + key.packageName() + " for user " + key.userId(), error);
                facts = PackageFacts.transientError();
            }
        } finally {
            long now = clock.elapsedRealtime();
            synchronized (stateLock) {
                Hooker.PushPolicy currentPolicy = policySupplier.get();
                inFlight.remove(key);
                if (!closed && facts != null) {
                    boolean superseded = globalGeneration != startGlobalGen
                            || userGenerationLocked(key.userId()) != startUserGen
                            || packageGenerationLocked(key.userId(), key.packageName()) != startPkgGen;
                    if (superseded) {
                        // Package/user state changed while lookup was in flight: do not publish stale
                        // facts, and schedule a UID reevaluation so active jobs re-query fresh facts.
                        reevaluate = true;
                    } else {
                        long ttl = facts.error() ? ERROR_BACKOFF_MS
                                : (facts.installed() && facts.fcmApp() ? POSITIVE_TTL_MS : NEGATIVE_TTL_MS);
                        var previous = cache.put(key, new CacheEntry(facts, now + ttl));
                        trimCacheLocked(now);
                        if (!facts.error()) {
                            boolean previouslyExempt = previous != null
                                    && previous.facts().installed()
                                    && previous.facts().fcmApp();
                            boolean nowExempt = evaluateEntry(currentPolicy, key.packageName(), facts)
                                    == LookupStatus.EXEMPT;
                            reevaluate = nowExempt || previouslyExempt;
                        }
                    }
                }
            }
        }
        if (reevaluate && !closed) {
            reevaluator.reevaluateUid(key.uid());
        }
    }

    private void trimCacheLocked(long now) {
        if (cache.size() <= MAX_CACHE_ENTRIES) return;
        for (Iterator<Map.Entry<PackageKey, CacheEntry>> it = cache.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (now >= entry.getValue().expiresAtMs()) {
                it.remove();
            }
        }
        int excess = cache.size() - MAX_CACHE_ENTRIES;
        if (excess <= 0) return;
        for (Iterator<PackageKey> it = cache.keySet().iterator(); it.hasNext() && excess > 0; ) {
            it.next();
            it.remove();
            excess--;
        }
    }

    void invalidatePackage(int userId, String packageName, int uid) {
        List<Integer> affectedUids = new ArrayList<>();
        synchronized (stateLock) {
            if (userId >= 0 && packageName != null && !packageName.isEmpty()) {
                bumpPackageGenerationLocked(userId, packageName);
            } else if (userId >= 0) {
                bumpUserGenerationLocked(userId);
            } else {
                globalGeneration++;
            }
            for (Iterator<Map.Entry<PackageKey, CacheEntry>> it = cache.entrySet().iterator(); it.hasNext(); ) {
                var key = it.next().getKey();
                boolean matchesPkg = packageName != null && packageName.equals(key.packageName())
                        && (userId < 0 || key.userId() == userId);
                boolean matchesUid = uid >= 0 && key.uid() == uid;
                if (matchesPkg || matchesUid) {
                    it.remove();
                    if (!affectedUids.contains(key.uid())) {
                        affectedUids.add(key.uid());
                    }
                }
            }
            if (uid >= 0 && !affectedUids.contains(uid)) {
                affectedUids.add(uid);
            }
        }
        if (!closed) {
            for (int affectedUid : affectedUids) {
                reevaluator.reevaluateUid(affectedUid);
            }
        }
    }

    void invalidateUser(int userId) {
        if (userId < 0) return;
        List<Integer> affectedUids = new ArrayList<>();
        synchronized (stateLock) {
            bumpUserGenerationLocked(userId);
            for (Iterator<Map.Entry<PackageKey, CacheEntry>> it = cache.entrySet().iterator(); it.hasNext(); ) {
                var key = it.next().getKey();
                if (key.userId() == userId) {
                    it.remove();
                    if (!affectedUids.contains(key.uid())) {
                        affectedUids.add(key.uid());
                    }
                }
            }
        }
        if (!closed) {
            for (int affectedUid : affectedUids) {
                reevaluator.reevaluateUid(affectedUid);
            }
        }
    }

    private long userGenerationLocked(int userId) {
        return userGenerations.getOrDefault(userId, 0L);
    }

    private void bumpUserGenerationLocked(int userId) {
        userGenerations.put(userId, userGenerationLocked(userId) + 1L);
    }

    private static String pkgGenKey(int userId, String packageName) {
        return userId + ":" + packageName;
    }

    private long packageGenerationLocked(int userId, String packageName) {
        return packageGenerations.getOrDefault(pkgGenKey(userId, packageName), 0L);
    }

    private void bumpPackageGenerationLocked(int userId, String packageName) {
        String key = pkgGenKey(userId, packageName);
        packageGenerations.put(key, packageGenerations.getOrDefault(key, 0L) + 1L);
    }

    private Context resolveSystemContext() {
        Context value = contextSupplier.get();
        if (value != null) return value;
        try {
            var activityThread = Class.forName("android.app.ActivityThread");
            var thread = activityThread.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return null;
            return (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static Context resolveUserContext(Context systemContext, int userId) throws ReflectiveOperationException {
        if (userId == 0) return systemContext;
        UserHandle handle = (UserHandle) UserHandle.class.getMethod("of", int.class).invoke(null, userId);
        try {
            Method method = Context.class.getMethod("createContextAsUser", UserHandle.class, int.class);
            return (Context) method.invoke(systemContext, handle, 0);
        } catch (NoSuchMethodException ignored) {
            Method method = Context.class.getMethod("createPackageContextAsUser", String.class, int.class, UserHandle.class);
            return (Context) method.invoke(systemContext, "android", 0, handle);
        }
    }

    private PackageFacts inspectAndroidPackage(int userId, String packageName, int uid) throws Exception {
        Context systemContext = resolveSystemContext();
        if (systemContext == null) return PackageFacts.transientError();
        Context userContext = resolveUserContext(systemContext, userId);
        if (userContext == null) return PackageFacts.transientError();
        PackageManager pm = userContext.getPackageManager();
        if (pm == null) return PackageFacts.transientError();

        ApplicationInfo info;
        try {
            info = pm.getApplicationInfo(packageName, 0);
        } catch (PackageManager.NameNotFoundException ignored) {
            return PackageFacts.missing();
        }
        if (info == null || info.uid != uid) {
            return PackageFacts.missing();
        }
        boolean systemApp = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        var intent = new Intent(ACTION_REMOTE_INTENT);
        intent.setPackage(packageName);
        List<ResolveInfo> receivers = pm.queryBroadcastReceivers(intent, 0);
        boolean fcmApp = false;
        if (receivers != null) {
            for (var resolveInfo : receivers) {
                if (resolveInfo != null
                        && resolveInfo.activityInfo != null
                        && resolveInfo.activityInfo.applicationInfo != null
                        && Objects.equals(packageName, resolveInfo.activityInfo.packageName)
                        && resolveInfo.activityInfo.applicationInfo.uid == uid) {
                    fcmApp = true;
                    break;
                }
            }
        }
        return new PackageFacts(true, fcmApp, systemApp, false);
    }

    private synchronized void tryRegisterReceivers() {
        if (receiverAttempted || closed) return;
        Context systemContext = resolveSystemContext();
        if (systemContext == null) return;
        receiverAttempted = true;
        var pkgFilter = new IntentFilter();
        pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pkgFilter.addDataScheme("package");

        var userFilter = new IntentFilter();
        userFilter.addAction("android.intent.action.USER_REMOVED");
        userFilter.addAction(Intent.ACTION_USER_UNLOCKED);
        userFilter.addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE);
        userFilter.addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE);

        var pkgReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (closed || intent == null) return;
                Uri data = intent.getData();
                String pkg = data != null ? data.getSchemeSpecificPart() : null;
                int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
                int userId = uid >= 0 ? uid / 100000 : -1;
                if (pkg != null || uid >= 0) {
                    invalidatePackage(userId, pkg, uid);
                }
            }
        };
        var usrReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (closed || intent == null) return;
                int userId = intent.getIntExtra("android.intent.extra.user_handle", -1);
                if (userId < 0) {
                    UserHandle user = readUserExtra(intent);
                    if (user != null) {
                        try {
                            userId = (Integer) UserHandle.class.getMethod("getIdentifier").invoke(user);
                        } catch (ReflectiveOperationException ignored) {
                            userId = -1;
                        }
                    }
                }
                if (userId >= 0) {
                    invalidateUser(userId);
                }
            }
        };

        try {
            registerAllUsersReceiver(systemContext, pkgReceiver, pkgFilter);
            registerAllUsersReceiver(systemContext, usrReceiver, userFilter);
            this.registeredContext = systemContext;
            this.packageReceiver = pkgReceiver;
            this.userReceiver = usrReceiver;
        } catch (Exception error) {
            safeUnregister(systemContext, pkgReceiver);
            safeUnregister(systemContext, usrReceiver);
            errorLogger.log("Failed to register package/user invalidation receivers (falling back to TTL)", error);
        }
    }

    @SuppressWarnings("deprecation")
    private static UserHandle readUserExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(Intent.EXTRA_USER, UserHandle.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_USER);
    }

    private static void registerAllUsersReceiver(Context context, BroadcastReceiver receiver, IntentFilter filter)
            throws ReflectiveOperationException {
        try {
            UserHandle all = (UserHandle) UserHandle.class.getField("ALL").get(null);
            Method method = Context.class.getMethod("registerReceiverAsUser",
                    BroadcastReceiver.class, UserHandle.class, IntentFilter.class, String.class, Handler.class);
            method.invoke(context, receiver, all, filter, null, null);
        } catch (NoSuchMethodException | NoSuchFieldException ignored) {
            context.registerReceiver(receiver, filter);
        }
    }

    private static void safeUnregister(Context context, BroadcastReceiver receiver) {
        if (context == null || receiver == null) return;
        try {
            context.unregisterReceiver(receiver);
        } catch (RuntimeException ignored) {
        }
    }

    void close() {
        closed = true;
        synchronized (stateLock) {
            globalGeneration++;
            cache.clear();
            inFlight.clear();
            packageGenerations.clear();
            userGenerations.clear();
        }
        synchronized (this) {
            safeUnregister(registeredContext, packageReceiver);
            safeUnregister(registeredContext, userReceiver);
            registeredContext = null;
            packageReceiver = null;
            userReceiver = null;
        }
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }
}
