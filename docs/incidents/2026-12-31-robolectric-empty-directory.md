# 手机主机测试退出时临时目录未清理

2026-12-31 UTC，手机版 1.4.2-25（167）构建提交 `e6309564`。在 Linux 的隔离环境按测试类分别启动进程执行 `:app:testDebugUnitTest -PwatchrssTestProfile=full`，其中一次 Robolectric 的 `TempDirectory.destroy` 报 `DirectoryNotEmptyException`。路径对应 `WatchLibraryClearOperationTest.probeTimeoutAndNoDeviceHaveDistinctErrorsAndNeverClear`。本次该方法通过。影响为主机遗留临时目录，没有执行真实设备的资料清除操作。

## 原因、处理与验证

退出清理时目录非空。事后只发现这个目录和两个子目录，未发现文件。没有足够证据确认哪个任务创建了它们，也没有证明与[主机后台异常](2026-12-29-robolectric-background-startup.md)同因。可用同一任务复查退出日志，本轮仅出现一次，尚不保证稳定复现。

核实仅本次运行的路径、属主和类型后，逐层用 `rmdir` 清除空目录。工作区 `.codex-tmp/phone-next-1231-release/phone/` 中的 `unit.log`、`clean-jvm-tmp.log` 与 `cases.tsv` 分别记录告警、清理和测试结果。未改应用和测试框架，无单独产品修复提交。后续主机测试仍可能留下空目录。[官网正式包](../phone-167.md)不包含该测试程序。
