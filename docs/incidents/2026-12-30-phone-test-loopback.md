# 手机全量复测期间本机连接失败

2026-12-30 UTC。手机 1.4.2-23 的隔离源码副本，仅涉及主机测试。没有连接用户账号或生产服务。

## 复现和范围

在 `6e679874` 上加入本轮蓝牙修订的中间版本，执行 `:app:testDebugUnitTest -PwatchrssTestProfile=full`。`SyncV2P6ProductTest.manualRetryLetsStagedControlUploadOutliveTheOrdinaryRoundBudget` 使用本机测试服务，首次返回 `java.net.ConnectException`，目标是本机回环地址，未走真实云端。该轮还有[测试开始前的异步异常](2026-12-29-robolectric-background-startup.md)。

另一次对最终候选进行按类分进程的全量尝试时，Gradle 报测试工作进程连接被拒，`Gradle Test Executor 308` 以 1 退出。该次未取得完整 XML。两个连接故障出现在不同阶段，尚无证据能证明两者同源。并行运行的其他测试进程也有中断，未把它们计入通过数。

## 恢复、验证与剩余风险

在 `edffca3d` 的隔离副本中保持原测试和超时值，单独启动 JVM，原 P6 用例连续 3 次通过。全量复测使用独立 Gradle 缓存及仅开放回环网络的独立环境。见[汇总](../bluetooth-regression-20261230.md)。未定位首次连接失败的具体原因，未改产品或测试服务，未发布。若复发，先保存工作进程退出状态和本机服务的启动、停止时刻，再单独复测，不要清空应用数据。
