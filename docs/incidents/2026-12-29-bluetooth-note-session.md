# 普通蓝牙笔记回包跨过账号切换仍可提交

2026-12-29。手机 `0cc6d1e0`。来源为独立审查，随后用合成对端复现。原始反馈没有账号切换记录可证明此故障发生。

## 复现、影响和原因

普通笔记请求通过登录检查后，延迟对端回包。分别模拟退出、换账号、退出后登录同一个账号。放行旧回包，检查笔记行与远端收据。另在事务末尾模拟撤销。

旧代码的三个普通回包用例均失败。初次检查到提交之间缺少同一登录代次检查，旧帧仍可写库。只看账号名称不能识别同账号重新登录。实验没有操作真实账号，也没有判断真实界面是否总会先取消任务。

## 修复、验证和恢复

手机 `092560a0` 复用会话捕获的账号和代次，在普通笔记交换、附件交接和事务提交处再核对。事务中撤销会回滚正文与收据。无代次的旧式独立调用仍须保持同一已授权账号，不能在缺失原代次时接手有代次的连接。

- `ReconnectMainSessionTest` 的 `ordinaryNoteReplyAfterLogoutCannotCommit`、`ordinaryNoteReplyAfterSwitchCannotCommit`、`ordinaryNoteReplyAfterReloginCannotCommit` 先失败，后通过。
- `NoteMergeFixTest.ordinaryRemoteUpdateRevokedAtCommitRollsBackRowAndReceipt` 验证事务撤销。定向共 127 项通过。实际管理器与 NEXT 的稳定会话复测见[验收记录](../bluetooth-regression-20261229.md)。

登录变化后应由当前账号重新连接。若旧数据已落库，应先核对原件和归属。本次不清理任何已有记录。

手机端修订已随 [1.4.2-23（165）官网正式版](../bluetooth-regression-20261229.md#官网发布核验)发布。
