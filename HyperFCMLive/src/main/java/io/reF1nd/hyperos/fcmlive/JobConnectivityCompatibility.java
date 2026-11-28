package io.reF1nd.hyperos.fcmlive;

import android.annotation.SuppressLint;
import android.app.job.JobInfo;
import android.content.ComponentName;
import android.content.Context;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Relaxes NET_CAPABILITY_NOT_VPN in JobScheduler's ConnectivityController for apps covered by the
 * module's FCM push exemption policy, without mutating JobInfo, persisted jobs, or cached networks.
 */
final class JobConnectivityCompatibility {
    private static final String TAG = "HyperGreeze";
    private static final String CC = "com.android.server.job.controllers.ConnectivityController";
    private static final String JOB_STATUS = "com.android.server.job.controllers.JobStatus";
    private static final String JSS = "com.android.server.job.JobSchedulerService";
    private static final String CONSTANTS = "com.android.server.job.JobSchedulerService$Constants";
    private static final String JSI = "com.android.server.job.JobSchedulerInternal";
    private static final String LOCAL_SERVICES = "com.android.server.LocalServices";

    static final int CAP_NOT_METERED = NetworkCapabilities.NET_CAPABILITY_NOT_METERED; // 11
    static final int CAP_INTERNET = NetworkCapabilities.NET_CAPABILITY_INTERNET; // 12
    static final int CAP_NOT_VPN = NetworkCapabilities.NET_CAPABILITY_NOT_VPN; // 15
    static final int TRANSPORT_VPN = NetworkCapabilities.TRANSPORT_VPN; // 4

    interface NetworkBridge {
        boolean hasTransport(Object capabilities, int transport);
        boolean hasCapability(Object capabilities, int capability);
        boolean hasForbiddenCapability(Object capabilities, int capability);
        boolean requestHasTransport(Object request, int transport);
        boolean requestHasCapability(Object request, int capability);
        boolean requestHasForbiddenCapability(Object request, int capability);
        Object cloneCapabilitiesWithNotVpn(Object capabilities) throws ReflectiveOperationException;
        boolean requestCanBeSatisfiedBy(Object request, Object capabilities) throws ReflectiveOperationException;
        boolean supportsRelaxedPrecheck();
        boolean relaxedRequestSatisfiedWithoutNotMetered(Object request, Object capabilities) throws ReflectiveOperationException;
    }

    private final Hooker module;
    private final ClassLoader loader;
    private final Supplier<Hooker.PushPolicy> policySupplier;
    private final boolean enforceMinApi;
    private final NetworkBridge networkBridge;
    private final FcmPackageCache packageCache;

    private final Set<String> loggedErrors = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Object> controllerRef = new AtomicReference<>();
    private final Object reevalLock = new Object();
    private final Set<Integer> pendingReevalUids = new LinkedHashSet<>();
    private boolean pendingReevalAll;
    private boolean reevalPosted;
    // Dedicated Handler on ConnectivityController's Looper so firmware's mHandler.removeMessages(0)
    // cannot cancel our posted re-evaluation callbacks and strand reevalPosted == true.
    private Handler moduleReevalHandler;
    private Looper moduleReevalLooper;
    private volatile boolean closed;

    // Resolved JobStatus accessors
    private Method jsGetJob;
    private Method jsGetSourcePackageName;
    private Method jsGetSourceUid;
    private Method jsGetSourceUserId;
    private Method jsGetCallingUid;
    private Method jsIsProxyJob;

    // Resolved controller re-evaluation members
    private Field ccContextField;
    private Field ccLockField;
    private Field ccHandlerField;
    private Method ccUpdateTrackedJobsLocked;
    private Method ccUpdateTrackedJobsUnlocked;
    private Method ccPostAdjustCallbacks;

    JobConnectivityCompatibility(Hooker module, ClassLoader loader, Supplier<Hooker.PushPolicy> policySupplier) {
        this.module = module;
        this.loader = loader;
        this.policySupplier = policySupplier;
        this.enforceMinApi = true;
        this.networkBridge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? AndroidNetworkBridge.tryCreate(module)
                : null;
        this.packageCache = new FcmPackageCache(this::readControllerContext, policySupplier,
                this::requestReevaluateUid, (msg, err) -> callbackError(msg, err));
    }

    JobConnectivityCompatibility(Hooker module, ClassLoader loader, Supplier<Hooker.PushPolicy> policySupplier,
            NetworkBridge networkBridge, FcmPackageCache.PackageInspector inspector,
            FcmPackageCache.Clock clock, java.util.concurrent.Executor executor) {
        this.module = module;
        this.loader = loader;
        this.policySupplier = policySupplier;
        this.enforceMinApi = false;
        this.networkBridge = networkBridge;
        this.packageCache = new FcmPackageCache(inspector, clock, executor, policySupplier,
                this::requestReevaluateUid, (msg, err) -> callbackError(msg, err));
    }

    @FunctionalInterface
    private interface Installation {
        void run() throws ReflectiveOperationException;
    }

    private void installFeature(String feature, Installation installation) {
        try {
            installation.run();
            module.log(Log.INFO, TAG, "Installed " + feature);
        } catch (ReflectiveOperationException e) {
            module.log(Log.INFO, TAG, "Unavailable on this firmware: " + feature + " (" + e + ")");
        } catch (RuntimeException | LinkageError e) {
            module.log(Log.ERROR, TAG, "Failed to install " + feature, e);
        }
    }

    private void callbackError(String feature, Throwable error) {
        if (loggedErrors.add(feature)) {
            module.log(Log.ERROR, TAG, "Preserving system behavior: " + feature, error);
        }
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return loader.loadClass(name);
    }

    private static Field findFieldInHierarchy(Class<?> owner, String name) throws NoSuchFieldException {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static Method findMethod(Class<?> owner, String name, Class<?> returnType, Class<?>... params)
            throws NoSuchMethodException {
        Method m = owner.getDeclaredMethod(name, params);
        if (m.getReturnType() != returnType) {
            throw new NoSuchMethodException(m.toGenericString());
        }
        m.setAccessible(true);
        return m;
    }

    void install() {
        if (enforceMinApi && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            module.log(Log.INFO, TAG, "Skipping job VPN connectivity hooks on API " + Build.VERSION.SDK_INT);
            return;
        }
        if (networkBridge == null) {
            module.log(Log.INFO, TAG, "Unavailable on this firmware: job VPN network capability bridge");
            return;
        }

        Class<?> ccClass;
        Class<?> jsClass;
        Class<?> constantsClass;
        try {
            ccClass = type(CC);
            jsClass = type(JOB_STATUS);
            constantsClass = type(CONSTANTS);
            resolveJobStatusAccessors(jsClass);
        } catch (ReflectiveOperationException e) {
            module.log(Log.INFO, TAG, "Unavailable on this firmware: job VPN connectivity (" + e + ")");
            return;
        }

        Class<?> networkClass = resolveParamClass(ccClass, "isStrictSatisfied", 1, Network.class);
        Class<?> capsClass = resolveParamClass(ccClass, "isStrictSatisfied", 2, NetworkCapabilities.class);

        // Must deoptimize isSatisfied before hooking isStrictSatisfied / isRelaxedSatisfied.
        Method isSatisfied;
        try {
            isSatisfied = findMethod(ccClass, "isSatisfied", boolean.class,
                    jsClass, networkClass, capsClass, constantsClass);
        } catch (ReflectiveOperationException e) {
            module.log(Log.INFO, TAG, "Unavailable on this firmware: ConnectivityController.isSatisfied (" + e + ")");
            return;
        }
        if (!module.deoptimize(isSatisfied)) {
            module.log(Log.WARN, TAG, "Could not deoptimize ConnectivityController.isSatisfied; skipping job VPN hooks");
            return;
        }
        deoptimizeCallersBestEffort(ccClass, "isNetworkAvailable", "updateConstraintsSatisfied");

        boolean strictInstalled = installStrictHook(ccClass, jsClass, networkClass, capsClass, constantsClass);
        if (!strictInstalled) return;

        installRelaxedHook(ccClass, jsClass, networkClass, capsClass, constantsClass);
        installControllerLifecycleAndReevaluation(ccClass, networkClass);
    }

    private Class<?> resolveParamClass(Class<?> ccClass, String methodName, int index, Class<?> fallback) {
        for (Method m : ccClass.getDeclaredMethods()) {
            if (m.getName().equals(methodName) && m.getParameterCount() == 4 && m.getReturnType() == boolean.class) {
                return m.getParameterTypes()[index];
            }
        }
        return fallback;
    }

    private void resolveJobStatusAccessors(Class<?> jsClass) throws NoSuchMethodException {
        jsGetJob = findMethod(jsClass, "getJob", resolveJobReturnType(jsClass));
        jsGetSourcePackageName = findMethod(jsClass, "getSourcePackageName", String.class);
        jsGetSourceUid = findMethod(jsClass, "getSourceUid", int.class);
        jsGetSourceUserId = findMethod(jsClass, "getSourceUserId", int.class);
        jsGetCallingUid = findMethod(jsClass, "getUid", int.class);
        try {
            jsIsProxyJob = findMethod(jsClass, "isProxyJob", boolean.class);
        } catch (NoSuchMethodException ignored) {
            jsIsProxyJob = null;
        }
    }

    private Class<?> resolveJobReturnType(Class<?> jsClass) throws NoSuchMethodException {
        Method m = jsClass.getDeclaredMethod("getJob");
        return m.getReturnType();
    }

    private void deoptimizeCallersBestEffort(Class<?> ccClass, String... names) {
        for (Method m : ccClass.getDeclaredMethods()) {
            for (String name : names) {
                if (m.getName().equals(name) && !module.deoptimize(m)) {
                    module.log(Log.WARN, TAG, "Could not deoptimize " + m.toGenericString());
                }
            }
        }
    }

    private boolean installStrictHook(Class<?> ccClass, Class<?> jsClass,
            Class<?> networkClass, Class<?> capsClass, Class<?> constantsClass) {
        final boolean[] ok = {false};
        installFeature("job VPN strict connectivity", () -> {
            Method target = findMethod(ccClass, "isStrictSatisfied", boolean.class,
                    jsClass, networkClass, capsClass, constantsClass);
            module.hookE(target).intercept(chain -> {
                Object[] relaxedArgs = null;
                try {
                    relaxedArgs = maybeRelaxArgs(chain.getArgs().toArray(), false);
                } catch (Exception error) {
                    callbackError("job VPN strict connectivity", error);
                }
                return relaxedArgs != null ? chain.proceed(relaxedArgs) : chain.proceed();
            });
            module.deoptimize(target);
            ok[0] = true;
        });
        return ok[0];
    }

    private void installRelaxedHook(Class<?> ccClass, Class<?> jsClass,
            Class<?> networkClass, Class<?> capsClass, Class<?> constantsClass) {
        if (!networkBridge.supportsRelaxedPrecheck()) {
            module.log(Log.INFO, TAG, "Unavailable on this firmware: job VPN relaxed precheck");
            return;
        }
        installFeature("job VPN relaxed connectivity", () -> {
            Method target = findMethod(ccClass, "isRelaxedSatisfied", boolean.class,
                    jsClass, networkClass, capsClass, constantsClass);
            module.hookE(target).intercept(chain -> {
                if (!Modifier.isStatic(target.getModifiers()) && chain.getThisObject() != null) {
                    controllerRef.compareAndSet(null, chain.getThisObject());
                }
                Object[] relaxedArgs = null;
                try {
                    relaxedArgs = maybeRelaxArgs(chain.getArgs().toArray(), true);
                } catch (Exception error) {
                    callbackError("job VPN relaxed connectivity", error);
                }
                return relaxedArgs != null ? chain.proceed(relaxedArgs) : chain.proceed();
            });
            module.deoptimize(target);
        });
    }

    private void installControllerLifecycleAndReevaluation(Class<?> ccClass, Class<?> networkClass) {
        installFeature("job VPN controller tracking", () -> {
            ccContextField = findFieldInHierarchy(ccClass, "mContext");
            ccLockField = findFieldInHierarchy(ccClass, "mLock");
            ccHandlerField = findFieldInHierarchy(ccClass, "mHandler");
            try {
                ccUpdateTrackedJobsLocked = findMethod(ccClass, "updateTrackedJobsLocked",
                        void.class, int.class, networkClass);
            } catch (NoSuchMethodException ignored) {
                ccUpdateTrackedJobsUnlocked = findMethod(ccClass, "updateTrackedJobs",
                        void.class, int.class, networkClass);
            }
            try {
                ccPostAdjustCallbacks = findMethod(ccClass, "postAdjustCallbacks", void.class);
            } catch (NoSuchMethodException ignored) {
                ccPostAdjustCallbacks = null;
            }

            for (var ctor : ccClass.getDeclaredConstructors()) {
                module.hookE(ctor).intercept(chain -> {
                    Object result = chain.proceed();
                    Object instance = chain.getThisObject();
                    if (instance != null) {
                        controllerRef.set(instance);
                    }
                    return result;
                });
                module.deoptimize(ctor);
            }

            Object live = discoverLiveController(ccClass);
            if (live != null) {
                controllerRef.set(live);
                requestReevaluateAll();
            }
        });
    }

    private Object discoverLiveController(Class<?> ccClass) {
        try {
            Class<?> localServices = type(LOCAL_SERVICES);
            Class<?> jsiClass = type(JSI);
            Object internal = localServices.getMethod("getService", Class.class).invoke(null, jsiClass);
            if (internal == null) return null;

            Class<?> jssClass = type(JSS);
            Object service = null;
            if (jssClass.isInstance(internal)) {
                service = internal;
            } else {
                for (Field f : internal.getClass().getDeclaredFields()) {
                    if (jssClass.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        service = f.get(internal);
                        if (service != null) break;
                    }
                }
            }
            if (service == null) return null;

            try {
                Field ccField = findFieldInHierarchy(service.getClass(), "mConnectivityController");
                Object cc = ccField.get(service);
                if (ccClass.isInstance(cc)) return cc;
            } catch (NoSuchFieldException ignored) {
            }

            Field controllersField = findFieldInHierarchy(service.getClass(), "mControllers");
            Object list = controllersField.get(service);
            if (list instanceof List<?> controllers) {
                for (Object item : controllers) {
                    if (ccClass.isInstance(item)) return item;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            module.log(Log.INFO, TAG, "Live ConnectivityController lookup skipped (" + e + ")");
        }
        return null;
    }

    private Object[] maybeRelaxArgs(Object[] args, boolean relaxed) throws ReflectiveOperationException {
        if (closed || args == null || args.length < 3) return null;
        Object jobStatus = args[0];
        Object network = args[1];
        Object actualCaps = args[2];
        if (jobStatus == null || network == null || actualCaps == null) return null;

        boolean actualHasVpn = networkBridge.hasTransport(actualCaps, TRANSPORT_VPN);
        boolean actualHasInternet = networkBridge.hasCapability(actualCaps, CAP_INTERNET);
        boolean actualHasNotVpn = networkBridge.hasCapability(actualCaps, CAP_NOT_VPN);
        if (!actualHasVpn || !actualHasInternet || actualHasNotVpn) return null;

        Object job = jsGetJob.invoke(jobStatus);
        if (job == null) return null;
        Object requiredNetwork = readRequiredNetwork(job);
        if (requiredNetwork == null) return null;

        if (!CompatibilityPolicy.shouldRelaxVpnNotVpn(
                actualHasVpn,
                actualHasInternet,
                actualHasNotVpn,
                networkBridge.hasForbiddenCapability(actualCaps, CAP_NOT_VPN),
                networkBridge.requestHasCapability(requiredNetwork, CAP_NOT_VPN),
                networkBridge.requestHasCapability(requiredNetwork, CAP_INTERNET),
                networkBridge.requestHasTransport(requiredNetwork, TRANSPORT_VPN),
                networkBridge.requestHasForbiddenCapability(requiredNetwork, CAP_NOT_VPN))) {
            return null;
        }

        String sourcePkg = (String) jsGetSourcePackageName.invoke(jobStatus);
        int sourceUid = (Integer) jsGetSourceUid.invoke(jobStatus);
        int sourceUserId = (Integer) jsGetSourceUserId.invoke(jobStatus);
        int callingUid = (Integer) jsGetCallingUid.invoke(jobStatus);
        boolean proxyJob = jsIsProxyJob != null && Boolean.TRUE.equals(jsIsProxyJob.invoke(jobStatus));
        String servicePkg = readServicePackageName(job);

        if (!CompatibilityPolicy.isValidJobUserUid(sourceUid, sourceUserId)
                || !CompatibilityPolicy.isOwnAppJob(sourcePkg, servicePkg, sourceUid, callingUid, proxyJob)) {
            return null;
        }

        Hooker.PushPolicy policy = policySupplier.get();
        if (packageCache.checkPushExemption(policy, sourceUserId, sourcePkg, sourceUid)
                != FcmPackageCache.LookupStatus.EXEMPT) {
            return null;
        }

        Object candidate = networkBridge.cloneCapabilitiesWithNotVpn(actualCaps);
        if (candidate == null) return null;

        boolean precheckPassed = networkBridge.requestCanBeSatisfiedBy(requiredNetwork, candidate);
        if (!precheckPassed && relaxed
                && isPrefetchJob(job)
                && networkBridge.requestHasCapability(requiredNetwork, CAP_NOT_METERED)) {
            precheckPassed = networkBridge.relaxedRequestSatisfiedWithoutNotMetered(requiredNetwork, candidate);
        }
        if (!precheckPassed) return null;

        Object[] updated = args.clone();
        updated[2] = candidate;
        return updated;
    }

    private static Object readRequiredNetwork(Object job) throws ReflectiveOperationException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && job instanceof JobInfo jobInfo) {
            return jobInfo.getRequiredNetwork();
        }
        return job.getClass().getMethod("getRequiredNetwork").invoke(job);
    }

    private static String readServicePackageName(Object job) throws ReflectiveOperationException {
        if (job instanceof JobInfo jobInfo) {
            ComponentName service = jobInfo.getService();
            return service != null ? service.getPackageName() : null;
        }
        Object service = job.getClass().getMethod("getService").invoke(job);
        if (service == null) return null;
        return (String) service.getClass().getMethod("getPackageName").invoke(service);
    }

    private static boolean isPrefetchJob(Object job) throws ReflectiveOperationException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && job instanceof JobInfo jobInfo) {
            return jobInfo.isPrefetch();
        }
        return Boolean.TRUE.equals(job.getClass().getMethod("isPrefetch").invoke(job));
    }

    private Context readControllerContext() {
        Object controller = controllerRef.get();
        if (controller == null || ccContextField == null) return null;
        try {
            return (Context) ccContextField.get(controller);
        } catch (IllegalAccessException | ClassCastException ignored) {
            return null;
        }
    }

    void onPushPolicyChanged() {
        if (!closed) {
            requestReevaluateAll();
        }
    }

    void requestReevaluateAll() {
        requestReevaluateUid(-1);
    }

    private boolean postToControllerLooper(Object controllerHandler, Runnable task) {
        if (controllerHandler instanceof Handler h) {
            Looper looper = h.getLooper();
            if (looper == null) return false;
            Handler target;
            synchronized (reevalLock) {
                if (closed) return false;
                if (moduleReevalHandler == null || moduleReevalLooper != looper) {
                    moduleReevalLooper = looper;
                    moduleReevalHandler = new Handler(looper);
                }
                target = moduleReevalHandler;
            }
            return target.post(task);
        }
        if (controllerHandler instanceof Executor e) {
            e.execute(task);
            return true;
        }
        return false;
    }

    void requestReevaluateUid(int uid) {
        if (closed) return;
        Object controller = controllerRef.get();
        if (controller == null || ccHandlerField == null) return;
        if (ccUpdateTrackedJobsLocked == null && ccUpdateTrackedJobsUnlocked == null) return;

        Object handler;
        try {
            handler = ccHandlerField.get(controller);
        } catch (IllegalAccessException error) {
            callbackError("job VPN controller handler", error);
            return;
        }
        if (handler == null) return;

        boolean shouldPost;
        synchronized (reevalLock) {
            if (uid < 0) {
                pendingReevalAll = true;
                pendingReevalUids.clear();
            } else if (!pendingReevalAll) {
                pendingReevalUids.add(uid);
            }
            shouldPost = !reevalPosted;
            if (shouldPost) {
                reevalPosted = true;
            }
        }
        if (shouldPost && !postToControllerLooper(handler, this::drainReevaluations)) {
            synchronized (reevalLock) {
                reevalPosted = false;
            }
        }
    }

    private void drainReevaluations() {
        if (closed) return;
        Object controller = controllerRef.get();
        if (controller == null) return;

        boolean all;
        List<Integer> uids;
        synchronized (reevalLock) {
            all = pendingReevalAll;
            pendingReevalAll = false;
            uids = all ? List.of() : new ArrayList<>(pendingReevalUids);
            pendingReevalUids.clear();
            reevalPosted = false;
        }

        try {
            if (ccUpdateTrackedJobsLocked != null) {
                Object lock = ccLockField != null ? ccLockField.get(controller) : null;
                if (lock == null) return;
                synchronized (lock) {
                    if (all) {
                        ccUpdateTrackedJobsLocked.invoke(controller, -1, null);
                    } else {
                        for (int uid : uids) {
                            ccUpdateTrackedJobsLocked.invoke(controller, uid, null);
                        }
                    }
                    if (ccPostAdjustCallbacks != null) {
                        ccPostAdjustCallbacks.invoke(controller);
                    }
                }
            } else if (ccUpdateTrackedJobsUnlocked != null) {
                if (all) {
                    ccUpdateTrackedJobsUnlocked.invoke(controller, -1, null);
                } else {
                    for (int uid : uids) {
                        ccUpdateTrackedJobsUnlocked.invoke(controller, uid, null);
                    }
                }
                if (ccPostAdjustCallbacks != null) {
                    ccPostAdjustCallbacks.invoke(controller);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            callbackError("job VPN reevaluation", error);
        }

        // If new invalidations arrived while running, schedule one more pass.
        boolean more;
        synchronized (reevalLock) {
            more = !closed && (pendingReevalAll || !pendingReevalUids.isEmpty()) && !reevalPosted;
            if (more) {
                reevalPosted = true;
            }
        }
        if (more) {
            try {
                Object handler = ccHandlerField.get(controller);
                if (handler == null || !postToControllerLooper(handler, this::drainReevaluations)) {
                    synchronized (reevalLock) {
                        reevalPosted = false;
                    }
                }
            } catch (IllegalAccessException error) {
                synchronized (reevalLock) {
                    reevalPosted = false;
                }
                callbackError("job VPN reevaluation repost", error);
            }
        }
    }

    FcmPackageCache packageCacheForTest() {
        return packageCache;
    }

    void close() {
        closed = true;
        Handler handlerToClear;
        synchronized (reevalLock) {
            pendingReevalAll = false;
            pendingReevalUids.clear();
            reevalPosted = false;
            handlerToClear = moduleReevalHandler;
            moduleReevalHandler = null;
            moduleReevalLooper = null;
        }
        if (handlerToClear != null) {
            handlerToClear.removeCallbacksAndMessages(null);
        }
        packageCache.close();
    }

    @RequiresApi(Build.VERSION_CODES.R)
    @SuppressLint({"PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
    private static final class AndroidNetworkBridge implements NetworkBridge {
        private final Method ncAddCapability;
        private final Method ncHasForbiddenCapability;
        private final Method nrHasForbiddenCapability;
        private final Field nrCapabilitiesField;
        private final Method ncRemoveCapability;
        private final Method ncSatisfiedBy;

        private AndroidNetworkBridge(Method ncAddCapability, Method ncHasForbiddenCapability,
                Method nrHasForbiddenCapability, Field nrCapabilitiesField,
                Method ncRemoveCapability, Method ncSatisfiedBy) {
            this.ncAddCapability = ncAddCapability;
            this.ncHasForbiddenCapability = ncHasForbiddenCapability;
            this.nrHasForbiddenCapability = nrHasForbiddenCapability;
            this.nrCapabilitiesField = nrCapabilitiesField;
            this.ncRemoveCapability = ncRemoveCapability;
            this.ncSatisfiedBy = ncSatisfiedBy;
        }

        static AndroidNetworkBridge tryCreate(Hooker module) {
            try {
                Method addCap = NetworkCapabilities.class.getDeclaredMethod("addCapability", int.class);
                addCap.setAccessible(true);

                Method ncForbidden = null;
                try {
                    ncForbidden = NetworkCapabilities.class.getDeclaredMethod("hasForbiddenCapability", int.class);
                    ncForbidden.setAccessible(true);
                } catch (NoSuchMethodException ignored) {
                }

                Method nrForbidden = null;
                try {
                    nrForbidden = NetworkRequest.class.getDeclaredMethod("hasForbiddenCapability", int.class);
                    nrForbidden.setAccessible(true);
                } catch (NoSuchMethodException ignored) {
                }

                Field nrCaps = null;
                Method removeCap = null;
                Method satisfiedBy = null;
                try {
                    nrCaps = NetworkRequest.class.getDeclaredField("networkCapabilities");
                    nrCaps.setAccessible(true);
                    removeCap = NetworkCapabilities.class.getDeclaredMethod("removeCapability", int.class);
                    removeCap.setAccessible(true);
                    satisfiedBy = NetworkCapabilities.class.getDeclaredMethod("satisfiedByNetworkCapabilities",
                            NetworkCapabilities.class);
                    satisfiedBy.setAccessible(true);
                } catch (ReflectiveOperationException ignored) {
                    nrCaps = null;
                    removeCap = null;
                    satisfiedBy = null;
                }

                return new AndroidNetworkBridge(addCap, ncForbidden, nrForbidden, nrCaps, removeCap, satisfiedBy);
            } catch (ReflectiveOperationException e) {
                module.log(Log.INFO, TAG, "Unavailable on this firmware: NetworkCapabilities.addCapability (" + e + ")");
                return null;
            }
        }

        @Override
        public boolean hasTransport(Object capabilities, int transport) {
            return ((NetworkCapabilities) capabilities).hasTransport(transport);
        }

        @Override
        public boolean hasCapability(Object capabilities, int capability) {
            return ((NetworkCapabilities) capabilities).hasCapability(capability);
        }

        @Override
        public boolean hasForbiddenCapability(Object capabilities, int capability) {
            if (ncHasForbiddenCapability == null) return false;
            try {
                return Boolean.TRUE.equals(ncHasForbiddenCapability.invoke(capabilities, capability));
            } catch (ReflectiveOperationException e) {
                return true; // fail closed if unexpected
            }
        }

        @Override
        public boolean requestHasTransport(Object request, int transport) {
            return ((NetworkRequest) request).hasTransport(transport);
        }

        @Override
        public boolean requestHasCapability(Object request, int capability) {
            return ((NetworkRequest) request).hasCapability(capability);
        }

        @Override
        public boolean requestHasForbiddenCapability(Object request, int capability) {
            if (nrHasForbiddenCapability == null) return false;
            try {
                return Boolean.TRUE.equals(nrHasForbiddenCapability.invoke(request, capability));
            } catch (ReflectiveOperationException e) {
                return true; // fail closed if unexpected
            }
        }

        @Override
        public Object cloneCapabilitiesWithNotVpn(Object capabilities) throws ReflectiveOperationException {
            var copy = new NetworkCapabilities((NetworkCapabilities) capabilities);
            ncAddCapability.invoke(copy, CAP_NOT_VPN);
            return copy;
        }

        @Override
        public boolean requestCanBeSatisfiedBy(Object request, Object capabilities) {
            return ((NetworkRequest) request).canBeSatisfiedBy((NetworkCapabilities) capabilities);
        }

        @Override
        public boolean supportsRelaxedPrecheck() {
            return nrCapabilitiesField != null && ncRemoveCapability != null && ncSatisfiedBy != null;
        }

        @Override
        public boolean relaxedRequestSatisfiedWithoutNotMetered(Object request, Object capabilities)
                throws ReflectiveOperationException {
            if (!supportsRelaxedPrecheck()) return false;
            var reqCaps = (NetworkCapabilities) nrCapabilitiesField.get(request);
            if (reqCaps == null) return false;
            var copy = new NetworkCapabilities(reqCaps);
            ncRemoveCapability.invoke(copy, CAP_NOT_METERED);
            return Boolean.TRUE.equals(ncSatisfiedBy.invoke(copy, capabilities));
        }
    }
}
