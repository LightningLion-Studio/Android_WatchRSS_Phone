# 蓝牙长连接未发出结束确认时手机仍报告成功

2026-12-29。在手机 `0a43b203` 复测非快速同步。独立静态审查发现，反馈文件里的四次拒收发生在更早的文章交换阶段，无法归到本故障。

## 复现和原因

1. 让模拟对端正常完成业务帧，保留长连接。仅在手机回复 `syncSession/complete` 时让输出流写入失败。
2. 再做一次，在结束前撤掉连接。另测无需最终确认的旧会话。
3. 旧版前两种情况均正常返回。此时手表可能仍在等待确认。业务数据可能已经落地。

`PhoneBluetoothSyncClient` 对空连接直接返回，写确认出错也只记日志。手表 `phone/PhoneWire.kt` 在收到确认后才结束。此处无法用已有业务回包推断整个会话成功。

## 修复、验证和恢复

手机 `387096b9` 让要求确认的会话在这两种情况下抛出明确的连接错误。中止和兼容旧会话仍按原协议处理。原始两个反例见 `ReconnectMainSessionTest` 的 `fullTransferCannotClaimCompletionAfterFinalAckWriteFailed` 和 `missingPersistentTransportCannotConfirmButLegacyDoesNotRequireFinalAck`。先失败，复测通过。正常重连、重复传输和结束见[回归记录](../bluetooth-regression-20261229.md)。

发生后保留两端数据，重连并重新核对。确认写入成功仍不能证明对端收到了最后一帧。未在物理链路精确丢弃最后一帧。另见[手表侧协议和现场证据](../../../Compose_WatchRSS/docs/incidents/2026-12-29-bluetooth-library-metadata.md)。

手机端修订已随 [1.4.2-23（165）官网正式版](../bluetooth-regression-20261229.md#官网发布核验)发布。
