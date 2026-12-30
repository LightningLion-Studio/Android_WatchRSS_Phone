# 客户端配置并发刷新测试出现一次断言失败

2026-12-30 UTC。手机基线 `6e679874`，蓝牙修订 `edffca3d`，仅主机验证。未观察到真机配置读取失败。

## 复现和证据

按类分进程执行 `:app:testDebugUnitTest -PwatchrssTestProfile=full`。`ClientConfigRepositoryTest.inFlightRefreshIsSharedAndDoesNotBlockPastTheSyncBudget` 在该轮报告 `AssertionError`。测试使回环服务延迟 2,100 毫秒响应，要求共享同一刷新、等待期间在 2,050 毫秒内取得旧快照、完成后取得新版且服务端仅收到一次请求。

日志只指向测试方法的协程入口第 313 行。这轮另有[测试工作进程中断](2026-12-30-phone-test-loopback.md)，无完整 XML。不能确定哪一个断言失败，不能将其归为超时或蓝牙传输故障。

## 恢复与状态

在独立 JVM 中保留原断言和预算重复 3 次，均通过。另见[全量复测](../bluetooth-regression-20261230.md)。未查明根因，未修改该模块或放宽测试，未发布。若再次发生，需要保留每次快照版本、请求次数和等待耗时，单独核对。
