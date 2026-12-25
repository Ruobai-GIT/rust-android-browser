# M0 Profile 所有权与清理安全设计（第二轮 Fail-Closed 重构）

> - **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（基线 CI Run `51573323248` 全部 `success`）
> - **对应提交 SHA**：P0 核心 `0d4f514`，P1 关联 `3448b8b`、`9ac115b`，Janitor 漏洞闭环加固 `76601a3`，提交 URL / 安全状态一致性加固 `d1db9bc`（完整提交表见《M0_SECURITY_FIX_REPORT.md》）
> - **核心原则**：**Fail-Closed**——无法确认目录归属时禁止删除；`pref_store` 解析失败时禁止执行未经确认的目录清理；`OWNERSHIP_UNKNOWN` 永不触发目录删除或 `deleteProfile`。
> - **核验依据**：Chromium `124.0.6367.219` 与 `133.0.6943.137` 官方源码及 `androidx.webkit:1.16.0` 字节码反汇编。

---

## 1. 源码核验结论（设计的事实基础）

核对 Chromium `124.0.6367.219` 官方源码（`aw_browser_context_store.cc`、`aw_browser_context.cc`、`json_pref_store.cc`、`pref_service.cc`、`scoped_user_pref_update.cc`、`AwBrowserContext.java`、`AwBrowserContextStore.java`）：

1. **路径与序列化格式**：
   - `pref_store` 位于 `<dataDir>/app_webview/pref_store`（`DIR_ANDROID_APP_DATA` 下的 `"pref_store"`），由 `JsonPrefStore` 管理。
   - `prefs::kProfileListPref = "profile.list"`，`prefs::kProfileCounterPref = "profile.counter"`。`ScopedListPrefUpdate` 经 `GetMutableUserPref` + 点分路径写入 JSON，落盘为**嵌套对象**：`{"profile":{"list":[{"name":...,"path":"Profile N"}],"counter":K}, ...}`。
2. **`Default` 是隐式 Profile，永不写入 `profile.list`**：
   - `CreateNewContext` 中：`if (name == kDefaultContextName) { entry->path = "Default"; /* Do not store in prefs - it is implicit. */ }`。
   - 推论：除本应用账本外，Chromium 的 `profile.list` 无法区分一个名字是无痕还是普通命名 Profile；若外部异常数据把 `name="Default"` 放进 `profile.list`，清理器必须按异常处理。
3. **`profile.counter` 单调递增与回滚风险**：
   - `AssignNewProfileNumber()` 执行 `prefs_->GetInteger("profile.counter") + 1`（`CHECK_GE(number, 1)`），正常运行不复用编号。
   - 但 `pref_store` 由 `base::ImportantFileWriter` 在后台序列异步批量写盘。在 `PrepareNewContext` 已同步创建 `Profile N` 目录后、异步写盘完成前进程遭 `SIGKILL`，重启后磁盘上的 `counter` 和 `list` 可能滞后甚至回滚，下一次分配会再次产生 `Profile N`。
   - **基线的根本错误**：基线 `PrivateProfileJanitor` 在冷启动时主动删除 `pref_store`，这**主动清零了 `profile.counter`**，人为制造 `Profile 1..N` 目录编号复用，再把脏目录分配给新 Profile。本轮重构后**永不删除、修改或重写 `pref_store` / `.bak` / `.bad`**。
4. **`AwBrowserContextStore` 构造与删除的 native `CHECK` 崩溃风险（SIGABRT）**：
   - 构造器遍历 `profile.list` 对每个元素执行 `CHECK(name)`、`CHECK(path)`、`CHECK(!path->empty())`、`CHECK_NE(path, "."/"..")`、`CHECK_EQ(path.find_first_of(separators), npos)`、`CHECK(name_is_new)`（重名直接 native 崩溃）。
   - 因此清理器**绝不修改 `pref_store` 内容**（绝不写入未经 Chromium 验证的 `profile.list`，避免诱发 native `CHECK` 崩溃）。
   - `Delete(name)` 返回路径：
     - 名字不在 `contexts_` 内存 map → 返回 `kDoesNotExist`（Java 层返回 `false`，**完全不碰磁盘目录**）。
     - `entry->instance != nullptr`（本进程曾 `setProfile` 实例化过）→ 抛 `IllegalStateException("Cannot delete in-use profile <name>")`。
     - 未实例化且在内存 map 中 → 同步调用 `AwBrowserContext::DeleteContext(entry->path)`：`CHECK_NE(rel, "Default")`、`CHECK(DeletePathRecursively(storage_path))`、`CHECK(DeletePathRecursively(cache_path))`，随后 `deleteSharedPreferences`（Java 内为 `SharedPreferences.edit().clear().apply()`），从 `profile.list` 移除并返回 `true`。
   - 已核实 Chromium 文件删除实现对不存在路径（`Lstat` 返回 `ENOENT`）返回 `true`。因此**若物理目录已不存在，调用 `deleteProfile` 不会因 `DeletePathRecursively` 返回 false 而触发 `CHECK` 崩溃**。
5. **目录创建与路径映射时机**：
   - `WebViewCompat.setProfile(webView, name)` 经 JNI 调 `AwBrowserContextStore.Get(name, true)`：`CreateNewContext` 同步执行 `PrepareNewContext` → `base::CreateDirectory(<dataDir>/app_webview/Profile N)`，随后实例化 `AwBrowserContext`。
   - 物理存储路径：`BuildStoragePath(rel)` = `DIR_ANDROID_APP_DATA / rel` = `<dataDir>/app_webview/<rel>`。
   - 物理缓存路径：`BuildCachePath(rel)` = `DIR_CACHE / rel` = `<cacheDir>/WebView/<rel>`（HTTP Cache 在 `<rel>/HTTP Cache`）。
6. **进程内常驻性**：
   - 一旦 `Get(name, true)` 实例化了 `entry->instance`（`AwBrowserContext`），该实例在本进程生命周期内常驻内存，`deleteProfile` 会抛 `Cannot delete in-use profile` 直到进程退出。这决定了**本进程加载过的 Profile 不能在同进程内反复重试删除，只能进入 `PENDING_COLD_START`**。
   - 推论：对“Activity 旋转重建后重新绑定同一个 `profileName`”，Chromium 不会新建 `Profile N` 目录（`added` 差分为 0），不能把这种“同进程二次绑定”误判成“目录复用回滚”（设计见 §4.2）。
7. **无需初始化 WebView 即可安全读取 WebView 包信息**：
   - 反汇编确认 `WebViewCompat.getCurrentWebViewPackage(context)` 只调用 `WebViewFactory.getCurrentWebViewPackageName()` 与 `PackageManager.getPackageInfo`，不初始化 WebView native / PrefService。可在 `Application.onCreate` 最早期安全调用。

---

## 2. 独立所有权账本：`ProfileOwnershipStore`

### 2.1 文件位置与格式

- 目录：`<filesDir>/profile_ownership/`（不放在 `app_webview` 内，避免 Chromium 内部维护干扰）。
- 主文件：`profile_ownership.json`；已知良好备份：`profile_ownership.json.bak`；锁文件：`profile_ownership.lock`。
- Envelope 格式（外层 JSON）：`formatVersion`（`1`）、`payloadJson`（内层 JSON 字符串）、`checksumSha256`（`payloadJson` 的 UTF-8 字节 SHA-256 摘要，比对使用 `MessageDigest.isEqual` 常量时间比较）。
- `payloadJson` 字段：`schemaVersion`（`1`）、`generation`（单调递增）、`processInstanceId`（本次进程实例随机 UUID）、`writtenAtMs`、`records`（数组）、`usedProfileNames`（字符串数组，永久记录所有曾经分配过的名字，只增不减）。

### 2.2 记录字段（`ProfileOwnershipRecord`）

| 字段 | 类型 | 校验 / 含义 |
|---|---|---|
| `profileName` | String | 必须匹配 UUID v4 形态的 `private_<uuid>`，且 ≠ `"Default"` |
| `sessionUuid` | String | 必须通过 `UUID.fromString` 解析 |
| `createdAtMs` | Long | 创建时间 |
| `profileType` | String | 严格等于 `"PRIVATE"` |
| `relativeDirectoryMapping` | String? | 确认过的目录名，如 `"Profile 3"`；仅允许安全单段（非空、非 `.`/`..`、不含 `/`、`\`、NUL） |
| `storageDirectories` | List<String> | 存储目录相对路径列表；`isSafeRelativePath` 严格校验（叶子必须是 `Profile [1-9][0-9]*`，禁 Default） |
| `cacheDirectories` | List<String> | 缓存目录相对路径列表（同上的安全校验） |
| `prefsFileNames` | List<String> | 仅允许 `WebViewProfilePrefsProfile <N>...xml(.bak)`，禁 Default、禁 `WebViewChromiumPrefs.xml` |
| `lifecycleState` | Enum | `ACTIVE` / `CLOSING` / `CLOSED` |
| `cleanupState` | Enum | 7 态清理状态机（见 §2.4） |
| `ownerProcessInstanceId` | String | 创建并拥有该会话的进程实例 ID |
| `loadedProcessInstanceId` | String? | 一旦在本进程执行过 `setProfile` 成功，记录本进程实例 ID（标识 Chromium 内存已常驻实例化） |
| `webViewPackage` / `webViewVersion` | String | 分配时系统 WebView 包名与版本号 |
| `cleanupAttemptCount` | Int | 删除尝试累计次数 |
| `lastCleanupAttemptAtMs` | Long? | 上次清理尝试时间 |
| `lastCleanupResult` | String | 最后清理结果的文字记录 |
| `diskCleanupVerified` | Boolean | 仅在手动磁盘清理后物理目录确实不存在时为 `true`（区别于注册表删除成功）；为 `true` 时该记录不再参与任何 `Profile N` 占用保护 |
| `historicalDirectoryMapping` | String? | 目录核实删净后保存的历史映射（只用于审计追溯，不再声明当前所有权）；`diskCleanupVerified=true` 时 `relativeDirectoryMapping`/`storageDirectories` 释放清空，避免编号复用时造成假冲突 |

`fromJson` 对以上字段做严格非空与格式校验，任何字段缺失、枚举未知、路径非法均抛异常 → 整个账本判为 `Corrupt`（Fail-Closed）。

### 2.3 一致性保护与原子写入协议

1. **跨进程互斥锁**：`withFileLock(exclusive)` 使用 `profile_ownership.lock` 的 `FileChannel.lock`（共享读锁 / 排他写锁，捕获 `OverlappingFileLockException` 重试，超时上限 3 秒），外层加 JVM `synchronized` 保证同进程线程安全。
2. **先写临时文件 + 文件 fsync**：写 `.profile_ownership.tmp.<uuid>.json`，`FileOutputStream.fd.sync()` 强制刷盘，然后**立即回读临时文件并重新验证 Envelope SHA-256 和 Schema**。
3. **轮换已知良好备份**：当前主文件若完好，先复制为临时文件并 `fsync`，再 `Os.rename` 到 `profile_ownership.json.bak`；首次写入时创建主文件后同时播种 `.bak`。
4. **原子替换主文件 + 目录 fsync**：`Os.rename(tmp, mainFile)` 原子替换，然后 `Os.open(dir, O_RDONLY)` + `Os.fsync(fd)` 持久化目录项。清理临时文件在 `finally` 中执行。
5. **损坏恢复与 `healthy` 判定**：
   - 主文件有效 → 用主文件（`healthy=true`）。
   - 主文件无效但 `.bak` 有效 → 用 `.bak`（`healthy=true, recoveredFromBackup=true`）。
   - 主文件与 `.bak` 均不存在 → 若目录中存在残留 `.tmp` 文件，判 `healthy=false`（说明上次写入中途异常）；完全干净无账本文件（首次安装）才判 `healthy=true` 空账本。
   - 主文件与 `.bak` 均损坏 → `healthy=false, corruptionDetected=true`，`update` 一律拒绝写入返回 `false`（**绝不通过覆盖写入把损坏账本洗白成空账本**）。
6. **粘性 `OWNERSHIP_UNKNOWN`**：`update` 在应用业务 `mutator` 后强制遍历：若某记录变更前是 `OWNERSHIP_UNKNOWN`，变更后的 `cleanupState` 强制保留为 `OWNERSHIP_UNKNOWN`。任何清理重试、普通会话关闭都无法将 `OWNERSHIP_UNKNOWN` 洗成可删状态。`usedProfileNames` 也强制只增不减。

### 2.4 七态清理状态机

枚举 `OwnershipCleanupState`：`ACTIVE`、`CLOSING`、`PENDING_DELETE`、`PENDING_COLD_START`、`DELETE_CONFIRMED`、`DELETE_FAILED`、`OWNERSHIP_UNKNOWN`（完整覆盖任务要求的 7 种状态名）。

| 状态 | 进入条件 | 允许的下一步 | 能否触发目录删除 / `deleteProfile` |
|---|---|---|---|
| `ACTIVE` | 账本预落盘分配 Profile 名成功（在创建 WebView 前） | `CLOSING`、`PENDING_COLD_START`（冷启动发现属于死进程） | **否**（任何 `ACTIVE` 记录绝不自动删除） |
| `CLOSING` | 会话最后一个标签关闭，正在销毁 WebView 前持久化 | `PENDING_DELETE`（视图销毁完成）、`PENDING_COLD_START`（死进程恢复） | **否** |
| `PENDING_DELETE` | 视图已销毁，`deleteProfile` 尚未调用或刚发起前落盘 | `DELETE_CONFIRMED`、`PENDING_COLD_START`（in-use）、`DELETE_FAILED` | **仅**由 `ProfileController` 在未在本进程加载且不在 active 集合时调用 `deleteProfile`；清理器在磁盘门禁通过时只删该记录自己的精确目录 |
| `PENDING_COLD_START` | `deleteProfile` 因 in-use 延后、Activity 退出对账清理、冷启动发现死进程遗留 `ACTIVE`/`CLOSING` | `DELETE_CONFIRMED`、`DELETE_FAILED` | 本进程内已加载的不重试 `deleteProfile`；冷启动清理器在门禁通过时清理精确目录 |
| `DELETE_CONFIRMED` | `deleteProfile` 确认成功并复核注册表已不含该名（或复核确认已不存在） | 若 `diskCleanupVerified=false` 且记录了精确 `mapping`：预初始化冷启动清扫（`pref_store` VALID 时）或后置注册表对账（`ProfileStore` 初始化完成后）核验物理删除 → `diskCleanupVerified=true` 并释放当前 `mapping` 占用（名称永不复用） | 注册表删除：**否**；物理目录清理：**仅在** `diskCleanupVerified=false` 且精确映射经冷启动清理器全部磁盘门禁核验通过时清理残留物理目录（提交 `76601a3` 修复孤儿目录滞留漏洞） |
| `DELETE_FAILED` | `deleteProfile` 返回 false 但复核仍在列表、或返回 true 但列表仍存在、或抛非 in-use 异常 | 注册表删除重试 → 再次尝试；同一名字连续 3 次非 in-use `IllegalStateException` → `privateSessionPaused=true` | 盲目调 `deleteProfile`：**否**（仅由 `ProfileController` 重试并复核注册表）；冷启动物理目录清理：仅当 `pref_store` 严格有效、WebView 版本已验证且精确 `mapping` 唯一归属时由清理器执行（提交 `0d4f514`/`76601a3`） |
| `OWNERSHIP_UNKNOWN` | 账本映射与 `pref_store` 映射冲突、目录被多个账本记录争用、或显式标记 | 不可变更（粘性保护，永远停留） | **绝对禁止**（既不删目录也不调 `deleteProfile`） |

---

## 3. Fail-Closed 冷启动清理器（`PrivateProfileJanitor`）

### 3.1 `pref_store` 严格解析规则（`inspectPrefStore`）

解析结果状态：`VALID`、`MISSING`（文件不存在）、`INVALID`（其余一切无法确认完整性的情况）。

- **不存在 / 非普通文件**：返回 `MISSING`（或 `INVALID`），禁止任何手动目录清理。
- **JSON 语法错误、根节点非对象、尾随非空白字符**：返回 `INVALID`。
- **嵌套/扁平键歧义**：同时出现 `"profile.list"` 和 `"profile"` 内嵌 `list`（或 counter 同理），或 `"profile"` 存在但不是 JSON 对象 → `INVALID`。
- **字段缺失**：缺少 `profile.list` 或 `profile.counter` → `INVALID`（字段缺失绝不默认为空列表或 0）。
- **`profile.counter` 类型与范围**：仅接受 JSON 整数（`Int` 或非负且不超 `Int.MAX_VALUE` 的 `Long`）；字符串 `"1"`、浮点 `1.5`、负数、布尔值 → `INVALID`。
- **`profile.list` 元素结构**：非 `JSONArray` → `INVALID`；任一元素非 JSON 对象、缺 `name` 或 `path`、二者非非空字符串、`path` 为 `.`/`..`/`Default`/含路径分隔符、名字重复、`path` 重复 → 全部 `INVALID`，**绝不静默跳过坏条目**（因为 Chromium 启动时同样会对坏条目 native `CHECK` 崩溃）。
- **禁止动作**：任何分支都不修改、重命名或删除 `pref_store`、`pref_store.bak`、`pref_store.bad`（`removedPrefStore` 恒为 `false`）。

### 3.2 清理器门禁流水线（按顺序短路，任一失败立即返回 0 删除）

1. **主进程门禁**：`options.processName` 非空且等于 `expectedPackageName`（`sweepForApp` 中 `currentProcessNameStrict()` 也必须严格等于包名）。否则 `skippedReason = process_name_unconfirmed`。
2. **跨进程排他锁门禁**：对 `<ledgerDir>/locks/cold_start_sweep.lock` 执行非阻塞 `tryLock()`（捕获同 JVM `OverlappingFileLockException` 转为失败）。拿不到锁返回 `skippedReason = sweep_lock_busy`，删除 0 项（**并发访问安全原则 #9**）。
3. **所有权账本健康门禁**：`ownership.snapshot().healthy == true`。若主文件与备份均损坏、或存在残留临时文件而无有效账本，返回 `ownership_ledger_unhealthy`（`ledgerHealthy=false`）。
4. **死进程遗留记录状态收敛（先持久化，后碰磁盘）**：所有 `ownerProcessInstanceId != 当前进程实例` 且状态为 `ACTIVE`/`CLOSING`（或 `lifecycleState` 为 `ACTIVE`/`CLOSING`）的私有记录，批量持久化转为 `lifecycleState=CLOSED, cleanupState=PENDING_COLD_START`。若 `ownership.update` 返回 `false` → 中止清理（`ledger_persist_failed`），**绝不因清理失败而绕过账本持久化门禁**。
5. **手动磁盘清理总闸门 `manualDiskGateOpen`**：
   - 必须 `inspection.isValid == true`（`pref_store` 严格合法）**且**当前 WebView `versionName` 主版本 ∈ `DEFAULT_VERIFIED_WEBVIEW_MAJOR_VERSIONS = {124, 133}`（`enforceVerifiedWebViewVersion=true` 时）。
   - 若 `pref_store` 缺失/损坏、或 WebView 版本未知/不在已验证集合（包括版本名为空）：`manualDiskGateOpen = false`（报告 `manualDiskSweepAllowed = false`），**手动物理目录删除 0 项**。这对应原则“不允许在未知 WebView 版本下使用未经验证的磁盘清理规则”。
6. **受保护目录集合 `protectedPaths` 构建（白名单反向保护）**：
   - 初始包含 `"Default"`。
   - `pref_store` 有效时加入 `inspection.nonPrivatePaths`（所有非 `private_<UUIDv4>` 名字和 `Default` 映射的目录）。
   - `pref_store` 有效时遍历其中每个条目 `(name, path)`：若名字不在账本、或账本记录 `profileType != PRIVATE`、或 `cleanupState == OWNERSHIP_UNKNOWN`、或 `loadedProcessInstanceId == 当前进程实例`，或不满足 `isDiskCleanableRecord`（即既不属于 `{PENDING_DELETE, PENDING_COLD_START, DELETE_FAILED}`，也不属于 `DELETE_CONFIRMED && !diskCleanupVerified` 的磁盘待核验残留），将 `path` 加入 `protectedPaths`。
   - 若 `pref_store` 有效且账本记录有已知映射 `mappingKnown`，但 `pref_store` 中同名记录的 `path` 与 `mappingKnown` 不一致（映射与目录不一致，关注点 #7）：把该记录标为 `OWNERSHIP_UNKNOWN` 并同时保护 `path` 与 `mappingKnown`；若标记落盘失败记录到 `errors`。
   - **无论 `pref_store` 是否有效**，把账本中所有 `!isDiskCleanableRecord(rec)` 的记录（非 `PENDING_DELETE`/`PENDING_COLD_START`/`DELETE_FAILED` 且非 `DELETE_CONFIRMED && !diskCleanupVerified`，或已在本进程加载）的 `storageDirectories`、`cacheDirectories`、`relativeDirectoryMapping` 全部加入 `protectedPaths`（即使某活跃会话目录尚未落盘进 `pref_store` 也绝不误删）。
   - **显式粘性 `OWNERSHIP_UNKNOWN` 归属冲突检测（提交 `76601a3` 新增，先于任何磁盘删除执行）**：只要某私有记录的 `mapping` 满足以下任一情形，立即通过 `markOwnershipUnknown` 将账本持久化为 `CLOSED + OWNERSHIP_UNKNOWN + diskCleanupVerified=false` 并加入保护集，且粘性状态之后无法洗白：
     (a) 记录携带除自身 `mapping` 以外的额外冲突 `storageDirectories`、`mapping` 不匹配 `^Profile [1-9][0-9]*$` 或为 `Default`；
     (b) `pref_store` 中该 `mapping` 被多个条目引用，或被**另一个不同 profileName** 引用（目录映射给了别的 Profile）；
     (c) 账本中存在另一个非 `OWNERSHIP_UNKNOWN` 的记录同时声明了同一 `mapping`（跨记录争用）。
7. **精确目录删除（只针对账本记录自己唯一确认的一个 `Profile N`）**：
   - 仅遍历 `isDiskCleanableRecord(rec) == true` 的记录：`profileType == PRIVATE`、非 `OWNERSHIP_UNKNOWN`、`loadedProcessInstanceId != 当前进程实例`，且状态属于 `{PENDING_DELETE, PENDING_COLD_START, DELETE_FAILED}` **或** `DELETE_CONFIRMED && !diskCleanupVerified`。
   - 必须有非空 `relativeDirectoryMapping` 且匹配 `^Profile ([1-9][0-9]*)$`；`storageDirectories` 除 `mapping` 外无额外路径（防歧义）。
   - `mapping` 不在 `protectedPaths` 中。
   - `pref_store` 中引用 `mapping` 的条目必须 ≤ 1 且若存在其 `name` 必须等于本记录的 `profileName`。
   - **跨账本记录唯一性检查**：账本中任何其他非 `OWNERSHIP_UNKNOWN` 记录若也通过 `relativeDirectoryMapping` 或 `storageDirectories` 声明了同一个 `mapping`，视为所有权冲突：将当前记录标记为 `OWNERSHIP_UNKNOWN`、加入 `protectedPaths` 并记录 `ambiguous_shared_mapping_refused`，**不删**。
   - 目标路径验证 `verifyDirectChild`：根目录自身非符号链接，目标 `normalize().parent` 严格等于根目录 `normalize()`，`target.name != "Default"` 且匹配 `Profile N`。
   - `deleteTreeNoFollow` 删除：遇到符号链接（包括顶层目标本身或子项）**只解除链接本身（`Files.deleteIfExists`），绝不跟随进入被链接目录**；真实目录递归深度上限 64，任一层删除失败记录失败。
   - 缓存目录 `<cacheDir>/WebView/<mapping>` 同样按直接子项校验后无符号链接删除。
   - **精确 SharedPreferences XML 删除**：只删 `WebViewProfilePrefs<mapping>.xml(.bak)` 及带下划线后缀且不与他人路径冲突的精确文件名；`WebViewProfilePrefsDefault*`、`WebViewChromiumPrefs.xml` 永不删除；其它记录或 `pref_store` 引用的路径对应的 XML 受保护。
   - **结果如实入账**：删除后检查物理目录是否仍存在及过程是否发生任何错误。全部消失且无错误 → 记录 `lastCleanupResult="disk_directories_verified_absent"`、`diskCleanupVerified=true`（保留原 `cleanupState`，后续由 `ProfileController` 的 `cleanupOrphanedProfilesOnStartup` 调 `deleteProfile` 清理 `pref_store` 注册表条目并确认最终状态）；若有失败或残留 → 若原本已是 `DELETE_CONFIRMED`（注册表已确认不存在）或 `PENDING_COLD_START` 则转为/保持 `PENDING_COLD_START`，否则保持 `DELETE_FAILED`，递增 `cleanupAttemptCount`、写 `lastCleanupResult="disk_sweep_incomplete_or_failed"`、`diskCleanupVerified=false`，下次冷启动继续核验，绝不遗弃物理残留目录。
8. **无账本兼容入口**：`sweepOnColdStart(paths: Paths)`（只有路径参数的旧签名）永远返回 0 删除、`skippedReason = "ownership_ledger_required"`。它不会“退化成删所有非 Default 目录”。

### 3.3 清理中途异常终止（关注点 #10）与恢复

- **原子写与多版本恢复**：所有权账本每次状态跃迁（`ACTIVE→CLOSING→PENDING_DELETE`、死进程 `ACTIVE→PENDING_COLD_START`、清理结果写入）都是独立原子落盘。清理过程中进程被杀，磁盘上主文件要么是旧状态要么是完整新状态（不会半截 JSON）；即使主文件恰好截断，`.bak` 仍保存上一份完整快照。
- **幂等性**：下次冷启动重新执行清理器时：
  - 对 `PENDING_COLD_START` 记录重新核对目录归属与锁后再次执行删除——已删掉的部分已不存在（跳过删除直接算成功），残留的部分继续删；SharedPreferences 文件删除同样检查 `!f.exists()`。
  - 已完成物理目录验证（`diskCleanupVerified=true`）的 `DELETE_CONFIRMED` 记录不会重复进入删除队列；若 `DELETE_CONFIRMED` 尚未来得及核验物理磁盘（`diskCleanupVerified=false`），下次冷启动清理器仍会按其账本已确认的精确 `mapping` 核验并清除残留目录（防止 ProfileStore 注册表条目先删导致映射丢失后永久遗弃物理目录，对应测试 `diskCleanupSurvivesRegistryConfirmedAndUnflushedPrefStoreRollback`）。名称已被 `usedProfileNames` 永久占用，绝不会再分配给新会话。
- **锁自动释放**：进程死亡时内核自动关闭文件描述符释放 `cold_start_sweep.lock` 与账本锁，不会出现“死锁文件永久存在导致永远无法清理”（同时即使拿不到锁也只会安全跳过本次，不会死等或强删）。

---

### 3.4 后置注册表对账清扫 `sweepReconciledDisk`（防止 SIGKILL 默认值回滚后物理孤儿目录永久残留）

**为什么在 `sweepOnColdStart` 之外还需要一条独立路径？**

本轮在 API 36（WebView 133）模拟器上从 `pm clear` 全新状态实测发现：Chromium 的 `JsonPrefStore` **不会序列化等于默认值的整型键**。当 `profile.counter` 为 0 时（新建了 `Profile 1`、`Profile 2` 但异步落盘定时器尚未执行就被 `SIGKILL`），磁盘上的 `pref_store` 内容为 `{"profile":{"list":[]}}`——`list` 为空且**根本没有 `counter` 字段**。

此时两条安全约束同时成立、缺一不可：
1. **预初始化冷启动清扫 `sweepOnColdStart` 必须 100% Fail-Closed**：由于它还运行在 `ProfileStore` 初始化之前（无法读取 Chromium 内存注册表交叉确认），只要 `pref_store` 缺失、`counter` 缺失或 JSON 损坏就判 `INVALID`/`MISSING` 并删除 **0** 项——这保住了 A01/A02/A03 和“`pref_store` 解析失败时禁止未经确认的目录清理”硬原则。
2. **物理孤儿目录又绝不能永久遗弃**：旧进程（已死）的账本记录携带创建期目录差分证明过的精确 `mapping`（如 `Profile 1`、`Profile 2`）。如果仅因为 Chromium 未刷盘就把它标为 `DELETE_CONFIRMED` 而不管磁盘，`Profile 1/2` 里完整的 Cookies、IndexedDB、Local Storage 会一直留在磁盘上，并且 Chromium 重启后 `counter` 从 0 重算会把这些脏目录分配给后续新 Profile 名。

`sweepReconciledDisk(paths, ownership, options, liveRegistryNames)` 正是为解决这一对矛盾而设的**第二阶段（初始化后、新 `setProfile` 前）**对账清扫：

- **运行时机（硬约束）**：只能在主线程 `ProfileStore` 已初始化后运行，且在任何新无痕 `setProfile` 之前。调用点有两个：
  1. `ProfileController.cleanupOrphanedProfilesOnStartup()`：先对注册表内仍在列表的待清理记录调用官方 `ProfileStore.deleteProfile(name)`，随后立即执行 `reconcileOrphanDisksAfterRegistryInit()`。
  2. `ProfileController.acquireOrCreateSessionForTab(...)` 分配任何新无痕名字之前：强制执行 `ensurePriorProcessOrphanDisksReconciledBeforeAllocate()`。
- **额外硬前置（比预初始化多出的安全锚点）**：调用方必须传入实时读取的 `ProfileStore.getAllProfileNames()` 快照 `liveRegistryNames`；若读取异常则直接放弃磁盘清理（Fail-Closed）。物理删除目标记录必须满足：
  - 记录 `profileType == PRIVATE`、非 `OWNERSHIP_UNKNOWN`、`diskCleanupVerified == false`；
  - `loadedProcessInstanceId != 当前进程实例`（本进程内加载过 `AwBrowserContext` 的记录绝不碰磁盘，防止与 Chromium 进程内异步删除器竞争）；
  - **`profileName !in liveRegistryNames`（Chromium 当前进程内存注册表确认无此名字）**——因为 Chromium 只在注册项在当前进程实例化过时由自己异步删除目录，对当前进程注册表里根本不存在的先前世代孤儿，Chromium 不会再有任何磁盘写入者；
  - 具备账本在创建期通过 `beforeDirs`/`afterDirs` 差分确认的精确 `relativeDirectoryMapping`（匹配 `^Profile ([1-9][0-9]*)$`，从不按编号猜测未入账目录）。
- **`pref_store` 容忍边界（结构上只对后置路径开放，且不可由外部开关误开到预初始化路径）**：
  - `pref_store` 为 `VALID` 时正常按 `list` 做冲突否决检查；
  - `pref_store` 文件尚不存在（`MISSING`，Chromium 首次写盘前）或唯一缺陷是 `invalidReason == "profile_counter_field_missing"`（即 `list` 及全部元素严格合法，仅缺省 `counter` 未序列化）时允许继续，但 **`list` 内容若有任何结构问题（坏 JSON、非对象、`path` 非法/重复、尾随垃圾、`counter` 存在但非整数/负数/浮点）一律返回 0 删除**；容忍逻辑直接写死在 `sweepReconciledDisk` 内部，`SweepOptions` 不提供开启它的开关，因此 `sweepOnColdStart` 永远不可能容忍缺 `counter`。
- **冲突与保护规则与 §3.2 完全一致**：`Default`、非私有路径、`pref_store` 中指向其他名字的 `path`、其他未核清记录声明的 `mapping`、跨记录共享 `mapping`、符号链接均受保护；冲突记录先持久化为粘性 `OWNERSHIP_UNKNOWN` 再进入删除阶段；绝不修改 `pref_store` 文件本身。
- **核实删除后的终态**：存储目录 `<app_webview>/<mapping>`、缓存目录 `<cacheDir>/WebView/<mapping>` 和专属 `WebViewProfilePrefs<mapping>*.xml` 全部确认不存在且无错误后，原子落盘：
  `diskCleanupVerified = true`、`cleanupState = DELETE_CONFIRMED`、`historicalDirectoryMapping = <旧 mapping>`、`relativeDirectoryMapping = null`、`storageDirectories/cacheDirectories/prefsFileNames = []`。
  **释放当前 `mapping` 占用**是关键闭环：一旦旧物理目录被删净，Chromium 未来在 `counter` 回滚时仍可能新建编号为 `Profile 1` 的干净目录；若老记录永久占用 `"Profile 1"` 字符串，未来新孤儿记录会被误判为“跨记录共享映射”而卡死成 `OWNERSHIP_UNKNOWN`（`76601a3` 中已观察到这类假冲突）。历史追溯仍完整保留在 `historicalDirectoryMapping` 与 `usedProfileNames` 中。
- **新会话分配前硬门控（绝不带脏目录撞号）**：完成上述对账后，`pendingPhysicalOrphanDirectories()` 再次检查所有“非本进程加载、不在实时注册表、非 `OWNERSHIP_UNKNOWN`、未核实磁盘”的已知 `mapping` 目录。只要还有任何一个目录仍物理存在，立即抛出 `PrivateSessionException("prior_orphan_disk_unreclaimed", ...)` **拒绝开启新无痕会话**，普通浏览不受影响；绝不进入“撞号 → 销毁 WebView → 换新 UUID 名字再 `setProfile`”的重试循环（那个循环正是把废弃名字灌进 Chromium 注册表、`pref_store` 随后把旧目录映射给新名字从而触发 `OWNERSHIP_UNKNOWN` 假冲突的根源）。`BrowserHost` 的兜底重试上限也从 64 次收敛到 3 次（仅处理瞬时异常，不再制造注册表污染）。

## 4. `ProfileController` 生命周期与 WebView 绑定保证

### 4.1 会话组（并发无痕会话）与 Profile 映射

- 每个 `PrivateSession` 拥有唯一 `sessionId`（UUID）与 `profileName = "private_" + UUID.randomUUID()`，并记录 `groupId`（会话组 ID）。
- 标签与 Profile 映射：
  - `sessionIdByTab[tabId]` 维护标签 → 会话 ID 的持久运行映射。
  - 同一 `groupId` 下的多个标签共享同一个 `PrivateSession`（`profileName` 相同），适合同一无痕浏览窗口内打开多个标签。
  - 不同 `groupId`（UI 上通过“新建独立无痕会话（独立 Profile）”或 API `openTab(1, ..., sessionGroupId = ...)` 指定）各自持有独立的 `PrivateSession` 和独立 `ProfileStore` Profile，实现**多无痕会话并发隔离**。
  - `acquireOrCreateSessionForTab(tabId, groupId)` **优先检查 `sessionIdByTab[tabId]`**：已注册的标签（例如 Activity 重建后重新绑定）永远回到它原本所属的会话 Profile，绝不会错误并入当前活跃的其它会话组（防止跨会话串数据）。
- **账本健康检查先于一切**：若 `ownershipStore.snapshot().healthy == false` 或新建所有权记录持久化失败（`update` 返回 false），立即抛出 `PrivateSessionException("ownership_ledger_unhealthy" / "ownership_persist_failed")`，**拒绝开启无痕**。

### 4.2 WebView 创建前绑定与目录映射确认

`BrowserHost.ensureViewForTab` 对私有标签严格执行：
1. 先调用 `profileController.acquireOrCreateSessionForTab(tabId, sessionGroupId)` 获取账本已落盘的 Profile 名。
2. 快照 `app_webview` 当前 `Profile *` 目录集合 `beforeDirs`。
3. `val webView = WebView(appContext)`（此时只是空壳，尚未加载任何页面），立即调用 `WebViewCompat.setProfile(webView, pname)`。
4. `setProfile` 成功返回后（Chromium 同步创建了该 Profile 的目录），快照 `afterDirs` 并调用 `profileController.confirmProfileBindingAndRecordMapping(tabId, beforeDirs, afterDirs)`：
   - **确认条件 A（首次创建目录）**：`added = afterDirs - beforeDirs` 恰好 1 个合法 `Profile N` 且 `removed` 为空 → 将 `mapping` 写入账本记录，并记录 `loadedProcessInstanceId = 当前进程实例`。
   - **确认条件 B（同进程内二次绑定，Activity 重建）**：`added` 为空、`removed` 为空，且该 `profileName` 在账本里**已有** `relativeDirectoryMapping` 且该目录仍存在于 `afterDirs`（Chromium `AwBrowserContextStore` 对同一 `name` 返回已有 `Entry` 并复用原 `path`，不会新建目录）→ 复用账本里已确认的原 `mapping`（**绝不**因目录差分为空就误判为脏目录复用）。
5. 只有在返回了非空 `confirmedMapping` 后，才执行 `configureWebView`（配置 Cookie/Settings/Client）、`bridge.bindView`、挂载到视图树以及 `loadUrl` / `evaluateJavascript`。这保证了 **Profile 绑定严格早于任何配置、加载和 JS 执行**，WebView 绝不意外落入 `Default` Profile。
6. **若绑定失败或目录差分不可信**（如 `pref_store` 回滚导致 `counter` 重新分配了磁盘上已存在的 `Profile N` 目录，使 `added` 为空且无前序映射）：
   - **在 `loadUrl` 之前**立即 `webView.stopLoading()` + `webView.destroy()`；
   - `markProfileLoadedInThisProcess(pname)` 防止本进程内清理器误碰刚实例化的 Context；
   - 释放该 tab 的当前注册（若整个会话无其他标签则标为 `PENDING_COLD_START`），并使用全新独立重试 `groupId` 重新分配**全新 UUID Profile 名**重试（最多 64 次）；
   - 若连续 64 次均无法获得干净的新目录映射，抛出 `PrivateSessionException("directory_mapping_unconfirmed")` 并关闭占位标签，**绝不让用户在来源不明的脏目录上浏览**。

### 4.3 关闭、删除与名称不复用

- 关闭单个标签（`closeTab`）：
  - 普通标签：直接 `bridge.closeTab` + 销毁视图。
  - 私有标签：`bridge.closeTab(tabId)`（Rust 核心关闭标签）→ `destroyViewForTab`（销毁该 WebView 并 `unbindView`）→ `profileController.onTabClosed(tabId, ...)`。
  - `onTabClosed` 只移除 `sessionIdByTab[tabId]` 与该 session 的这一个 `openTabIds` 元素；**只有 `openTabIds` 为空（最后标签关闭）且 session 未关闭时**，才把 session 标为关闭并进入 `finishClosingSession`。同组还有其它标签存活时，绝不会提前删除它们正在使用的 Profile。（同时移除了旧代码中把 `session.openTabIds` 剩余标签错误放进 `idsToDestroy` 销毁的缺陷。）
- `finishClosingSession`：
  - 先持久化 `CLOSING` → 调用视图销毁钩子 → 再持久化 `lifecycleState=CLOSED, cleanupState=PENDING_DELETE`（若这步账本落盘失败，**绝不调用 `deleteProfile`**，直接返回 `ClosedSessionPendingRetry`）。
  - 调用 `deleteProfile` 后用 `getAllProfileNames()` 复核：
    - 返回 `true` 且复核列表不含该名（或复核接口本身异常无法获取列表但 API 返回 true）→ `DELETE_CONFIRMED`，`ClosedSessionAndCleanupAccepted`。
    - 返回 `false` 且复核列表确认**不含**该名 → `DELETE_CONFIRMED`，`ClosedSessionAlreadyAbsent`（名称原本就不存在）。
    - **返回 `false` 但名字仍在列表、或返回 `true` 但名字仍在列表、或复核查询异常而返回为 false** → `recordDeleteFailure` → `DELETE_FAILED` + `ClosedSessionPendingRetry`（矛盾结果一律视为失败，绝不当作 `AlreadyAbsent`）。
  - 捕获 `IllegalStateException` 且消息含 `"Cannot delete in-use profile"`：转为 `PENDING_COLD_START` 并记录 `loadedProcessInstanceId`，状态显示 `PendingColdStart`，**不增加连续暂停失败计数**（不影响紧接着开新无痕会话，新会话会用新名字）。
  - 捕获其它非 in-use 异常：记录 `DELETE_FAILED`；**同一个 Profile 名**连续非 in-use `IllegalStateException` 达到 3 次 → `privateSessionPaused = true`（`PausedNeedsUpdate`），拒绝新无痕会话，但**普通浏览不受影响**，且恢复记录保留在账本中供后续重试。
- **名称永不复用**：`ProfileOwnershipStore.usedProfileNames` 记录历史上分配过的全部 `private_<UUID>`（即使已删除确认也保留在集合中），分配新名称时强制排除 `usedProfileNames` 与现存 `records` 键，并在 `update` 内断言 `!used.contains(profileName)` 防并发重复。
- **冷启动清理边界（`cleanupOrphanedProfilesOnStartup`）**：
  - 只清理**账本中**处于 `{PENDING_DELETE, PENDING_COLD_START, DELETE_FAILED}` 且非 `OWNERSHIP_UNKNOWN`、不属于当前活跃会话、不在本进程已加载列表中的记录。
  - 对 `getAllProfileNames()` 枚举到但**不在账本**中的 `private_<uuid>` 名字（例如其它工具、旧版本遗留或无归属记录的名字），**绝不自动收入删除队列**，只放入 `OrphanCleanupReport.ownershipUnknownNames` 作诊断报告（Fail-Closed：无法确认归属时不删除）。

---

## 5. Activity 重建与进程死亡一致性保证

### 5.1 Activity 重建（配置变更，如屏幕旋转）

1. 旧 `MainActivity.onDestroy()`：
   - **首行**设置 `@Volatile destroyedForHost = true`：阻止旧 Activity 尚未完成的异步 `getBrowserBridge(onReady)` 回调进入 `switchHost` 去覆盖新 Activity 的 Host（关闭基线 `isDestroyed` 时序竞态：旧 Activity `onDestroy` 执行时 `isDestroyed` 尚为 `false`）。
   - 仅当 `isFinishing && !isChangingConfigurations` **且** `host` 当前连接的正是应用真实 `BrowserBridge` 时，才调用 `host.closeAllPrivateTabs()` 关闭所有私有会话——防止用户在进程尚存时按返回键退出后，内存 Rust 核心中的私有标签在下次 Activity 启动时“复活”。**绝不在内存占位桥（placeholder bridge）上执行关闭或持久化逻辑**。
   - `host.releaseAll()` 销毁本 Host 的所有 `WebView`；Rust 桥 `unbindView(tabId, viewId)` 内部核对 `bound_view_id == viewId`，因此即使新 Activity 已经开始为新 Host 的视图调用 `bindView`，旧 Activity 晚到的 `unbindView`（携带旧 `viewId`）也会安全返回 false，**旧 Activity 不能释放或解绑新 Activity 正在使用的 WebView**。
   - `pc.reconcileWithOpenTabs(survivingPrivate)` 中的 `survivingPrivate` **仅从 `app.peekBrowserBridge()` 返回的真实 Rust 桥快照提取**；若真实桥尚未打开（`peekBrowserBridge() == null`），**跳过 `reconcileWithOpenTabs`**，绝不传一个空集合去把私有会话全部误标为关闭。
2. 新 `MainActivity.onCreate()`：
   - 创建新 `BrowserHost` 并在真实桥就绪后调用 `realHost.selectTab(...)` → `ensureViewForTab` → `acquireOrCreateSessionForTab(tabId)` 按 §4.1 命中原 `sessionIdByTab[tabId]` 返回原会话 → 绑定**同一个 `profileName`** → 命中 §4.2 确认条件 B 复用原目录映射。
   - 因此：同一个私有标签在旋转重建后仍是原 `tabId`、原 `profileName`、原 Profile 存储数据，且只存在 1 个存活的私有 WebView（A07 仪器测试直接断言这三点）。

### 5.2 进程死亡与冷启动恢复（A08 / T04）

1. 进程死亡（无论是外部 `kill -9` 还是系统回收）后，所有本进程内内存 `AwBrowserContext` 实例随之销毁，下次冷启动不再有 `in-use` 状态。
2. 新进程 `M0Application.onCreate` 分三步执行：
   - **第 1 步（同步，WebView / `ProfileStore` 未初始化前）**：`PrivateProfileJanitor.sweepForApp(this)` 按 §3 严格门禁执行 `sweepOnColdStart`：
     - 仅当 `pref_store` 严格 `VALID` 且 WebView 主版本 ∈ `{124, 133}` 时删除账本中已确认精确归属的死进程目录；
     - 若 `pref_store` 缺失、JSON 损坏、缺 `counter`（包括 `counter=0` 未序列化）或版本未验证，手动磁盘清理 Fail-Closed 0 删除——这一步绝不放宽（A01–A03 原样通过）。
   - **第 2 步（主线程 `ProfileStore` 初始化后）**：`ProfileController.cleanupOrphanedProfilesOnStartup()`：
     1. 先对 `ProfileStore.getAllProfileNames()` 中仍存在的账本待清理名字调用官方 `ProfileStore.deleteProfile(name)`，并由 `getAllProfileNames()` 复核名字已移除后落盘 `DELETE_CONFIRMED`（`diskCleanupVerified` 仍保持 `false`，不提前声称物理磁盘已清干净）；
     2. 紧接着执行 `reconcileOrphanDisksAfterRegistryInit()`（§3.4）：对不在实时 `getAllProfileNames()` 中、未在本进程加载且账本持有精确 `mapping` 的死进程孤儿目录，在实时注册表交叉确认 + 文件锁 + `pref_store` 结构无冲突校验下物理删除 `<app_webview>/<mapping>`、`<cacheDir>/WebView/<mapping>` 与精确 prefs XML；核实删净后置 `diskCleanupVerified=true` 并释放 `mapping` 占用（写入 `historicalDirectoryMapping`）。
   - **第 3 步（首次新建无痕会话前强制门控）**：`acquireOrCreateSessionForTab` 在分配任何新名字前再次运行 `reconcileOrphanDisksAfterRegistryInit()` 并调用 `pendingPhysicalOrphanDirectories()`。若上述任一先前世代孤儿的已知目录仍留在磁盘上（例如 `pref_store` 被人为破坏导致后置对账也拒删），直接抛出 `PrivateSessionException("prior_orphan_disk_unreclaimed")` 拒绝开启新无痕。
3. 新会话名称由 `usedProfileNames` 保证永不复用；首次绑定仍执行 §4.2 的 `beforeDirs`/`afterDirs` 目录差分确认。此时只要门控通过，旧孤儿物理目录已被删净，`setProfile` 新建出来的 `Profile N`（即使编号因 `counter` 回滚与旧编号相同）是**全新空目录**，绝不继承任何旧 Cookie/localStorage/IndexedDB/Cache。A08 Phase 2 显式断言：清理后开新无痕 C 之前，`mappingA` 与 `mappingB` 物理目录均不存在、`record.diskCleanupVerified == true`，且开 C 前一瞬间磁盘 `Profile *` 集合中不包含 C 最终确认的 `mapping`，原生 `WebViewCompat.getProfile(wv).name` 等于 C 的 `profileName`。

## 6. 与任务十条硬原则的逐条映射

| 任务硬原则 | 代码落实位置 |
|---|---|
| 无法确认目录归属时禁止删除 | 无 `mapping` 不删；`protectedPaths` 默认保护所有非账本/非私有/活跃记录目录；跨记录争用（排除已核实删净的历史记录）拒删 |
| `pref_store` 解析失败时禁止执行未经确认的目录清理 | `inspection.isValid == false` → `manualDiskGateOpen = false`（A01/A02/A03 验证） |
| 不允许通过 `Profile N` 的编号直接判断目录属于无痕模式 | 目录归属只认账本创建期 `beforeDirs`/`afterDirs` 差分确认的精确 `relativeDirectoryMapping`；`pref_store` 只做冲突否决（若其把该 `mapping` 映射给其他名字则判冲突拒删并标 `OWNERSHIP_UNKNOWN`）；从不按编号大小或规律推断归属 |
| 不允许把所有非 `Default` Profile 自动认定为废弃目录 | 无账本路径 API 0 删除；非私有名（如 `work_profile`）和非账本目录全部进 `protectedPaths`（A04 验证） |
| 不允许在未知 WebView 版本下使用未经验证的磁盘清理规则 | `DEFAULT_VERIFIED_WEBVIEW_MAJOR_VERSIONS = {124, 133}`；其它主版本、空版本均关闭手动磁盘闸门（A05 验证） |
| 不允许因清理失败而绕过安全检查 | 账本 `update` 返回 false → 分配拒绝/删除不调用；锁冲突 → 0 删除；`OWNERSHIP_UNKNOWN` 粘性不可清除 |
| 不允许误删普通 Profile | `Default` 永在 `protectedPaths`；非私有命名 Profile 受 `pref_store` 非私有路径保护；防符号链接攻击测试（A04 `Os.symlink` 指向 `Default` 验证不穿透） |
| `Default Profile` 必须始终受到保护 | `verifyDirectChild` 强制 `name != "Default"`，`pref_store` `path == "Default"` 判 `INVALID`，XML 白名单排除 Default，符号链接不跟随 |
| 清理操作必须有明确的所有权依据 | `ProfileOwnershipStore` 独立账本记录 Profile 名、Session UUID、创建时间、类型、映射、生命周期、清理状态、最后清理结果；SHA-256 + 原子重命名 + `.bak` 备份 + 跨进程文件锁 |
| 清理状态机区分 7 态且 `OWNERSHIP_UNKNOWN` 禁止删除 | `OwnershipCleanupState` 精确 7 态枚举；清理器显式跳过 `OWNERSHIP_UNKNOWN`，`ProfileController` 重试亦跳过 |

---

## 7. 已知边界说明（不作过度承诺）

1. **物理孤儿目录清理的三层边界**：
   - 正常/异常退出且归属无冲突的目录：由 `sweepOnColdStart`（`pref_store` 严格 `VALID` 且版本已验证时）和/或后置 `sweepReconciledDisk`（实时注册表已不含该名且账本有精确 `mapping`）物理删除。
   - `pref_store` 被人为破坏（坏 JSON、`list` 非数组、条目 `path` 非法等）且该目录已不在 `ProfileStore` 注册表时：后置 `sweepReconciledDisk` 同样 Fail-Closed 拒删；`acquireOrCreateSessionForTab` 检测到这类未清掉的先前世代孤儿目录时会明确拒绝开启新无痕（`prior_orphan_disk_unreclaimed`），普通浏览完全不受影响——绝不为“强行清掉孤儿目录”而放宽对损坏 `pref_store` 的防御。
   - 既不在账本、也不在当前 `ProfileStore` 注册表中的完全无主 `Profile N` 目录：永远不由任何自动清理器猜测删除（可能是非无痕命名 Profile）；新会话的目录差分检查同样阻止任何 WebView 加载已存在的旧目录。
2. **WebView 版本验证集合**：两条物理删除路径（`sweepOnColdStart` 与 `sweepReconciledDisk`）都默认只放行源码已核对过的 Chromium 主版本 `124` 与 `133`。用户真机若运行其他主版本（如 WebView 131/137），两条手动磁盘删除路径都会安全关闭（Fail-Closed），官方 `ProfileStore.deleteProfile`（对注册表仍存在的名字）与新建前物理残留门控继续工作，绝不盲删目录。

## 8. 交付追溯要素（按任务要求逐项列明）

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`。
- **对应提交 SHA**：账本与 7 态状态机首建于 `0d4f51401adc6ecc472a5cad34c0f1f747517acf`；目录差分与 Activity 生命周期守卫在 `9ac115bc62ce11e1914ee666528d6a3eef165e4b`；歧义显式 `OWNERSHIP_UNKNOWN` 与 `DELETE_CONFIRMED` 磁盘待核验状态在 `76601a3003a0694bca5ecb4af204594fe8454bfd`；后置注册表对账 `sweepReconciledDisk`、历史映射释放 `mapping` 及新建前孤儿门控的最终提交 SHA 见《M0_SECURITY_FIX_REPORT.md》顶部提交表。
- **修改文件清单**：`android-app/src/main/java/dev/m0browser/browser/ProfileOwnershipStore.kt`（新增 `historicalDirectoryMapping` 字段与序列化兼容）、`PrivateProfileJanitor.kt`（新增 `sweepReconciledDisk`/`reconcileLocked`/`readEntriesWhenCounterMissing`，释放已核清记录占用，保持 `sweepOnColdStart` 严格门禁）、`ProfileController.kt`（新增 `physicalReconcilePathsProvider`、`reconcileOrphanDisksAfterRegistryInit`、`pendingPhysicalOrphanDirectories`、分配前硬门控，`createForApp` 启用真实目录对账，`createForTest` 默认关闭真实目录触碰并允许沙盒显式开启）、`BrowserHost.kt`（`MAX_BINDING_ATTEMPTS` 64→3，移除撞号重试污染）。
- **修改前行为 vs 修改后行为**：修改前（含 `76601a3`）在 `pref_store` 回滚为 `{"profile":{"list":[]}}`（无 `counter`）时，冷启动 `sweepOnColdStart` 因 `INVALID` 跳过物理删除，`cleanupOrphanedProfilesOnStartup` 又把注册表不存在的记录直接置 `DELETE_CONFIRMED`（`diskCleanupVerified=false`）留下物理目录，随后新会话撞号重试把废弃名字写入 Chromium 注册表并制造跨记录映射假冲突。修改后：预初始化冷启动仍严格 0 删除；`ProfileStore` 初始化完成后用实时 `getAllProfileNames()` 交叉确认账本精确 `mapping` 归属并物理删除孤儿目录与缓存，核实删净后释放当前映射占用；新无痕分配前若仍有未清掉的先前世代孤儿目录则明确拒绝开启。
- **测试命令与测试结果**：`M0Round2SecurityTest`（含新增 `reconciledDiskSweepHandlesMissingDefaultCounterWithoutWeakeningColdStartGate`、`diskVerifiedHistoricalRecordsNeverBlockFutureRecycledDirectoryNumbers`、`profileControllerReconcilesOrphanDisksBeforeAllocatingNewPrivateSession`，全套共 16 项）、`PrivateLifecycleTest`（4 项，Phase 2 新增物理目录删除与开新会话前目录快照断言）、`scripts/run_emulator_suite.sh`（API 35 `full`、API 29 `api29`、API 36 `ps16k`，最后执行外部 `scripts/run_external_death_tests.sh` 真 `kill -9` A08/A09）。本地三模拟器与云端 CI 的最终实测结果与 Run ID 见《M0_REGRESSION_REPORT.md》与《M0_TEST_COVERAGE_MATRIX.md》。
- **未完成事项**：ARM64 真机/模拟器运行与 ARM64 16KB 硬件运行环境缺失（`BLOCKED`，附 `scripts/verify_arm64_device.sh`）；非 124/133 WebView 版本手动磁盘清理按 Fail-Closed 关闭（官方 `ProfileStore.deleteProfile` 与目录差分保护继续生效）；M1/M2/M3 范围外缺口见《M0_REMAINING_RISKS.md》。
