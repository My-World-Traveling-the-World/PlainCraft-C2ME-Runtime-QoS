package local.plaincraftc2meqos;

import java.io.IOException;
import java.io.Reader;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class RuntimeLimiter {
    private static final int PROFILE_NORMAL = 0;
    private static final int PROFILE_HYPERSPEED = 1;
    private static final int PROFILE_CHUNKY = 2;
    private static final int PROFILE_TELEPORT = 3;
    private static final int NORMAL_INITIAL_WORKERS = 4;
    private static final int NORMAL_PRESSURE_FLOOR = 2;
    private static final int NORMAL_RAMP_STEP = 1;
    private static final long NORMAL_ADAPT_REFRESH_NANOS = 2_000_000_000L;
    private static final double NORMAL_RAMP_CPU_THRESHOLD = 0.65D;
    private static final double NORMAL_RAMP_HEAP_THRESHOLD = 0.70D;
    private static final double NORMAL_SOFT_PRESSURE_CPU = 0.80D;
    private static final double NORMAL_SOFT_PRESSURE_HEAP = 0.80D;
    private static final double NORMAL_HARD_PRESSURE_CPU = 0.92D;
    private static final double NORMAL_HARD_PRESSURE_HEAP = 0.90D;
    private static final int HYPERSPEED_LIMIT = 5;
    private static final int TELEPORT_LIMIT = 12;
    private static final int AUTO_PARALLELISM = 0;
    private static final long HARDWARE_REFRESH_NANOS = 1_000_000_000L;
    private static final int HYPERSPEED_NO_TICK_LOAD_LIMIT = 8;
    private static final int TELEPORT_NO_TICK_LOAD_LIMIT = 12;
    private static final long PROFILE_REFRESH_NANOS = 25_000_000L;
    private static final Object MONITOR = new Object();
    private static final ThreadLocal<Boolean> ADMITTED = new ThreadLocal<>();
    private static final int CONFIGURED_PARALLELISM = loadConfiguredParallelism();
    private static volatile int workerPoolSize = workerPoolSizeForTest(
            CONFIGURED_PARALLELISM, Runtime.getRuntime().availableProcessors());
    private static volatile long workerPoolRefreshNanos;
    private static volatile int normalAdaptiveLimit = Math.min(NORMAL_INITIAL_WORKERS, workerPoolSize);
    private static volatile long normalAdaptiveRefreshNanos;
    private static final AtomicBoolean REPORTED_ACTIVE = new AtomicBoolean();
    private static final AtomicInteger REPORTED_PROFILE = new AtomicInteger(-1);
    private static final AtomicLong POLL_CALLS = new AtomicLong();
    private static final AtomicLong NO_TICK_LIMIT_CALLS = new AtomicLong();
    private static volatile long refreshAfterNanos;
    private static volatile int cachedProfile = PROFILE_NORMAL;
    private static int active;
    private static int maximumObservedActive;
    private static int reportedNoTickProfile = -1;
    private static int reportedNoTickConfigured = -1;
    private static int reportedNoTickEffective = -1;

    private RuntimeLimiter() {
    }

    public static void beforeTaskPoll() {
        POLL_CALLS.incrementAndGet();
        int profile = currentProfile();
        int limit = limitForProfile(profile, workerPoolSize);
        if (REPORTED_ACTIVE.compareAndSet(false, true)) {
            System.out.printf(
                    "[PlainCraft C2ME QoS] Direct WorkerThread gate active: configuredPool=%s, logical=%d, dynamicBudget=%d, actualPool=%d, normal=%d, hyperspeed=%d, chunky=%d, teleport=%d.%n",
                    CONFIGURED_PARALLELISM > 0 ? Integer.toString(CONFIGURED_PARALLELISM) : "auto",
                    Runtime.getRuntime().availableProcessors(),
                    currentWorkerPoolSize(),
                    workerPoolSize,
                    limitForTest(false, false, false, Runtime.getRuntime().availableProcessors(),
                            CONFIGURED_PARALLELISM),
                    limitForTest(false, false, true, Runtime.getRuntime().availableProcessors(),
                            CONFIGURED_PARALLELISM),
                    limitForTest(false, true, false, Runtime.getRuntime().availableProcessors(),
                            CONFIGURED_PARALLELISM),
                    limitForTest(true, true, true, Runtime.getRuntime().availableProcessors(),
                            CONFIGURED_PARALLELISM));
        }
        reportProfile(profile, limit);
        if (Boolean.TRUE.equals(ADMITTED.get())) {
            return;
        }
        boolean interrupted = false;
        synchronized (MONITOR) {
            while (active >= currentLimit()) {
                try {
                    MONITOR.wait(1L);
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
            ++active;
            maximumObservedActive = Math.max(maximumObservedActive, active);
            ADMITTED.set(Boolean.TRUE);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public static void afterTaskPoll() {
        if (!Boolean.TRUE.equals(ADMITTED.get())) {
            return;
        }
        ADMITTED.remove();
        synchronized (MONITOR) {
            if (active > 0) {
                --active;
            }
            MONITOR.notifyAll();
        }
    }

    public static int currentLimit() {
        return limitForProfile(currentProfile(), currentWorkerPoolSize());
    }

    public static int workerPoolSize(int configuredParallelism) {
        // In auto mode the C2ME-provided static value is only a legacy hint;
        // use the live hardware budget so a stale value such as 9 cannot cap
        // modern hybrid CPUs.
        return currentWorkerPoolSize();
    }

    public static int noTickLoadLimit(int configuredLimit) {
        NO_TICK_LIMIT_CALLS.incrementAndGet();
        int profile = currentProfile();
        int effective = noTickLoadLimitForProfile(profile, configuredLimit);
        reportNoTickProfile(profile, configuredLimit, effective);
        return effective;
    }

    public static long pollCalls() {
        return POLL_CALLS.get();
    }

    public static long noTickLimitCalls() {
        return NO_TICK_LIMIT_CALLS.get();
    }

    public static int maximumObservedActive() {
        synchronized (MONITOR) {
            return maximumObservedActive;
        }
    }

    public static int limitForTest(
            boolean teleportActive,
            boolean chunkyActive,
            boolean hyperspeedActive,
            int processors,
            int configuredParallelism) {
        int profile = teleportActive
                ? PROFILE_TELEPORT
                : chunkyActive
                ? PROFILE_CHUNKY
                : hyperspeedActive ? PROFILE_HYPERSPEED : PROFILE_NORMAL;
        return limitForProfile(profile,
                workerPoolSizeForTest(configuredParallelism, processors));
    }

    public static int noTickLoadLimitForTest(
            boolean teleportActive,
            boolean chunkyActive,
            boolean hyperspeedActive,
            int configuredLimit) {
        int profile = teleportActive
                ? PROFILE_TELEPORT
                : chunkyActive
                ? PROFILE_CHUNKY
                : hyperspeedActive ? PROFILE_HYPERSPEED : PROFILE_NORMAL;
        return noTickLoadLimitForProfile(profile, configuredLimit);
    }

    public static int workerPoolSizeForTest(int configuredParallelism, int processors) {
        int logical = Math.max(1, processors);
        int dynamic = hardwareBudgetForTest(logical, 16_384, 0.0D);
        if (configuredParallelism <= AUTO_PARALLELISM) return dynamic;
        return Math.min(configuredParallelism, dynamic);
    }

    static int hardwareBudgetForTest(int logicalProcessors, int maxHeapMb, double heapUsageRatio) {
        int logical = Math.max(1, logicalProcessors);
        int reserve = logical <= 4 ? 1 : Math.max(2, logical / 6);
        int cpuBudget = Math.max(1, logical - reserve);
        int memoryBudget = maxHeapMb < 4_096
                ? Math.max(2, logical / 2)
                : maxHeapMb < 8_192
                ? Math.max(3, logical * 3 / 4)
                : logical;
        int pressureBudget = heapUsageRatio >= 0.90D
                ? Math.max(1, cpuBudget / 2)
                : heapUsageRatio >= 0.80D
                ? Math.max(1, cpuBudget * 3 / 4)
                : cpuBudget;
        // No arbitrary global cap in automatic mode. The CPU/heap-derived
        // budget is the ceiling and pressureBudget reduces it when needed.
        return Math.max(1, Math.min(cpuBudget, Math.min(memoryBudget, pressureBudget)));
    }

    private static int currentWorkerPoolSize() {
        long now = System.nanoTime();
        if (now - workerPoolRefreshNanos >= HARDWARE_REFRESH_NANOS) {
            synchronized (RuntimeLimiter.class) {
                now = System.nanoTime();
                if (now - workerPoolRefreshNanos >= HARDWARE_REFRESH_NANOS) {
                    Runtime runtime = Runtime.getRuntime();
                    long total = runtime.totalMemory();
                    long used = total - runtime.freeMemory();
                    double heapRatio = total <= 0L ? 0.0D : used / (double) total;
                    int autoBudget = hardwareBudgetForTest(
                            runtime.availableProcessors(),
                            (int) Math.min(Integer.MAX_VALUE, runtime.maxMemory() / 1024L / 1024L),
                            heapRatio);
                    int configured = CONFIGURED_PARALLELISM > 0 ? CONFIGURED_PARALLELISM : AUTO_PARALLELISM;
                    int resolved = configured > 0 ? Math.min(configured, autoBudget) : autoBudget;
                    if (resolved != workerPoolSize) {
                        System.out.printf(
                                "[PlainCraft C2ME QoS] Hardware budget changed: logical=%d, heap=%.1f%%, autoBudget=%d, configured=%s, effective=%d.%n",
                                runtime.availableProcessors(), heapRatio * 100.0D, autoBudget,
                                configured > 0 ? Integer.toString(configured) : "auto", resolved);
                    }
                    workerPoolSize = resolved;
                    workerPoolRefreshNanos = now;
                }
            }
        }
        return Math.max(1, workerPoolSize);
    }

    private static int currentProfile() {
        long now = System.nanoTime();
        if (now - refreshAfterNanos < 0L) {
            return cachedProfile;
        }
        synchronized (RuntimeLimiter.class) {
            now = System.nanoTime();
            if (now - refreshAfterNanos < 0L) {
                return cachedProfile;
            }
            boolean teleport = invokeBoolean(ControlMethods.TWILIGHT_SERVER_ACTIVE)
                    || invokeBoolean(ControlMethods.GATEWAY_SERVER_ACTIVE)
                    || invokeBoolean(ControlMethods.CHUNKY_TELEPORT_ACTIVE)
                    || invokeBoolean(ControlMethods.TWILIGHT_CLIENT_ACTIVE);
            boolean chunky = !teleport && invokeBoolean(ControlMethods.CHUNKY_ACTIVE);
            boolean hyperspeed = !teleport && !chunky
                    && invokeBoolean(ControlMethods.HYPERSPEED_ACTIVE);
            cachedProfile = teleport
                    ? PROFILE_TELEPORT
                    : chunky
                    ? PROFILE_CHUNKY
                    : hyperspeed ? PROFILE_HYPERSPEED : PROFILE_NORMAL;
            refreshAfterNanos = now + PROFILE_REFRESH_NANOS;
            return cachedProfile;
        }
    }

    private static int limitForProfile(int profile, int workerPoolSize) {
        int requested = switch (profile) {
            case PROFILE_TELEPORT -> TELEPORT_LIMIT;
            case PROFILE_CHUNKY -> Math.max(1, workerPoolSize);
            case PROFILE_HYPERSPEED -> HYPERSPEED_LIMIT;
            default -> normalAdaptiveLimit(workerPoolSize);
        };
        return Math.max(1, Math.min(requested, Math.max(1, workerPoolSize)));
    }

    private static int normalAdaptiveLimit(int poolSize) {
        int pool = Math.max(1, poolSize);
        long now = System.nanoTime();
        if (now - normalAdaptiveRefreshNanos >= NORMAL_ADAPT_REFRESH_NANOS) {
            synchronized (RuntimeLimiter.class) {
                now = System.nanoTime();
                if (now - normalAdaptiveRefreshNanos >= NORMAL_ADAPT_REFRESH_NANOS) {
                    Runtime runtime = Runtime.getRuntime();
                    long total = runtime.totalMemory();
                    long used = total - runtime.freeMemory();
                    double heap = total <= 0L ? 0.0D : used / (double) total;
                    double cpu = readSystemCpuLoad();
                    int previous = Math.min(normalAdaptiveLimit, pool);
                    int floor = Math.min(NORMAL_PRESSURE_FLOOR, pool);
                    boolean hardPressure = heap >= NORMAL_HARD_PRESSURE_HEAP
                            || (cpu >= 0.0D && cpu >= NORMAL_HARD_PRESSURE_CPU);
                    boolean softPressure = heap >= NORMAL_SOFT_PRESSURE_HEAP
                            || (cpu >= 0.0D && cpu >= NORMAL_SOFT_PRESSURE_CPU);
                    boolean healthy = heap < NORMAL_RAMP_HEAP_THRESHOLD
                            && (cpu < 0.0D || cpu < NORMAL_RAMP_CPU_THRESHOLD);
                    int next = previous;
                    if (hardPressure) {
                        next = Math.max(floor, Math.min(previous - 2, Math.max(1, previous / 2)));
                    } else if (softPressure) {
                        next = Math.max(floor, previous - 1);
                    } else if (healthy) {
                        next = Math.min(pool, previous + NORMAL_RAMP_STEP);
                    }
                    normalAdaptiveLimit = Math.max(1, next);
                    normalAdaptiveRefreshNanos = now;
                    if (normalAdaptiveLimit != previous) {
                        System.out.printf(
                                "[PlainCraft C2ME QoS] Normal adaptive lane changed: cpu=%.1f%%, heap=%.1f%%, pool=%d, previous=%d, effective=%d.%n",
                                cpu < 0.0D ? -1.0D : cpu * 100.0D,
                                heap * 100.0D, pool, previous, normalAdaptiveLimit);
                    }
                }
            }
        }
        return Math.max(1, Math.min(normalAdaptiveLimit, pool));
    }

    private static double readSystemCpuLoad() {
        try {
            Object bean = ManagementFactory.getOperatingSystemMXBean();
            Method method = bean.getClass().getMethod("getCpuLoad");
            if (!method.canAccess(bean)) {
                method.setAccessible(true);
            }
            Object value = method.invoke(bean);
            if (value instanceof Number number) {
                double load = number.doubleValue();
                return load >= 0.0D && load <= 1.0D ? load : -1.0D;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Optional telemetry; heap pressure still controls the ramp.
        }
        return -1.0D;
    }

    private static int noTickLoadLimitForProfile(int profile, int configuredLimit) {
        int configured = Math.max(1, configuredLimit);
        return switch (profile) {
            case PROFILE_TELEPORT -> Math.min(configured, TELEPORT_NO_TICK_LOAD_LIMIT);
            case PROFILE_HYPERSPEED -> Math.min(configured, HYPERSPEED_NO_TICK_LOAD_LIMIT);
            default -> configured;
        };
    }

    private static void reportProfile(int profile, int limit) {
        int previous = REPORTED_PROFILE.getAndSet(profile);
        if (previous == profile) {
            return;
        }
        String name = switch (profile) {
            case PROFILE_TELEPORT -> "teleport";
            case PROFILE_CHUNKY -> "chunky";
            case PROFILE_HYPERSPEED -> "hyperspeed";
            default -> "normal";
        };
        System.out.printf("[PlainCraft C2ME QoS] Profile=%s, workerLimit=%d.%n", name, limit);
    }

    private static void reportNoTickProfile(int profile, int configured, int effective) {
        synchronized (RuntimeLimiter.class) {
            if (reportedNoTickProfile == profile
                    && reportedNoTickConfigured == configured
                    && reportedNoTickEffective == effective) {
                return;
            }
            reportedNoTickProfile = profile;
            reportedNoTickConfigured = configured;
            reportedNoTickEffective = effective;
        }
        String name = switch (profile) {
            case PROFILE_TELEPORT -> "teleport";
            case PROFILE_CHUNKY -> "chunky";
            case PROFILE_HYPERSPEED -> "hyperspeed";
            default -> "normal";
        };
        System.out.printf(
                "[PlainCraft C2ME QoS] NoTickVD profile=%s, configured=%d, effective=%d, calls=%d, sources(chunky=%s,hyperspeed=%s).%n",
                name,
                configured,
                effective,
                NO_TICK_LIMIT_CALLS.get(),
                ControlMethods.CHUNKY_ACTIVE != null,
                ControlMethods.HYPERSPEED_ACTIVE != null);
    }

    private static int loadConfiguredParallelism() {
        Properties properties = new Properties();
        Path path = Path.of("config", "plaincraft-chunky-autogen.properties");
        if (Files.isRegularFile(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException ignored) {
                // Fall through to the processor-derived default.
            }
        }
        String mode = properties.getProperty("performanceC2meParallelismMode", "auto").trim();
        if (!mode.equalsIgnoreCase("manual")) {
            // AutoTune historically writes a numeric performanceC2meParallelism
            // value. Without an explicit manual mode that value is treated as a
            // stale hint, so it cannot silently cap a newer hybrid CPU at nine.
            return AUTO_PARALLELISM;
        }
        String value = properties.getProperty("performanceC2meParallelism", "auto").trim();
        if (value.isEmpty() || value.equalsIgnoreCase("auto") || value.equalsIgnoreCase("dynamic")) {
            return AUTO_PARALLELISM;
        }
        try {
            if (!value.isEmpty()) {
                return Math.max(1, Math.min(128, Integer.parseInt(value)));
            }
        } catch (NumberFormatException ignored) {
            // Fall through to the processor-derived default.
        }
        int processors = Runtime.getRuntime().availableProcessors();
        return AUTO_PARALLELISM;
    }

    private static Method findBooleanMethod(String className, String methodName) {
        try {
            Class<?> owner = Class.forName(className, false, RuntimeLimiter.class.getClassLoader());
            Method method = owner.getMethod(methodName);
            return method.getReturnType() == boolean.class
                    && Modifier.isStatic(method.getModifiers()) ? method : null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            return null;
        }
    }

    private static boolean invokeBoolean(Method method) {
        if (method == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            return false;
        }
    }

    private static final class ControlMethods {
        private static final Method TWILIGHT_SERVER_ACTIVE = findBooleanMethod(
                "local.plaincraft.twilightteleportintent.TeleportDestinationPrewarmer", "active");
        private static final Method GATEWAY_SERVER_ACTIVE = findBooleanMethod(
                "local.plaincraft.immersivegatewaysstability.GatewayPrewarmManager", "active");
        private static final Method CHUNKY_TELEPORT_ACTIVE = findBooleanMethod(
                "local.plaincraftchunkyautogen.ChunkyRuntimeSafety", "teleportAdmissionPauseActive");
        private static final Method TWILIGHT_CLIENT_ACTIVE = findBooleanMethod(
                "local.plaincraft.twilightteleportintent.TeleportStreamingPriorityGate", "active");
        private static final Method CHUNKY_ACTIVE = findBooleanMethod(
                "local.plaincraftchunkyautogen.AdaptiveChunkController", "hasActiveTasks");
        private static final Method HYPERSPEED_ACTIVE = findBooleanMethod(
                "local.plaincraft.hyperspeed.CruiseState", "isCpuProtectionActive");

        private ControlMethods() {
        }
    }
}
