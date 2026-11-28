package io.reF1nd.hyperos.fcmlive;

import android.content.Context;
import android.os.Handler;
import io.github.libxposed.api.XposedInterface;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Fake-firmware unit tests for JobConnectivityCompatibility. */
public class JobConnectivityCompatibilityTest {

    // --- Fake Network & Job model ---
    public static class FakeNetwork {
        final int id;
        FakeNetwork(int id) { this.id = id; }
    }

    public static class FakeCaps {
        final Set<Integer> transports = new HashSet<>();
        final Set<Integer> caps = new HashSet<>();
        final Set<Integer> forbidden = new HashSet<>();
        Set<Integer> uids;
        String specifier;
        int minDownKbps;

        FakeCaps() { }

        FakeCaps(FakeCaps other) {
            this.transports.addAll(other.transports);
            this.caps.addAll(other.caps);
            this.forbidden.addAll(other.forbidden);
            this.uids = other.uids == null ? null : new HashSet<>(other.uids);
            this.specifier = other.specifier;
            this.minDownKbps = other.minDownKbps;
        }

        FakeCaps transport(int t) { transports.add(t); return this; }
        FakeCaps cap(int c) { caps.add(c); return this; }
        FakeCaps forbid(int c) { forbidden.add(c); return this; }
        FakeCaps uids(Integer... ids) { uids = new HashSet<>(Arrays.asList(ids)); return this; }
        FakeCaps specifier(String s) { specifier = s; return this; }
        FakeCaps downKbps(int kbps) { minDownKbps = kbps; return this; }

        boolean satisfiedBy(FakeCaps net) {
            for (int t : transports) if (!net.transports.contains(t)) return false;
            for (int c : caps) if (!net.caps.contains(c)) return false;
            for (int f : forbidden) if (net.caps.contains(f)) return false;
            if (uids != null && (net.uids == null || !net.uids.containsAll(uids))) return false;
            if (specifier != null && !Objects.equals(specifier, net.specifier)) return false;
            return net.minDownKbps >= minDownKbps;
        }
    }

    public static class FakeRequest {
        final FakeCaps nc;
        FakeRequest(FakeCaps nc) { this.nc = nc; }
    }

    public static class FakeComponent {
        final String pkg;
        FakeComponent(String pkg) { this.pkg = pkg; }
        public String getPackageName() { return pkg; }
    }

    public static class FakeJobInfo {
        final FakeRequest requiredNetwork;
        final FakeComponent service;
        final boolean prefetch;
        FakeJobInfo(FakeRequest req, String servicePkg, boolean prefetch) {
            this.requiredNetwork = req;
            this.service = new FakeComponent(servicePkg);
            this.prefetch = prefetch;
        }
        public FakeRequest getRequiredNetwork() { return requiredNetwork; }
        public FakeComponent getService() { return service; }
        public boolean isPrefetch() { return prefetch; }
    }

    public static class FakeJobStatus {
        final FakeJobInfo job;
        final String sourcePkg;
        final int sourceUid;
        final int sourceUserId;
        final int callingUid;
        final boolean proxy;
        final int standbyBucket;
        boolean connectivitySatisfied;

        FakeJobStatus(FakeJobInfo job, String sourcePkg, int sourceUid, int sourceUserId,
                int callingUid, boolean proxy, int standbyBucket) {
            this.job = job;
            this.sourcePkg = sourcePkg;
            this.sourceUid = sourceUid;
            this.sourceUserId = sourceUserId;
            this.callingUid = callingUid;
            this.proxy = proxy;
            this.standbyBucket = standbyBucket;
        }

        public FakeJobInfo getJob() { return job; }
        public String getSourcePackageName() { return sourcePkg; }
        public int getSourceUid() { return sourceUid; }
        public int getSourceUserId() { return sourceUserId; }
        public int getUid() { return callingUid; }
        public boolean isProxyJob() { return proxy; }
    }

    public static class FakeConstants { }

    public static class FakeHandler implements java.util.concurrent.Executor {
        final Queue<Runnable> posted = new ArrayDeque<>();
        @Override public void execute(Runnable r) { posted.add(r); }
        void drain() { while (!posted.isEmpty()) posted.poll().run(); }
    }

    public static abstract class FakeStateController {
        protected Context mContext;
        protected final Object mLock = new Object();
    }

    public static class FakeConnectivityController extends FakeStateController {
        final FakeHandler mHandler = new FakeHandler();
        final List<Integer> updatedUids = new ArrayList<>();
        int postAdjustCalls;
        boolean heldLockDuringUpdate;

        public FakeConnectivityController() { }

        boolean isSatisfied(FakeJobStatus js, FakeNetwork net, FakeCaps caps, FakeConstants c) {
            return isStrictSatisfied(js, net, caps, c) || isRelaxedSatisfied(js, net, caps, c);
        }

        private static boolean isStrictSatisfied(FakeJobStatus js, FakeNetwork net, FakeCaps caps, FakeConstants c) {
            if (js.standbyBucket == 5) {
                // Emulate firmware's copyCapabilities + NOT_METERED branch (deliberately strips uids/specifier).
                var reduced = new FakeCaps();
                reduced.transports.addAll(js.job.requiredNetwork.nc.transports);
                reduced.caps.addAll(js.job.requiredNetwork.nc.caps);
                reduced.caps.add(JobConnectivityCompatibility.CAP_NOT_METERED);
                return reduced.satisfiedBy(caps);
            }
            return js.job.requiredNetwork.nc.satisfiedBy(caps);
        }

        private boolean isRelaxedSatisfied(FakeJobStatus js, FakeNetwork net, FakeCaps caps, FakeConstants c) {
            if (!js.job.prefetch || js.standbyBucket == 5) return false;
            var reduced = new FakeCaps();
            reduced.transports.addAll(js.job.requiredNetwork.nc.transports);
            reduced.caps.addAll(js.job.requiredNetwork.nc.caps);
            reduced.caps.remove(JobConnectivityCompatibility.CAP_NOT_METERED);
            return reduced.satisfiedBy(caps);
        }

        boolean isNetworkAvailable(FakeJobStatus js) { return false; }
        boolean updateConstraintsSatisfied(FakeJobStatus js) { return false; }

        void updateTrackedJobsLocked(int filterUid, FakeNetwork filterNetwork) {
            heldLockDuringUpdate = Thread.holdsLock(mLock);
            updatedUids.add(filterUid);
        }

        void postAdjustCallbacks() {
            postAdjustCalls++;
        }
    }

    public static class StaticRelaxedConnectivityController extends FakeStateController {
        final FakeHandler mHandler = new FakeHandler();
        final List<Integer> updatedUids = new ArrayList<>();
        boolean heldLockDuringUpdate;
        boolean isSatisfied(FakeJobStatus js, FakeNetwork net, FakeCaps caps, FakeConstants c) { return false; }
        private static boolean isStrictSatisfied(FakeJobStatus js, FakeNetwork net, FakeCaps caps, FakeConstants c) { return false; }
        private static boolean isRelaxedSatisfied(FakeJobStatus js, FakeNetwork net, FakeCaps caps, FakeConstants c) { return false; }
        void updateTrackedJobs(int filterUid, FakeNetwork filterNetwork) {
            heldLockDuringUpdate = Thread.holdsLock(mLock);
            updatedUids.add(filterUid);
        }
    }

    public interface FakeJsi { }

    public static class FakeJss {
        final FakeConnectivityController mConnectivityController;
        final List<FakeStateController> mControllers;
        final LocalService localService = new LocalService();

        FakeJss(FakeConnectivityController cc) {
            this.mConnectivityController = cc;
            this.mControllers = List.of(cc);
        }

        final class LocalService implements FakeJsi {
            Object owner() { return FakeJss.this; }
        }
    }

    public static class FakeLocalServices {
        static Object service;
        public static Object getService(Class<?> type) { return service; }
    }

    private static class FakeNetworkBridge implements JobConnectivityCompatibility.NetworkBridge {
        boolean supportRelaxed = true;

        @Override public boolean hasTransport(Object c, int t) { return ((FakeCaps) c).transports.contains(t); }
        @Override public boolean hasCapability(Object c, int cap) { return ((FakeCaps) c).caps.contains(cap); }
        @Override public boolean hasForbiddenCapability(Object c, int cap) { return ((FakeCaps) c).forbidden.contains(cap); }
        @Override public boolean requestHasTransport(Object r, int t) { return ((FakeRequest) r).nc.transports.contains(t); }
        @Override public boolean requestHasCapability(Object r, int cap) { return ((FakeRequest) r).nc.caps.contains(cap); }
        @Override public boolean requestHasForbiddenCapability(Object r, int cap) { return ((FakeRequest) r).nc.forbidden.contains(cap); }

        @Override
        public Object cloneCapabilitiesWithNotVpn(Object capabilities) {
            var copy = new FakeCaps((FakeCaps) capabilities);
            copy.caps.add(JobConnectivityCompatibility.CAP_NOT_VPN);
            return copy;
        }

        @Override
        public boolean requestCanBeSatisfiedBy(Object request, Object capabilities) {
            return ((FakeRequest) request).nc.satisfiedBy((FakeCaps) capabilities);
        }

        @Override public boolean supportsRelaxedPrecheck() { return supportRelaxed; }

        @Override
        public boolean relaxedRequestSatisfiedWithoutNotMetered(Object request, Object capabilities) {
            var copy = new FakeCaps(((FakeRequest) request).nc);
            copy.caps.remove(JobConnectivityCompatibility.CAP_NOT_METERED);
            return copy.satisfiedBy((FakeCaps) capabilities);
        }
    }

    private static class FakeFirmware extends ClassLoader {
        final Class<?> ccClass;
        FakeFirmware(Class<?> ccClass) { this.ccClass = ccClass; }
        @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
            return switch (name) {
                case "com.android.server.job.controllers.ConnectivityController" -> ccClass;
                case "com.android.server.job.controllers.JobStatus" -> FakeJobStatus.class;
                case "com.android.server.job.JobSchedulerService$Constants" -> FakeConstants.class;
                case "com.android.server.job.JobSchedulerService" -> FakeJss.class;
                case "com.android.server.job.JobSchedulerInternal" -> FakeJsi.class;
                case "com.android.server.LocalServices" -> FakeLocalServices.class;
                default -> super.loadClass(name);
            };
        }
    }

    private static class FakeFramework {
        final Map<Executable, XposedInterface.Hooker> hooks = new HashMap<>();
        final Map<String, XposedInterface.Hooker> byName = new HashMap<>();
        final Set<String> deoptimized = new HashSet<>();
        boolean canDeoptimize = true;
        String failInterceptForName;
        final Hooker module = new Hooker();

        FakeFramework() {
            var api = (XposedInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{XposedInterface.class}, (self, method, args) -> switch (method.getName()) {
                        case "getApiVersion" -> 102;
                        case "deoptimize" -> {
                            if (!canDeoptimize) yield false;
                            deoptimized.add(((Executable) args[0]).getName());
                            yield true;
                        }
                        case "hook" -> builder((Executable) args[0]);
                        default -> null;
                    });
            module.attachFramework(api, () -> { });
        }

        private XposedInterface.HookBuilder builder(Executable target) {
            return (XposedInterface.HookBuilder) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{XposedInterface.HookBuilder.class}, (self, method, args) -> {
                        if (method.getName().equals("intercept")) {
                            if (target.getName().equals(failInterceptForName)) {
                                throw new RuntimeException("Hook registration failed");
                            }
                            var h = (XposedInterface.Hooker) args[0];
                            hooks.put(target, h);
                            byName.put(target.getName(), h);
                            return null;
                        }
                        return self;
                    });
        }
    }

    private static class Chain implements XposedInterface.Chain {
        final Executable executable;
        final Object receiver;
        final Object[] args;
        final java.util.function.Function<Object[], Object> impl;
        int calls;
        Object[] lastArgs;
        Throwable failure;

        Chain(Executable executable, Object receiver, java.util.function.Function<Object[], Object> impl, Object... args) {
            this.executable = executable;
            this.receiver = receiver;
            this.impl = impl;
            this.args = args;
        }

        @Override public Executable getExecutable() { return executable; }
        @Override public Object getThisObject() { return receiver; }
        @Override public List<Object> getArgs() { return Arrays.asList(args); }
        @Override public Object getArg(int index) { return args[index]; }
        @Override public Object proceed() throws Throwable { return proceed(args); }
        @Override public Object proceed(Object[] value) throws Throwable {
            calls++;
            lastArgs = value;
            if (failure != null) throw failure;
            return impl.apply(value);
        }
        @Override public Object proceedWith(Object r) throws Throwable { return proceed(); }
        @Override public Object proceedWith(Object r, Object[] v) throws Throwable { return proceed(v); }
    }

    private FakeFramework fw;
    private FakeConnectivityController cc;
    private FakeNetworkBridge bridge;
    private AtomicReference<Hooker.PushPolicy> policyRef;
    private AtomicLong clock;
    private Queue<Runnable> bgTasks;
    private AtomicInteger inspectCalls;
    private JobConnectivityCompatibility compat;

    @Before
    public void setUp() {
        fw = new FakeFramework();
        cc = new FakeConnectivityController();
        FakeLocalServices.service = new FakeJss(cc).localService;
        bridge = new FakeNetworkBridge();
        policyRef = new AtomicReference<>(Hooker.PushPolicy.DEFAULT);
        clock = new AtomicLong(1000L);
        bgTasks = new ArrayDeque<>();
        inspectCalls = new AtomicInteger();

        compat = new JobConnectivityCompatibility(
                fw.module,
                new FakeFirmware(FakeConnectivityController.class),
                policyRef::get,
                bridge,
                (userId, pkg, uid) -> {
                    inspectCalls.incrementAndGet();
                    if ("com.google.android.gm".equals(pkg) && userId == 0 && uid == 10414) {
                        return new FcmPackageCache.PackageFacts(true, true, false, false);
                    }
                    if ("com.non.fcm".equals(pkg)) {
                        return new FcmPackageCache.PackageFacts(true, false, false, false);
                    }
                    return FcmPackageCache.PackageFacts.missing();
                },
                clock::get,
                bgTasks::add);
        compat.install();
    }

    private void drainBgAndHandler() {
        while (!bgTasks.isEmpty()) bgTasks.poll().run();
        cc.mHandler.drain();
    }

    private static FakeCaps vpnCaps(int uid, boolean metered) {
        var caps = new FakeCaps()
                .transport(1) // WIFI
                .transport(JobConnectivityCompatibility.TRANSPORT_VPN)
                .cap(JobConnectivityCompatibility.CAP_INTERNET)
                .cap(16) // VALIDATED
                .cap(14) // TRUSTED
                .uids(uid);
        if (!metered) caps.cap(JobConnectivityCompatibility.CAP_NOT_METERED);
        return caps;
    }

    private static FakeRequest gmailRequest(int uid, boolean requireUnmetered) {
        var nc = new FakeCaps()
                .cap(JobConnectivityCompatibility.CAP_INTERNET)
                .cap(JobConnectivityCompatibility.CAP_NOT_VPN)
                .cap(16)
                .cap(14)
                .uids(uid);
        if (requireUnmetered) nc.cap(JobConnectivityCompatibility.CAP_NOT_METERED);
        return new FakeRequest(nc);
    }

    private boolean invokeStrict(FakeJobStatus js, FakeCaps actual) throws Throwable {
        Method m = FakeConnectivityController.class.getDeclaredMethod("isStrictSatisfied",
                FakeJobStatus.class, FakeNetwork.class, FakeCaps.class, FakeConstants.class);
        m.setAccessible(true);
        var chain = new Chain(m, null, a -> {
            try {
                return m.invoke(null, a);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, js, new FakeNetwork(105), actual, new FakeConstants());
        boolean res = (Boolean) fw.byName.get("isStrictSatisfied").intercept(chain);
        assertEquals("proceed must be called exactly once", 1, chain.calls);
        return res;
    }

    private boolean invokeRelaxed(FakeJobStatus js, FakeCaps actual) throws Throwable {
        Method m = FakeConnectivityController.class.getDeclaredMethod("isRelaxedSatisfied",
                FakeJobStatus.class, FakeNetwork.class, FakeCaps.class, FakeConstants.class);
        m.setAccessible(true);
        var chain = new Chain(m, cc, a -> {
            try {
                return m.invoke(cc, a);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, js, new FakeNetwork(105), actual, new FakeConstants());
        boolean res = (Boolean) fw.byName.get("isRelaxedSatisfied").intercept(chain);
        assertEquals("proceed must be called exactly once", 1, chain.calls);
        return res;
    }

    @Test
    public void gmailStrictRelaxationWorksAfterAsyncCacheWarmupAndDoesNotMutateOriginal() throws Throwable {
        // Initial hot-reload discovery triggered a coalesced global reevaluation (-1).
        cc.mHandler.drain();
        assertEquals(List.of(-1), cc.updatedUids);
        assertTrue(cc.heldLockDuringUpdate);
        assertEquals(1, cc.postAdjustCalls);
        cc.updatedUids.clear();

        var actual = vpnCaps(10414, false);
        var js = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, false), "com.google.android.gm", false),
                "com.google.android.gm", 10414, 0, 10414, false, 0);

        // Cold cache: preserves original false, does NOT call PM inline, enqueues async lookup.
        assertFalse(invokeStrict(js, actual));
        assertEquals(0, inspectCalls.get());
        assertEquals(1, bgTasks.size());

        // Background lookup resolves Gmail as FCM and schedules UID reevaluation.
        drainBgAndHandler();
        assertEquals(1, inspectCalls.get());
        assertEquals(List.of(10414), cc.updatedUids);

        // Next strict check passes using cloned candidate; original actualCaps still lacks NOT_VPN!
        assertTrue(invokeStrict(js, actual));
        assertFalse(actual.caps.contains(JobConnectivityCompatibility.CAP_NOT_VPN));
        assertTrue(js.job.requiredNetwork.nc.caps.contains(JobConnectivityCompatibility.CAP_NOT_VPN));

        // Revoking via blacklist immediately rejects without re-querying PM.
        policyRef.set(new Hooker.PushPolicy(ExemptConfig.BLACKLIST, Set.of("com.google.android.gm")));
        compat.onPushPolicyChanged();
        cc.mHandler.drain();
        assertTrue(cc.updatedUids.contains(-1));
        assertFalse(invokeStrict(js, actual));
        assertEquals(1, inspectCalls.get());
    }

    @Test
    public void fullPrecheckRejectsMissingValidatedUidMismatchAndRestrictedBucketMeteredVpn() throws Throwable {
        // Warm cache for Gmail.
        var jsWarm = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, false), "com.google.android.gm", false),
                "com.google.android.gm", 10414, 0, 10414, false, 0);
        invokeStrict(jsWarm, vpnCaps(10414, false));
        drainBgAndHandler();

        // Missing VALIDATED (16) -> still rejected.
        var unvalidatedVpn = vpnCaps(10414, false);
        unvalidatedVpn.caps.remove(16);
        assertFalse(invokeStrict(jsWarm, unvalidatedVpn));

        // Restricted bucket (5): firmware copyCapabilities strips UIDs, so our precheck MUST catch UID mismatch!
        var restrictedMismatch = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, false), "com.google.android.gm", false),
                "com.google.android.gm", 10414, 0, 10414, false, 5);
        assertFalse(invokeStrict(restrictedMismatch, vpnCaps(10999, false)));

        // Restricted bucket (5) with matching UID but METERED VPN -> firmware still rejects for missing NOT_METERED!
        assertFalse(invokeStrict(restrictedMismatch, vpnCaps(10414, true)));

        // Restricted bucket (5) with matching UID and UNMETERED VPN -> passes!
        assertTrue(invokeStrict(restrictedMismatch, vpnCaps(10414, false)));
    }

    @Test
    public void prefetchRelaxedPathPreservesRealMeteredStateAndRejectsSpecifierMismatch() throws Throwable {
        // Warm cache.
        var warmJs = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, false), "com.google.android.gm", false),
                "com.google.android.gm", 10414, 0, 10414, false, 0);
        invokeStrict(warmJs, vpnCaps(10414, false));
        drainBgAndHandler();

        // Prefetch job requesting NOT_METERED + NOT_VPN on a METERED VPN -> strict rejects, relaxed passes.
        var prefetchJs = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, true), "com.google.android.gm", true),
                "com.google.android.gm", 10414, 0, 10414, false, 0);
        var meteredVpn = vpnCaps(10414, true);
        assertFalse(invokeStrict(prefetchJs, meteredVpn));
        assertTrue(invokeRelaxed(prefetchJs, meteredVpn));
        assertFalse("original actualCaps must remain metered", meteredVpn.caps.contains(JobConnectivityCompatibility.CAP_NOT_METERED));

        // Add specifier mismatch on prefetch job -> relaxed precheck MUST reject even though firmware strips specifier.
        var reqWithSpec = gmailRequest(10414, true);
        reqWithSpec.nc.specifier("corp-wifi");
        var specJs = new FakeJobStatus(
                new FakeJobInfo(reqWithSpec, "com.google.android.gm", true),
                "com.google.android.gm", 10414, 0, 10414, false, 0);
        assertFalse(invokeRelaxed(specJs, meteredVpn));
    }

    @Test
    public void proxyJobsAndNonFcmAppsAreNeverRelaxed() throws Throwable {
        var vpn = vpnCaps(10414, false);
        var proxyJs = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, false), "android", false),
                "com.google.android.gm", 10414, 0, 1000, true, 0);
        assertFalse(invokeStrict(proxyJs, vpn));
        assertEquals(0, bgTasks.size());

        var nonFcmJs = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10555, false), "com.non.fcm", false),
                "com.non.fcm", 10555, 0, 10555, false, 0);
        assertFalse(invokeStrict(nonFcmJs, vpnCaps(10555, false)));
        drainBgAndHandler();
        assertFalse(invokeStrict(nonFcmJs, vpnCaps(10555, false)));
    }

    @Test
    public void deoptimizeFailureSkipsAllJobHooksAndOriginalExceptionsPropagateOnce() throws Throwable {
        var badFw = new FakeFramework();
        badFw.canDeoptimize = false;
        new JobConnectivityCompatibility(
                badFw.module,
                new FakeFirmware(FakeConnectivityController.class),
                () -> Hooker.PushPolicy.DEFAULT,
                bridge,
                (u, p, uid) -> FcmPackageCache.PackageFacts.missing(),
                clock::get,
                Runnable::run).install();
        assertTrue(badFw.hooks.isEmpty());

        // Original firmware exception propagates untouched with single proceed call.
        Method m = FakeConnectivityController.class.getDeclaredMethod("isStrictSatisfied",
                FakeJobStatus.class, FakeNetwork.class, FakeCaps.class, FakeConstants.class);
        var boom = new IllegalStateException("firmware boom");
        var chain = new Chain(m, null, a -> null,
                new FakeJobStatus(new FakeJobInfo(gmailRequest(10414, false), "com.google.android.gm", false),
                        "com.google.android.gm", 10414, 0, 10414, false, 0),
                new FakeNetwork(105), vpnCaps(10414, false), new FakeConstants());
        chain.failure = boom;
        try {
            fw.byName.get("isStrictSatisfied").intercept(chain);
            fail("Expected original exception");
        } catch (IllegalStateException ex) {
            assertSame(boom, ex);
            assertEquals(1, chain.calls);
        }
    }

    @Test
    public void supportsStaticRelaxedMethodAndUnlockedUpdateOnAndroid11StyleFirmware() throws Throwable {
        var legacyFw = new FakeFramework();
        var legacyCc = new StaticRelaxedConnectivityController();
        FakeLocalServices.service = null;
        var legacyCompat = new JobConnectivityCompatibility(
                legacyFw.module,
                new FakeFirmware(StaticRelaxedConnectivityController.class),
                () -> Hooker.PushPolicy.DEFAULT,
                bridge,
                (u, p, uid) -> FcmPackageCache.PackageFacts.missing(),
                clock::get,
                Runnable::run);
        legacyCompat.install();
        assertTrue(legacyFw.byName.containsKey("isStrictSatisfied"));
        assertTrue(legacyFw.byName.containsKey("isRelaxedSatisfied"));
        assertTrue(legacyFw.deoptimized.contains("isSatisfied"));

        // Capture instance via constructor hook and verify unlocked updateTrackedJobs runs without mLock.
        var ctor = StaticRelaxedConnectivityController.class.getDeclaredConstructor();
        legacyFw.hooks.get(ctor).intercept(new Chain(ctor, legacyCc, a -> null));
        legacyCompat.requestReevaluateUid(10414);
        legacyCc.mHandler.drain();
        assertEquals(List.of(10414), legacyCc.updatedUids);
        assertFalse(legacyCc.heldLockDuringUpdate);
    }

    @Test
    public void unloadedSettingsFailClosedUntilPolicyLoads() throws Throwable {
        // Warm cache first while policy is loaded, then simulate unloaded settings (null policy).
        var js = new FakeJobStatus(
                new FakeJobInfo(gmailRequest(10414, false), "com.google.android.gm", false),
                "com.google.android.gm", 10414, 0, 10414, false, 0);
        var actual = vpnCaps(10414, false);
        invokeStrict(js, actual);
        drainBgAndHandler();
        assertTrue(invokeStrict(js, actual));

        policyRef.set(null);
        assertFalse(invokeStrict(js, actual));
        policyRef.set(Hooker.PushPolicy.DEFAULT);
        assertTrue(invokeStrict(js, actual));
    }

    @Test
    public void failedHookRegistrationDoesNotRecordHookId() {
        var failFw = new FakeFramework();
        failFw.failInterceptForName = "isStrictSatisfied";
        var failedCompat = new JobConnectivityCompatibility(
                failFw.module,
                new FakeFirmware(FakeConnectivityController.class),
                () -> Hooker.PushPolicy.DEFAULT,
                bridge,
                (u, p, uid) -> FcmPackageCache.PackageFacts.missing(),
                clock::get,
                Runnable::run);
        failedCompat.install();
        assertFalse(failFw.byName.containsKey("isStrictSatisfied"));
        assertEquals("failed intercept must not leave stale ID in hookedIds", 0, failFw.module.hookedIdCount());
    }
}
