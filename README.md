# PlainCraft C2ME Runtime QoS (injected)

对应客户端版本：`0.3.2-feature-cycle-fallback`

这是一个**注入式补丁工程**：用 ASM 把自定义运行时限流逻辑（`local.plaincraftc2meqos.RuntimeLimiter` /
`FeatureOrderCycleFallback`）注入到原版 C2ME jar，而不是独立分发完整 mod。

## 结构
- `src/main/java` 注入后运行的类（运行时限流、特性顺序循环回退）
- `src/patch/java` ASM 类补丁（改写 C2ME 的 WorkerThread / GlobalExecutors / NoTick / FeatureCycle 调用）
- `src/test/java` 自测与集成测试
- `build.py` / `build_dynamic_from_patched.py` 注入构建脚本（校验原 jar 的 SHA-256 后打补丁）

## 构建
需要原版 C2ME jar 作为 base（见 `build.py` 内的 sha256 校验），运行
`build.py` 会产出注入后的 c2me-fabric QoS jar。
