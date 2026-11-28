package io.reF1nd.hyperos.fcmlive;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class FcmPackageCacheTest {
    private static final Hooker.PushPolicy DEFAULT_POLICY = Hooker.PushPolicy.DEFAULT;

    private static class ManualExecutor implements java.util.concurrent.Executor {
        final Queue<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        void runAll() {
            while (!tasks.isEmpty()) {
                tasks.poll().run();
            }
        }

        void runOne() {
            var task = tasks.poll();
            if (task != null) task.run();
        }
    }

    @Test
    public void coldMissNeverQueriesInlineAndDeduplicatesConcurrentLookups() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();
        var inspectCount = new AtomicInteger();
        var reevaluated = new ArrayList<Integer>();

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> {
                    inspectCount.incrementAndGet();
                    return new FcmPackageCache.PackageFacts(true, true, false, false);
                },
                clock::get,
                executor,
                () -> DEFAULT_POLICY,
                reevaluated::add,
                (msg, err) -> fail("Unexpected error: " + msg));

        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        assertEquals(0, inspectCount.get());
        assertEquals(1, executor.tasks.size());
        assertTrue(reevaluated.isEmpty());

        executor.runAll();
        assertEquals(1, inspectCount.get());
        assertEquals(List.of(10414), reevaluated);

        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        assertEquals(0, executor.tasks.size());
        assertEquals(1, inspectCount.get());
    }

    @Test
    public void policyModesReevaluateFactsWithoutRequeryingPackageManager() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();
        var inspectCount = new AtomicInteger();

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> {
                    inspectCount.incrementAndGet();
                    return switch (pkg) {
                        case "com.google.android.gm" -> new FcmPackageCache.PackageFacts(true, true, false, false);
                        case "com.system.fcm" -> new FcmPackageCache.PackageFacts(true, true, true, false);
                        default -> new FcmPackageCache.PackageFacts(true, false, false, false);
                    };
                },
                clock::get,
                executor,
                () -> DEFAULT_POLICY,
                uid -> { },
                (msg, err) -> fail("Unexpected error: " + msg));

        cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414);
        cache.checkPushExemption(DEFAULT_POLICY, 0, "com.system.fcm", 10200);
        cache.checkPushExemption(DEFAULT_POLICY, 0, "com.non.fcm", 10300);
        executor.runAll();
        assertEquals(3, inspectCount.get());

        var blacklistGm = new Hooker.PushPolicy(ExemptConfig.BLACKLIST, Set.of("com.google.android.gm"));
        var whitelistGm = new Hooker.PushPolicy(ExemptConfig.WHITELIST, Set.of("com.google.android.gm"));
        var whitelistEmpty = new Hooker.PushPolicy(ExemptConfig.WHITELIST, Set.of());

        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(blacklistGm, 0, "com.google.android.gm", 10414));
        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(whitelistGm, 0, "com.google.android.gm", 10414));
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(whitelistEmpty, 0, "com.google.android.gm", 10414));
        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(whitelistEmpty, 0, "com.system.fcm", 10200));
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.non.fcm", 10300));
        assertEquals(3, inspectCount.get());
    }

    @Test
    public void policyWhitelistGrantDuringInFlightLookupTriggersUidReevaluation() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();
        var reevaluated = new ArrayList<Integer>();
        var policyRef = new AtomicReference<>(new Hooker.PushPolicy(ExemptConfig.WHITELIST, Set.of()));
        var cacheRef = new AtomicReference<FcmPackageCache>();

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> {
                    // Simulate policy switching to grant whitelist & global reeval seeing PENDING
                    // right before runLookup acquires stateLock to publish facts.
                    policyRef.set(new Hooker.PushPolicy(ExemptConfig.WHITELIST, Set.of("com.google.android.gm")));
                    assertEquals(FcmPackageCache.LookupStatus.PENDING,
                            cacheRef.get().checkPushExemption(policyRef.get(), 0, "com.google.android.gm", 10414));
                    return new FcmPackageCache.PackageFacts(true, true, false, false);
                },
                clock::get,
                executor,
                policyRef::get,
                reevaluated::add,
                (msg, err) -> fail("Unexpected error: " + msg));
        cacheRef.set(cache);

        // Enqueue while app is NOT yet in whitelist.
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(policyRef.get(), 0, "com.google.android.gm", 10414));

        // Lookup completes after whitelist changed while inFlight and MUST read current policy inside stateLock.
        executor.runAll();
        assertEquals(List.of(10414), reevaluated);
        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(policyRef.get(), 0, "com.google.android.gm", 10414));
    }

    @Test
    public void multiUserIsolationAndUidReuseNeverLeakAcrossUsers() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> {
                    if (userId == 0 && uid == 10414) {
                        return new FcmPackageCache.PackageFacts(true, true, false, false);
                    }
                    if (userId == 999 && uid == 99910414) {
                        return new FcmPackageCache.PackageFacts(true, false, false, false);
                    }
                    return FcmPackageCache.PackageFacts.missing();
                },
                clock::get,
                executor,
                () -> DEFAULT_POLICY,
                uid -> { },
                (msg, err) -> fail("Unexpected error: " + msg));

        cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414);
        cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414);
        cache.checkPushExemption(DEFAULT_POLICY, 999, "com.google.android.gm", 99910414);
        executor.runAll();

        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414));
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 999, "com.google.android.gm", 99910414));
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10499));
    }

    @Test
    public void expiredPositiveEntryDoesNotAuthorizeAndTriggersRefresh() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();
        var reevaluated = new ArrayList<Integer>();
        var fcmEnabled = new boolean[]{true};

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> new FcmPackageCache.PackageFacts(true, fcmEnabled[0], false, false),
                clock::get,
                executor,
                () -> DEFAULT_POLICY,
                reevaluated::add,
                (msg, err) -> fail("Unexpected error: " + msg));

        cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414);
        executor.runAll();
        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        reevaluated.clear();

        clock.addAndGet(FcmPackageCache.POSITIVE_TTL_MS + 1);
        fcmEnabled[0] = false;
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        executor.runAll();
        assertEquals(List.of(10414), reevaluated);
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
    }

    @Test
    public void invalidationDuringInFlightLookupDiscardsStaleResultAndTriggersRetryReeval() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();
        var reevaluated = new ArrayList<Integer>();
        var unlocked = new boolean[]{false};

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> new FcmPackageCache.PackageFacts(true, unlocked[0], false, false),
                clock::get,
                executor,
                () -> DEFAULT_POLICY,
                reevaluated::add,
                (msg, err) -> fail("Unexpected error: " + msg));

        // User 10 lookup starts before user unlock.
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414));

        // User 10 unlocks while lookup is in flight.
        unlocked[0] = true;
        cache.invalidateUser(10);
        reevaluated.clear();

        // Stale lookup finishes: must NOT cache stale facts, MUST request UID reevaluation so a fresh lookup runs.
        executor.runOne();
        assertEquals(List.of(1010414), reevaluated);
        reevaluated.clear();

        // Reevaluation triggers checkPushExemption -> fresh lookup succeeds with unlocked=true.
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414));
        executor.runOne();
        assertEquals(List.of(1010414), reevaluated);
        assertEquals(FcmPackageCache.LookupStatus.EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414));

        // Close before an in-flight lookup runs: must not cache or reevaluate.
        cache.invalidatePackage(10, "com.google.android.gm", 1010414);
        reevaluated.clear();
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414));
        cache.close();
        executor.runAll();
        assertTrue(reevaluated.isEmpty());
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 10, "com.google.android.gm", 1010414));
    }

    @Test
    public void transientInspectionErrorUsesShortBackoffWithoutReevaluating() {
        var clock = new AtomicLong(1000L);
        var executor = new ManualExecutor();
        var reevaluated = new ArrayList<Integer>();
        var errors = new AtomicInteger();

        var cache = new FcmPackageCache(
                (userId, pkg, uid) -> {
                    throw new IllegalStateException("PM unavailable");
                },
                clock::get,
                executor,
                () -> DEFAULT_POLICY,
                reevaluated::add,
                (msg, err) -> errors.incrementAndGet());

        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
        executor.runAll();
        assertEquals(1, errors.get());
        assertTrue(reevaluated.isEmpty());
        assertEquals(FcmPackageCache.LookupStatus.NOT_EXEMPT,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));

        clock.addAndGet(FcmPackageCache.ERROR_BACKOFF_MS + 1);
        assertEquals(FcmPackageCache.LookupStatus.PENDING,
                cache.checkPushExemption(DEFAULT_POLICY, 0, "com.google.android.gm", 10414));
    }
}
