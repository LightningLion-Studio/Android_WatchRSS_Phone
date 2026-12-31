# 2026-12-29 手机主机测试的后台异常和中断

## 现象与影响

手机 1.4.2-23（165）程序提交 `25bda360`。在完整主机测试 `finalAll` 中，以下三个用例在测试主体运行前报告 `UncaughtExceptionsBeforeTest`。随后进程退出码为 143，未生成完整 XML。这次运行不计为通过。

- `PhoneCloudHeadPollerTest.serverDisableFallsBackAfterAnAcceptedHeadAndResumesWithAFreshTag`
- `ChunkedInQuerySafetyTest.upsertRssIdentityRowsDeletesMoreThan1000RetiredIdsWithoutSqliteLimitError`
- `FeatureDebugCardTest.switchWritesBothOverridesAndRestoreReturnsToCloud`

## 复现和证据

在 Linux 主机用 Gradle 执行 `:app:testDebugUnitTest -PwatchrssTestProfile=full`，多类共用进程，检查测试开始前的协程异常和进程退出码。主机日志另有 `AndroidKeyStore not found`。在 `PhoneCompanionApplication.kt` 第 211 行，应用异步初始化账号。读取会话时进入 `EncryptedAccountSessionStore.kt` 第 315 行，普通主机 JVM 没有 Android 的密钥存储提供者。一轮较早的 `nextall` 中有 58 份类报告包含该消息，测试仍可通过。

该异常可能从前一组异步工作延续到下一组。没有足够的异常链把三次失败逐项归因到它。也没有证据证明它触发了终止信号。主机环境的现象不能证明反馈者的手机发生相同故障。

## 恢复、复测和残留风险

用同一程序代码在仅开放回环网络的独立 JVM 复跑，每类各三轮。轮询每轮 15/15，批量数据库操作每轮 3/3，调试卡片每轮 2/2。另按测试类分进程复测全套，见[回归记录](../bluetooth-regression-20261229.md)。保留原始中断记录，不把中断的运行与重跑相加。

没有更改发布程序、密钥处理或账号数据。分进程防止跨类影响，不能补全主机缺失的 Android 服务。未确定首次终止信号的来源。签名包在 Android 上的登录页和覆盖安装另行验证，未模拟真机密钥服务宕机。

## 分进程对照

`clean165` 共有 425 份测试类 XML，其中 92 份仍能检索到 `AndroidKeyStore not found`。3,219 项断言通过，6 项跳过，全组没有失败或错误。`stableAll` 的唯一失败出现在[等待离线读取回调](2026-12-29-bluetooth-offline-queue-test.md)，没有复现上述三项入口异常。两组结果都不能排除主机后台仍有未处理异常。

## 2026-12-30 UTC 复查

中间版 `fullPhone` 多个测试类共用 JVM 时，`PhoneCloudHeadPollerTest`、`ChunkedInQuerySafetyTest`、`FeatureDebugCardTest`、`DashboardImportedContentTileTest` 各有一项在开始前被 `UncaughtExceptionsBeforeTest` 中断。该轮 95 份类报告中出现 `AndroidKeyStore not found`。另有一起[本机测试服务连接失败](2026-12-30-phone-test-loopback.md)。

四个受影响的方法在最终候选 `edffca3d` 分别用独立 JVM 各复测一次，均通过。按类分进程的全量复测有 91 份 XML 仍含上述密钥服务记录，详见[本轮回归](../bluetooth-regression-20261230.md)。未改测试断言、应用会话存储或主机密钥环境。未发布，后台异常仍需单独处理。

## 2026-12-31 阅读器切章用例中的对照

按阅读器、章节、仓库规则和清单四组筛选 JVM 用例时，`ChunkedInQuerySafetyTest.bookReadingBatchHandlesMoreThan1000ChapterIndicesWithoutSqliteLimitError` 在进入方法前被 `UncaughtExceptionsBeforeTest` 中断。测试 XML 同样含 `AndroidKeyStore not found`。按相同条件分别测切章前的 `dc3d62f0` 和切章后的 `16f01728`，分别通过 119/120、135/136。两版各自单独运行该方法均为 1/1。切章后按测试类隔离进程时 136/136 通过。以上只能说明该现象在基线上也存在，未判定后台异常已消除。保留对照记录在工作区 `.codex-tmp/chapter-phone-1231/logs/host-{base,dev3,basesingle,dev3single}`，未更改应用或主机的密钥服务，未发布。

同日对手机 `73783b85` 重复上述筛选并按测试类分别启动 JVM，51 个类、138 个方法均通过。与切章后的 136 个方法逐名比对一致，另增两项 Material 控件配色断言。所有 XML 均在本轮开始后生成，未复用旧结果。仍有 12 份 XML 含 `AndroidKeyStore not found`，本轮未处理 Robolectric 后台密钥服务。工作区用例明细在 `.codex-tmp/chapter-phone-1231/logs/host-material/cases.tsv`。

`5fde6227` 最终重复相同筛选，138/138 通过，无跳过。11 份新的 XML 仍含相同密钥服务记录。按类隔离只能减少测试间互相干扰，未证明后台异常已修复。结果与类名在 `logs/host-panel/`。

## 1.4.2-25 官网发布

2026-12-31，`e6309564` 从已提交的源码独立构建，在仅开放回环网络的环境中执行 `:app:testDebugUnitTest -PwatchrssTestProfile=full`。通过外部 Gradle 配置让每个类使用独立进程，最多并行 3 个进程。本机的标准单元测试任务按类隔离进程，共 429 个类、3,249 项。通过 3,245 项，跳过 4 项，失败和错误均为 0。91 个类的 XML 有 `AndroidKeyStore not found` 记录。按类隔离减少测试之间的干扰，不能证明后台异常已消失。

[本版发布说明](../phone-167.md)提供独立安装与核验记录。主机问题没有单独的产品修复，未修改 Android 密钥服务。证据保留在工作区 `.codex-tmp/phone-next-1231-release/phone/` 的 `tests.json`、`cases.tsv`、`unit.log` 和 `fork.init.gradle`。
