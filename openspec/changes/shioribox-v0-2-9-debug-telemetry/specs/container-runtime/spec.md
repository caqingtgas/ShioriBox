# Spec Delta: container-runtime

## ADDED Requirements

### Requirement: Debug 诊断探针只读无侵入与 D4/D5/D6/Unity 不变量隔离
向运行时层新增的 5 维诊断探针（画布缩略与黑屏率采样、X11 窗口树只读转储、5s/15s/30s 运行态心跳、SELinux `/proc` 读错显式化、`.reg` 前后段只读比对与现场快照）MUST 严格保持只读无副作用、单次采样有界耗时与异常隔离，且 MUST NOT 修改既有 D4（`WarmWineServer.stopAll` 先 `-k15` 退服再清客户端及 Box64 `wineserver` 保守 DynaRec 参数）、D5（`WRAPPER_LOG_LEVEL=info,error` 与分号黑名单）、D6（ARM64EC/FEXCore 驱动重链与无虚拟桌面约束）以及 Unity 启动参数与渲染路由。

#### Scenario: 诊断采样异常或关闭时零影响容器启停核心行为
- **WHEN** 5s/15s/30s 心跳、画布采样或 `.reg` 对比过程中发生 I/O 或权限异常，或在 `release` 模式下关闭详细诊断
- **THEN** 异常被局部吞并并记入诊断摘要，不中断游戏进程，不改变 `WarmWineServer.stopAll` 先 `-k15` 后清客户端的执行顺序、Box64 参数与 Unity 启动命令行
