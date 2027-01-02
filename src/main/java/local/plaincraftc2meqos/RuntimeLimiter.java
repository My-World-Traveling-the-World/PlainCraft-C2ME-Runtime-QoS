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
    // 0.3.4：NORMAL 档位（玩家正常跑图/游玩）从"试探式慢爬"改为"直接给足"。
    //
    // 背景（2026-09-18 真机，用 javap + 直接反射调用实测）：
    //   limitForProfile(pool=12) 实测 NORMAL -> 5、CHUNKY -> 12。
    //   而 NORMAL 只有 5 的原因是这套自适应在【CPU 常年高位】的机器上必然卡死：
    //     healthy 要求 cpu < 0.65 才允许 +1，softPressure 在 cpu >= 0.80 就 -1，
    //   本机跑图期 CPU 稳定在 80~100%，于是"永远升不上去、还一路被减"，
    //   起步值 4 就是它的上限，实际长期停在 2~5。
    //   16 逻辑核里 11 个闲置，区块生成自然追不上玩家 → LOD 大片空白。
    //
    // 现在改为：起步就给 {#NORMAL_INITIAL_WORKERS}，只有在 CPU 接近打满时才回收，
    // 且保底 {#NORMAL_PRESSURE_FLOOR}。CPU 高不再是"少给 worker"的理由 ——
    // worker 太少正是任务排队、CPU 反而更满的原因（真实成因是任务堆积，
    // 不是 worker 本身太多）。渲染线程的份额由 pool 大小（logical - reserve）
    // 与 CHUNKY/TELEPORT 档位共同保证。
    private static final int NORMAL_INITIAL_WORKERS = 8;
    /** 保底并发：低于此值 runtime prewarm 队列清不完，会形成"压力→更慢→更压"的死循环。 */
    private static final int NORMAL_PRESSURE_FLOOR = 5;
    private static final int NORMAL_RAMP_STEP = 2;
    private static final long NORMAL_ADAPT_REFRESH_NANOS = 1_000_000_000L;
    /** CPU 低于此值才算"健康"、可以继续加 worker。 */
    private static final double NORMAL_RAMP_CPU_THRESHOLD = 0.88D;
    private static final double NORMAL_RAMP_HEAP_THRESHOLD = 0.80D;
    /** CPU 超过此值才轻度回收 1 个。 */
    private static final double NORMAL_SOFT_PRESSURE_CPU = 0.94D;
    private static final double NORMAL_SOFT_PRESSURE_HEAP = 0.88D;
    /** CPU 超过此值才减半。 */
    private static final double NORMAL_HARD_PRESSURE_CPU = 0.98D;
    private static final double NORMAL_HARD_PRESSURE_HEAP = 0.94D;
    /**
     * 高速巡航（鞘翅/极速飞行）档：故意低于 NORMAL，因为玩家每 tick 跨越的区块数
     * 远大于正常跑图，给再多 worker 也追不上，只会把 CPU 全吃掉、拖垮渲染。
     * 这里保持 5 不动：0.3.4 只改了 NORMAL（有实测依据 —— 跑图期 16 核只用 5 个），
     * 巡航档属于显式的 CPU 保护，没有实测数据支持就不动它。
     */
    private static final int HYPERSPEED_LIMIT = 5;
    private static final int TELEPORT_LIMIT = 12;
    /**
     * 0.3.5：NORMAL 档在「玩家前台活动」（移动/交互）时的并发上限。
     *
     * <p>目的（用户 2026-09-18 要求）：跑图时把 C2ME 的世界生成并发让出一部分给渲染，
     * 帧率更稳；一旦停下（静止）立刻恢复到 {@code normalAdaptiveLimit} 的更高值。
     * 只作用于 NORMAL —— Chunky 独占期必须满载、超速飞行走它自己的档，
     * 两者都在 {@link #limitForProfile} 里显式跳过本限制。</p>
     *
     * <p>取值 5：与改动前的实测水平一致（那时 NORMAL 长期停在 2~5），既能把
     * 移动期的 CPU 抢占用降下来，又不会低到让 LOD 完全追不上 —— 5 个 worker
     * 在 16 核机器上仍有足够吞吐维持跑图时的区块补给。</p>
     */
    private static final int FOREGROUND_LIMIT = 5;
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
    private static volatile boolean foreground;
    private static volatile int framePressure;
    private static volatile int heapPressure;
    private static volatile boolean generationHeadroom;
    private static volatile boolean ingestBacklog;
    private static int active;
    private static int waiting;
    private static int maximumObservedActive;
    private static int reportedNoTickProfile = -1;
    private static int reportedNoTickConfigured = -1;
    private static int reportedNoTickEffective = -1;

    private RuntimeLimiter() {
    }

    public static void beforeTaskPoll() {
        POLL_CALLS.incrementAndGet();
        if (!REPORTED_ACTIVE.get() && REPORTED_ACTIVE.compareAndSet(false, true)) {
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
        reportProfile(currentProfile());
        if (Boolean.TRUE.equals(ADMITTED.get())) {
            return;
        }
        boolean interrupted = false;
        synchronized (MONITOR) {
            while (active >= currentLimit()) {
                try {
                    ++waiting;
                    MONITOR.wait(25L);
                } catch (InterruptedException exception) {
                    interrupted = true;
                } finally {
                    --waiting;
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
        // Fixed worker threads reuse the same entry across polls.
        ADMITTED.set(Boolean.FALSE);
        synchronized (MONITOR) {
            if (active > 0) {
                --active;
            }
            if (waiting > 0) MONITOR.notify();
        }
    }

    public static int currentLimit() {
        return limitForProfile(currentProfile(), currentWorkerPoolSize());
    }

    public static int workerPoolSize(int configuredParallelism) {
        // 0.3.3：池大小改为【只按 CPU 核数】决定，不再掺入堆占用率。
        //
        // 背景（2026-09-14 真机）：GlobalExecutors.<clinit> 只在【启动时执行一次】，
        // 而启动/预热阶段堆占用率天然偏高（本机实测启动瞬间即 ≥0.90），于是
        // hardwareBudgetForTest 的 pressureBudget 档位把池砍半：
        //     cpuBudget = 16 - reserve(2) = 14  →  pressureBudget = 14/2 = 7
        // 池大小就此【永久定为 7】，之后堆回落到 ~67% 也不会重建（<clinit> 不再跑），
        // 而 Math.min(configured, autoBudget) 又让 manual=14 同样被夹到 7。
        // 结果：16 核机器上世界生成长期只有 7 个 worker（实测 CPU 84.8%、
        // 0/16 核空闲，却仍跑不满 —— 是线程数不够，不是调度问题）。
        //
        // 现在池大小只取决于【核数】，天然适配任何机器（16→14、8→6、32→30、
        // 4→3），"按硬件自动"的语义不变，只是不再被启动瞬间的内存假象干扰。
        // 运行期的内存压力仍由 beforeTaskPoll() 的 currentLimit() 动态调节，
        // 那里能看到实时堆占用，属于正确的干预位置。
        return cpuOnlyPoolSize();
    }

    /**
     * 仅按逻辑核数推导的 worker 池上限：留出少量核给渲染/系统。
     * 与 {@link #hardwareBudgetForTest} 的 cpuBudget 采用同一套保留策略，
     * 保证两者口径一致。
     */
    static int cpuOnlyPoolSize() {
        return Math.max(1, cpuOnlyPoolSizeForTest(Runtime.getRuntime().availableProcessors()));
    }

    static int cpuOnlyPoolSizeForTest(int processors) {
        int logical = Math.max(1, processors);
        int reserve = logical <= 4 ? 1 : Math.max(2, logical / 6);
        return Math.max(1, logical - reserve);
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
        // 0.3.3：内存压力档位放宽。ZGC 下堆占用率高是常态（本机实测真生成期
        // 在 58~94% 之间来回震荡，且 97.9% 也能自行回落到 61%），用 0.80/0.90
        // 两级大幅降级会把并发砍掉四分之一到一半，反而拖慢生成、延长堆高位时间。
        // 收敛为单级、且只在接近打满（0.99）时才轻度降级（保留 3/4），
        // 既维持"按硬件自动"，又不再被正常的堆波动误伤。
        int pressureBudget = heapUsageRatio >= 0.99D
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
                    double heapRatio = used / (double) runtime.maxMemory();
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
            // Status queries used to call back through reflection for every worker poll.
            boolean normal = !teleport && !chunky && !hyperspeed;
            foreground = normal && invokeBoolean(ControlMethods.FOREGROUND_ACTIVE);
            framePressure = normal ? Integer.getInteger("plaincraft.autotune.framePressure", 0) : 0;
            heapPressure = Integer.getInteger("plaincraft.autotune.heapPressure", 0);
            int retained = chunky ? Integer.getInteger("plaincraft.autotune.afterGcPercent", -1) : -1;
            generationHeadroom = generationHeadroom(retained, heapPressure, generationHeadroom);
            ingestBacklog = !chunky && invokeBoolean(ControlMethods.INGEST_BACKLOG);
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
        // Chunky's producer already owns the in-flight window. Keep the worker
        // pool available to complete those chunks when post-GC space permits.
        int pressure = heapPressure;
        if (profile == PROFILE_CHUNKY && pressure == 2 && generationHeadroom) pressure = 1;
        return pressureLimit(requested, workerPoolSize, profile == PROFILE_NORMAL,
                foreground, framePressure, pressure);
    }

    static boolean generationHeadroom(int retained, int heap, boolean previous) {
        return heap < 3 && retained >= 0 && retained <= (previous ? 82 : 81);
    }

    static int pressureLimit(int requested, int pool, boolean gameplay, boolean moving, int frame, int heap) {
        int limit = Math.min(requested, pool);
        if (gameplay) {
            if (moving) limit = Math.min(limit, FOREGROUND_LIMIT);
            if (frame >= 3) limit = Math.min(limit, Math.max(2, pool / 4));
            else if (frame == 2) limit = Math.min(limit, Math.max(2, pool / 2));
        }
        // Let already running work drain. Retain spare workers for dependent tasks.
        if (heap >= 3) limit = Math.min(limit, Math.max(2, pool / 4));
        else if (heap == 2) limit = Math.min(limit, Math.max(2, pool / 2));
        return Math.max(1, limit);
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
                    double heap = used / (double) runtime.maxMemory();
                    double cpu = readSystemCpuLoad();
                    int previous = Math.min(normalAdaptiveLimit, pool);
                    int floor = Math.min(NORMAL_PRESSURE_FLOOR, pool);
                    // 0.3.4：健康线只需"没到降级线"即可继续加。原来要求 cpu < 0.65
                    // 才算健康，在本机（跑图期 CPU 稳定 80~100%）永远不成立，
                    // 于是起步值就是上限。现在降到 0.88，并把加档步长提到 2，
                    // 让 NORMAL 能真正爬到 NORMAL_INITIAL_WORKERS 之上。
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

    static double readSystemCpuLoad() {
        try {
            // The concrete MXBean implementation is in a non-exported JDK package.
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean) {
                double load = bean.getCpuLoad();
                return load >= 0.0D && load <= 1.0D ? load : -1.0D;
            }
        } catch (LinkageError | RuntimeException ignored) {
            // Optional telemetry; heap pressure still controls the ramp.
        }
        return -1.0D;
    }

    private static int noTickLoadLimitForProfile(int profile, int configuredLimit) {
        int configured = Math.max(1, configuredLimit);
        int requested = switch (profile) {
            case PROFILE_TELEPORT -> Math.min(configured, TELEPORT_NO_TICK_LOAD_LIMIT);
            case PROFILE_HYPERSPEED -> Math.min(configured, HYPERSPEED_NO_TICK_LOAD_LIMIT);
            default -> configured;
        };
        return backgroundLoads(requested, profile == PROFILE_CHUNKY, framePressure, heapPressure, ingestBacklog);
    }

    // Limit speculative reads before they allocate NBT and light data. Never
    // stall a worker that already owns a chunk-system lock or a player ticket.
    static int backgroundLoads(int requested, boolean generation, int frame, int heap, boolean backlog) {
        if (heap >= 3) return Math.min(requested, 2);
        if (generation) return requested;
        if (backlog && heap >= 2) return Math.min(requested, 2);
        if (backlog || frame >= 3) return Math.min(requested, 4);
        if (frame >= 2 || heap >= 2) return Math.min(requested, 8);
        return requested;
    }

    private static void reportProfile(int profile) {
        if (REPORTED_PROFILE.get() == profile || REPORTED_PROFILE.getAndSet(profile) == profile) {
            return;
        }
        int limit = limitForProfile(profile, currentWorkerPoolSize());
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
        private static final Method CHUNKY_ACTIVE = findGenerationPriority();
        private static final Method INGEST_BACKLOG = findBooleanMethod(
                "local.plaincraftchunkyautogen.VoxyIngestProgress", "backlogHigh");
        private static Method findGenerationPriority() {
            String controller = "local.plaincraftchunkyautogen.AdaptiveChunkController";
            Method priority = findBooleanMethod(controller, "generationPriorityActive");
            return priority != null ? priority : findBooleanMethod(controller, "hasActiveTasks");
        }
        private static final Method HYPERSPEED_ACTIVE = findBooleanMethod(
                "local.plaincraft.hyperspeed.CruiseState", "isCpuProtectionActive");
        /**
         * 0.3.5：玩家前台活动（移动/交互）。chunky-autogen 侧已经做好位移采样与
         * 交互时间窗的合成，这里只读结果，避免在 QoS 里重复实现一套判定。
         * 缺失时 findBooleanMethod 返回 null，isForegroundActivityActive() 退化为 false。
         */
        private static final Method FOREGROUND_ACTIVE = findBooleanMethod(
                "local.plaincraftchunkyautogen.PlayerChunkPriorityGuard", "isForegroundActivityActive");

        private ControlMethods() {
        }
    }
}
