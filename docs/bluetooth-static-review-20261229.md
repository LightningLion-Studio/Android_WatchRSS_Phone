# 手机与 NEXT 手表蓝牙同步静态复审

2026-12-29。独立只读审查已完成。未运行测试、构建、查看用户原始日志、连接设备、访问网络或生产环境。以下步骤是建议的合成用例，静态判断均未在此审查中运行验证。没有证据表明下列其他问题已在本次用户设备上发生。

## 开发机联测后的书籍专项复审

12 月 29 日再次独立只读核对手机 `739757c8`、手表 `2e90bb43` 和书籍修订。复审只读源码及差异，未接触账号或原始日志。以下实验证据由总协调另行复核。

| 复审结论 | 处置和边界 |
| --- | --- |
| 异常书可在登记、补建或排除普通来源时中断一轮 | [逐项验证和隔离](incidents/2026-12-29-bluetooth-book-manifest.md)。不能用坏状态重建原件。 |
| 进度未随异常书隔离，可能回传错误取消收藏 | [进度与确认范围](incidents/2026-12-29-bluetooth-book-reading.md)。已验证坏 ID 不出页、不应用、无新整域收据。错误取消收藏是风险推断。 |
| 只交换阅读部分时仍承认全量完成 | 同一报告覆盖是否已协商跳过、普通分页及 R46 根。完整阅读确认和已命中的历史收据分别验证。 |
| 旧书缺可选格式字段，直接接收和断点续传失败 | [双屏复现和修复](../../Compose_WatchRSS/docs/incidents/2026-12-29-bluetooth-book-kind.md)。未知格式仍校验既有原件。 |
| 账号切换时，手机可能在确认过期前写出回执 | [账号代次与阅读确认](incidents/2026-12-29-bluetooth-book-owner.md)。已测合成窗口切换及最后块到达后撤销。 |

同代的删除取并集以及对明确拒收不写肯定回执通过了本次复审。限制见[手表删除合并](../../Compose_WatchRSS/docs/incidents/2026-12-29-bluetooth-book-lifecycle.md)及[手机回执](incidents/2026-12-29-bluetooth-book-ack.md)。

复审后，实际传输又发现[PodJS 书名快照转换](../../Compose_WatchRSS/docs/incidents/2026-12-29-bluetooth-book-display.md)，扩大手机测试发现[旧书本机删除捕获](incidents/2026-12-29-bluetooth-book-capture.md)。这两项的证据来自联测和合成反例。见[最终验证范围](bluetooth-regression-20261229.md)。

## 审查后的实验和处置

以下是总协调在独立审查结束后完成的验证。下文保留当时的静态分析和源码位置，阅读时以本表区分推断与实测。详细范围见[回归记录](bluetooth-regression-20261229.md)，用户日志单列在[现场报告](incidents/2026-12-29-bluetooth-library-metadata.md)。

| 审查点 | 后续结果 |
| --- | --- |
| [同网址不同 ID](incidents/2026-12-29-bluetooth-article-id.md) | 同网址的两个新 ID 分别暂缓，已有原文保留。只保存独立网页时可传。 |
| [手机删除后选择](incidents/2026-12-29-bluetooth-delete-choice.md) | 保留和合并的样本在下一轮解除暂缓。确认删除但没有撤回依据时保留手表原件。 |
| [手表删除后选择](incidents/2026-12-29-bluetooth-watch-delete.md) | 接受删除的样本次轮解除暂缓。保留手机的样本仍待核对，手表没有自动恢复旧行。 |
| [删除且缺原文](incidents/2026-12-29-bluetooth-delete-missing.md) | 暂缓无原件的删除记录。手表已有副本和从未收到两种状态均验证了新增内容。 |
| [同 ID 更新](incidents/2026-12-29-bluetooth-changed-body.md) | 两端各自保留原文。实测后续两轮文章和备忘录能继续到达，不代选正文。 |
| [待补正文](incidents/2026-12-29-bluetooth-pending-notes.md) | 复现误发，手机修复后真实空文仍可交换。 |
| [最终确认](incidents/2026-12-29-bluetooth-session-ack.md) | 复现两项误报，手机已修。 |
| [版本图片](incidents/2026-12-29-bluetooth-note-assets.md) | 两端都复现快速核对漏检，两端已修。 |
| [旧账号回包](incidents/2026-12-29-bluetooth-note-session.md) | 复现退出、重登、切换三类回包，手机已修，另验事务回滚。 |

## 独立审查时的结论

手机 `0a43b203` 修正了本轮单篇文章被拒的已知生成路径。索引仅携带身份信息时沿用清单摘要，完整行按传输时的字段计算摘要，资料库缓存从 v7 升到 v8 时重新生成。此次差异未见新增的高风险回退。旧版另有同网址多身份、删除决定和缺失原文等问题，可以出现相近报错。不能由清单交互成功推定正文、笔记、图片和最终回执都已通过。

手机基线 `d505b06b`，初审对应上述四文件修复提交。审查时另有身份投影修改，以下单列。未纳入其他并行测试和构建修改。手表基线 `04dda9f0`，审查时工作区 HEAD 为 `315ff53b`，审查涉及的同步路径未见两者有差异。

源码行号以该快照为准。手机相对 `Android_WatchRSS_Phone/app/src/main/java/com/lightningstudio/watchrss/phone/`，手表相对 `Compose_WatchRSS/app/src/main/java/com/lightningstudio/watchrss/`。手机侧未注明子目录的蓝牙文件均在 `connection/bluetooth/`。`PhoneCompanionRepository.kt` 在 `data/repo/`，`BleDomainStore.kt` 在 `data/ble/`。

## P1　文章同步阻塞

### 同一网址的独立网页与 RSS 互相占用 ID

**已有缺陷，已复现并追加修改。** 一个真实独立网页 W 的 ID 源自网址，RSS G 的 ID 源自 GUID，二者链接相同且 ID 不同。手机 `PhoneCompanionRepository.kt:2193-2224,2283-2309,2423-2442` 允许同时存在。`d505b06b` 的 `BluetoothArticleIdentityProjection.kt:15-20` 只统计公开 RSS 行。`0a43b203` 的同文件第 50–55、69–72、83–99 行仍把 W 当作 G 的别名。仅 W 保存时会保留 W 摘要，却按 G 找正文。两篇均保存时会发两个 G。见手机 `PhoneBluetoothSyncManager.kt:1616-1618`、手表 `transfer/TransferBody.kt:272`、`transfer/LibraryTransfer.kt:81`。

后续工作区的 `BluetoothArticleIdentityProjection.kt:54-60,74-77,88-93` 已优先保留本机实际 ID 并过滤已占用别名。**剩余差异**在手表 `transfer/LibrarySql.kt:726-730`。即使发两个不同 ID，插入第二篇同链接记录仍会被拒。手表导出也会排除占用别名，见同文件第 391–397 行。建议同时覆盖独立网页单独保存、两篇都保存、多 RSS 来源使用不同 GUID 共用一个网址。验证清单 ID、摘要、正文及双端实际入库。产品未定义合并策略时应保留两篇原文，明确指出冲突项。

### 手机删除，用户选择保留手表或合并正文

**已有跨端流程不一致。** 双端先同步独立网页。仅手机删除，手表仍有原文，保留时钟早于手机删除。手机 `PhoneCompanionRepository.kt:1786-1791,1824-1828,1837-1854,2898-2904,2913-2945` 先保存决定并强制请求手表正文，手机 `PhoneBluetoothSyncManager.kt:1591,1607-1618` 仍答复手表对删除记录的请求。手表 `transfer/LibraryTransfer.kt:102-107,207-211,265-273` 已将此 ID 记为本轮发出，无法满足撤回要求的 `id !in sent`，因而报 `library_delete_conflict`。手表 `transfer/LibrarySql.kt:441-459` 所需的更晚保留凭据在此例中不存在。若两端状态未变，重试继续沿用旧决定，用户无法重选。

**最短回归**分别选择保留手表、合并，随后普通重试及重启再同步。应先安全取回手表原文，再按明确决定同步结果。未完成时保留双方数据和重选入口。不可放宽对未同步手表改动的保护。

### 手表手动删除，手机仍有原文

**已有跨端流程不一致，首轮和次轮结果需分开验证。** 手表手动删除满足条件的手机导入副本，见 `importactions/ImportDeletion.kt:179-201`、`importactions/ImportTombstones.kt:16-36,69-90`。若手机仍是此前原样副本，手表验证通过后继续跳过该 ID 的正文请求，仍在清单导出删除记录，见 `transfer/LibraryTransfer.kt:90-94,143-146`。手机检测冲突后，保留手机会更新时间并发出活文。接受手表删除也会更新时间并发出删除记录，见 `PhoneCompanionRepository.kt:1829-1845`。手机 `PhoneBluetoothSyncManager.kt:1616-1618,1639` 和 `LibrarySyncPayload.kt:424-426,1503-1516,1520-1534` 会在请求为空时发送完整记录。手表 `transfer/LibraryTransfer.kt:202` 要求收到的 ID 恰等于已请求集合，首轮失败。保留手机后新时间还可能在下一轮触发 `ImportTombstones.kt:86-89` 的旧副本检查。接受删除后第二轮可按较新删除记录再次协商，未确认是否可恢复。

**最短回归**双端同步独立网页，手表手动删除，分别选择保留手机和接受删除。记录两轮的请求 ID、上传 ID、决定记录和业务状态。更改决定后重新交换清单，避免向已冻结的清单追加未请求记录。

### 删除记录缺少外置正文

**已有跨端约定不一致。** 手机 `PhoneCompanionRepository.kt:3114-3133` 可发出 `deleted=true,bodyAvailable=false` 的清单，但缺原文时不会发正文。手机测试 `PhoneCompanionRepositoryTest.kt:1042-1068` 已有对应预期。空手表 `transfer/LibraryTransfer.kt:102-107,202` 仍明确请求完整记录并核对集合。手表 `docs/transfer.md:43-45` 假定手机可提供完整记录，未覆盖实际原件缺失。单个缺件即可阻止整批。

**最短回归**一条缺失外置原文的删除记录加一篇正常网页，分别对空表和有副本的表同步。应可交付正常文章，缺件保持待恢复，绝不能把缺原文当作删除手表活文的依据。

### 同 ID 的正常内容更新会被保守拒绝

**既有设计限制。** 手表 `docs/transfer.md:10-11` 明确拒绝同 ID 不同正文、标题、网址或来源。手机 `PhoneCompanionRepository.kt:637-640,2193-2205,2233-2244` 再导入同一网址时可更新原文。手表 `transfer/LibraryTransfer.kt:109-139` 会请求新正文，`transfer/LibrarySql.kt:735-745` 要求本地正文与新正文相等。旧文 A 更新为 B 后，即使手表无用户改动，也会报 `library_article_conflict`。同轮无关新文 C 共用 `LibraryTransfer.kt:216-219,255-287` 的事务，不能单独落地。

**最短回归**先同步 A，再发同 ID 的 B 和新 C。分别验证有无手表本地编辑两种情况。保留冲突保护，避免无关项目永久卡住。只有来源与未更改状态均可证明时再考虑自动更新。

## P1　分片笔记可能写入空正文并确认

**已有条件性缺陷，现场开关未确认。** 手机 `features/FeatureRegistry.kt:20` 中 `ble_note_parts_v1` 默认 0。手表 `phone/PhoneWire.kt:495-497` 要求双方协商、长连接且探测未携带二进制版本。手机 `syncv3/SyncV3RoomModel.kt:634-646` 和 `syncv3/SyncV3RoomStore.kt:912-917` 允许空 Markdown 与真实非空摘要暂存。普通路径 `PhoneBluetoothSyncManager.kt:2000-2004` 排除待取正文，分片路径第 1979–1998 行直接使用 `syncNoteMetadata` 和 `syncNote`。手机 `data/note/NoteDao.kt:64-95` 只分段读取，`NotePartsSync.kt:97-123,142-143` 与 `NoteSyncPayload.kt:32-36,64-65,86-92` 使用声明的状态摘要，上传时不再核对实际正文。手表 `memotransfer/NoteParts.kt:141-151` 核对传输包，`memotransfer/NoteWire.kt:55-63` 沿用声明摘要，`memotransfer/MemoTransfer.kt:207-219,234-236` 可在空库写入并记回执。补回原文后，若声明摘要、时间和其他状态不变，清单仍显示一致。

**最短回归**先让待补正文笔记走分片同步，再原版本补回，重启并重试。首次不能留下空文或完成回执，补回后手表应收到原文。还应覆盖真正空笔记、删除记录、旧错误回执。不要对仅包含元数据的查询结果直接套用“正文为空”判断，这会错排全部正常笔记。应按待补 ID 排除，并在完整读取后校验实际正文。

## P2　会话确认、附件与账号切换

### 非快速路径最终 ACK 失败仍显示成功

**已有缺陷。** 强制全量、未协商快速路径或重连后，手机 `PhoneBluetoothSyncManager.kt:884,1193-1207,1251-1261` 可走 `finishSession` 后正常返回。`PhoneBluetoothSyncClient.kt:430-432,1117-1124,1151-1153,3399-3416` 对空连接直接返回，对最终 ACK 写失败仅记日志。普通响应 ACK 失败也可能先清空连接，见第 1022–1029、3434–3435 行。手表 `phone/PhoneWire.kt:195-212,234-239` 需要收到确认才到 `END`，`phone/Radio.kt:472-475,495-499` 可能提示手机未确认或等待重连。快速路径另用 `exchangeApplied`，需单独比较。

**最短回归**强制全量，仅令最后一次 `complete` 的 ACK 写失败。手机应区分已落地内容和会话未确认。手表重连后应能重放，不能重复应用已确认的正文、阅读进度和笔记。

### 快速同步未覆盖版本化图片

**已有漏检，依赖已取得双端快速同步回执。** 手表 `memoassets/NoteAssets.kt:76-90,278-315` 使用 `note_asset_files` 和 `notes/asset-versions`。手表 `phone/domain/DomainStoreDefinitions.kt:74,95-96` 只跟踪笔记与目录表，`phone/domain/DomainExternal.kt:31-34` 只纳入 `notes/assets`。手机 `BleDomainStore.kt:116,176` 同样没有覆盖 `data/note/NoteAssetFiles.kt:19,32,44,146` 的版本引用和 `notes/.b2-originals`。手表 `phone/domain/DomainWindow.kt:35,54,166-181,198-211` 在双方根与回执匹配时允许 24 小时内跳过。手机 `PhoneBluetoothSyncManager.kt:1167-1174` 会因此连图片核对也一并跳过。

**最短回归**合成笔记带一张图片，稳定同步到双方都有快速回执。仅让手表版本化文件在隔离库中缺失，保持笔记及旧目录不变，再同步并对照强制全量。普通核对会在手表 `memoassets/NoteAssets.kt:93-113` 发现缺件并由手机 `PhoneBluetoothSyncManager.kt:2340-2357` 补发。快速路径应同样能发现缺件，或在无法证明附件完整时禁用该域跳过。手机 `NoteAssetSyncPayload.kt:29-41` 还会略去本机不可读的文件。旧路径只见手机发往手表的图片补传，未确认有手表反向补齐手机原图的协议保证。

### 账号退出与普通笔记接收同时发生

**待验证风险。** 手机 `PhoneBluetoothSyncManager.kt:802-817,887-890` 会核对账号，文章和图书也有单独检查。普通笔记在请求发出后至入库前，`PhoneBluetoothSyncManager.kt:1933-1941,1964-1977,2015-2022,2092-2106` 在未协商分片且未选择受保护二进制路由时没有调用同一代次检查。`data/note/NoteRepository.kt:169-172` 普通提交也不执行 `admit`。`AccountDataSession.kt:18-20` 只共享修复次数。退出会撤销原代次，见 `account/EncryptedAccountSessionStore.kt:116-132`。手表本身对资料库所有者另有校验。未确认应用外层是否总会提前取消任务，未证明实际发生跨账号写入。

**最短回归**将普通笔记响应暂停在读取和提交之间，切换为退出、同账号重新登录、不同账号登录，分别检查本地记录、回执和旧会话状态。旧代次不应在新状态提交。

## 其他已覆盖路径与现有报告

- 手机 `BleDomainStore.kt:19-20,152-159` 重建索引与缓存。手机 `PhoneCompanionRepository.kt:1133-1137,1445-1468,3185-3205` 及身份投影区分清单索引与完整行。未在此审查中运行真实旧库升级、冷热缓存切换和中断重开。
- 手表 `phone/LibraryFrames.kt:10,429-465` 默认不提供权威替换，拒绝文章检查点标志，游标回复为零。手表 `binary/BinarySession.kt:16-17,29-33` 与 `binary/B2Negotiation.kt:37-40` 的当前生产身份判断不会给 Compose 开启 B2。未将其他客户端或测试路由当成本次设备实际能力。
- 已查看游标、清单批次、正文整篇及局部分块、仅元数据、手表反向发文、重连和重复回执。图书核对了手机 `BookBluetoothSync.kt:96-113,178-201,254-258`、`BookReadingDeltaSync.kt:90-123` 及手表 `booktransfer/BookTransfer.kt:73-112,121-168`、`booktransfer/Packages.kt:112-129,153-180`。暂存块齐全但未提交时手表会重新请求末块。未找到同等级且证据充分的额外图书缺陷。未运行真实断电、多设备并发、固件兼容及大书压力测试。
- 检索了两个仓库 `docs/incidents/` 的现有标题和关键字。未找到与上述文章阻塞或最后 ACK 同根的独立报告。手表 `docs/transfer.md:10-11,43-45` 记录既有设计。相近的手表报告 `docs/incidents/2026-12-27-memo-body-unavailable.md` 讨论旧库缺正文，`docs/incidents/2026-12-27-memo-ble-lost-original.md` 讨论 V3 云端原图补取，`docs/incidents/2026-12-27-memo-ble-image-first.md` 讨论新库图片先到，`docs/incidents/2026-12-27-memo-ble-unowned-notes.md` 讨论游客笔记归属。它们不直接覆盖本报告的分片上传、快速同步图片漏检或退出竞态。

## 2026-12-30 补充审查

继续跟踪同址文章、订阅在多轮间回传和手表待补登记。补充了两端能力协商、保留整库确认位置和故障后重放的实测。见[新增内容与恢复矩阵](bluetooth-regression-20261230.md)。手机 `edffca3d` 和手表 `44098351` 仅在本地提交。
