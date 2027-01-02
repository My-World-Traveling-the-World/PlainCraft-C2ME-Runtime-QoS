# ASM 补丁与 QoS 策略参考

## 1. 运行时并发档位（`RuntimeLimiter`）

`RuntimeLimiter` 按优先级 `teleport > chunky > hyperspeed > normal` 动态判定当前并发上限：

| 档位 | 触发来源（反射探测） | Worker 并发上限 | NoTickVD 上限 |
|---|---|---|---|
| `teleport` | `TeleportDestinationPrewarmer` / `GatewayPrewarmManager` / `ChunkyRuntimeSafety.teleportAdmissionPauseActive` / `TeleportStreamingPriorityGate` | `min(12, workerPoolSize)` | `min(configured, 12)` |
| `chunky` | `generationPriorityActive()`，旧版回退到 `hasActiveTasks()` | 手动预生成、预检及开局按线程池容量运行 | `configured` |
| `hyperspeed` | `CruiseState.isCpuProtectionActive()` | `min(5, workerPoolSize)` | `min(configured, 8)` |
| `normal` | 默认游玩态 | 自适应爬坡/回收：初始 `8`，步长 `2`，保底 `5`；若 `PlayerChunkPriorityGuard.isForegroundActivityActive()` 为真（移动/交互），再限制为 `min(limit, 5)` | `configured` |

### 核数与堆压力预算

0.3.8 按 JVM 最大堆计算占用率。堆压力为 2、3 时分别收至线程池的一半、四分之一，最低保留两路且服从当前池大小。普通游玩在帧率压力为 2、3 时也执行对应收缩。前台活动按 25 毫秒缓存，归还名额时只唤醒一名等待者。

手动预生成与开局预热在堆压力 2 档时，读取 AutoTune 发布的 `plaincraft.autotune.afterGcPercent`。回收后整数百分比至多 81% 时，已准入区块可用整个工作池完成，达到 83% 或读数缺失时回到半池。堆压力 3 档始终执行四分之一上限。

NoTickVD 按上表先取配置和场景上限。普通跑图帧压 2、3 档分别最多加载 8、4 块。预生成以外的场景在堆压 2 档时最多加载 8 块，Voxy 积压时最多 4 块，两者叠加时最多 2 块。堆压 3 档在所有场景均限制为至多 2 块。已提交的任务继续执行。

- **初始线程池大小 `workerPoolSize(int)`**：仅按逻辑核数计算（`logical <= 4` 保留 `1` 核，否则保留 `max(2, logical / 6)` 核），避免启动阶段高堆占用的假象将池大小永久锁死。
- **运行期自适应阈值（`normalAdaptiveLimit`）**：
  - 加档（`+2`）：`heap < 80%` 且 `cpu < 88%`
  - 轻度回收（`-1`，不低于 `5`）：`heap >= 88%` 或 `cpu >= 94%`
  - 重度回收（`min(prev - 2, prev / 2)`，不低于 `5`）：`heap >= 94%` 或 `cpu >= 98%`

### 2026-12-29　CPU 采样和工作线程轮询

普通游玩档通过 `com.sun.management.OperatingSystemMXBean.getCpuLoad()` 读取系统 CPU 负载。接口不可用或读数超出 `[0, 1]` 时返回 `-1`，由堆压力决定升降档。工作线程归还额度时将线程本地标记设为 `false`，下次轮询复用该标记。档位变化时日志才额外计算并发上限，每次准入仍检查当前额度。

JDK 21 固定堆 256 MiB，单线程运行普通档，用计数替身记录前台状态查询。预热 10 万次后测 3 轮，每轮 10 万次。旧实现和新包内的 `RuntimeLimiter` 分别查询 20 万次和 10 万次，`ThreadMXBean` 测得的每轮分配量中位数分别为 3,200,000 字节和 0 字节。系统 CPU 采样 3 次，旧实现均为 `-1`，新包均为 `1.0`。数据仅覆盖离线轮询，记录见本地 `build/verify-runtime-qos/poll-verification.log`。

使用 JDK 21、ASM 9.10.1 和本地基准包在 `build/verify-runtime-qos/` 执行完整 `build.py`。基准 SHA-256 校验、`-Xverify:all` 两项自测、5 个 ASM 补丁和 4 个嵌套包校验通过。回读确认嵌套包内两个限流类与本次编译结果逐字节一致。报告见 `build/verify-runtime-qos/build/build-report.json`。本地产物 `build/c2me-qos-patched.jar` 共 3,823,337 字节，SHA-256 `05973805eb3a5e7e1c885043973b1a45c8c807fb17feda196ba9416d79b141e8`。

2026-12-29 已按 `c2me` ID 更新启用包并复核摘要。传送集成用例按当次采样的并发预算与线程池容量判定普通档，覆盖自动、手动限 4 和单核限 1 三种设置。Chunky、Gateway 和 Twilight 的进入及恢复共 21 项检查通过。

## 2. `C2meNativesMathClassPatch` 索引契约

`com.ishland.c2me.opts.natives_math.common.NativeLoader` 静态初始化块通过 `c2me_natives_get_system_isa(boolean allowAVX512)` 返回 `ISA_x86_64` 枚举索引：

| 索引 | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
|---|---|---|---|---|---|---|---|---|---|---|
| ISA | `SSE2` | `SSE4_1` | `SSE4_2` | `AVX` | **`AVX2`** | `AVX2ADL` | `AVX512KNL` | `AVX512SKX` | `AVX512ICL` | `AVX512SPR` |

补丁在 `invokeExact(Z)I` 后的第一条 `ISTORE` 后插入 `Math.min(index, 4)`，确保不会选中索引 `5..9`（含 AVX2ADL 与全系 AVX512）。
