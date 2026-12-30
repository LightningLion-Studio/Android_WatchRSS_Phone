# 手机正文互读回归缺少旧小程序依赖

## 范围和复现

2026-12-29，手机程序 `25bda360`、测试树 `7e8aa1ae`。主机测试 `SyncV2BodyReviewVectorsTest.independentThreeKindCrossLanguageAndBoundaryVectors` 需要同期手表和小程序的源码。默认目录缺失时测试跳过。将手表指向 PodJS `d5c6a39d4`，小程序从 `31d4475a` 只导出 `miniprogram/lib`，在禁网的独立 JVM 中一并运行 `SyncV2BodyChannelTest` 和 `SyncV2BodyReviewVectorsTest`。得到 12 项中 1 项失败。

## 原因、复测和处理

加载小程序依赖时缺少 `../vendor/noble-crypto`。该样本尚未完成正文比较。把同一提交中的 `miniprogram/vendor` 一起放入临时目录，并通过 `WATCHRSS_PODJS_BODY_SOURCE` 和 `WATCHRSS_MINI_BODY_SOURCE` 指向两套完整样本，原 12 项全部通过。额外用 JUnit 的事件监听核对实际启动的方法名，结果为 12 个不同方法、0 忽略、0 条件跳过、0 失败。监听器初版在记录通过后因 Android 测试框架的常驻线程没有立即退出。已在记录并断言结果后显式退出测试进程，复跑结果相同。

没有更改运行代码、兼容协议或生产配置。样本只用合成数据。重新执行时需同时提供这两层小程序文件。本次属于旧格式互读补测，不代表真实网关或云端已联调。见[验证范围](../bluetooth-regression-20261229.md)。

## 2026-12-30 UTC 复查

`SyncV2BodyChannelTest.realPodjsBidirectionalAssetBookGzipAndFrozenLegacyVectors` 和 `SyncV2BodyReviewVectorsTest.independentThreeKindCrossLanguageAndBoundaryVectors` 默认跳过。两次显式补跑时，提供的历史目录不完整，均未通过。后续在隔离副本补齐 PodJS `d5c6a39d4`、框架 `003bc0a25`、PocketJS `214fd8c1e` 以及小程序 `31d4475a` 的关联代码、测试样本与依赖。对手机 `edffca3d` 保留原断言复跑，两个方法各 1 项均通过，无跳过。未连接真实服务器、未修改产品或发布。见[回归记录](../bluetooth-regression-20261230.md)。
