# SPW-Listen-Stats 新一代架构演进与执行路线图

本文承接 **Phase 1（SQLite WAL 脏行持久化、`v3` 流式压缩备份、播放期单曲增量合并、队列插播降级解耦、纯本机音频指纹底座）**，记录 Stage 0～5 的架构改造、收尾要求和验证结果。

开始任何代码修改前，请按顺序核对：根目录 `AGENTS.md` → `docs/REQUIREMENTS.md` → `docs/AI_ARCHITECTURE.md` → 本文对应章节。

## 执行记录

| 阶段 | 开发包 | 验证结果 |
| --- | --- | --- |
| Stage 0 | `0.5.5-dev.19` | 编译、合成导航和存储回归、安装包结构通过。SPW 实机的弹窗侧键投递与 Tooltip 悬停帧耗时待核对。 |
| Stage 1 | `0.5.5-dev.20` | 编译、SQLite v2 合成回归、宿主行摘要与包结构检查通过。跨重启命中跳过事件合并和时段重算，首屏仍需校验宿主历史及元数据。 |
| Stage 2 | `0.5.5-dev.21` | 编译、导航状态组合、界面状态、播放完整性、数据和包结构检查通过。 |
| Stage 3 | `0.5.5-dev.22` | 指纹采样、SQLite v3、备份往返、跨库唯一匹配、歧义保留、时段明细和包结构检查通过。 |
| Stage 4 | `0.5.5-dev.23` | Gradle 编译、JUnit、队列通知和包结构检查通过。SPW 1.19.0、1.19.3、1.20.0 均通过 PF4J 隔离归档契约及离屏渲染检查。 |
| Stage 5 | `0.5.5-dev.24` | 5 组 JUnit 通过，覆盖首轮预读命中认亲预聚合、文件戳失效、单曲增量与冷全量一致。包结构和 SPW 1.19.0、1.19.3、1.20.0 隔离归档契约复验通过。 |

---

## 0. 全局执行铁律

1. **统计口径零退化**：50% 有效播放计次、暂停与拖动不补算空档、跨自然日／跨小时／夏令时拆分（`TimeSplitter`）、精确片段位置保留与宿主近似差额分配（`ListeningEvents.withApproximateRemainder`）、本机已拒绝宿主关联过滤（`rejectedHostIds`）、删除源文件仅在视图层隐藏而不删库表——任何性能优化或重构必须与原全量合并逐项对齐。
2. **保留工作区与版本保护**：先运行 `git status --short --branch` 确认未提交改动，不得覆盖或丢弃用户改动；已发布版本号严禁重编覆盖，开发包使用独立递增 `-dev.*` 版本号。
3. **验证纪律**：每次完成一个独立 Stage（或子任务）后，集中执行一轮与改动范围相称的编译与合成回归检查；离屏检查或替身测试不得表述为“已完成真实 SPW 验收”。

---

## Stage 0：当前 `0.5.5-dev.18` 收尾必做修复（最高优先级）

当前工作区已引入 `HostSaltGlass.kt`（SPW 1.20 毛玻璃桥接）、`AboutDialog` / `DateRangeDialog` 原生 `Dialog` 改造及配置页“撤销上次导入”按钮，在正式打包或进入下一阶段前需补齐以下 4 个收尾点：

### 0.1 补齐 `Dialog` 弹窗的返回拦截优先级与退出收起
- **现状问题**：
  1. `StatisticsPage.kt` 中 `requestExit` 仅检查 `if (aboutDialogOpen) aboutDialogOpen = false`，漏掉了 `dateDialogOpen`；点击统计页左上角返回按钮时，若打开的是自定义日期范围弹窗，会直接触发整页退出。
  2. 鼠标返回侧键走 `StatsNavigationHooks` → `StatsHostState.consumeBack()`，未感知 `ListenStatsApp` 内部的 `aboutDialogOpen` 或 `dateDialogOpen`，在弹窗打开时按鼠标返回侧键会直接关闭底层统计页（违反 `docs/REQUIREMENTS.md`“明确返回优先关闭已打开弹窗，再关闭统计页”）。
- **执行方案**：
  - 在 `StatsHostState`（或页面 presenter 回调）注册顶层内建弹窗关闭钩子 `dismissTopDialog: (() -> Boolean)?`；
  - 当 `aboutDialogOpen || dateDialogOpen` 为 `true` 时，左上角返回按钮与 `StatsHostState.consumeBack()` 均优先消费返回并关闭当前弹窗（不触发统计页向下退出动画，也不记录 `rememberForwardReturn`）；
  - 当外部导航强制退出统计页（`exiting == true`）时，保持 `dateDialogOpen = false; aboutDialogOpen = false` 立即收起。
- **验证**：在 `NavigationRegressionTest.kt` 增加“关于弹窗打开时触发返回”“日期弹窗打开时触发返回”两个回归断言，确认首次返回仅关闭弹窗、第二次返回才关闭统计页。

### 0.2 修正 `StatsStore` 单曲增量合并后的 `liveRevision` 缓存偏差
- **现状问题**：
  - `StatsStore.loadInternal()` 在调用 `applyIncrementalUpdate(...)` 前先读取了 `val liveRevision = LiveStore.revision()`；
  - `applyIncrementalUpdate` 内部调用 `LiveStore.matchAndBuildTrackLiveEvents(...)` 时，若触发宿主行关联修复（`publishRepairs`），`LiveStore` 会再次自增 `mutationRevision`；
  - 但 `applyIncrementalUpdate` 末尾存入 `MergeCache` 的仍是调用前的旧 `liveRevision`，导致下一轮 5 秒轮询即便没有任何新播放变化，也会发生一次无意义的缓存未命中。
- **执行方案**：
  - 在 `applyIncrementalUpdate` 完成所有 `changedTracks` 匹配（或 `LiveStore.merge` 全量合并返回）后，捕获合并结束时刻的 `LiveStore.revision()` 写入 `MergeCache`（注意仅当期间没有并发新播放采样跨越合并输入时推进，或让 `publishRepairs` 精确区分输入会话版本与修复状态）。
- **验证**：在 `Phase1StorageRegressionTest.kt` 补充“带 `hostId` 首次绑定修复的增量刷新后，紧接下一次无变化 `StatsStore.load()` 直接命中对象缓存（`===`）”断言。

### 0.3 补充 `HostSaltGlass` 诊断输出与高频 Tooltip 评估
- **现状问题**：
  - `HostSaltGlass` 通过 `MethodHandles` 反射绑定 SPW 1.20 SaltUI 内部符号（`SmoothRoundedRectangleShape`、`style-zf8z9n0`、`darkGlassLuminanceLimit-4WTKRHQ`），回退静默发生，诊断文件未体现当前窗口是否激活毛玻璃。
- **执行方案**：
  - 为 `HostSaltGlass` 增加只读 `diagnostics(): String`（输出 `glassHandles=available|unavailable(<reason>); popupSharesHostCanvas=<bool>`），并拼入 `MainPlugin.writeDiagnostics()`。
  - 保留 `StatsTooltip` 的毛玻璃或评估实机快速扫过 365 格热力图时的帧耗时；若实机存在悬停掉帧，优先仅对下拉菜单／更多操作菜单启用 `hostGlass`，Tooltip 保持轻量 `Surface`。

### 0.4 配置页“撤销上次导入”与插件停用／并发导入安全核对
- **执行方案**：
  - 核对 `MainPlugin.undoLastImport()` 在插件 `stop()` 取消 `session.pageActions` 时能及时关闭确认框（`BackupDialogs` 生命周期与统计页内调用保持一致）；
  - 补充合成回归测试，验证连续导入两批备份后通过 `undoLastImport` 依次撤销及空记录提示逻辑。

---

## Stage 1：存储引擎深化（冷启动瘦身与持久化预聚合）

Phase 1 已解决“听歌写盘 `O(N)` 写放大”与“播放期刷新全量重算”，但**冷启动阶段**仍存在全表读入内存与双份宿主行缓存：

1. **移除 `LiveStore` 无用的 Compose 快照列表与启动全表常驻**：
   - `LiveStore.sessions` 当前使用 `androidx.compose.runtime.mutableStateListOf<LiveSession>()`，但没有任何 UI Composable 直接订阅它（UI 仅消费 `StatsSnapshots`）。将其替换为非 Compose 集合（普通 `ArrayList` + 只读快照拷贝或按曲目按需查询），消除每次播放采样触发的 Compose Snapshot 写屏障开销。
2. **收敛 `HostDatabase.rawRows` 双倍常驻内存**：
   - `HostDatabase.Cache` 当前同时保存全量 `rows: LinkedHashMap<Long, ListenEntry>` 与 `rawRows: LinkedHashMap<Long, RawListen>`（50 万行时常驻双份对象）。
   - 将旧前缀一致性校验 `olderRowsMatch` 改为**分块滚动 64-bit 哈希摘要（如每 1024 行一个 `Long` 校验值 + 总行数 + 最大 `rowid`）**，不再常驻 `rawRows` 对象表，宿主缓存内存直接减半，且当宿主其他表（歌单／设置）修改导致 `PRAGMA data_version` 变化时可快速比对。
3. **在 `listen-stats.db` 引入持久化预聚合缓存表（Schema v2 迁移）**：
   - 通过 `PRAGMA user_version = 2` 新增 `canonical_track_totals` 与 `daily_hourly_rollups`（绑定宿主快照摘要、时区 `ZoneId` 与 `statisticsStart`）；
   - 冷启动首次打开页面时，若宿主 `Listen` 最大 `rowid`／摘要、时区及配置起点未变，直接毫秒级加载预聚合结果用于首屏渲染，无需每次重启播放器都把十万条历史重新跑一遍 `ListeningEvents.union` + `aggregate`。

---

## Stage 2：并发作用域收敛与显式状态机（消除全局单例竞态）

当前插件拥有约 20 个可变全局单例 `object` 和 7 套线程／执行器，靠分散的 `generation`、`ticket`、`blockedHandles` 防御重入竞态。本阶段将其收敛为清晰的单向层级：

1. **引入实例级 `PluginSession` 容器**：
   - 将 `StatsSnapshots`、`StatsEntryPlacement`、`Updates`、`PlaybackTracker` 运行态、`CoverStore` 会话缓存及 `HostUiIntegration` 封装进单一 `PluginSession(pluginContext)` 实例；
   - `MainPlugin.start()` 创建新 `PluginSession`，`MainPlugin.stop()` 调用 `session.close()` 一次性取消根 `SupervisorJob`、排空存储队列并异步释放 EDT Hook。旧会话对象失去引用后天然隔离，彻底消除跨启用会话的状态污染。
2. **抽离纯 Kotlin 导航与转场有限状态机（`StatsNavigationStateMachine`）**：
   - 将 `Hidden`、`PreparingOpen`、`AwaitingLeaveGuard`、`Entering`、`Visible`、`ExitingBack`、`ExitingCover` 建模为密封状态（`sealed interface`），把打开请求、其他插件延迟确认、明确返回、前进恢复（`ForwardReturn`）、弹簧收敛完成统一建模为输入事件；
   - 状态机本身不依赖 AWT/Compose，可在离线单元测试中 100% 穷举覆盖“进入中途按返回”“退出中途再打开”“歌词未保存拒绝离开”“停用打断”等全部组合。
3. **前端页面单向数据流化（`StatsViewModel`）**：
   - 将 `ListenStatsApp`（`StatisticsPage.kt`）顶部的近 30 个零散 `remember { mutableStateOf(...) }` 与散落在回调里的二十余处 `Prefs.putStringAsync(...)` 收拢进会话级 `StatsViewModel`；
   - 暴露单一不可变 `StateFlow<StatsUiState>`，偏好持久化在 ViewModel 内统一防抖写入，UI 组件退化为纯展示与事件转发函数。

---

## Stage 3：跨库与重扫曲库的歌曲认亲（接通 `AudioFingerprint`）

在不违反“严禁仅凭同名歌名合并歌曲”红线的前提下，激活 `AudioFingerprint.kt` 解决换电脑、改盘符或重建 SPW 曲库后的历史断联（无封面、无法双击播放、同曲分裂）：

1. **修正指纹计算调用约定（必做前置）**：
   - `AudioFingerprint.compute(path, durationMs)` 当前在传入 `durationMs` 时按 `durationMs / 1000L` 整秒分桶混入 SHA-256，导致 `200_999ms` 与 `201_001ms`（仅差 2ms）跨桶后哈希完全不一致。
   - **规范**：持久化与跨库匹配统一调用 **无时长参数的 `AudioFingerprint.compute(path)`**（仅哈希格式标签、音频有效载荷字节长度及头／中／尾各 16KB 纯音频采样）；匹配候选时再在外部附加 `abs(durationA - durationB) <= 2_000L`（当两侧时长均已知）作为安全护栏。
2. **后台惰性指纹索引与身份映射表**：
   - 在 `listen-stats.db` 建立 `track_fingerprints(path, mtime_ms, file_size, audio_fingerprint)` 缓存表，在 `Dispatchers.IO` 低并发后台为本地可见曲库文件增量计算并缓存指纹（每首歌仅读约 48KB，SSD 上千首歌仅需数百毫秒，不阻塞启动和页面首帧），同时写入 `live_sessions.audio_fingerprint` 并在 `v3` 备份事件中可选携带 `afp` 字段。
3. **只读视图层身份桥接（不篡改原始历史 ID）**：
   - 当导入事件或历史记录的 `(libraryId, trackId)` 在当前宿主曲库中不存在，但其 `audio_fingerprint`（或保留路径计算出的指纹）在当前宿主曲库中有**唯一匹配曲目**（且时长误差在阈值内）时，聚合层将其归并至当前曲库该有效 `trackId` 下：自动恢复当前曲库元数据、专辑封面加载（`CoverStore`）与排行双击播放／下一首插播；
   - 若当前曲库存在多个相同音频副本（歧义）或无匹配文件，则保持原有异库隔离身份不变，绝不猜测合并。

---

## Stage 4：宿主兼容能力矩阵与标准 Gradle 工程化

1. **统一宿主字节码发现缓存与能力表**：
   - 保持现有原生 Salt UI 控件风格与“单包同时兼容 SPW 1.19 + 1.20”策略；
   - 将目前散落在 `HostTargetCache` 之外的 `QueueNotificationHooks.prepare()` 字节码扫描结果纳入统一的宿主目标缓存（绑定宿主文件 SHA-256 与缓存格式版本），消除每次启动重复解析控制器与协程类字节码的开销；
   - 为所有宿主内部桥接（`HostUiDiscovery`、`HostSongPlayback`、`QueueNotificationHooks`、`HostSaltGlass`）建立统一的诊断快照输出。
2. **引入标准 Gradle 构建与多宿主归档契约测试**：
   - 在保留现有打包产物结构（`classes/` + `lib/` + UTF-8 70 字节折行 `MANIFEST.MF`）与“严禁覆盖已存在 `.spmod` 包”检查的前提下，补齐标准 `build.gradle.kts`（Kotlin JVM + 官方 `org.jetbrains.kotlin.plugin.compose`），恢复增量编译、IDE 符号索引与 JUnit 测试运行能力；
   - 建立针对本地归档宿主（如 `1.19.0`、`1.19.3`、`1.20.0`）的自动化只读契约测试，在隔离 PF4J 类加载器中一次性核验全部字节码发现规则、反射签名与离屏首帧绘制。

---

## Stage 5：发版前收尾补漏（解除 Stage 1/3 互斥与补齐测试挂接）

代码审查确认 Stage 0～4 主体功能已到位，正式发版前需完成以下两项收尾修复（使用新的递增 `-dev.*` 版本号，不得覆盖已有开发包）：

### 5.1 解除音频指纹认亲（Stage 3）与预聚合／增量刷新（Stage 1）之间的互斥退化
- **现状问题**：
  1. **首屏缺失已缓存指纹导致二次全量重算与跳变**：`PluginSession.open()`（`PluginSession.kt`）在 `snapshotPreload.awaitInitialRead()` 完成后才启动 `fingerprints.start(...)`。即使 `listen-stats.db` 中已存有上次计算好的 `track_fingerprints`，每次启动预读时 `fingerprints` 仍为 `null`，导致跨库／挪盘歌曲在首帧处于未认亲状态，几秒后后台扫描发布 `Snapshot` 时又使 `sameFingerprintIndex` 失效，触发第二次全量合并。
  2. **存在认亲记录时 `StatisticsRollups` 被禁用且未保存 `bridgedTrackIds`**：`StatsStore.kt` 当前通过 `bridge?.hasFileEvidence != true` 阻止了任何含路径／指纹证据场景的预聚合落盘，且 `StatisticsRollups.Snapshot` 未持久化 `StatsData.bridgedTrackIds`（`ListeningDetailsCalculator` 与 `visibleTrackId` 依赖该映射）。
  3. **存在任意认亲历史时播放期单曲增量合并全部失效**：`StatsStore.kt` 当前要求 `cached.preLegacyData.bridgedTrackIds.isEmpty()` 才允许进入 `applyIncrementalUpdate`，导致只要用户历史中有哪怕 1 首通过指纹认亲的旧歌，播放任何普通歌曲时每 5 秒刷新都会退回全量合并。
- **执行方案**：
  1. **首屏快读已缓存指纹**：在首次统计预读前，若 `listen-stats.db` 已存在 `track_fingerprints`，先快速校验已缓存条目（对比当前宿主 `Track` 表与缓存文件戳，不阻塞等待未缓存新文件的磁盘采样）以生成初始指纹快照参与首屏预读与 `rollupKey` 计算；未命中的新音频文件继续由后台协程补齐采样。
  2. **持久化 `bridgedTrackIds` 与已观测文件校验**：递增 `StatisticsRollups.Key` 格式版本号，将 `bridgedTrackIds` 及指纹桥接实际依赖的本地文件戳写入 `StatisticsRollups` 并支持完整恢复（同步核验恢复后的 `ListeningDetailsCalculator` 明细结果一致），移除 `bridge?.hasFileEvidence != true` 的一刀切限制。
  3. **放行无关曲目的播放期单曲增量合并**：调整 `StatsStore` 增量入口条件——保留其他未变更曲目的 `bridgedTrackIds`，当 `changedTracks` 不与任何 `bridgedTrackIds` 的目标曲目冲突（`changedTracks.none { it in bridgedTargetTrackIds }`）且均属于当前曲库时，正常走 `applyIncrementalUpdate` 单曲增量路径；仅当正在播放的曲目本身就是某条异库／旧记录的指纹桥接目标时，才将该曲目的桥接事件一并重算或安全回退全量合并。
- **验证**：在 `FingerprintBridgeRegressionTest.kt` / `Phase1StorageRegressionTest.kt` 增加回归断言：存在指纹桥接歌曲时，① 重启后首屏预读直接命中持久化 `StatisticsRollups` 且保留桥接封面／排行／时段明细归属；② 播放另一首普通本机歌曲时命中 `StatsStore.incrementalMerge`，且结果与冷全量合并完全一致。

### 5.2 补齐 Gradle JUnit 测试入口挂接与工作区文档同步
- **现状问题**：
  - `build.gradle.kts` 已将 `UndoImportRegressionTest.kt` 和 `FingerprintBridgeRegressionTest.kt` 纳入 `test` 编译源集，但 `tests/junit/PluginRegressionTest.java` 仅调用了 3 个测试类，漏掉了这两个回归入口；
  - 工作区中已同步更新的 `docs/AI_MAINTENANCE.md` 尚未纳入 Git 提交。
- **执行方案**：
  - 在 `tests/junit/PluginRegressionTest.java` 中补齐 `UndoImportRegressionTestKt.main(...)` 与 `FingerprintBridgeRegressionTestKt.main(...)` 的 `@Test` 方法，确保 `./gradlew test` 实际执行全部 5 组回归；
  - 将 `docs/AI_MAINTENANCE.md` 与更新后的 `docs/ARCHITECTURE_ROADMAP.md` 随 Stage 5 提交一并保存。
