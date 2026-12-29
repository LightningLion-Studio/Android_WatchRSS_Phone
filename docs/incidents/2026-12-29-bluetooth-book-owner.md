# 蓝牙书籍传输期间账号变化，旧进度窗口仍可能收到确认

2026-12-29 独立静态复审发现。手机 1.4.2-22（164）基线 `739757c8`。涉及长连接上的书包分片和增量阅读提交。不涉及云端成员权限变更。

## 复现与原因

在合成对端返回成功的 `readingCommit` 时切换资料库代次。旧实现会在写手机游标时拒绝过期窗口，但已先向手表写出成功确认。确定发生的是回执顺序不正确。没有证明真机发生了串号或用户数据丢失。

## 修复与验证

手机 `1ab8ff1e` 在书籍各次交换前后核对协程和账号。阅读提交前、收到响应且写肯定回执前再次核对窗口。保留原事务提交前的保护。

`BookReadingDeltaSyncTest.ownerChangesWhileCommitIsInFlightMustNotAcknowledgeTheOldWindow` 修前失败。修后返回过期，肯定回执 0 次，手机不记录游标。`BookSessionIsolationTest.finalV1PartAfterAccountClearedDoesNotCommit` 验证最后一块返回时账号清除，章节和原件均不落库。未在真实账号上强制退出或精确制造半包竞态。

## 恢复与状态

关闭过期连接。重新确认两端账号一致后，在新窗口发起同步。生产配置不变。相关记录见[书籍拒收回执](2026-12-29-bluetooth-book-ack.md)及[手表端处理](../../../Compose_WatchRSS/docs/incidents/2026-12-29-bluetooth-book-lifecycle.md)。

手机端修订已随 [1.4.2-23（165）官网正式版](../bluetooth-regression-20261229.md#官网发布核验)发布。涉及手表端的修订尚未公开发布。
