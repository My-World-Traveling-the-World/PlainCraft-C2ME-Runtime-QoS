# PlainCraft C2ME Runtime QoS (injected)

对应客户端版本：`0.3.5-foreground-lane-cap`

这是一个**注入式补丁工程**：用 ASM 把自定义运行时限流逻辑（`local.plaincraftc2meqos.RuntimeLimiter` /
`FeatureOrderCycleFallback`）注入到原版 C2ME jar，而不是独立分发完整 mod。

## 结构
- `src/main/java` 注入后运行的类（运行时限流、特性顺序循环回退）
- `src/patch/java` ASM 类补丁（改写 C2ME 的 WorkerThread / GlobalExecutors / NoTick / FeatureCycle 调用）
- `src/test/java` 自测与集成测试
- `base/` **原版 C2ME 基准 jar**（构建的输入，见下）
- `build.py` 完整注入构建（含 SHA 校验、自测、字节码验证）
- `build_dynamic_from_patched.py` 简化构建（以「已打补丁的 jar」为 base 二次注入）

## 改哪个文件（速查）

| 想改什么 | 改哪个文件 | 说明 |
|---|---|---|
| **各档位并发数**（跑图/预生成/传送/巡航） | `src/main/java/local/plaincraftc2meqos/RuntimeLimiter.java` | `NORMAL_INITIAL_WORKERS`、`NORMAL_PRESSURE_FLOOR`、`NORMAL_RAMP_STEP`、`NORMAL_RAMP_CPU_THRESHOLD`、`NORMAL_SOFT_PRESSURE_CPU`、`NORMAL_HARD_PRESSURE_CPU`、`HYPERSPEED_LIMIT`、`TELEPORT_LIMIT`；档位分发看 `limitForProfile`，NORMAL 的爬升/回收看 `normalAdaptiveLimit` |
| **线程池总大小** | 同上 | `workerPoolSize(int)` / `cpuOnlyPoolSizeForTest(int)`（后者决定留几个核给渲染） |
| **NoTickVD 并发上限** | 同上 | `noTickLoadLimit` / `noTickLoadLimitForProfile` |
| **特性顺序循环（Feature order cycle）回退行为** | `src/main/java/local/plaincraftc2meqos/FeatureOrderCycleFallback.java` | 世界生成遇循环依赖时不让它中断 |
| **4 个 ASM 挂载点本身** | `src/patch/java/C2me*ClassPatch.java` | ⚠️ **只在 C2ME 升级、挂载点变了时才动**。补丁类内有自检，目标方法/字段找不到会直接抛异常，不会静默打空 |
| **自测** | `src/test/java/local/plaincraftc2meqos/*SelfTest.java` | `build.py` 会自动编译并 `-Xverify:all` 运行，失败即中止构建 |

改了 `src/main/java` 下的任何类，直接重跑 `build.py` 即可；只有挂载点变化才需要碰 `src/patch/java`。

## 基准 jar

`base/c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar`

- 来源：Modrinth 上 C2ME-fabric 的 `0.4.0-alpha.0.27 backport devbuild for 1.21.1`
- SHA-256：`F0A488FA26A1D1C7668F644527C470941D41474DA2D7D620620DA13473509B84`
- 与 `build.py` 里的 `C2ME_BASE_SHA256` 常量一致

**⚠️ 必须用这个 jar**：`build.py` 会校验它的 SHA-256，不匹配会拒绝构建。
有了它就能从**干净基准**构建；`build_dynamic_from_patched.py` 只是为了在
拿不到基准时能对已注入的 jar 再注入一次，属于应急路径。

## 构建

```bash
python build.py \
  --c2me-base base/c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar \
  --c2me-output build/c2me-qos-<版本>.jar \
  --javac <JDK21>/bin/javac.exe \
  --java  <JDK21>/bin/java.exe \
  --asm      <asm-9.x.jar> \
  --asm-tree <asm-tree-9.x.jar>
```

`build.py` 会依次：编译主类 → 编译并运行自测（`-Xverify:all`）→ 逐类执行 4 个 ASM 补丁 →
重写三层嵌套 jar（base / notickvd / rewrites-chunk-system）→ 输出构建报告 JSON。
任一环节失败都会中止，不会产出半成品。

ASM 库可直接取 Gradle 缓存里的：

```
~/.gradle/caches/modules-2/files-2.1/org.ow2.asm/asm/9.10.1/*/asm-9.10.1.jar
~/.gradle/caches/modules-2/files-2.1/org.ow2.asm/asm-tree/9.10.1/*/asm-tree-9.10.1.jar
```

## 补丁挂载点

| # | 目标类 | 挂载点 | 作用 |
|---|---|---|---|
| ① | `com.ishland.flowsched.executor.WorkerThread` | `pollTasks()Z` 首尾 | 每个任务轮询前后调用 `RuntimeLimiter.beforeTaskPoll/afterTaskPoll`，实现按 profile 限流 |
| ② | `com.ishland.c2me.base.common.GlobalExecutors` | `<clinit>` 里 `GLOBAL_EXECUTOR_PARALLELISM` 的读取处 | 把线程池大小交给 `RuntimeLimiter.workerPoolSize` 决定 |
| ③ | `com.ishland.c2me.notickvd.common.PlayerNoTickLoader` | 并发上限 | 接入 `RuntimeLimiter.noTickLoadLimit` |
| ④ | `com.ishland.c2me.rewrites.chunksystem.common.statuses.VanillaWorldGenerationDelegate` | 特性顺序解析 | 遇 `Feature order cycle found` 时回退，避免世界生成中断 |

## 上游源码

补丁基于 C2ME 上游的 **`backports/1.21.1`** 构建工程（**不是** `ver/1.21.1`，后者是旧主线）：

```
backports/1.21.1
├── C2ME-fabric/      子模块 → 内含真实源码 + FlowSched + 4 个移植补丁
├── FlowSched/        子模块
└── current-upstream  = tag-d870bc7933840ba621ad9cb41a556da4c06e7d6c
```

拉取（子模块用 SSH URL，需临时替换为 HTTPS）：

```bash
git clone --depth 1 --branch backports/1.21.1 \
  https://github.com/RelativityMC/C2ME-fabric.git c2me-backport
cd c2me-backport
git config submodule.C2ME-fabric.url https://github.com/RelativityMC/C2ME-fabric.git
git config submodule.FlowSched.url   https://github.com/RelativityMC/FlowSched.git
git submodule update --init --recursive --depth 1
```

真实源码在 `C2ME-fabric/C2ME-fabric/`（`bb32ce8`，739 个 `.java`）。
已核验：原版 jar 的 146 个顶层类里 **145 个**能在该源码树中找到
（唯一差异 `ScopedValueEmulation` 由移植补丁 `0003-*.patch` 生成，属预期）。
