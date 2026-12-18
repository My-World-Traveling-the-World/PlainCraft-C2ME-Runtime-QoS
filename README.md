<div align="center">

# PlainCraft C2ME Runtime QoS

**面向 C2ME (`0.4.0-alpha.0.27` / MC 1.21.1) 的 ASM 字节码注入补丁工程：Worker 线程分档限流、核数预算、NoTickVD 并发控制、Feature 循环错误恢复与 AVX2 ISA 夹紧**

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-5D8731?style=flat-square)
![Loader](https://img.shields.io/badge/Loader-Fabric-DBD0B4?style=flat-square)
![Java](https://img.shields.io/badge/Java-21%2B-ED8B00?style=flat-square)
![Type](https://img.shields.io/badge/Type-ASM%20Binary%20Patch-4A6FA5?style=flat-square)
![License](https://img.shields.io/badge/License-未声明-7A7A7A?style=flat-square)
[![GitHub Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-C2ME-Runtime-QoS?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-C2ME-Runtime-QoS/stargazers)
[![GitHub Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-C2ME-Runtime-QoS?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-C2ME-Runtime-QoS/issues)

</div>

---

## 简介

`plaincraft-c2me-runtime-qos`（对应客户端运行版本 `0.3.5-foreground-lane-cap` / natives-math `0.3.6` 夹紧）是一个**ASM 二进制 JAR 注入补丁工程**（非 Gradle 项目）。它通过 `org.ow2.asm` 直接改写官方 `c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar` 内部 **4 个嵌套子 JAR 中的 5 个目标类**，并注入自定义运行时类 `RuntimeLimiter` 与 `FeatureOrderCycleFallback`。

---

## 工作原理与 5 个 ASM 注入点

| # | 嵌套子 JAR | 目标类与挂载点 | 注入逻辑与作用 |
|---|---|---|---|
| ① | `c2me-fabric-base-...-all.jar` | `WorkerThread.pollTasks()Z`（方法入口 & 全部 `IRETURN`） | 调用 `RuntimeLimiter.beforeTaskPoll()` / `afterTaskPoll()`，按运行档位与前台移动状态动态限流 |
| ② | `c2me-fabric-base-...-all.jar` | `GlobalExecutors.<clinit>()` 读取 `GLOBAL_EXECUTOR_PARALLELISM` 处 | 交由 `RuntimeLimiter.workerPoolSize(int)` 按逻辑核数计算线程池上限（不再受启动瞬间高堆占用率误伤） |
| ③ | `c2me-fabric-notickvd-...jar` | `PlayerNoTickLoader.tickFutures()V` 读取 `maxConcurrentChunkLoads` 处 | 交由 `RuntimeLimiter.noTickLoadLimit(int)` 按运行档位约束 NoTickVD 并发加载上限 |
| ④ | `c2me-fabric-rewrites-chunk-system-...jar` | `VanillaWorldGenerationDelegate.upgradeToThis` 第 3 个 `ARETURN`（生成路径） | 包装 `FeatureOrderCycleFallback.wrap(...)`，当 `minecraft:features` 阶段抛出 `"Feature order cycle found"` 时跳过该区块的群系装饰并推进区块状态，防止世界生成任务链路崩断 |
| ⑤ | `c2me-fabric-opts-natives-math-...jar` | `NativeLoader.<clinit>()` 调用 `invokeExact(Z)I` 后 | 插入 `Math.min(index, 4)` 将原生数学库 ISA 索引无条件夹紧至 **AVX2**，规避 Zen 5 等支持 AVX512 的 CPU 在 `natives-math.dll` 中发生 `0xc0000005` 崩溃 |

> 详情及 `RuntimeLimiter` 各档位预算规则参见 [docs/asm-patches.md](docs/asm-patches.md)。

```mermaid
flowchart TD
    B["C2ME 基准 JAR (c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar)"] --> U["解包 4 个嵌套子 JAR"]
    U --> P1["C2meWorkerClassPatch -> WorkerThread"]
    U --> P2["C2meGlobalExecutorClassPatch -> GlobalExecutors"]
    U --> P3["C2meNoTickClassPatch -> PlayerNoTickLoader"]
    U --> P4["C2meFeatureCycleClassPatch -> VanillaWorldGenerationDelegate"]
    U --> P5["C2meNativesMathClassPatch -> NativeLoader (AVX2 Clamp)"]
    P1 & P2 & P3 & P4 & P5 --> R["注入 RuntimeLimiter / FeatureOrderCycleFallback 并剥离签名文件"]
    R --> O["输出打好补丁的 C2ME JAR + build-report.json"]
```

---

## 运行环境、基准 JAR 与配置

### 1. 基准 JAR 要求（重要）

`.gitignore` 已忽略 `/base/`，因此**仓库不包含上游二进制基准 JAR**，构建前需自行在本地准备：

- **C2ME 基准**：`base/c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar`（来自 Modrinth `0.4.0-alpha.0.27 backport devbuild for 1.21.1`）
  - 强制校验 SHA-256：`F0A488FA26A1D1C7668F644527C470941D41474DA2D7D620620DA13473509B84`
- **Chunky AutoGen 伴随基准（可选 `--chunky-base`）**：若传入则强制校验 SHA-256 `3E443780A0FFA4D3D3D84C1C5BC4E11771B73B43A0BF157D74F6903941FC7D8B`，移除旧版 `plaincraft-c2me-runtime-limiter.mixins.json` 并更新版本为 `0.7.16-local`。
- **Java / ASM 依赖**：`javac` / `java`（`--release 21` 目标）、`asm-9.x.jar` 与 `asm-tree-9.x.jar`（可取自本地 Gradle 缓存）。

### 2. 运行期配置文件与档位

`RuntimeLimiter` **不使用** JVM `-D` 系统属性，启动时读取 `config/plaincraft-chunky-autogen.properties`：

- `performanceC2meParallelismMode`：默认 `"auto"`（按处理器核数与堆状态动态决定预算）；仅当显式设为 `"manual"` 时才读取 `performanceC2meParallelism`（`1..128`）作为池上限约束。
- **可选伴随模组探测**：通过 `Class.forName(..., false, ...)` 无硬依赖反射探测 `chunky-autogen`（`AdaptiveChunkController`、`ChunkyRuntimeSafety`、`PlayerChunkPriorityGuard`）、`twilightteleportintent`、`immersivegatewaysstability` 与 `hyperspeed`（`CruiseState`），缺失时自动安全退化。

---

## 构建与自测

```powershell
python build.py `
  --c2me-base base/c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar `
  --c2me-output build/c2me-qos-patched.jar `
  --javac <jdk-21+-bin>/javac.exe `
  --java  <jdk-21+-bin>/java.exe `
  --asm      <path-to>/asm-9.10.1.jar `
  --asm-tree <path-to>/asm-tree-9.10.1.jar
```

`build.py` 会严格按序执行：
1. 校验基准 JAR 的 SHA-256；
2. 从基准 JAR 内提取嵌套的 `rxjava-3.1.12.jar` 与 `reactive-streams-1.0.4.jar`，使用 `--release 21` 编译主类、测试类与 5 个 ASM 补丁类；
3. 以 `java -Xverify:all` 运行 `RuntimeLimiterSelfTest` 与 `FeatureOrderCycleFallbackSelfTest`（失败即中止）；
4. 逐类执行 5 个 ASM 补丁（同样带 `-Xverify:all`）并重写 4 个嵌套 JAR；
5. 对输出 JAR 进行条目计数与字节码常量池断言校验，并生成 `build/build-report.json`。

**应急二次注入脚本**：若需在不重新执行完整 ASM 挂载的情况下仅更新 `RuntimeLimiter.java`，可使用 `build_dynamic_from_patched.py`（向已打补丁的 C2ME JAR 替换 `RuntimeLimiter.class` 与 `RuntimeLimiter$ControlMethods.class`）。

---

## 上游源码参考

本补丁对应 C2ME 上游 **`backports/1.21.1`** 分支（而非旧主线 `ver/1.21.1`）：

```text
backports/1.21.1
├── C2ME-fabric/      子模块 -> 真实源码 + FlowSched + 4 个移植补丁
├── FlowSched/        子模块
└── current-upstream  = tag-d870bc7933840ba621ad9cb41a556da4c06e7d6c
```

拉取命令（子模块默认 SSH URL，需临时替换为 HTTPS）：

```bash
git clone --depth 1 --branch backports/1.21.1 \
  https://github.com/RelativityMC/C2ME-fabric.git c2me-backport
cd c2me-backport
git config submodule.C2ME-fabric.url https://github.com/RelativityMC/C2ME-fabric.git
git config submodule.FlowSched.url   https://github.com/RelativityMC/FlowSched.git
git submodule update --init --recursive --depth 1
```

---

## 已知限制

1. **严格绑定 C2ME 版本与 SHA-256**：`build.py` 强制校验 `0.4.0-alpha.0.27` 基准哈希与目标类字节码结构（如 `Upgrade` 恰好 3 个 `ARETURN`、`GlobalExecutors` 恰好 1 次 `GETSTATIC` 读取）；升级 C2ME 后需重新核对 `src/patch/java/`。
2. **`FeatureOrderCycleFallback` 行为边界**：当区块触发 `"Feature order cycle found"` 时，该单一区块的 `minecraft:features` 装饰会被跳过以保住世界生成流程不断裂，其他正常区块不受影响。
3. **AVX2 夹紧不可配置**：`C2meNativesMathClassPatch` 在字节码层无条件将 `ISA_x86_64` 枚举索引夹紧为 `<= 4`（AVX2），以防止 `allowAVX512=false` 时原生 DLL 仍走 AVX512 路径崩溃。

---

## 许可证

`未声明`（仓库自身为注入补丁工程，不含 `LICENSE` 或 `fabric.mod.json`；运行产物基于上游 C2ME 二进制再封装）。
---

## 🧩 云游四海生态

本项目属于 **[云游四海（PlainCraft）](https://github.com/My-World-Traveling-the-World)** Minecraft 1.21.1 Fabric 开源模组生态：

- 🌏 **[云游四海组织主页](https://github.com/My-World-Traveling-the-World)** — 全生态 44 个公开模组/组件索引与世界生成架构总览
- 🔌 **[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)** — 公共世界生成与负载协同前置契约（`roadweaver_api`）
- 🌊 **[Streams-Reflowing](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)** → 🏯 **[PlainCraft-Great-Wall](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)** → 🛤️ **[Roadweaver-Remastered](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered)** — 主世界严格串行生成核心三部曲
