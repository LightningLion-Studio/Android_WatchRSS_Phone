# 手机快速同步漏掉变动或失效的版本图片

2026-12-29。独立审查后用手机 `387096b9` 验证。与[手表端](../../../Compose_WatchRSS/docs/incidents/2026-12-29-bluetooth-note-assets.md)同一核对链路。

## 复现和原因

笔记有一张按版本保存的原图。建立快速同步指纹后保留笔记数据库行和旧目录不变，仅移掉当前原件。旧版的笔记指纹没有变化，双端若还有有效回执，可跳过本应执行的图片核对。另一种输入是保持文件均存在，只切换当前引用。

`BleDomainStore` 原先只检查旧目录，没有跟踪 `note_asset_file_references`、`notes/.b2-originals` 和待收正文状态。此处验证了漏检，未在用户资料库确认有缺图。

## 修复、验证和恢复

手机 `0cc6d1e0` 追踪已存在的可选表和版本目录，并检查当前引用对应文件及大小。存在缺件、引用无法核实或有待补正文时，不能据此跳过笔记域。保留其他域的快速路径。表按需创建，不做数据库重建。

`BleDomainStoreTest.versionedNoteOriginalCannotBeSkippedAfterItsFileDisappears` 修改前失败。修复后与 `switchingExistingOriginalOrWaitingForBodyInvalidatesNotesOnly` 一起通过。定向共 85 项通过。另见[回归记录](../bluetooth-regression-20261229.md)。

缺件后保留完整来源并重新核对。快速路径检查元数据，普通传输仍校验内容。仅禁用跳过无法凭空恢复原图，也未证明手表可反向修补所有手机原件。

手机端修订已随 [1.4.2-23（165）官网正式版](../bluetooth-regression-20261229.md#官网发布核验)发布。涉及手表端的修订尚未公开发布。
