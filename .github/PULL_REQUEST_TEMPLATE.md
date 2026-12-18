## 变更说明
简述本次修改的 `RuntimeLimiter` 策略、`FeatureOrderCycleFallback` 或 ASM 补丁逻辑。

## 变更类型
- [ ] Bug 修复
- [ ] 并发策略 / 阈值调整
- [ ] ASM 挂载点更新
- [ ] 文档更新

## 验证清单
- [ ] 已使用干净的 `c2me-fabric-mc1.21.1-0.4.0-alpha.0.27.jar` 完成完整 `build.py` 构建
- [ ] `RuntimeLimiterSelfTest` 与 `FeatureOrderCycleFallbackSelfTest` 在 `-Xverify:all` 下通过
- [ ] 5 个 ASM 补丁字节码验证通过且 `build/build-report.json` 指标符合预期
