# M0 第二轮完整源码审计报告（`M0_ROUND2_AUDIT_REPORT.md`）

> - **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（`main` 分支 HEAD）
> - **基线 CI 状态**：GitHub Actions Run `51573323248`（针对 `1b94b898` 的全部 job：`rust-tests`、`build-release`、API 29/35/36 模拟器矩阵、`publish-preview-apk`）均为 `success`。
> - **工程纪律核对**：
>   - 开工前检查 `git rev-parse HEAD` = `1b94b898cf25443fff9f63f7727224df1ab5a82e`，`git ls-remote origin refs/heads/main` = `1b94b898…`，基线与远程 `main` 完全一致。
>   - 新建独立分支 `fix/m0-security-round2` 开展全部工作，未在用户工作区做强制回退，未覆盖任何未提交修改，全程未使用 `git push --force`。
>   - 每次推送及合并前重新执行 `git ls-remote origin refs/heads/main` 检查 `main` 是否出现新提交。
>   - 原方案文件 `C:\Users\Administrator\Downloads\Rust-Android-浏览器方案.md` 全程未修改。
> - **审计方式**：阶段 A 源码全量审计 → 核对 Chromium `124.0.6367.219` / `133.0.6943.137` 官方源码与 `androidx.webkit:1.16.0` 反汇编 → 建立风险清单（阶段 B）→ 修复与针对性测试（阶段 C/D/E）→ 测试与 CI（阶段 F/G/H）→ 独立全量 diff 复核与反向断言审查（阶段 I）。
> - **注意**：本文是审计与复核合并记录；对应修复与验证结果详见《M0_SECURITY_FIX_REPORT.md》与《M0_REGRESSION_REPORT.md》。文中提交 SHA 占位处在定稿后全部替换为真实完整 SHA。

---

## 1. 审计范围与状态边界声明

本次审计覆盖以下子系统：
1. `PrivateProfileJanitor`、`ProfileController`、`M0Application` 中的 Profile 生命周期、磁盘清理与恢复路径。
2. `BrowserHost`、`MainActivity`、`BrowserViewModel` 中的 WebView 创建/绑定/销毁、Activity 重建、占位桥与真实桥切换、进程死亡恢复。
3. T03/T04 存储通道（Cookie、localStorage、IndexedDB、Cache API、WebSQL、Service Worker）与测试有效性。
4. 进程死亡测试机制（区分宿主进程自杀/外部杀死、WebView 渲染进程死亡）。
5. ARM64 与 16 KB 页兼容性（交叉编译、ELF `PT_LOAD`/`e_machine`、APK ZIP 对齐、`DT_NEEDED`、R8 混淆、Release/Debug、运行时页大小与兼容模式）。
6. Rust/Kotlin 状态一致性（UniFFI 错误传播、`nav_seq`/`epoch`/`revision`、`binding.viewId`、页面回调、迟到写入、双重状态所有权）。
7. SQLite 故障恢复（WAL、`synchronous`、迁移备份、事务原子性、损坏与空间不足恢复）。
8. 网络与协议安全（HTTP 明文提示、HTTPS↔HTTP 重定向、SSL 证书错误、外部 Intent、非 http(s) 协议、JS 发起导航、下载行为）。

---

## 2. P0 级风险清单（最高优先级：数据破坏、误删普通 Profile、跨会话隐私泄露）

### R2-P0-01：`PrivateProfileJanitor` 删除 `pref_store`，主动清零 Chromium Profile 计数器并摧毁归属表
- **位置（基线）**：`PrivateProfileJanitor.kt` 冷启动磁盘清理分支。
- **基线行为**：清理器删除 `<app_webview>/pref_store` 以及扫描到的非 `Default` Profile 目录。
- **危害（经 Chromium 源码证实）**：
  - `pref_store` 是 Chromium 存储 `profile.list`（名字 → `Profile N` 目录映射）与 `profile.counter`（单调递增计数器）的唯一持久化文件。
  - 删除 `pref_store` 会把 `profile.counter` 重置为默认值 0、清空 `profile.list`，下一次启动后 `AssignNewProfileNumber` 从 `0 + 1 = 1` 重新分配 `Profile 1`、`Profile 2`……直接撞上磁盘上未删干净或因权限未删掉的旧目录（或已恢复的非无痕命名 Profile 目录），导致跨会话数据串用与编号复用。
  - 同时任何非无痕的命名 Profile（如用户在其它场景通过 `ProfileStore.getOrCreateProfile("work")` 创建的目录）也会被当成“非 Default 废弃目录”删除。
- **违反的原则**：不允许通过编号判断归属；不允许把非 Default 自动认定为废弃目录；清理必须有明确所有权依据。
- **修复方向**：永不删除或改写 `pref_store`；建立独立所有权账本，只删账本明确确认映射且门禁全部通过的精确目录。

### R2-P0-02：`PrivateProfileJanitor` 在 `pref_store` 缺失/损坏或存在未入账 Profile 时仍扫描删除目录，误伤非无痕 Profile
- **基线行为**：通过 `Profile N` 目录是否存在、是否在 `pref_store` 列表内等启发式规则推断“废弃 Profile”，在无法确认目录归属时继续执行删除；并发执行或另一组件正在使用该 Profile 时也无跨进程排他锁保护。
- **危害**：`pref_store` 由 `ImportantFileWriter` 异步写盘，刚创建的 Profile 可能尚未写入磁盘 `profile.list`；清理器按“不在 `pref_store` 列表即废弃”清理会误删活跃会话。非主进程（`:privileged_process0` 等）或后台回调触发时也可能误清理。
- **违反的原则**：无法确认归属时禁止删除；`pref_store` 解析失败禁止清理；Default 与非私有 Profile 必须受保护；并发访问安全。
- **修复方向**：严格解析器 + 无账本 0 删除 + 主进程名严格相等 + 跨进程排他锁 + 账本健康门禁 + 版本验证门禁 + 全量受保护路径集合 + 符号链接不跟随删除。

### R2-P0-03：缺少独立、一致性强保护的 Profile 所有权记录，清理状态机不完备
- **基线行为**：`ProfileController` 依赖 SharedPreferences 字符串集合（`pending_profile_names` / `active_private_profile_names`）和 `filesDir/pending_profile_cleanup.txt` / `active_private_profiles.txt` 多套分散文件记录待清理名称。
- **危害**：
  - 多套记录无统一事务与校验和，部分写入成功/失败会造成记录互相矛盾；
  - 记录内容只有 Profile 名，没有 `sessionUuid`、创建时间、`profileType`、目录映射、进程实例、生命周期状态、最后清理结果；
  - 没有 `OWNERSHIP_UNKNOWN` 状态，归属矛盾时无法进入安全隔离状态；
  - `pendingNames` 对外暴露为可直接 `.clear()` 的可变集合（基线测试中确有 `M0TestSupport.app().profileController.pendingNames.clear()` 直接清空内存/持久状态的用法），可被外部代码绕过状态机清空待清理记录。
- **修复方向**：新增 `ProfileOwnershipStore`（SHA-256 校验和、临时文件 `fd.sync()`、回读验证、原子 `Os.rename`、目录 `fsync`、`.bak` 已知良好备份、跨进程文件锁）；7 态 `OwnershipCleanupState`；`OWNERSHIP_UNKNOWN` 粘性不可清除；`usedProfileNames` 永久只增不减；`pendingNames` 改为只读派生快照。

### R2-P0-04：`ProfileController.cleanupOrphanedProfilesOnStartup` 把枚举到的非账本 `private_<uuid>` 自动加入删除队列
- **基线行为**：启动时用 `ProfileStore.getAllProfileNames()` 枚举名字，匹配 `private_` 前缀后即视为孤儿 Profile 加入删除队列。
- **危害**：无法区分该 Profile 是否是当前应用其它组件、测试或前一个尚未退出的进程正在使用的 Profile；`getAllProfileNames()` 返回的是 Chromium 内存注册表，不等同于“已废弃”。
- **修复方向**：只清理所有权账本中存在且处于可清理终态前状态（`PENDING_DELETE`/`PENDING_COLD_START`/`DELETE_FAILED`）、非本进程加载的记录；账本外枚举到的 `private_<uuid>` 只记入 `ownershipUnknownNames` 诊断，绝不删除。

### R2-P0-05：`deleteProfile` 返回值与真实删除结果未严格闭环校验
- **基线行为**：部分路径对 `deleteProfile` 返回 `false` 或异常后的状态未区分“已不存在”与“仍在列表/查询失败”；`deleteProfile` 未先持久化 `CLOSING`/`PENDING_DELETE` 状态就调用外部 API。
- **危害**：在 `deleteProfile` 调用中途进程被杀，重启后丢失“已尝试删除”的状态；返回矛盾结果时被误当成成功，导致新会话前清理被跳过。
- **修复方向**：严格顺序：落盘 `CLOSING` → 销毁视图 → 落盘 `PENDING_DELETE` → 调 `deleteProfile` → `getAllProfileNames()` 复核：
  - `true` 且复核不含该名 → `DELETE_CONFIRMED`；
  - `false` 只有复核确认不含该名才视为已不存在（`AlreadyAbsent`）；
  - `false` 但仍在列表、或复核查询失败（返回 false 时）→ `DELETE_FAILED` 保留恢复记录。
  - 账本 `update` 落盘失败时不调用 `deleteProfile`。

---

## 3. P1 级风险清单（生命周期一致性、存储隔离、崩溃恢复、网络安全、验证有效性）

### R2-P1-01：Activity 重建与异步桥替换竞态（旧 Activity 覆盖新 Host、空集合误关私有会话）
- **位置**：`MainActivity.kt` `createOrReuseHost` / `switchHost` / `onDestroy`。
- **问题**：
  1. `getBrowserBridge(onReady)` 回调里的守卫是 `if (isFinishing || isDestroyed) return`。旧 Activity 执行 `onDestroy()` 期间，`isDestroyed` 仍为 `false`，若异步桥回调恰在此窗口到达，旧 Activity 会执行 `switchHost` 替换 `host`，随后 `onDestroy` 继续执行 `host.releaseAll()`，可能释放刚切换的 Host 资源，或让旧 Activity 晚到的 `unbindView` 干扰新 Host 绑定（`unbindView` 有 `viewId` 校验兜底，但 `host` 引用被覆盖属于确定的状态混乱）。
  2. `onDestroy` 在占位桥（内存假桥）上读取 `host.currentSnapshot()`（占位桥只有占位标签甚至为空）传给 `pc.reconcileWithOpenTabs(...)`，会把真实桥中仍存活的私有标签会话误判为“已无打开标签”而关闭（转为 `PENDING_COLD_START`），导致旋转后私有标签换 Profile、旧数据“丢失”（或更严重地误关并发会话）。
  3. `ProfileController` 旧 `onTabClosed` 逻辑把 `session.openTabIds` 里剩余兄弟标签的 ID 也放进 `idsToDestroy` 并触发视图销毁钩子，可能提前销毁同组其它标签仍在使用的视图；`rollbackTabRegistration` 在非空标签上调用也会走关闭流程。
- **修复方向**：`destroyedForHost` 首行标记拦截所有晚到回调与 `switchHost`；`closeAllPrivateTabs` 与 `reconcileWithOpenTabs` 只在真实桥上进行，真实桥未就绪则跳过对账；`onTabClosed` 只从待销毁集合移除已关闭标签，不销毁同组其它标签。

### R2-P1-02：SIGKILL 后 `pref_store` 异步落盘滞后导致 `Profile N` 目录复用污染新无痕会话
- **问题**：`PrepareNewContext` 同步创建 `Profile N` 目录，而 `pref_store` 异步落盘。进程在目录创建后、`pref_store` 写盘前被 `kill -9`，下次启动 `profile.counter` 回退，新 Profile 被分配到仍存有旧 Cookie/IndexedDB 的 `Profile N` 目录；即使新 Profile 的名字是全新 UUID，物理目录 `Profile N` 里的数据仍在磁盘上并被 Chromium 直接打开使用。
- **修复方向**：`BrowserHost` 在 `setProfile` 前后对 `app_webview/Profile *` 做目录集合差分：首次绑定必须恰好新增 1 个目录才确认映射，差分为 0（说明复用了已存在目录）时在 `loadUrl` 前立即销毁 WebView 拒绝加载。同进程再次绑定（Activity 重建）则验证原映射仍存在后复用，不误判。
- **深度复核后修正（提交见修复报告）**：最初设计的“差分为空时换新 UUID 重试（上限 64 次）”在后续真机 SIGKILL 测试中被证明有严重副作用——撞号时 Chromium 内存注册表已登记被拒绝的名字和旧路径，重试会把大量废弃名字灌入 `ProfileStore` 并把旧目录映射给其他名字。现已改为：**分配前先做后置注册表对账物理回收孤儿目录，分配前仍清不掉就直接拒绝开启新无痕**，`BrowserHost` 兜底重试上限收敛为 3 次且重试只针对非目录复用歧义（详见补遗 R2-P1-13）。

### R2-P1-03：T03 存储隔离测试遗漏 WebSQL 与 Service Worker，并发多无痕会话未在真实存储层验证
- **基线**：T03 只测试了 Cookie、localStorage、IndexedDB、Cache API 四通道，且只测“普通 vs 默认组无痕 A vs 新无痕 B”，未验证多个并发独立无痕会话组、Activity 重建后的跨通道隔离，以及 WebSQL / Service Worker。
- **修复方向**：新增 `StorageAndNetworkBoundaryTest.t03_extended_storage_channels_websql_serviceworker_concurrent_isolation`：3 个会话（Normal、并发组 A（含两个标签 A1/A2）、并发组 B）交叉读取验证互不可见；WebSQL 显式能力探测（支持则真写入重开读并跨会话验证隔离，不支持严格断言 `WEBSQL_UNSUPPORTED_ON_PROVIDER` 并记录报告）；Service Worker 在 `SERVICE_WORKER_BASIC_USAGE` 支持时通过本地脚本拦截真实注册，断言跨 Profile 注册独立、注销 A 不影响 B。

### R2-P1-04：进程死亡测试与渲染进程测试混淆“真实杀死”与“调用测试钩子”
- **基线**：
  - T04 Phase 1 在测试进程内部调用 `android.os.Process.killProcess(myPid())` 自杀，并非外部独立主体终止应用；
  - T02 渲染进程退出测试只调用测试辅助方法 `handleRendererGoneForTest`（直接调 `handleRendererGone`），从未真正终止 WebView 沙箱渲染进程，也没有从外部验证宿主 PID 不变。
- **修复方向**：
  - 新增 `Round2RealDeathRunner` + `scripts/run_external_death_tests.sh`：测试进程只负责准备与落盘证据并阻塞等待，由外部 root shell 发送 `kill -9`（真正终止 OS 进程）；Phase 2 在全新 PID 进程验证恢复、普通数据保留、私有数据清理、账本状态迁移。
  - A09 由外部 shell 从 logcat 精确匹配 `dev.m0browser` 的 `sandboxed_process` PID 后 `kill -9`，外部验证 `/proc/<rendererPid>` 消失与宿主 `hostPid` 存活，再由**宿主进程自身**在原进程内断言自身 PID 未变、被杀渲染 PID 不存在、普通 Cookie 标记完好，最后才 `finish(0)`。若环境不允许外部 `kill -9`（如未 root 且 shell 无权限），测试明确失败报告原因，绝不回退成假通过。

### R2-P1-05：SQLite 迁移原子性、备份验证与进程崩溃恢复缺乏证明；数据库损坏后 UI 静默停留在内存占位桥
- **基线**：
  - 迁移前备份直接写 `.pre-migration.bak`（若备份中途进程被杀，目标备份文件可能不完整）；迁移 DDL 未全部包裹在单事务 `BEGIN IMMEDIATE … COMMIT` 的显式逐语句受控边界与故障注入点内；连接未开启 `synchronous = FULL`。
  - `M0Application` 在 `BrowserBridge(dbPath)` 打开失败时把异常吞掉或返回内存 `createInMemory()` 占位桥，导致用户在界面上操作半天却发现数据没有写进持久化 SQLite，且没有任何明确错误提示。
- **修复方向**：
  - `Storage` 设置 `PRAGMA journal_mode=WAL`、`synchronous=FULL`、`busy_timeout=5000`；打开时若遗留持久化 `max_page_count < 1_000_000` 则重置（避免测试遗留磁盘满上限污染后续运行）。
  - 迁移前 `PRAGMA quick_check` 校验完整性；备份先写入 `.pre-migration.bak.tmp`（支持 `backup.step(8)` 分块，便于真实模拟“备份中途崩溃”），校验备份库 `user_version` 正确后原子 `rename` 为 `.pre-migration.bak`。
  - 迁移在单个 `Immediate` 事务中逐条执行 DDL 并更新 `user_version`，支持 7 个阶段注入点；新增 `crash_recovery.rs` 用子进程在 6 个阶段真实 `SIGKILL`/`TerminateProcess` 硬杀验证回滚/恢复完整性。
  - `M0Application` 打开失败时将 `browser.db`（及 `-wal`/`-shm`/`-journal`）**重命名移动**到时间戳隔离目录 `filesDir/quarantined_dbs_<ts>/`（保留原文件绝不删除），重试打开一次；仍失败则通过 `onError` 在主线程回调并弹 Toast 明确提示，UI 不静默卡在假桥上。

### R2-P1-06：Rust/Kotlin 导航回调一致性与自动恢复边界缺陷
- **基线问题**：
  1. 回调 `applyPageEvent` 主要依赖当前 `inst.binding`，旧轮次的迟到 `onPageCommitVisible` / `onPageFinished` / `onReceivedTitle` 可能覆盖新导航的 `confirmedUrl`、`title` 或错误地记历史；`state.rs` 的 `PageCommitVisible` 不检查 URL 是否属于本轮导航链（initial URL 或 redirect URL）。
  2. `restore_url` 计算：`PageCommitVisible` 阶段不更新 `restore_url`，若新导航开始但尚未 finished，或 `commit_visible` 后 URL 带 query/fragment，`restore_url` 仍残留上一页的安全地址；非用户手势 JS 跳转被 Kotlin 标为 `"bookmark"` 导致 `user_initiated=true`。
  3. Activity 重建 `tryRestoreState` 走 `page_commit_visible`（非 `user_initiated`），若处理不当会清空原本合法的 `restore_url`。
- **修复方向**：
  - Kotlin 新增 `NavigationCallbackTracker`（维护当前轮次 `activeSeq`、`activeUrls`、上一轮回合 `previousRoundUrls`、`pendingProgrammaticUrl`）：旧轮 URL 的迟到 `start` 不派发，`commit`/`finished` 通过 `resolveForUrlEvent` 过滤；无法归属的隐式加载先经 `beginNavigation(source="restore")` 开新轮次而不继承 `user_initiated`；同轮次两个不同非重定向 start 传 `isRedirect=false` 让 Rust 核心标 `ambiguous` 跳过历史。
  - `InputSource` 新增 `InPage`（tag `"in_page"`），Kotlin 对 `!request.hasGesture()` 的页内跳转传 `"in_page"`；Rust 对 `Restore` 与 `InPage` 均不标 `user_initiated`（不进入静默自动恢复）。
  - `state.rs` 引入 `NavRound.known_urls` 与 `saw_redirect`：`PageCommitVisible` 拒绝非 http/https 及不在本轮已知 URL 链（含同文档 `#fragment`）的 URL；更新 `confirmed_url` 时同步重算 `restore_url`（仅普通模式、`user_initiated && !saw_redirect && !ambiguous && is_safe_auto_restore_url`），URL 变化清空旧标题；`PageFinished` 只有 URL 属于本轮链且与 commit 一致才记历史，`restore_url` 要求 `!saw_redirect`（重定向最终页记历史但不自动恢复，符合方案 §4.2/§4.3）；`tryRestoreState` 对同一已确认安全 URL 保留原 `restore_url`。

### R2-P1-07：网络与外部协议安全边界不足
- **基线问题**：
  - `shouldOverrideUrlLoading` 对子框架（`!isForMainFrame`）直接 `return false` 未先拦截非 http(s) scheme（若 iframe 发起 `intent:`/`file:`/`content:` 存在被系统解析风险）；非手势 URL 统一传 `"bookmark"`；HTTP→HTTPS 与 HTTPS→HTTP 重定向后地址栏状态栏文案没有按最终 URL 同步刷新（HTTP→HTTPS 成功后仍可能保留 HTTP 明文警告，或 HTTPS→HTTP 降级后仍显示原 HTTPS 状态）；`onReceivedSslError` 调 `handler.cancel()` 后，Chromium 随后回调的 `onReceivedError`（错误码 `-11` `ERROR_FAILED_SSL_HANDSHAKE`）会用通用“页面加载失败（错误码 -11）”覆盖 SSL 错误提示。
  - 外部 `ACTION_VIEW` Intent 处理后未消费 `intent.data`，旋转重建时可能重复打开外部链接；`onNewIntent` 未同步清理 `data`。
- **修复方向**：`shouldOverrideUrlLoading` 第一行拦截所有非 http/https scheme（含所有 frame，返回 `true`）；状态栏文案每次按回调的真实 URL 经 `NavigationSecurityPolicy.statusForNavigation` 重算，顶部状态栏新增常驻安全徽章（HTTP 红色警告 `⚠ HTTP 明文（不安全）` / HTTPS `🔒 HTTPS`），`onReceivedTitle` 也拒绝覆盖安全提示；SSL 错误后记录 `sslErrorPending` 并持续输出 SSL 证书错误提示；`isAllowedExternalViewUri` 严格只允许无凭据、无空白/控制字符的 `http(s)://host`；`MainActivity` 在消费 `ACTION_VIEW` 后立即替换为无 data 的 `ACTION_MAIN` Intent，并处理 `onNewIntent`。下载行为：审计确认应用**未设置 `setDownloadListener`**，网页触发下载不会自动下载或自动启动外部安装 Intent（保持安全默认，同时如实记录“下载功能未实现”属于 M2 缺口）。

### R2-P1-08：16 KB / ARM64 验证中的测试掩盖与脚本不完整
- **基线问题**：
  - `.github/workflows/m0.yml` 对 `androidTest` APK 跑 `check_alignment.py` 后加了 `|| true`（掩盖测试失败）；只检查 Release APK 不检查 Debug 构建；`check_alignment.py` 未校验 ELF `e_machine` 与 `lib/<abi>/` 目录是否匹配，未解析 `DT_NEEDED` 验证动态依赖闭包，未校验 `(p_vaddr - p_offset) % 16384 == 0`，也未强制要求 `arm64-v8a` 与 `x86_64` 两个 ABI 同时存在。
  - `emulator-rerun.yml` 的 ps16k 矩阵还指向已知易崩的 API 35 `google_apis_ps16k`（主 CI 已改用 API 36）。
  - ARM64 运行验证在 CI 完全缺失，也无可复用的真机一键验收脚本。
- **修复方向**：
  - `check_alignment.py` 增加 `e_machine`↔ABI 匹配（183↔arm64-v8a，62↔x86_64）、64 位 ELF 检查、`PT_LOAD p_align >= 16384` 与同余检查、ZIP `STORED` 与 16KB 偏移检查、`DT_NEEDED` 解析与依赖闭包检查（只允许 APK 内自带库与明确列出的 Android NDK 系统库）、双 ABI 同时存在检查；新增 `--allow-no-native` 仅用于明确断言 test APK 不含原生库，**移除 `|| true`**。
  - `m0.yml` 增加 `:android-app:assembleDebug` 并对 Release 与 Debug 都做 `check_alignment.py` + `zipalign -c -P 16 -v 4` + `apksigner verify`（有预览密钥时强制比对证书 SHA-256）；`emulator-rerun.yml` ps16k 同步改为 API 36。
  - 提供 `scripts/verify_arm64_device.sh` 一键 ARM64/16KB 真机验收脚本（非 ARM64 或非 16KB 环境拒绝冒充通过）。
  - 通过临时探测分支实测 GitHub `ubuntu-24.04-arm`（Run `51583480253`）并查询 Google 官方仓库元数据，取得“ARM64 模拟器环境客观不存在（无 `/dev/kvm` 且无 `linux-aarch64` 模拟器二进制）”的证据，据此将 ARM64 运行与 ARM64 16KB 硬件运行如实评定为 `BLOCKED`，而不是伪造或用 x86_64 替代。

---

## 4. 独立复核（阶段 I）记录

- **复核方式**：由于运行环境多代理规则限制，本轮独立复核由未参与该次具体 diff 编写的审查视角重新执行：对 `1b94b898..HEAD` 做全量 diff 审查、反向断言审查、Chromium 源码交叉验证与测试失败路径推演。
- **独立复核中额外发现并修复的问题**（非首轮编写时一次到位，全部有记录）：
  1. **同进程二次绑定 `setProfile` 目录差分为空**：复核发现若首次绑定与二次绑定都用同一“必须新增 1 个目录”规则，Activity 旋转后同进程重绑原 Profile 会因差分为 0 被误判为脏目录复用而换 Profile。修复：账本已有确认映射且原目录仍在 `afterDirs` 时复用原映射（`ProfileController.confirmProfileBindingAndRecordMapping`）。
  2. **跨控制器账本共享时的 `loadedProcessInstanceId` 保护**：若测试/代码同时创建两个 `ProfileController` 共享同一账本，控制器 A 已加载的 Profile 可能被控制器 B 的 `cleanupOrphanedProfilesOnStartup` 当成待清理项重试删除。修复：`retryPendingCleanupInternal` 额外过滤 `loadedProcessInstanceId == ownershipStore.processInstanceId` 的记录。
  3. **非可清理记录映射未全部进保护集**：当 `pref_store` 尚未落盘某 `ACTIVE` 记录映射时，旧版清理器未把其账本映射加入 `protectedPaths`。修复：所有非可清理记录声明的路径一律加入 `protectedPaths`。
  4. **跨账本记录共享同一目录映射**：新增显式检查，任何两个不同账本记录声明同一目录都拒删。
  5. **`tryRestoreState` 清空安全 `restore_url`**：修复 Rust `state.rs` 保留同一已确认安全 URL 的 `restore_url` 并补 Rust 单测。
  6. **JS 非手势导航传 `"bookmark"` 导致 `user_initiated=true`**：改为 `"in_page"`（`InputSource::InPage`）并在 Rust 层与 `Restore` 一样设 `user_initiated=false`。
  7. **A07 测试使用新建 `ProfileController` 实例导致内存 `sessionIdByTab` 不含 Activity 标签**：修正测试使用 `M0TestSupport.app().ensureProfileController()`；并删除一句恒为 1 的无意义断言，换成真实的存活视图计数断言与 Profile 名一致性断言。
  8. **进程死亡测试键名不一致**：发现 `writeDurableMarkers` 写入键名与 Phase 2 `readMarkersJson` 读取键名不一致会导致测试假失败，已统一键名与 Cookie 持久化；API 29（无 `MULTI_PROFILE`）上也真正执行外部主进程 `kill -9` 与普通数据恢复验证，不跳过进程死亡测试。
  9. **生产代码测试钩子可见性**：`setTestResponseOverrideForInstrumentation` 收紧为 `internal`。
  10. **`OWNERSHIP_UNKNOWN` 落盘一致性**：清理器对映射不一致的记录调用 `ownership.update` 标记 `OWNERSHIP_UNKNOWN` 后再做最终快照检查（`snap.healthy` 校验），落盘失败时不按未知状态删除。

- **独立复核确认无以下反模式**：
  - 无 `git push --force`；
  - 测试与 CI 对齐检查无新增 `|| true` 掩盖（仅清理缓存、临时文件、logcat 抓取等环境清理辅助命令保留容错，且不影响测试通过判定）；
  - 无新增 `assertTrue(true)` / 恒等式断言；
  - 未降低 Rust 或 Android 测试断言强度（T04 中被替换的 3 处断言原先是断言“清理器删除未确认归属的 `Profile N` 和 `pref_store`”，本身违反本轮强制安全规范，替换为更严格的“未确认归属绝不删除 + 确认归属精确删除 + Default/非私有 Profile 完整保留”断言）；
  - Release 产物不含测试自签证书（自签 `.p12` 只放在 `src/androidTest/assets`）与测试服务器代码。

---

## 5. 第二轮回归与深度复核中新发现并修复的问题（补遗记录）

本节记录在首轮修复（`3448b8b`–`52c2c83`）之后，通过真实模拟器回归、外部 `kill -9` 测试和独立代码复核新发现的缺陷。这些发现均已修复并经过 API 29（WebView 74.0.3729.185）与 API 35（WebView 124.0.6367.219）实测。

### R2-P1-09：已确认注册表删除（`DELETE_CONFIRMED`）可能永久遗弃未核验的物理残留目录
- **发现来源**：深度审查 `ProfileController.retryPendingCleanupInternal` 与 `PrivateProfileJanitor` 的交互。
- **根因**：当进程在 `PENDING_COLD_START` / `DELETE_FAILED` 状态下重启，且 Chromium 内存注册表已经不含该名字（例如上次 `deleteProfile` 删除注册表成功但进程在确认磁盘前被杀，或 `pref_store` 未记录该名字），`ProfileController` 会把它转为 `DELETE_CONFIRMED`。原清理器只处理 `PENDING_DELETE`/`PENDING_COLD_START`/`DELETE_FAILED` 三种状态，于是该记录名下已写入账本的物理 `Profile N` 目录和缓存目录**永远不会再被清理器检查**，成为永久孤儿残留（其中可能仍包含 Cookie / IndexedDB / Local Storage）。
- **修复（提交 `76601a3`）**：
  - 新增统一的 `isDiskCleanableRecord(r)` 判定：私有记录、非 `OWNERSHIP_UNKNOWN`、非本进程实例加载，且满足 (`state ∈ {PENDING_DELETE, PENDING_COLD_START, DELETE_FAILED}`) 或 (`state == DELETE_CONFIRMED && !diskCleanupVerified`)。
  - `ProfileController` 确认注册表已不存在时，更新 `lastCleanupResult = "registry_verified_absent_disk_pending=${cur.relativeDirectoryMapping != null}"`，**保留 `DELETE_CONFIRMED` 且不提前抹掉 `relativeDirectoryMapping`**；**后续深度复核发现仅留给“下次冷启动的 `sweepOnColdStart`”在 `pref_store` 缺省 `counter` 时仍会漏清，已在补遗 R2-P1-13 中改为在 `ProfileStore` 初始化完成后立即执行后置注册表对账物理清理**。
  - 清理器在磁盘清理未完成或仍有残留时，若原状态为 `DELETE_CONFIRMED` 或 `PENDING_COLD_START`，持久化为 `PENDING_COLD_START` 并保留恢复记录。
  - 回归测试：`M0Round2SecurityTest#diskCleanupSurvivesRegistryConfirmedAndUnflushedPrefStoreRollback`（同时覆盖 Case 2：账本有精确 `mapping` 但 `pref_store` JSON 合法而 `list` 为空、`counter` 回滚为 0 的 SIGKILL 异步刷盘滞后场景，断言物理孤儿目录被删除且 `work_named` 的非私有 `Profile 9` 与 `Default` 完整无损）。

### R2-P1-10：`pref_store` 映射归属冲突在某些分支只被“静默保护”而未持久化为 `OWNERSHIP_UNKNOWN`；共享映射判定未排除其它 `OWNERSHIP_UNKNOWN` 记录
- **发现来源**：逐分支核对任务硬原则“归属矛盾必须进入 `OWNERSHIP_UNKNOWN`”与代码实际分支。
- **根因**：
  1. 原代码把 `mapping in protectedPaths` 放在循环前部直接 `continue`，若某记录因其它原因进保护集或因账本内存映射指向冲突而跳过，不会触发 `markOwnershipUnknown` 落盘。
  2. `pref_store` 中出现 `refs.size > 1`（同一路径多个名字引用）时，原代码没有显式把账本对应记录持久化标为 `OWNERSHIP_UNKNOWN`。
  3. 跨记录争用检查 `claimedByOtherRecord` 原先包含其它已是 `OWNERSHIP_UNKNOWN` 的记录，会导致一个已隔离的未知记录把后续所有正常关闭记录连带卡死。
  4. `ProfileController.retryPendingCleanupInternal` 和单条重试循环未统一过滤 `loadedProcessInstanceId == currentProcessInstanceId` 的记录，存在多个 `ProfileController` 实例共享同一账本时误删另一控制器在本进程内已加载 Profile 的风险。
- **修复（提交 `76601a3`）**：新增独立的歧义检测阶段（在磁盘删除前对所有账本私有记录运行），显式处理 (a) 额外冲突存储路径/非法 mapping/Default、(b) `pref_store` 把该目录映射到其它名字或存在多重引用（`refs.size > 1 || refs.any { it.name != name }`）、(c) 与另一非 `OWNERSHIP_UNKNOWN` 记录共享 `mapping`；统一用 `markOwnershipUnknown` 持久化 `CLOSED + OWNERSHIP_UNKNOWN + diskCleanupVerified=false`（若落盘失败记入 `errors` 并保护路径）。跨控制器 `loadedProcessInstanceId` 过滤同步补齐。

### R2-P1-11：安全提示与文件选择器 `topOrigin` 共用的 `lastTopUrl` 在导航未提交时被提前改写
- **发现来源**：A14 HTTPS→HTTP 降级测试只验证了 `contains("不安全")`，未验证是否显示“安全降级警告”；独立代码追踪 `lastTopUrl` 的全部读取点后发现问题。
- **根因**：`lastTopUrl` 同时被用于 ① 判断上一轮是否为 HTTPS 以输出“已从 HTTPS 跳转到 HTTP 明文连接”降级警告，和 ② `onShowFileChooser` / 文件选择器结果回调时计算 `topOrigin` 作为 `FileChooserRules` 的安全上下文。但 `submitAddressInput` 和 `shouldOverrideUrlLoading` 在 `webView.loadUrl()` 尚未提交（甚至尚未开始）时就把 `inst.lastTopUrl = target` 覆盖掉了。后果：
  - HTTPS→HTTP 跳转降级警告退化成普通“当前页面使用 HTTP 明文连接”提示（丢失了“从 HTTPS 降级”的安全事实）；
  - 更严重的是：若当前页面是可信 `https://trusted.example`，攻击者诱导导航到 `https://attacker.example`（该地址尚在加载中，或 SSL 证书无效被拦截根本没有显示！），用户在此刻点击页面元素打开文件选择器时，`topOrigin` 拿到的是 `attacker.example` 而非当前实际显示的文档 `trusted.example`，违背文件选择器来源绑定原则。
- **修复（提交 `d1db9bc`）**：`lastTopUrl` 恢复为**严格只记录已提交（committed）页面**的 URL（仅在 `onPageCommitVisible` 成功提交且 `activeNavSeq` 匹配、或 `onPageFinished` 成功且无错误时更新），所有 `beginNavigation` 前的提前赋值全部移除；新增 `navStartTopUrl` 在每次发起新导航时快照当时的 `lastTopUrl`，使 `onPageStarted`、`onPageCommitVisible`、`onPageFinished` 三个阶段输出一致的安全提示。A14 断言收紧为必须包含 `"降级"` 和 `"不安全"`。

### R2-P1-12：同轮次未经 `shouldOverrideUrlLoading` 预告的服务端 302 被误判为“并发歧义导航”；M0 未显式设置下载拦截监听器
- **发现来源**：Chromium 回调跟踪审查与 A14 下载链路测试。
- **根因**：
  1. `NavigationCallbackTracker.onPageStarted` 中，同一 `navSeq` 轮次里收到第二个不同 URL 的 `onPageStarted` 且未被 `shouldOverrideUrlLoading(request.isRedirect=true)` 预告时，原先返回 `isRedirect=false`，导致 Rust 核心将其标记为 `round.ambiguous = true`（历史不记录，且部分边界与重定向链混淆）。实际上在 WebView 74 等版本上，服务端 302 常常只产生目标 URL 的第二次 `onPageStarted` 而不回调 `shouldOverrideUrlLoading`，这是合法的重定向跳转而不是两个独立并发导航。
  2. 基线代码没有给 WebView 设置 `setDownloadListener`。虽然 Android WebView 在默认情况下触发下载时倾向于把请求交回系统，但不同 WebView 版本/厂商实现的默认 `DownloadListener` 行为不统一，M0 阶段应显式声明“禁止自动下载、禁止未经用户确认启动外部下载/安装应用”。
- **修复（提交 `d1db9bc`）**：
  - `NavigationCallbackTracker`：旧轮 URL（在 `previousRoundUrls` 中）依旧返回 `dispatch=false`（防迟到回调覆盖新导航，A13 验证）；同一轮内非旧轮 URL 的第二次不同 `onPageStarted` 返回 `isRedirect=true` 并加入 `activeUrls`，Rust 核心将其并入本轮 `known_urls`（A13 扩展断言验证 `b.test/fast -> c.test/final` 链与旧轮 `a.test/slow` 隔离）。
  - `BrowserHost.configureWebView` 显式设置 `setDownloadListener`，对 `http(s)` 下载发出状态栏提示“已阻止自动下载文件（M0 暂不启用下载功能）”，对非 `http(s)` 协议提示“已拦截非 HTTP/HTTPS 下载请求”，不写入公共存储、不发送任何外部 Intent（A14 使用本地返回 `Content-Disposition: attachment` 的真实 APK 下载响应验证拦截生效且 `ActivityMonitor` 外部启动增量为 0）。

### R2-ENV-TEST-01：外部 SIGKILL 测试在 CI 超时 90 秒的直接根因——测试与脚本读取了不同包名的外部目录
- **根因（已实测复现并修复）**：`Round2ProcessDeathTest.reportDir()` 使用 `InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)`，实际路径为 `/sdcard/Android/data/dev.m0browser/files/m0-reports`；而 `scripts/run_external_death_tests.sh` 与 `run_emulator_suite.sh` 收集报告时读取的是 `/sdcard/Android/data/dev.m0browser.test/files/m0-reports`（`.test` 测试 APK 包名）。因此测试进程 Phase 1 写好的 `round2_main_kill_phase1.json` 外部 shell 永远看不到，卡满 90 秒后自杀失败。A09 渲染进程存活验证还使用测试包 UID 去 chown 结果文件，目标应用进程（`dev.m0browser`）无权读取。
- **修复（提交 `1d70ecc`）**：所有脚本与 Runner 统一使用 `targetContext` 对应目录 `/sdcard/Android/data/dev.m0browser/files/m0-reports`；脚本用 `stat -c %u /data/data/dev.m0browser` 获取目标应用 UID 执行 `chown` 并 `restorecon`、`chmod 0666`；渲染进程 PID 结合宿主进程通过 `ActivityManager.runningAppProcesses` 上报的列表与 logcat `Start proc` 解析双通道，并逐个读取 `/proc/<pid>/cmdline` 确认包含 `sandboxed_process` 且非宿主 PID 后才允许外部 `kill -9`；增加 `trap cleanup_external EXIT` 防止异常退出残留测试进程；Windows Git Bash 增加 `MSYS2_ARG_CONV_EXCL="*"` 防止 MSYS 将 `/sdcard/...` 改写成 `C:/Program Files/Git/sdcard/...`。

### R2-PLATFORM-01：Chromium 74（API 29 WebView）平台固有限制：302 重定向目标绕过 `shouldInterceptRequest`
- **源码级铁证**（Chromium `74.0.3729.185` `android_webview/browser/aw_proxying_url_loader_factory.cc` 第 304–315 行）：
  ```cpp
  bool InterceptedRequest::ShouldNotInterceptRequest() {
    if (request_was_redirected_)
      return true;
    ...
  }
  ```
  `InterceptedRequest::OnReceiveRedirect` 中 Google 源码注释原文：`// TODO(timvolodine): handle redirect override.` 一旦响应为 302，`request_was_redirected_` 置为 true，跳转目标**不再回调 `shouldInterceptRequest`**，直接交给 Chromium 底层网络栈发起真实网络连接（`shouldOverrideUrlLoading` 也仅在部分路径回调）。
- **实测证据**：在 API 29 模拟器上通过 Chromium `--enable-logging=stderr --v=1` 与 `--log-net-log` 抓取（命令行开关 `webview --log-net-log=...`），确认 `/redir-to-https` 收到 `HTTP/1.1 302 Found` 后，Chromium 网络栈直接对 `Location: https://appassets.androidplatform.net/test/p5.html` 发起真实 `HOST_RESOLVER_IMPL_REQUEST` 与 `TCP_CONNECT`（`app_webview` 的 `WebViewAssetLoader` 拦截回调一次都没有被调用），导致指向本地内存测试域名的 302 目标永远打不开。
- **测试方法学结论（不降低任何安全断言）**：
  - **绝不用 `WebResourceResponse` 构造 3xx 响应**：Android 框架 `WebResourceResponse` 构造函数明确拒绝状态码在 `[300, 399]` 区间（`IllegalArgumentException: statusCode can't be in the [300, 399] range`），基线草稿中这种写法会在主线程直接崩溃。
  - A14 对 HTTP→HTTPS 拆分为两个互补且严格的真实测试：
    1. **HTTP 页面真实用户手势点击 `<a href="https://appassets.androidplatform.net/test/p5.html">` 链接升级**：走完整 `shouldOverrideUrlLoading` → `shouldInterceptRequest` → `AssetLoader` → `onPageCommitVisible` 链路，严格断言 `webView.url` 与 Rust `confirmedUrl` 均精确等于最终 HTTPS URL，且状态栏为 `HTTPS 加密连接`（不含“不安全”）——在 API 29/35/36 上均真实通过。
    2. **真实服务器 HTTP 302 跳转到 HTTPS 自签证书端点**：验证 WebView 确实跟随了 302（进入 HTTPS 握手），并严格断言 SSL 证书错误被取消、`SSL_SHOULD_NEVER_RENDER` 正文绝不渲染、状态栏绝不显示 `HTTPS 加密连接`——验证 302 跳转后安全策略绝不失效。

### R2-PLATFORM-02：WebView 74 的 Default Profile 磁盘布局差异与测试证书 PKCS#12 兼容性
- **Default Profile 目录布局**：Chromium 74（不支持 `MULTI_PROFILE`）将默认配置的 `Cookies`、`Local Storage`、`IndexedDB`、`pref_store` 直接存放在 `<dataDir>/app_webview/` 根目录下，而不创建 `app_webview/Default/` 子目录。A09 原测试硬编码断言 `app_webview/Default` 存在会在 API 29 假失败。修复后断言真实数据根目录（`Default` 子目录若存在则用它，否则用 `app_webview` 根目录）以及 `Cookies` 数据库文件存在，并进一步**在存活的宿主进程内新建启用了 `domStorageEnabled` 和 `WebViewAssetLoader` 的 WebView** 重新加载同源页面，实测读取 `document.cookie` 与 `localStorage.getItem('m0_marker')` 均包含原标记（比单纯看目录名更强的证据）。
- **PKCS#12 算法兼容**：原自签测试 `.p12` 使用 OpenSSL/JDK 新版默认的 PBES2（OID `1.2.840.113549.1.5.12`），Android 10（API 29）BouncyCastle 不支持，抛 `IOException: PKCS12 key store mac invalid` 导致 `SSLContext` 初始化失败。已用 `keytool -J-Dkeystore.pkcs12.legacy` 重新生成 `pbeWithSHA1AndDESede`（`m0test` 别名、有效期 10 年、仅位于 `src/androidTest/assets/`），API 29 自签 HTTPS 服务实测正常握手并触发 SSL 证书拦截。
- **测试状态机 stub 真实性**：`PrivateLifecycleTest#t04_simulatedDeleteFailure...` 原 stub 在模拟 `deleteProfile` 返回 `false` 时忘了把 `s1` 加入模拟注册表列表 `fakeProfiles`，导致 `false` 被生产代码正确地判为 `AlreadyAbsent`（与 Chromium `kDoesNotExist` 源码语义一致）。补齐 `fakeProfiles.add(s1.profileName)` 后，“返回 false 但仍在列表”的矛盾分支真正被覆盖并断言为 `DELETE_FAILED`。同时 A03 测试字符串 `private_cccccccc-...-ccccccccccc$i` 在 `i >= 10` 时变成 37 个字符不符合 UUID 格式，被账本严格 Schema 校验正确拒绝，已改为 `"%012d".format(i)`。

---

## 6. 第三轮深度复核（看“测试 PASS 但磁盘实况”发现的重大漏报与闭环）

> 独立复核不仅看 `am instrument` 的退出码，还直接对模拟器文件系统（`/data/data/dev.m0browser/app_webview`、`pref_store` 原文与 `profile_ownership.json` 账本原文）做杀前/杀后/冷启动清理后三方比对。

### R2-P1-13：`pref_store` 缺省 `counter` 不落盘导致“测试 PASS、物理孤儿目录永久残留并被新会话撞号映射”——测试假阳性根因与彻底修复

- **发现经过（测试假阳性实证）**：在提交 `99be398` 上，本地 API 36 16KB 套件与云端 CI Run `51611490930` 全部显示 `PASS`（`failureCount=0`）。但独立复核直接读取设备上的 `round2_main_kill_phase2_result.json` 和 `/data/data/dev.m0browser/app_webview` 目录清单，发现：
  - 账本记录 A（`mapping = Profile 11`）已变成 `cleanupState = DELETE_CONFIRMED`，但 `diskCleanupVerified = false`、`lastCleanupResult = "registry_verified_absent_disk_pending=true"`；
  - **物理目录 `Profile 11`（含 Cookies、IndexedDB、Local Storage 等 14 项）仍然原封不动躺在磁盘上**；开新无痕 C 后目录 `Profile 11` 再次被写入 `pref_store` 并映射给一个新名字，原孤儿记录反被判为 `mapping_owned_by_other_profile_in_pref_store` 进入 `OWNERSHIP_UNKNOWN`。
- **受控最小复现实验（`pm clear` 后单次 Phase 1 + 外部 `kill -9`）**：只建两个无痕会话 A（`Profile 1`）、B（`Profile 2`）并写入持久化标记，3 秒后用外部 root shell `kill -9` 主进程，立即从 root shell 读取 `/data/data/dev.m0browser/app_webview/pref_store` 原文，内容为：
  ```json
  {"profile":{"list":[]},"uninstall_metrics":{"installation_date2":"1798125409"},"user_experience_metrics":{"low_entropy_source3":5947}}
  ```
  `Profile 1` 和 `Profile 2` 目录（各 14 项数据）同时完整存在。随后在全新进程运行 Phase 2，结果 `Profile 1`、`Profile 2` 都没被删，新会话 C 连续撞号 `Profile 1`、`Profile 2` 把两个废弃名字注册进 `pref_store`，C 最后绑定到 `Profile 3`。
- **根因拆解（四个环节叠加）**：
  1. **Chromium `JsonPrefStore` 对默认值不落盘**：`profile.counter` 默认值为 0；当会话在首次异步落盘定时器触发前被 `SIGKILL`，文件里只有 `"list":[]` 而没有 `"counter"`（后续普通浏览初始化后写盘实测同样是无 `counter` 的 `{"profile":{"list":[]}}`）。
  2. **预初始化冷启动清理器按 A03 判 `INVALID` 0 删除**（这是正确行为，不能放松）：`inspectPrefStore` 要求 `counter` 必须存在，因此 `manualDiskGateOpen=false`。
  3. **`cleanupOrphanedProfilesOnStartup` 把注册表不存在的记录置为 `DELETE_CONFIRMED` 后断链**：由于孤儿名字不在新进程加载的 `pref_store` 列表里，`ProfileStore.getAllProfileNames()` 返回不含 A/B，控制器把 A/B 标成 `DELETE_CONFIRMED`（`diskCleanupVerified=false`），期望“下次冷启动的 `sweepOnColdStart` 去删物理目录”——**可下次冷启动 `pref_store` 仍然缺 `counter`（或被 Chromium 刷成含新孤儿映射的列表），于是永远清不掉，形成死循环式遗弃**。
  4. **`BrowserHost` 的 64 次撞号重试污染 Chromium 注册表**：A/B 标成 `DELETE_CONFIRMED` 后，`pendingNames` 不再包含它们，分配新会话前不再触发重试，直接 `setProfile` 撞 `Profile 1` → 差分为空销毁 WebView → `releaseTabRegistrationOnly` 把新名字记为 `PENDING_COLD_START` 留到**下次**进程冷启动才删注册表 → 换新名字再撞 `Profile 2` → 再失败 → 第 3 次才拿到 `Profile 3`。前两个废弃名字已经进入了当前进程内存 `AwBrowserContextStore` 并写进 `pref_store`（`path` 恰好是旧孤儿目录 `Profile 1`/`Profile 2`），后续清理器看到“`pref_store` 把该路径映射给其他名字”便把真正的旧孤儿记录标成 `OWNERSHIP_UNKNOWN` 永久拒删——**残留目录被永久合法化**。
- **彻底修复（提交见《M0_SECURITY_FIX_REPORT.md》提交表）**：
  1. **预初始化 `sweepOnColdStart` 严格不变**：`pref_store` 缺失、损坏或缺 `counter` 仍然 `INVALID` 并删除 0 项；`SweepOptions` 不设任何放行开关，A01–A03 断言原封不动全过。
  2. **新增后置注册表对账 `PrivateProfileJanitor.sweepReconciledDisk`**：在 `ProfileStore` 初始化完成后、任何新 `setProfile` 之前执行；额外要求实时 `ProfileStore.getAllProfileNames()` 中**不含**该记录 `profileName`、未在本进程加载、账本有创建期差分确认的精确 `mapping`；对 `pref_store` 只容忍“文件尚未写入”或“仅缺省 `counter` 未序列化且 `list` 结构严格合法”两种 Chromium 原生状态，其他 JSON/字段/`counter` 类型错误照样 0 删除；`Default`、非私有路径、指向他人的路径、跨记录争用一律保护并粘性标记 `OWNERSHIP_UNKNOWN`。
  3. **释放已核清记录的当前映射占用（消除编号复用假冲突）**：`ProfileOwnershipRecord` 新增 `historicalDirectoryMapping` 字段；物理目录与缓存确认删净后落盘 `diskCleanupVerified=true`、`relativeDirectoryMapping=null`、`storageDirectories=[]`（历史映射写入 `historicalDirectoryMapping`），且清理器的保护集与跨记录争用检查一律忽略 `diskCleanupVerified=true` 的记录。这样即使 Chromium 后续把已清空的 `Profile 1` 编号分给新会话，也不会再被历史记录误判为争用。
  4. **新建无痕前硬门控 + 收敛重试**：`ProfileController.acquireOrCreateSessionForTab` 在分配新名字前强制运行后置对账并检查 `pendingPhysicalOrphanDirectories()`；只要仍有先前世代孤儿的已知 `mapping` 目录在磁盘上未清掉，就抛 `PrivateSessionException("prior_orphan_disk_unreclaimed")` **拒绝开启新无痕**，普通浏览不受影响。`BrowserHost` 的 `MAX_BINDING_ATTEMPTS` 从 64 降为 3（仅防瞬时异常，不再靠撞号制造脏注册表）。
- **测试断言加固（堵死“PASS 但物理残留”假阳性）**：
  - A08 Phase 2（`Round2ProcessDeathTest`）：在打开任何新无痕会话**之前**断言——非 `OWNERSHIP_UNKNOWN` 的孤儿 A/B 的 `mapping` 存储目录与缓存目录物理上均不存在，且 `record.diskCleanupVerified == true`；同时记录开 C 前一瞬间磁盘 `Profile *` 目录快照，开 C 后断言 C 确认的 `mapping` **不在开 C 前的目录集合中**（即必须由 C 自己的 `setProfile` 全新创建）并核对 `WebViewCompat.getProfile(wv).name == profC`。
  - T04 Phase 2（`PrivateLifecycleTest`）：同样断言 Phase 1 记录的旧映射目录与缓存目录物理消失，且新会话 `newMapping` 不在开新会话前一瞬间已存在的目录集合内。
  - 新增 3 个可失败的定向测试：`reconciledDiskSweepHandlesMissingDefaultCounterWithoutWeakeningColdStartGate`（先验证预初始化对同一份缺 `counter` 的 `pref_store` 仍 0 删除，再验证后置对账精确删孤儿并保护未入账目录、`Default` 与 `pref_store` 字节不变，另覆盖仍在实时注册表中的记录拒删、5 种 JSON/字段/counter 损坏拒删、未知 WebView 版本拒删）、`diskVerifiedHistoricalRecordsNeverBlockFutureRecycledDirectoryNumbers`（验证历史已核清记录不阻碍未来复用同一编号的新孤儿清理）、`profileControllerReconcilesOrphanDisksBeforeAllocatingNewPrivateSession`（验证控制器分配前自动清孤儿，以及在孤儿因 `pref_store` 损坏不可清时拒绝分配新会话）。

### 阶段 J 报告交付追溯要素补充（按任务硬性模板核对）

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`。
- **修改文件（审计相关全量）**：与《M0_SECURITY_FIX_REPORT.md》顶部“修改文件总清单”一致（共 26 个代码/脚本/配置文件，外加根目录 7 份报告 Markdown 文档；`git diff --name-status 1b94b898..HEAD` 可追溯全部逐文件变更）。
- **修改前 vs 修改后行为（总纲）**：修改前基线 `1b94b898` 删除 `pref_store`、按非 `Default` 目录编号盲目扫描删除、无独立账本、删除返回结果不闭环、导航安全状态被未提交地址覆盖、SQLite 迁移非原子备份。修改后：Fail-Closed 账本+7 态状态机、预初始化严格清扫 + `ProfileStore` 初始化后实时注册表交叉对账、新无痕分配前无孤儿物理残留门控、原生 `WebViewCompat.getProfile` 一致性验证、SQLite 事务化迁移+原子校验备份、严格网络边界；唯一新增的物理目录放行路径同样要求账本精确 `mapping` + 实时注册表缺席 + 未在本进程加载 + 已验证 WebView 版本四重交叉确认。
- **测试命令与测试结果**：完整命令见《M0_REGRESSION_REPORT.md》§2.1，实测结果见《M0_REGRESSION_REPORT.md》§3–§6 与《M0_TEST_COVERAGE_MATRIX.md》。最终代码提交 SHA、CI Run URL、PR 合并 SHA 与 Release 资产 SHA-256 记录于《M0_REGRESSION_REPORT.md》第 1 节。
- **未完成事项**：ARM64 真机/模拟器运行与 ARM64 16KB 硬件运行环境客观不可用，严格标 **BLOCKED**（附 `scripts/verify_arm64_device.sh` 人工验收步骤，详见《M0_REMAINING_RISKS.md》）；WebSQL 被 Chromium 平台禁用（如实记录 `WEBSQL_UNSUPPORTED_ON_PROVIDER`）；M1/M2/M3 范围外的下载管理、权限授予确认弹窗、正式签名与 AAB、TalkBack 全遍历等尚未实现（未冒充本轮完成）。
