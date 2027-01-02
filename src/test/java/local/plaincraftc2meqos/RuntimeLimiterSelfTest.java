package local.plaincraftc2meqos;

import java.lang.management.ManagementFactory;

public final class RuntimeLimiterSelfTest {
    private RuntimeLimiterSelfTest() {
    }

    public static void main(String[] args) {
        require(RuntimeLimiter.workerPoolSizeForTest(0, 24) == 20,
                "24 logical processors should receive a dynamic 20-worker budget.");
        require(RuntimeLimiter.workerPoolSizeForTest(0, 16) == 14,
                "16 logical processors should receive a dynamic 14-worker budget.");
        require(RuntimeLimiter.workerPoolSizeForTest(0, 8) == 6,
                "8 logical processors should receive a dynamic 6-worker budget.");
        require(RuntimeLimiter.workerPoolSizeForTest(0, 128) > 64,
                "Automatic hardware budget must not retain the legacy 64-worker ceiling.");
        require(RuntimeLimiter.workerPoolSizeForTest(6, 32) == 6,
                "A low hardware plan must not be promoted by a high logical-thread count.");
        require(RuntimeLimiter.workerPoolSizeForTest(9, 8) == 6,
                "Manual parallelism must still respect the dynamic processor budget.");
        int normalLimit = RuntimeLimiter.limitForTest(false, false, false, 16, 9);
        require(normalLimit >= 1 && normalLimit <= 9,
                "Normal play must use an adaptive limit within the hardware budget.");
        require(RuntimeLimiter.limitForTest(false, false, true, 16, 9) == 5,
                "HyperSpeed must use 5 workers.");
        require(RuntimeLimiter.limitForTest(false, true, true, 24, 0) == 20,
                "Chunky must use the dynamic hardware budget instead of a fixed nine-worker cap.");
        require(RuntimeLimiter.pressureLimit(14, 14, false, true, 3, 0) == 14,
                "Frame pressure cannot throttle startup or manual generation.");
        require(RuntimeLimiter.pressureLimit(14, 14, false, false, 0, 2) == 7,
                "Heap pressure must still limit concurrent generation.");
        require(RuntimeLimiter.generationHeadroom(81, 2, false)
                        && RuntimeLimiter.generationHeadroom(82, 2, true)
                        && !RuntimeLimiter.generationHeadroom(82, 2, false)
                        && !RuntimeLimiter.generationHeadroom(83, 2, true)
                        && !RuntimeLimiter.generationHeadroom(75, 3, true)
                        && !RuntimeLimiter.generationHeadroom(-1, 2, true),
                "The generation window needs measured headroom and must yield at critical pressure.");
        require(RuntimeLimiter.pressureLimit(14, 14, true, true, 1, 0) == 5
                        && RuntimeLimiter.pressureLimit(14, 14, true, true, 3, 0) == 3,
                "Moving and render pressure must bound normal play independently.");
        require(RuntimeLimiter.pressureLimit(1, 1, true, true, 3, 3) == 1,
                "Pressure must respect the single-worker floor.");
        require(RuntimeLimiter.limitForTest(true, true, true, 24, 0) == 12,
                "Teleport retains its bounded safety profile while Chunky is dynamic.");
        require(RuntimeLimiter.limitForTest(true, true, true, 32, 6) == 6,
                "Teleport must retain the low hardware-plan ceiling.");
        require(RuntimeLimiter.limitForTest(false, true, false, 4, 9) == 3,
                "The dynamic budget must reserve one logical processor on a four-thread host.");
        require(RuntimeLimiter.limitForTest(false, false, true, 1, 9) == 1,
                "The limit must retain a one-worker floor.");
        require(RuntimeLimiter.noTickLoadLimitForTest(false, false, false, 24) == 24,
                "Normal play must preserve the configured no-tick load limit.");
        require(RuntimeLimiter.noTickLoadLimitForTest(false, false, true, 24) == 8,
                "HyperSpeed must cap no-tick loads at eight.");
        require(RuntimeLimiter.noTickLoadLimitForTest(false, true, true, 24) == 24,
                "Chunky must preserve the configured no-tick load limit.");
        require(RuntimeLimiter.noTickLoadLimitForTest(true, true, true, 24) == 12,
                "Teleport must cap unrelated no-tick loads at twelve.");
        require(RuntimeLimiter.noTickLoadLimitForTest(false, false, true, 4) == 4,
                "HyperSpeed must not raise a lower configured no-tick limit.");
        require(RuntimeLimiter.noTickLoadLimitForTest(false, false, true, 0) == 1,
                "The no-tick limit must retain a one-load floor.");
        require(RuntimeLimiter.backgroundLoads(32, false, 2, 0, false) == 8
                        && RuntimeLimiter.backgroundLoads(32, false, 3, 0, false) == 4
                        && RuntimeLimiter.backgroundLoads(32, false, 0, 2, false) == 8
                        && RuntimeLimiter.backgroundLoads(32, false, 0, 0, true) == 4
                        && RuntimeLimiter.backgroundLoads(32, false, 0, 2, true) == 2
                        && RuntimeLimiter.backgroundLoads(32, true, 3, 2, true) == 32
                        && RuntimeLimiter.backgroundLoads(32, true, 3, 3, false) == 2
                        && RuntimeLimiter.backgroundLoads(1, false, 3, 3, true) == 1,
                "NoTickVD pressure must bound new reads without raising a configured ceiling.");
        require(RuntimeLimiter.currentLimit() >= 1
                        && RuntimeLimiter.currentLimit() <= RuntimeLimiter.workerPoolSizeForTest(0, 24),
                "missing optional control mods must degrade to the adaptive normal profile");
        require(RuntimeLimiter.noTickLoadLimit(24) == 24,
                "the normal runtime profile must preserve configured no-tick loads");
        verifyCpuTelemetry();
        verifyWorkerPolls();
    }

    private static void verifyCpuTelemetry() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean
                && bean.getCpuLoad() >= 0.0D) {
            double load = RuntimeLimiter.readSystemCpuLoad();
            require(load >= 0.0D && load <= 1.0D,
                    "The limiter must read available CPU telemetry without opening JDK internals.");
        }
    }

    private static void verifyWorkerPolls() {
        pollRepeatedly(10_000);
        require(RuntimeLimiter.maximumObservedActive() == 1, "One worker must reuse its admission slot.");
        if (ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean threads
                && threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled()) {
            int polls = 20_000;
            long before = threads.getCurrentThreadAllocatedBytes();
            pollRepeatedly(polls);
            long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            // Allow occasional profile refreshes, but catch even one new ThreadLocal entry per poll.
            require(allocated < polls * 16L, "Worker polls allocated " + allocated + " bytes for " + polls + " polls.");
        }
    }

    private static void pollRepeatedly(int polls) {
        for (int i = 0; i < polls; ++i) {
            RuntimeLimiter.beforeTaskPoll();
            RuntimeLimiter.afterTaskPoll();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
