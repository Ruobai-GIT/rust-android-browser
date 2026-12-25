# M0 第二轮安全修复报告（`M0_SECURITY_FIX_REPORT.md`）

> - **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（基线 `main` HEAD，基线 CI Run `51573323248` 全绿）
> - **工作分支**：`fix/m0-security-round2`（基线检查：`git rev-parse HEAD = 1b94b898…`、`git ls-remote origin refs/heads/main = 1b94b898…`）
> - **代码修复提交序列（全部位于 `1b94b898` 之后，无 force push）**：

| 提交短 SHA | 完整提交 SHA | 提交说明 | 主要范围 |
|---|---|---|---|
| `3448b8b` | `3448b8bc7fdceefe669a58fed3469c263dfaf90c` | fix(core): strict URL-chain ownership, non-gesture nav source, crash-safe SQLite migrations (P1) | Rust 核心导航归属、SQLite WAL/备份/原子迁移 |
| `0d4f514` | `0d4f51401adc6ecc472a5cad34c0f1f747517acf` | fix(private): fail-closed ProfileOwnershipStore, PrivateProfileJanitor and ProfileController (P0) | 独立所有权账本、Fail-Closed 清理器、生命周期状态机 |
| `9ac115b` | `9ac115bc62ce11e1914ee666528d6a3eef165e4b` | fix(host): pre-load profile directory mapping verification, navigation security and activity lifecycle guards (P1) | WebView 绑定目录差分、Activity 重建守卫、网络安全策略、外部 Intent 去重 |
| `52c2c83` | `52c2c83d310e776bfe3303434b99fb36270308da` | test(round2): A01-A14 regressions, external SIGKILL A08/A09 and strict CI checks | A01–A14 测试、外部 SIGKILL 脚本、CI 严格对齐校验 |
| `f7654e4` | `f7654e40da0998ac799577f0d8242f88f9f5f0ed` | chore(arm64): add reproducible ARM64 / 16KB device acceptance harness | ARM64/16KB 真机一键验收脚本 `scripts/verify_arm64_device.sh` |
| `76601a3` | `76601a3003a0694bca5ecb4af204594fe8454bfd` | fix(private): close Janitor ambiguity and DELETE_CONFIRMED disk stranding gaps | 清理器歧义显式落盘 `OWNERSHIP_UNKNOWN`、`DELETE_CONFIRMED` 未核验物理目录闭环 |
| `d1db9bc` | `d1db9bc974ea9dcd5aebb404d8aafc69a9872807` | fix(host): bind security badge and file-chooser origin to committed URL; block auto-downloads | `lastTopUrl` 提交态语义、`navStartTopUrl` 降级警告、同轮 302 归属、下载拦截 |
| `4750779` | `47507796a0ccc2ac133a4e6cddab8340441cf749` | test(round2): fix A01-A14 regressions and real SIGKILL harness across API 29/35 | A03/A07/A13/A14/T03/T04/A08/A09 测试准确性修复与自签证书兼容 |
| `1d70ecc` | `1d70ecc7b5529e9e76618c74bcf8b944796711c8` | fix(test-harness): read SIGKILL reports from target package dir and harden renderer PID checks | SIGKILL 目录对齐、渲染 PID 校验与权限修复、MSYS 兼容 |
| `99be398` | `99be398260bf28adb30e2d00ece8b4d26ff92245` | test(round2): record complete pre/post cleanup directory and ledger inventories for A08 | A08 完整根目录与清理后账本/目录快照证据增强（不改断言逻辑） |
| `fe21181` | `fe21181df82af1ef482e5b75ca7d631c6332e14b` | fix(private): reconcile prior-process orphan disks after ProfileStore init and gate new private allocation | 后置注册表对账 `sweepReconciledDisk`、历史映射释放 `mapping`、新建前孤儿残留门控、A08/T04 物理断言加严（修复 `99be398` PASS 下实际残留 `Profile N` 的假阳性） |
| `667dbaa` | `667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5` | test(private): make orphan reconcile test WebView version explicit across API 29/35/36 | 沙盒对账测试显式注入已验证 WebView 版本（避免 API 29 真机 WebView 74 触发正确的 Fail-Closed 拒删导致测试误判）+ 显式断言 WebView 74 版本拒删孤儿目录并阻止开新无痕 |

> - **报告定稿与合并 SHA**：报告随 docs 提交定稿，并通过 GitHub PR 合并到 `main`（具体 docs SHA、PR 编号、合并 commit SHA、合并后 `main` CI Run URL 与 Release `m0-preview` 更新时间记录于《M0_REGRESSION_REPORT.md》第 1 节与《PROGRESS.md》最新章节）。
> - **修改文件总清单（`git diff --name-status 1b94b898..667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`）**：共 26 个文件，无无关技术栈改动，未改动方案原稿。

| 修改文件路径 | 变更性质 | 所属修复项 |
|---|---|---|
| `.github/workflows/m0.yml` | 修改 | 增加 `assembleDebug`；Release/Debug 严格 `check_alignment.py` + `zipalign -c -P 16 -v 4` + `apksigner` 证书指纹比对（去掉 test APK 的 `\|\| true`） |
| `.github/workflows/emulator-rerun.yml` | 修改 | `ps16k` 目标同步为 API 36 `google_apis_ps16k` |
| `android-app/src/androidTest/AndroidManifest.xml` | 修改 | 注册外部死亡测试专用 `Round2RealDeathRunner`（target instrumentation 配置） |
| `android-app/src/androidTest/assets/m0-test-only-selfsigned.p12` | 新增/重生成 | A14 自签 HTTPS 服务证书（仅 androidTest assets，legacy PKCS#12 兼容 API 29） |
| `android-app/src/androidTest/java/dev/m0browser/test/M0Round2SecurityTest.kt` | 新增 | A01–A07、A10、A11、A13、A14 定向仪器测试与账本并发/锁/损坏测试 |
| `android-app/src/androidTest/java/dev/m0browser/test/PrivateLifecycleTest.kt` | 修改 | T04 Fail-Closed 安全预期更新、in-use 延后、删除失败恢复记录与未复用验证 |
| `android-app/src/androidTest/java/dev/m0browser/test/Round2ProcessDeathTest.kt` | 新增 | A08 外部主进程 SIGKILL 两阶段与 A09 外部渲染进程 SIGKILL 存活宿主原地验证 Runner |
| `android-app/src/androidTest/java/dev/m0browser/test/StorageAndNetworkBoundaryTest.kt` | 新增 | T03 扩展存储通道（WebSQL 探测、Service Worker、并发组隔离）与 A14 真实网络边界测试 |
| `android-app/src/main/java/dev/m0browser/BrowserViewModel.kt` | 修改 | 桥快照同步与状态边界收敛，避免占位快照覆盖 |
| `android-app/src/main/java/dev/m0browser/M0Application.kt` | 修改 | 真实桥懒加载线程安全、冷启动最早期执行 Janitor、账本不健康时安全提示、损坏 SQLite 隔离恢复（不静默清空用户数据） |
| `android-app/src/main/java/dev/m0browser/MainActivity.kt` | 修改 | `destroyedForHost` 生命周期守卫、旧 Host 只释放自身 WebView、`reconcileWithOpenTabs` 仅基于真实桥快照、`ACTION_VIEW` 消费后清空 data |
| `android-app/src/main/java/dev/m0browser/browser/BrowserHost.kt` | 修改 | `setProfile` 先于一切配置/加载、目录差分确认绑定、视图归属 `viewId` 保护、安全提示徽章、`lastTopUrl`/`navStartTopUrl`、显式下载拦截 |
| `android-app/src/main/java/dev/m0browser/browser/NavigationSecurity.kt` | 新增 | `NavigationCallbackTracker`（`activeUrls`/`previousRoundUrls` 轮次归属）与 `NavigationSecurityPolicy`（纯函数安全策略） |
| `android-app/src/main/java/dev/m0browser/browser/PrivateProfileJanitor.kt` | 重构 | 严格 `inspectPrefStore`、7 重门禁、符号链接不跟随删除、粘性 `OWNERSHIP_UNKNOWN`、`isDiskCleanableRecord` 磁盘闭环 |
| `android-app/src/main/java/dev/m0browser/browser/ProfileController.kt` | 重构 | 基于 `ProfileOwnershipStore` 的状态机、会话组映射、矛盾删除结果闭环、in-use 延后冷启动、名称永不复用、非账本孤儿不删 |
| `android-app/src/main/java/dev/m0browser/browser/ProfileOwnershipStore.kt` | 新增 | 独立所有权账本：SHA-256 校验、原子 rename + fsync、`.bak` 备份恢复、跨进程文件锁、粘性状态保护 |
| `android-app/src/main/java/dev/m0browser/browser/TestPages.kt` | 修改 | 测试专用响应 override 钩子收紧为 `internal` 且默认 `null` |
| `rust/browser-core/src/navigation.rs` | 修改 | 新增 `InputSource::InPage`（`"in_page"`），区分用户点击与 JS 非手势导航 |
| `rust/browser-core/src/state.rs` | 修改 | `NavRound.known_urls` 与 `saw_redirect`、严格 URL 链归属、`user_initiated` 收紧、`restore_url` 安全重算与保留 |
| `rust/browser-core/tests/acceptance.rs` | 修改 | 新增 `round2_unredirected_auto_restore_and_strict_url_chain_ownership`、`round2_bundle_restore_preserves_safe_restore_and_closed_tab_rejects_late_writes` |
| `rust/storage/src/lib.rs` | 修改 | `PRAGMA synchronous=FULL`、迁移前 `quick_check`、临时 `.bak.tmp` 在线备份验证后原子 promote、事务化 DDL+`user_version` 迁移、测试专用崩溃点 hook |
| `rust/storage/tests/crash_recovery.rs` | 新增 | `crash_recovery.rs` 10 个测试函数（含 6 个真实子进程 `SIGKILL`/`TerminateProcess` 崩溃硬杀恢复测试 + 文件头损坏拒改 + `ClearScope` 清理范围保护 + 2 个子进程入口） |
| `scripts/check_alignment.py` | 修改 | `e_machine`↔ABI 校验、64 位 ELF、`PT_LOAD` 16KB 对齐与同余、ZIP STORED 16KB 偏移、`DT_NEEDED` 闭包、双 ABI 强制存在、`--allow-no-native` |
| `scripts/run_emulator_suite.sh` | 修改 | 目标包报告目录、900s 超时、外部 SIGKILL 测试接入并致命判定、收集 dropbox/设备 JSON |
| `scripts/run_external_death_tests.sh` | 新增 | 外部 shell `kill -9` 主进程（A08）与渲染进程（A09）编排与证据导出 |
| `scripts/verify_arm64_device.sh` | 新增 | ARM64 / ARM64 16KB 真机可执行人工验收脚本（严格校验 ABI、页大小与 `pageSizeCompat=0`） |

---

## 1. P0：PrivateProfileJanitor 与所有权账本安全修复（对应最高优先级 10 项检查）

### 修改前行为（基线 `1b94b898`）
- 清理器删除 Chromium `pref_store`，重置 `profile.counter` 并摧毁归属映射表，后续制造 `Profile 1..N` 编号复用。
- 扫描 `app_webview` 下 `Profile *` 目录，把不在 `pref_store` 列表中的目录推断为废弃并删除——非无痕命名 Profile、`pref_store` 未刷盘的新活跃 Profile 都会被误删。
- 归属记录分散在 SharedPreferences Set 和多个 `.txt` 文件，存在可外部 `.clear()` 的公开可变 `pendingNames`；没有 `OWNERSHIP_UNKNOWN` 状态。
- `ProfileController.cleanupOrphanedProfilesOnStartup` 把 `ProfileStore.getAllProfileNames()` 中所有 `private_` 前缀名字直接放进删除队列；`onTabClosed` 把同组其它打开标签也销毁。

### 修改后行为
1. **独立所有权账本 `ProfileOwnershipStore`**（`0d4f514`）：
   - 字段完整覆盖要求：Profile 名称（`profileName`）、Session UUID（`sessionUuid`）、创建时间（`createdAtMs`）、Profile 类型（`profileType="PRIVATE"`）、目录映射（`relativeDirectoryMapping` / `storageDirectories` / `cacheDirectories` / `prefsFileNames`）、生命周期状态（`lifecycleState`）、清理状态（`cleanupState`）、最后清理时间/结果/次数（`lastCleanupAttemptAtMs` / `lastCleanupResult` / `cleanupAttemptCount`）、`diskCleanupVerified`、`ownerProcessInstanceId`、`loadedProcessInstanceId`。
   - 一致性保护：`formatVersion` + `payloadJson` + `checksumSha256`（常量时间比对）；写入临时文件 → `fd.sync()` → 回读校验 → `.bak` 轮换 → `Os.rename` 原子替换 → 目录 `fsync`；跨进程 `FileChannel.lock` + JVM `synchronized`；主文件与 `.bak` 均坏则 `healthy=false` 拒绝一切 `update`（绝不洗白）。
   - 7 态 `OwnershipCleanupState`：`ACTIVE`、`CLOSING`、`PENDING_DELETE`、`PENDING_COLD_START`、`DELETE_CONFIRMED`、`DELETE_FAILED`、`OWNERSHIP_UNKNOWN`。
   - `OWNERSHIP_UNKNOWN` **粘性不可洗白**：`update` 对变更前已为 `OWNERSHIP_UNKNOWN` 的记录强制保留其状态；任何 `OWNERSHIP_UNKNOWN` 既不触发 `deleteProfile` 也不触发目录删除。`usedProfileNames` 只增不减。
2. **Fail-Closed 冷启动清理器 `PrivateProfileJanitor`**（`0d4f514`、`76601a3`）：
   - **永不删除、修改或重命名 `pref_store`**（`removedPrefStore` 恒为 `false`）。
   - `inspectPrefStore` 严格解析：文件缺失返回 `MISSING`；JSON 语法坏、根非对象、尾随垃圾、扁平/嵌套键歧义、`profile` 非对象、`list` 或 `counter` 缺失、`counter` 非非负整数、`list` 非数组、元素缺 `name`/`path` 或非字符串、`path` 为 `.`/`..`/`Default`/含分隔符、名字或路径重复，一律 `INVALID`。绝不默认空列表/0、绝不静默跳过坏条目。
   - 门禁顺序短路：主进程名严格等于包名 → 非阻塞排他文件锁（拿不到返回 `sweep_lock_busy`，删除 0）→ 账本 `healthy==true` → 死进程遗留 `ACTIVE`/`CLOSING` 原子落盘转 `PENDING_COLD_START`（落盘失败立即中止）→ `manualDiskGateOpen` 要求 `pref_store` 严格 `VALID` **且** WebView 主版本 ∈ `{124, 133}`（未知版本一律关闭手动磁盘清理）。
   - 归属完全由账本确认：不按 `Profile N` 编号规律判断；`Default`、非私有 `pref_store` 路径、未入账目录、非可清理记录声明的所有路径全部加入 `protectedPaths`；无 `mapping` 不删、`mapping` 必须在账本中精确匹配 `^Profile [1-9][0-9]*$`。
   - **歧义显式落盘 `OWNERSHIP_UNKNOWN`（`76601a3` 加固）**：`mapping` 在 `pref_store` 中被映射到其它名字或存在多重引用、账本记录含额外冲突存储路径/非法路径、跨记录共享同一 `mapping`，均通过 `markOwnershipUnknown` 持久化标记并保护路径；落盘失败记入 `errors` 且不删。
   - **物理目录与注册表闭环（`76601a3`）**：`isDiskCleanableRecord` 额外覆盖 `DELETE_CONFIRMED && !diskCleanupVerified` 的记录，确保注册表已删除确认不会导致物理磁盘残留目录永久无人核验。清理器对 `pref_store` 异步刷盘滞后（JSON 结构合法但 `list` 尚未包含账本已知 `mapping`）仍按账本精确归属清理，绝不靠 `pref_store` 猜测编号。
   - 文件系统安全：`verifyDirectChild` 校验根非符号链接、目标是根的直接子目录；`deleteTreeNoFollow` 遇到符号链接只 unlink 链接自身，绝不跟随进入 `Default`；精确删除对应 `WebViewProfilePrefs<mapping>` XML，绝不碰 Default 的 prefs。
3. **`ProfileController` 生命周期收敛**（`0d4f514`、`9ac115b`、`76601a3`）：
   - 分配前账本落盘 `ACTIVE`；关闭最后一个会话标签时先落盘 `CLOSING` → 销毁视图 → 落盘 `PENDING_DELETE`，账本落盘失败绝不调 `deleteProfile`；同组仍有其它标签存活时不关闭整个 Profile、不销毁其它标签视图。
   - `deleteProfile` 结果闭环：用 `getAllProfileNames()` 复核，`false` 只有确认不在列表才判 `AlreadyAbsent`；矛盾结果/查询异常且返回 false → `DELETE_FAILED` 保留恢复记录；`IllegalStateException("Cannot delete in-use profile")` → `PENDING_COLD_START`（不累计暂停）；同一名字 3 次非 in-use `IllegalStateException` → `privateSessionPaused=true`（仅暂停新无痕，普通浏览可用，恢复记录不丢）。
   - 名称永不复用（`usedProfileNames` 强制排除）；冷启动注册表重试只处理账本内待清理记录且排除本进程 `loadedProcessInstanceId`（跨控制器共享账本安全，`76601a3`）；账本外的 `private_<uuid>` 仅记入 `ownershipUnknownNames` 报告不删除。

**测试命令与结果**：见《M0_REGRESSION_REPORT.md》第 2–5 节。`M0Round2SecurityTest` 16 个测试方法（含 A01–A05、A07、A13、A14 策略测试、并发锁/损坏账本测试、`diskCleanupSurvivesRegistryConfirmedAndUnflushedPrefStoreRollback`，以及新增的后置注册表对账 `reconciledDiskSweepHandlesMissingDefaultCounterWithoutWeakeningColdStartGate`、历史映射释放 `diskVerifiedHistoricalRecordsNeverBlockFutureRecycledDirectoryNumbers`、分配前门控 `profileControllerReconcilesOrphanDisksBeforeAllocatingNewPrivateSession`）与 `PrivateLifecycleTest` 4 个测试在 API 29 / API 35 / API 36(16KB) 全部 PASS（各环境精确通过数量见覆盖矩阵与 CI 日志）。对应提交：`0d4f514`、`76601a3`。


### 1.1 补充修复：SIGKILL 后 `pref_store` 缺省 `counter` 不落盘时的物理孤儿回收与假阳性根除

- **发现的问题（真实设备证据，非理论推测）**：提交 `99be398` 的 CI 和本地套件虽然全绿，但直接检查设备文件系统发现孤儿目录 `Profile 11` 在记录变成 `DELETE_CONFIRMED` 后仍留在磁盘（`diskCleanupVerified=false`）。最小复现（`pm clear` 后建 A=`Profile 1`、B=`Profile 2` → 外部 `kill -9`）确认 Chromium `pref_store` 落盘为 `{"profile":{"list":[]}}`（`JsonPrefStore` 不序列化默认值 `counter=0`，`list` 也未刷入 A/B），导致预初始化 `sweepOnColdStart` 按 Fail-Closed 判 `INVALID` 不删目录，而 `cleanupOrphanedProfilesOnStartup` 因注册表无此名将 A/B 置为 `DELETE_CONFIRMED` 后不再管磁盘；随后新会话撞号重试又把废弃名字注册进 `pref_store` 指向旧目录，造成假映射冲突。
- **修复后行为**：
  - **保持预初始化 `sweepOnColdStart` 100% 严格**：`pref_store` 缺失、损坏或缺 `counter` 仍返回 `MISSING`/`INVALID`、删除 0 项（A01–A03 全部原样通过，`SweepOptions` 无任何放行开关）。
  - **新增 `sweepReconciledDisk`（`ProfileStore` 初始化后、新 `setProfile` 前运行）**：额外以调用方传入的实时 `ProfileStore.getAllProfileNames()` 为硬前提——只对**当前实时注册表中不存在、且未在本进程加载过**、且账本持有创建期差分确认的精确 `mapping` 的记录清理物理存储目录、缓存目录和专属 prefs XML。对 `pref_store` 仅放行“文件尚未生成”或“唯一缺陷是 `profile_counter_field_missing` 且 `list` 结构严格合法”这两种 Chromium 默认序列化形态；`list` 损坏、路径非法、`counter` 存在但非整数等一律拒删。WebView 版本仍限制在已验证集合 `{124, 133}`。
  - **释放已核清记录映射占用**：`ProfileOwnershipRecord` 新增 `historicalDirectoryMapping`（向后兼容：`o.isNull` 读取，旧账本无此字段返回 `null`）；核实磁盘删净后写入 `diskCleanupVerified=true`、`historicalDirectoryMapping=<旧映射>`、`relativeDirectoryMapping=null` 并清空 `storageDirectories/cacheDirectories/prefsFileNames`；两条清理路径的保护集构建、跨记录争用判断与 XML 保护均跳过 `diskCleanupVerified=true` 的记录，历史记录不再与未来复用该编号的新孤儿抢目录。
  - **新建无痕前强制门控**：`ProfileController.reconcileOrphanDisksAfterRegistryInit()` 挂入 `cleanupOrphanedProfilesOnStartup()` 尾部和 `acquireOrCreateSessionForTab()` 分配前；门控 `pendingPhysicalOrphanDirectories()` 发现仍有未清掉的先前世代孤儿目录时抛 `PrivateSessionException("prior_orphan_disk_unreclaimed")` 拒绝开启新无痕（普通浏览不受影响，不进入撞号污染循环）。
  - **测试隔离保护**：物理对账只在 `createForApp`（正式 App 账本）或测试显式传入 `enablePhysicalReconcile=true` 时启用；`createForTest` 默认关闭真实目录对账，避免模拟测试的独立沙盒账本去检查真实设备上的 `Profile N` 目录。

---

## 2. P1-A：WebView 创建前绑定、Activity 重建与进程死亡（生命周期审计重点）

### 修改前行为
- 旧 Activity `onDestroy` 时 `isDestroyed` 为 false，晚到的异步 `getBrowserBridge` 回调可能覆盖新 Activity 的 Host；`onDestroy` 从内存占位桥读取空标签列表传给 `reconcileWithOpenTabs`，误把所有私有会话关闭。
- `pref_store` 异步落盘滞后 + SIGKILL 回滚 `profile.counter` 后，新 `setProfile` 可能复用已存在的脏 `Profile N` 目录。
- 原进程死亡测试仅在测试代码内调 `Process.killProcess(myPid())`，没有外部杀死与渲染进程真杀证据。

### 修改后行为
- **早于加载的绑定与目录差分（`9ac115b`）**：`WebView` 创建后第一件事就是 `WebViewCompat.setProfile(webView, pname)`（若失败立即销毁 WebView 并阻止无痕），随后做 `beforeDirs`/`afterDirs` 差分：首次创建必须恰好新增 1 个目录才记录 `mapping`；Activity 同进程重建时若 `added` 为空，则核对账本已有 `mapping` 且仍存在后复用（条件 B）。差分不可信（疑似脏目录复用）时在 `loadUrl` 之前销毁 WebView；更根本的预防是在 `ProfileController.acquireOrCreateSessionForTab` **分配名字前**先做后置注册表对账清掉所有先前世代孤儿的物理目录并校验 `pendingPhysicalOrphanDirectories()` 为空（非空直接抛 `PrivateSessionException("prior_orphan_disk_unreclaimed")` 拒绝开启新无痕，杜绝脏目录进入 `setProfile`）。`BrowserHost` 内的绑定差分兜底重试上限由 64 收敛为 3 次（仅应对瞬时异常，不再循环制造已废弃的 Chromium 注册表 `Entry`），3 次仍失败抛 `PrivateSessionException("directory_mapping_unconfirmed")` 绝不加载。绑定确认后才执行 `configureWebView`、`bridge.bindView`、挂载和加载 URL——普通 Profile 也不会意外落入 Default，私有 Profile 更不可能。
- **Activity 重建安全（`9ac115b`）**：`MainActivity.onDestroy` 首行 `@Volatile destroyedForHost = true` 拦截一切晚到回调；`closeAllPrivateTabs` 与 `reconcileWithOpenTabs` 只在真实 Rust 桥（`peekBrowserBridge()`）存在时执行；`unbindView` 带旧 `viewId` 核对，`BrowserHost.unbindView` 校验绑定 ID，旧 Activity 不能释放或解绑新 Activity 的 WebView；销毁旧 Host 的 WebView 后新 Host 对私有 tab 仍绑定原 `profileName` 且存活视图数为 1（A07 实测）。
- **进程死亡与冷启动（`9ac115b`、`0d4f514`）**：`M0Application.onCreate` 在 WebView 初始化前同步执行 `PrivateProfileJanitor.sweepForApp`（清理物理残留），随后异步通过 `ProfileStore.deleteProfile` 按名字清理注册表孤儿；死进程遗留记录统一转 `PENDING_COLD_START`，新会话分配全新 UUID 名字并受目录差分保护。
- **外部真实 `kill -9` 测试（`52c2c83`、`1d70ecc`）**：A08 由外部 `adb shell kill -9` 杀死主进程（非测试内自杀），A09 由外部 shell 精确选择本应用 `sandboxed_process` PID `kill -9`（宿主 PID 不变），宿主在原进程内验证 `/proc`、Default 数据、Cookie 与 localStorage 数据完整性。

**测试命令与结果**：A06、A07、T04 两阶段、A08、A09 全部 PASS（详见《M0_REGRESSION_REPORT.md》与《M0_TEST_COVERAGE_MATRIX.md》）。对应提交：`0d4f514`、`9ac115b`、`52c2c83`、`1d70ecc`、`4750779`。

---

## 3. P1-B：T03 / T04 存储隔离全面审计

### 修改前行为与本轮补强
- 原有 `PrivateIsolationTest` 已覆盖 Cookie、localStorage、IndexedDB、Cache API 四通道，但缺少 WebSQL 显式探测、Service Worker 注册/拦截隔离、并发多无痕会话组在真实存储层的交叉验证，且未把“关闭组 A 后组 B 与普通数据仍完整”严格串起来。
- `StorageAndNetworkBoundaryTest` 首版草稿把读取键名写成了 `m0test`/`markers`/`m0_marker` 和 `m0test-cache`，而 `writeMarkersJson` 实际写入的是 `m0db`/`kv`/`m0` 和 `m0cache`/`/cache-marker.txt`（`4750779` 已修正一致，保证断言真实检查写入的数据）。

### 验证机制与边界区分（明确区分 API 成功 / 写入完成 / 重启持久 / 清理完成）
- **写入完成验证**：`writeMarkersJson` 不只看 API 调用：IndexedDB 使用 `tx.oncomplete` 事务完成回调并 `db.close()`，Cache API `await c.put(...)` 后再次 `c.match('/cache-marker.txt')` 读取比对，localStorage 写入后立即 `getItem` 读回；Cookie 显式 `CookieManager.getInstance().flush()`（报告明确指出 `flush()` 只针对 Cookie 通道，绝不拿它替代 IndexedDB/localStorage/Cache 的事务完成验证）。
- **隔离矩阵**：普通（Normal）与私密组 A、B 并发：同组 A1/A2 共享同一 Profile 名和 Profile 目录、互相可见组内标记；跨组（A vs B vs Normal）在 Cookie、localStorage、IndexedDB、Cache 四通道逐一断言“包含自身标记”**且**“不包含任何其它组/普通组的标记”（`forbiddenTags` 在全部四个字段严格断言，无放水）；关闭整个组 A 后再次验证组 B 与普通组数据完整且无组 A 标记。后台视图被视图预算（view budget）回收重建时，测试会重新选中标签加载到测试 origin 再验证持久化数据仍完整。
- **重启与冷启动隔离（T04 + A08）**：真实进程被杀并冷启动后，新进程新建私密会话使用全新 `profileName` 和全新 `Profile N` 目录（旧目录已由账本+清理器清除或隔离），断言读不到旧无痕数据；普通数据四通道和 SQLite 书签完整保留。
- **WebSQL**：通过 JS `typeof openDatabase` 探测并 `openDatabase(...)` 真实建表写读；现代 WebView（含测试中的 WebView 74 与 WebView 124）实测禁用/移除 WebSQL，测试严格断言返回 `WEBSQL_UNSUPPORTED_ON_PROVIDER` 并在设备报告 `webSqlSkipReason` 中明确记录，不虚报 WebSQL 隔离通过（若返回其它错误字符串则测试失败）。
- **Service Worker**：在支持 `SERVICE_WORKER_BASIC_USAGE` 与 `SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST` 的 WebView 上实测（API 35 WebView 124 实测 `swBasicSupported=true, swInterceptSupported=true`）：普通 N、私密 A、私密 B 各自注册 `sw.js` 得到 `count=1` 独立注册（`serviceWorkerStorageVerified=true`）；不支持能力的 provider 走显式能力分支记录。

**测试命令与结果**：`PrivateIsolationTest`、`PrivateLifecycleTest`、`StorageAndNetworkBoundaryTest#t03_extended_storage_channels_websql_serviceworker_concurrent_isolation` 在 API 35 / 36 全通过（支持 `MULTI_PROFILE`），在 API 29 验证明确拒绝无痕且普通数据完好（详见《M0_REGRESSION_REPORT.md》）。

---

## 4. P1-C：Rust / Kotlin 状态一致性与迟到回调

### 修改前行为
- 无 Rust 核心追踪的回调关联器：WebView 晚到的旧 `onPageStarted` / `onPageCommitVisible` / `onPageFinished` / `onReceivedTitle` 会直接用当前 `binding` 发给 Rust，污染新导航地址栏或标题；Rust 对同轮第二个 `PageStarted` 只粗略判 ambiguous。
- 非手势页内跳转（JS `location.href` / `<a>.click()`）在 `shouldOverrideUrlLoading` 里被传成 `"bookmark"`，在 Rust 里被标成 `user_initiated=true`，可能导致非用户意愿的重定向目标被纳入自动恢复。
- `tryRestoreState` 在已有安全 `restore_url` 的同 URL 场景可能覆盖清空它；标签关闭后迟到的 `title_changed` / 异步写入缺乏严格核对。

### 修改后行为（提交 `3448b8b`、`9ac115b`、`d1db9bc`）
- **Rust/Kotlin 状态边界明确划分**：
  - **Rust（`browser-core` + `browser-storage`）是唯一持久化权威状态源**：负责标签/会话快照的持久存储、`epoch`（`clearData` 等全局失效递增）、`revision`（标签单调修订号，旧 revision 与关闭标签写入一律拒绝）、`nav_seq`（导航轮次序号）与 `ViewBinding`（`viewId` 绑定核对）、`known_urls` 当前轮导航 URL 链归属、是否 `user_initiated`、SQLite 事务与书签/历史去重写入。
  - **Kotlin（`BrowserHost` / `NavigationCallbackTracker`）只负责 Android WebView 宿主生命周期与回调配对**：管理原生 `WebView` 实例、Profile 绑定（`setProfile` 必须先于一切加载）、视图预算（同时存活 WebView 上限 ≤3）、把 Android 回调配对到正确的 `nav_seq`（配对不上直接丢弃 `dispatch=false`，绝不塞给当前轮），并把每次变更通过 `applyPageEvent` 的返回 `StateDelta`（`activeNavSeq` / `confirmedUrl`）同步回视图句柄。不存在 Kotlin 与 Rust 双重持久化标签状态的竞争。
- **URL 链归属与 `restore_url` 收紧（`state.rs`）**：每个 `NavRound` 记录 `initial_url` 与 `known_urls`（含重定向目标与同文档 `#fragment` 链）。`PageCommitVisible` 若 URL 不在本轮 `known_urls` 中直接拒绝覆盖 `confirmed_url`；重定向最终页记历史但 `saw_redirect=true` 保持 `restore_url=None`（不自动恢复重定向跳转）；`PageFinished` 仅在本轮未失败、已 commit 且 URL 匹配时才记一次访问历史。`InputSource` 新增 `InPage`，与 `Restore` 一样 `user_initiated=false`，隐式 `beginNavigation` 也 `user_initiated=false`。`tryRestoreState` 对同一个安全已确认 URL 保留已有 `restore_url`。关闭标签或旧 epoch/revision/`viewId` 的写入返回类型化错误或 `false`（`t05_...` 与 `round2_bundle_restore_...` 测试覆盖）。
- **Kotlin 回调跟踪（`NavigationSecurity.kt` + `d1db9bc`）**：`NavigationCallbackTracker` 维护 `activeSeq`、`activeUrls`、`previousRoundUrls`、`pendingProgrammaticUrl`。旧轮 URL 的迟到 `onPageStarted` 返回 `dispatch=false`，`resolveForUrlEvent` 对旧轮 URL 返回 `null`；同轮内未经 `shouldOverrideUrlLoading` 预告的第二个不同 `onPageStarted`（WebView 74 服务端 302 常见表现）作为当前轮的 `isRedirect=true` 重定向 hop 并入 `activeUrls`。`lastTopUrl` 严格记录已提交 URL，防止未提交/被拦截的新地址污染安全状态与文件选择器 `topOrigin`。

**测试命令与结果**：Rust `cargo test --locked --workspace` 全绿（含新增 2 个 Round2 核心测试）、`cargo clippy --locked --workspace --all-targets -- -D warnings` 零告警；A13 与桥一致性测试全 PASS。

---

## 5. P1-D：SQLite 迁移与故障恢复（A12）

### 修改前行为
- `PRAGMA synchronous` 未显式设为 `FULL`（默认 `NORMAL` 在断电/掉电极端场景下可能丢最后提交帧）；`busy_timeout` 只有 2 秒。
- 迁移前备份直接写到目标 `.bak` 路径，没有写临时文件验证后再原子改名——备份中途进程被杀会留下半截 `.bak` 并破坏上一份好备份；备份后未校验备份的 `user_version` 与源库一致。

### 修改后行为（提交 `3448b8b`）
- `PRAGMA foreign_keys = ON; PRAGMA journal_mode = WAL; PRAGMA synchronous = FULL;` 且 `busy_timeout` 提至 5000ms（`synchronous=FULL` 保证已提交事务在进程 `SIGKILL` 后重启可恢复；同时清楚区分“进程 SIGKILL”与“整机物理掉电”，见《M0_REMAINING_RISKS.md》）。
- 迁移前先在源库执行 `PRAGMA quick_check`，非 `"ok"` 立即返回 `MigrationFailed("pre_migration_integrity_check_failed")` 拒绝迁移（绝不带病迁移或悄悄重建空库覆盖用户数据）；`user_version > CURRENT_SCHEMA_VERSION`（未来版本）同样拒绝。
- **备份一致性**：SQLite Online Backup 写入兄弟临时文件 `.bak.tmp` → 关闭后重新打开 `.bak.tmp` 校验 `user_version == version` → 校验通过才 `std::fs::rename` 原子替换正式 `.bak`。因此**备份中途进程被杀**只会留下可丢弃的 `.tmp` 文件，正式主库零改动、上一份 `.bak` 完好。
- **迁移事务原子性**：DDL 变更与 `user_version = 2` 更新放在同一 SQLite 事务内，提交前调用 `mid_migration_tx` hook 后才 commit。进程在事务中途或提交前被杀 → 事务未提交，WAL 回滚，数据库保持完整的 v1 状态（`user_version=1`，无部分 v2 表/列），下次冷启动重新执行干净迁移；进程在提交后、后续收尾前被杀 → 事务已完整落盘，重启打开看到完整 v2（`integrity_check == "ok"`、`user_version=2`、60 条预置书签数据完整），重开幂等。绝不出现“半截迁移”不可恢复状态。
- **数据库损坏与磁盘满**：文件头损坏时 `Storage::open` 显式返回 `Err` 且原文件字节完全不被修改；应用层 `M0Application` 将损坏文件重命名移入隔离目录并明确记录，而不是在原路径悄悄建空库伪装正常。`SQLITE_FULL`（`max_page_count` 触发）返回类型化 `BridgeException.StorageFull`，部分写入被事务回滚。
- **测试故障注入隔离**：`Storage::open_with_hook` 是 `browser-storage` 内部 crate 函数，不经 UniFFI 导出给 Android 层；生产 `Storage::open` 传 `None` 时走正常 `Backup::run_to_completion` 分支，行为无 hook 开销。

**测试命令**：`cargo test --locked --workspace --offline`（本地）与 CI `cargo test --locked --workspace --verbose`。`rust/storage/tests/crash_recovery.rs` 通过 `Command::new(current_exe)` 拉起真实子进程在指定 hook 点调用 `libc::raise(SIGKILL)`（Windows 下 `TerminateProcess`）硬杀。
**测试结果**：本地（Windows x86_64）10/10 全部 PASS（0.75s），CI Ubuntu `rust-tests` job PASS。覆盖 6 个真实子进程 OS 硬杀点：迁移事务开始前（`pre_backup_done`，备份已完成后硬杀）、迁移事务中（`mid_migration_tx`）、提交前（`before_migration_commit`）、提交后（`post_migration_commit`）、在线备份过程中（`mid_backup`）、WAL 未提交写进行中（`walf_before_commit`）；外加损坏文件头拒绝清空/改写、清理范围 `ClearScope` 保护（`SQLITE_FULL` 专项测试在 `storage/acceptance.rs` 的 `t08_...` 与 Android `StorageAndRulesTest`）。对应提交：`3448b8b`。

---

## 6. P1-E：网络安全边界（A14）与下载拦截

### 修改前行为与本轮修复（`9ac115b`、`d1db9bc`、`4750779`）
- 非 http(s) 协议与外部 Intent：统一在所有 frame（含主框架与子框架）的 `shouldOverrideUrlLoading` 第一行拒绝非 `http`/`https` scheme（`intent:`、`tel:`、`mailto:`、`file:`、`content:`、`market:`、`javascript:` 全部返回 `true` 拦截）；外部传入 `ACTION_VIEW` 经 `NavigationSecurityPolicy.isAllowedExternalViewUri` 严格白名单（只允许无凭据 `@`、无控制/空白字符、host 非空的 `http(s)`），处理后立即把 Activity Intent 替换为无 `data` 的 `ACTION_MAIN` 并处理 `onNewIntent`，避免旋转重建重复打开外部链接。
- SSL 证书错误：绝不调用 `handler.proceed()`；`onReceivedSslError` 强制 `handler.cancel()`，记录 `sslErrorPending=true`，后续 Chromium 回调 `onReceivedError(ERROR_FAILED_SSL_HANDSHAKE)` 也不会把提示覆盖为通用“页面加载失败”，状态栏始终显示证书错误且绝不显示 `HTTPS 加密连接`。JS 设置 `javascript:` 进入历史或被伪装成安全连接的情况在 URL 链与安全徽章层双重拒绝。
- HTTP / HTTPS 跳转安全状态：每次 `onPageStarted` / `onPageCommitVisible` / `onPageFinished` 均按当前回调真实 URL 调用 `NavigationSecurityPolicy.statusForNavigation(url, navStartTopUrl)` 重新计算提示；顶部常驻徽章对 HTTP 显示红色 `HTTP 明文（不安全）`、HTTPS 显示 `HTTPS`；`onReceivedTitle` 拒绝覆盖安全提示；HTTPS→HTTP 降级显示 `⚠ 安全降级警告：已从 HTTPS 跳转到 HTTP 明文连接（不安全）`（`d1db9bc` 修复 `lastTopUrl` 提前覆盖）。
- 下载：显式 `setDownloadListener` 拦截自动下载，不写公共 Downloads、不启动外部 Intent，状态栏告知用户已阻止（`d1db9bc`）。
- 测试方法与平台适配：严格不用框架禁止的 `WebResourceResponse` 3xx（避免 `IllegalArgumentException` 崩溃），改用真实回环 TCP 302 响应和真实用户触摸点击链接覆盖所有安全断言（技术细节见《M0_ROUND2_AUDIT_REPORT.md》§R2-PLATFORM-01）。

**测试命令与结果**：`StorageAndNetworkBoundaryTest`（2 个测试，含真实 HTTP 回环服务、legacy PKCS12 自签 HTTPS 服务、触摸点击、ActivityMonitor）与 `M0Round2SecurityTest` A14 单元用例在 API 29 / 35 实测全 PASS（API 36 CI 结果见《M0_REGRESSION_REPORT.md》）。对应提交：`9ac115b`、`d1db9bc`、`4750779`。

---

## 7. ARM64 与 16 KB 页兼容性检查（A10 / A11）

### 修改后检查矩阵
| 检查维度 | 手段 | 结果 |
|---|---|---|
| `arm64-v8a` 与 `x86_64` 交叉编译 | CI `cargo ndk` / `cargoBuild` 构建 `aarch64-linux-android` 与 `x86_64-linux-android`，Gradle `assembleRelease` + `assembleDebug` | PASS（CI `build-release`） |
| ELF `PT_LOAD` 对齐与同余 | `scripts/check_alignment.py` 检查所有 64 位 `.so` `p_align >= 16384` 且 `(p_vaddr - p_offset) % 16384 == 0` | PASS（Release、Debug 均检查） |
| APK ZIP 16KB 对齐 | `check_alignment.py`（ZIP STORED 且偏移 `% 16384 == 0`）+ CI `zipalign -c -P 16 -v 4`（无 `\|\| true`） | PASS |
| ABI `e_machine` 与双 ABI 存在 | `e_machine == 183` 对应 `arm64-v8a`、`62` 对应 `x86_64`，强制两 ABI 同时存在 | PASS |
| 动态依赖闭包 `DT_NEEDED` | `check_alignment.py` 解析 ELF 动态段，只允许 APK 内自带库与明确 Android NDK 系统白名单库 | PASS |
| 混淆环境（R8 / 非 debuggable） | `BridgeReleaseTest` 在 `android-app-release.apk`（`isMinifiedReleaseExpected=true, appDebuggable=false`）上验证 UniFFI/JNA/SQLite/16KB | PASS |
| 运行时页大小（x86_64 真 16KB） | API 36 `google_apis_ps16k` 模拟器（内核页 16384）运行套件，`getconf PAGE_SIZE == 16384` 且 `dumpsys package dev.m0browser` 含 `pageSizeCompat=0`（拒绝 16KB 兼容模拟模式冒充） | PASS（本地与云端 CI 证据见回归报告） |
| ARM64 模拟器运行 / ARM64 真机运行 | `scripts/verify_arm64_device.sh` 提供一键真机验收；本机与 GitHub CI 均无 ARM64 Android 运行环境（`ubuntu-24.04-arm` 实测无 `/dev/kvm`，Google 无 `linux-aarch64` 模拟器） | **BLOCKED**（附可执行人工步骤） |
| ARM64 16KB 硬件运行 | 需 `CONFIG_ARM64_16K_PAGES=y` 的 ARM64 硬件实测 `getconf PAGE_SIZE == 16384` | **BLOCKED**（不以 x86_64 结果冒充） |

对应提交：`52c2c83`、`f7654e4`、`1d70ecc`。

---

## 8. 自动化测试扩展与工程纪律核对

- 新增测试均包含可失败的真实断言（断言文件内容精确匹配、状态机枚举精确相等、进程 PID/`/proc` 状态真实核对、网络响应正文与状态栏文案精确核对），无任何 `assertTrue(true)`、恒等式断言或删除失败测试的行为。
- 基线中唯一替换断言的地方：`PrivateLifecycleTest` 基线 T04 中原先断言“冷启动应删除未入账 `Profile N` 目录并删除 `pref_store`”。该旧预期直接违反本轮最高优先级安全要求（误删非无痕 Profile 与清零 `profile.counter`），替换为**更严格**的“未确认归属绝不删除 + `pref_store` 绝不删除 + Default 与非私有 Profile 完整保留”断言。
- 纪律核查：未使用 `git push --force`；每次推送/合并前检查 `git ls-remote origin refs/heads/main`；未覆盖用户未提交修改；CI 中对 test APK 对齐检查的 `|| true` 已移除（改用显式 `--allow-no-native` 断言无原生库）；测试类与方法的超时/重试只针对模拟器启动与包管理器安装等环境抖动，不断言放水。
- 未完成事项：ARM64 真机运行验收、ARM64 16KB 硬件运行验收（均为 `BLOCKED`）；M1/M2/M3 非本轮范围功能缺口（完整下载管理、权限授予确认弹窗、正式签名等）详见《M0_REMAINING_RISKS.md》。
