# ASM 补丁与 QoS 策略参考

## 1. 运行时并发档位（`RuntimeLimiter`）

`RuntimeLimiter` 按优先级 `teleport > chunky > hyperspeed > normal` 动态判定当前并发上限：

| 档位 | 触发来源（反射探测） | Worker 并发上限 | NoTickVD 上限 |
|---|---|---|---|
| `teleport` | `TeleportDestinationPrewarmer` / `GatewayPrewarmManager` / `ChunkyRuntimeSafety.teleportAdmissionPauseActive` / `TeleportStreamingPriorityGate` | `min(12, workerPoolSize)` | `min(configured, 12)` |
| `chunky` | `AdaptiveChunkController.hasActiveTasks()` | `workerPoolSize`（硬件上限满载） | `configured` |
| `hyperspeed` | `CruiseState.isCpuProtectionActive()` | `min(5, workerPoolSize)` | `min(configured, 8)` |
| `normal` | 默认游玩态 | 自适应爬坡/回收：初始 `8`，步长 `2`，保底 `5`；若 `PlayerChunkPriorityGuard.isForegroundActivityActive()` 为真（移动/交互），再限制为 `min(limit, 5)` | `configured` |

### 核数与堆压力预算

- **初始线程池大小 `workerPoolSize(int)`**：仅按逻辑核数计算（`logical <= 4` 保留 `1` 核，否则保留 `max(2, logical / 6)` 核），避免启动阶段高堆占用的假象将池大小永久锁死。
- **运行期自适应阈值（`normalAdaptiveLimit`）**：
  - 加档（`+2`）：`heap < 80%` 且 `cpu < 88%`
  - 轻度回收（`-1`，不低于 `5`）：`heap >= 88%` 或 `cpu >= 94%`
  - 重度回收（`min(prev - 2, prev / 2)`，不低于 `5`）：`heap >= 94%` 或 `cpu >= 98%`

## 2. `C2meNativesMathClassPatch` 索引契约

`com.ishland.c2me.opts.natives_math.common.NativeLoader` 静态初始化块通过 `c2me_natives_get_system_isa(boolean allowAVX512)` 返回 `ISA_x86_64` 枚举索引：

| 索引 | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
|---|---|---|---|---|---|---|---|---|---|---|
| ISA | `SSE2` | `SSE4_1` | `SSE4_2` | `AVX` | **`AVX2`** | `AVX2ADL` | `AVX512KNL` | `AVX512SKX` | `AVX512ICL` | `AVX512SPR` |

补丁在 `invokeExact(Z)I` 后的第一条 `ISTORE` 后插入 `Math.min(index, 4)`，确保不会选中索引 `5..9`（含 AVX2ADL 与全系 AVX512）。
