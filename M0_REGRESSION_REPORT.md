# M0 第二轮完整回归测试报告（`M0_REGRESSION_REPORT.md`）

> - **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（`main` 基线；基线 CI Run `51573323248` PASS）
> - **代码修复定稿提交 SHA（`fix/m0-security-round2`）**：`667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`（生产代码定稿于 `fe21181df82af1ef482e5b75ca7d631c6332e14b`，`667dbaa` 仅将沙盒测试的 WebView 版本来源改为显式可注入并增加 WebView 74 拒删断言；全部提交序列见《M0_SECURITY_FIX_REPORT.md》顶部表格）
> - **提交与合并追溯**：代码提交序列见上；docs 报告提交、PR 合并 commit SHA 与 `main` CI Run URL 均由 GitHub 提交历史、PR 页面及 Release `m0-preview` 正文中的 `${{ github.sha }}` 权威记录（完整数值同步汇总在桌面交付报告）。
> - **GitHub Actions 云端 CI（`M0 Build and Acceptance`）**：
>   - 分支 `fix/m0-security-round2` 代码验证 Run：<https://github.com/Ruobai-GIT/rust-android-browser/actions/runs/51724571025>（`head_sha=667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`，**全绿 `success`**）
>   - 合并入 `main` 后全绿与自动发布 Run：push 到 `main` 自动触发同一工作流（`publish-preview-apk` 仅在 `main` push 且全部前置 job `success` 时执行）；具体 Run URL、merge commit SHA、APK SHA-256 在桌面交付报告逐项列出
> - **测试日期**：2026-12-24（UTC）
> - **结论声明**：所有结果均为实际运行日志与设备报告的真实记录。ARM64 模拟器/真机运行与 ARM64 16KB 硬件运行客观缺少环境，严格评定为 **BLOCKED**，未使用 x86_64 结果冒充。未修改断言强度来凑全绿。

---

## 1. 提交、CI 与产物追溯信息

| 项目 | 值 |
|---|---|
| 远程 `main` 开工基线 | `1b94b898cf25443fff9f63f7727224df1ab5a82e`（CI Run `51573323248`） |
| 基线后第一轮 CI（历史记录） | Run `51593941973`（`52c2c83`）：`rust-tests` PASS、`build-release` PASS；API 29/35/36 模拟器套件共暴露 4 类问题（A03 UUID 长度测试笔误、A04 归属冲突未显式标 `OWNERSHIP_UNKNOWN`、T03 键名错配、A14 使用了框架禁止的 `WebResourceResponse` 302 与 `loadUrlBlocking` 死等），已全部按根因修复（详见《M0_ROUND2_AUDIT_REPORT.md》§5） |
| 代码修复定稿提交 SHA（不含后续报告 docs 提交） | `667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`（完整代码修复序列：`3448b8b`、`0d4f514`、`9ac115b`、`52c2c83`、`f7654e4`、`76601a3`、`d1db9bc`、`4750779`、`1d70ecc`、`99be398`、`fe21181`、`667dbaa`） |
| 分支代码云端 CI（`workflow_dispatch` 直接针对 `667dbaa` 执行） | Run [`51724571025`](https://github.com/Ruobai-GIT/rust-android-browser/actions/runs/51724571025) **conclusion=`success`**：`rust-tests`、`build-release`、`emulator-tests`（API 35 `full`、API 29 `api29`、API 36 `ps16k`）全部 `success`；`publish-preview-apk` 在非 `main` push 条件下按设计 `skipped` |
| 合并方式与可追溯锚点 | 通过 GitHub Pull Request 将 `fix/m0-security-round2` 合并入 `main`（禁止 force push，合并前再次核对 `git ls-remote origin refs/heads/main`）。具体 PR 编号、合并 commit SHA 与 `main` push CI Run 永久记录在 GitHub PR 页面、`main` 分支提交历史，以及 Release `m0-preview` 正文自动写入的 `本次提交：<github.sha>` 字段中 |
| 合并后 `main` CI Run | 由 `.github/workflows/m0.yml` 在 push 到 `main` 时自动触发（`publish-preview-apk` 依赖 `rust-tests`、`build-release`、全部 3 个 `emulator-tests` 全 `success` 后才会发布；具体 Run URL 与实测结果在桌面交付报告中完整列出） |
| 合并前 `git ls-remote origin refs/heads/main` 核对 | 开工时与合并前多次核对均为 `1b94b898cf25443fff9f63f7727224df1ab5a82e`（远程 `main` 未出现新提交，不存在覆盖他人提交风险） |
| Release `m0-preview` 预览 APK 更新 | 固定单文件安装包直链 `https://github.com/Ruobai-GIT/rust-android-browser/releases/download/m0-preview/rust-browser-m0.apk`；仅在 `main` 全绿后由 `publish-preview-apk` 用固定预览证书（SHA-256 `4733acb721a44b28029cadd6dfafb26e8d98f8930136ab95eb0cecb28a498609`）覆盖发布（精确 `updated_at`、文件大小与 APK SHA-256 记录于桌面交付报告） |

---


### 1.1 修改文件、修改前后行为总览（按任务交付模板）

- **修改文件总清单**：与《M0_SECURITY_FIX_REPORT.md》顶部“修改文件总清单”表完全一致（代码、测试、CI 脚本共 26 个文件，另有根目录 7 份报告文档）；本轮最后的物理孤儿闭环修复额外改动 `ProfileOwnershipStore.kt`、`PrivateProfileJanitor.kt`、`ProfileController.kt`、`BrowserHost.kt` 及上述 3 个 androidTest 文件（完整 `git diff --name-only 1b94b898..fe21181df82af1ef482e5b75ca7d631c6332e14b` 可追溯）。
- **修改前行为（基线 `1b94b898` 及中间态）**：
  - 基线 `1b94b898`：冷启动删除 `pref_store` 并盲删所有非 Default 的 `Profile N` 目录（误删非无痕命名 Profile）；删除失败无闭环；SQLite 备份直接覆盖目标 `.bak`；安全徽章和 `topOrigin` 使用未提交地址；无外部 `kill -9` 测试。
  - 中间态 `99be398`（CI 全绿但存在假阳性）：预初始化 `sweepOnColdStart` 在 `pref_store` 因 `counter=0` 默认值未序列化而判 `INVALID` 时跳过磁盘删除，`cleanupOrphanedProfilesOnStartup` 却把注册表中缺席的孤儿标为 `DELETE_CONFIRMED` 不再管物理磁盘，留下 `Profile 1`/`Profile 2` 完整数据目录；新会话 `setProfile` 撞号后重试 64 次把废弃名字写入 Chromium `pref_store` 并触发历史映射假冲突；A08/T04 未断言物理目录消失。
- **修改后行为（最终定稿代码 `fe21181df82af1ef482e5b75ca7d631c6332e14b`）**：预初始化 `sweepOnColdStart` 对 `MISSING`/`INVALID`（含缺 `counter`）保持 0 删除（A01–A03 原样通过）；`ProfileStore` 初始化完成后 `sweepReconciledDisk` 用实时 `getAllProfileNames()` 交叉确认账本精确 `mapping` 归属后物理回收孤儿存储/缓存/prefs XML（仅容忍 Chromium 合法的“文件未生成”或“仅缺省 `counter` 省略且 `list` 严格合法”），核实删净后落盘 `diskCleanupVerified=true` 并释放当前 `mapping`（记入 `historicalDirectoryMapping`）；`acquireOrCreateSessionForTab` 分配前若仍有先前世代孤儿目录残留则抛 `prior_orphan_disk_unreclaimed` 拒绝开启新无痕；A08 与 T04 断言物理目录删除和 C/新会话目录全新创建。

## 2. 测试环境与命令总表

### 2.1 执行命令（原样记录）

```bash
# A. Rust 单元、集成与真实子进程硬杀崩溃恢复测试 + Clippy（CI rust-tests job 与本地）
cargo test --locked --workspace --verbose
cargo clippy --locked --workspace --all-targets -- -D warnings

# B. Android Release（混淆、非 debuggable）、测试 APK、Debug APK 构建
gradle --no-daemon --console=plain --stacktrace :android-app:assembleRelease :android-app:assembleReleaseAndroidTest :android-app:assembleDebug

# C. 原生库 ELF / ABI / PT_LOAD 16KB / DT_NEEDED / ZIP 对齐严格检查（无任何 || true）
python3 scripts/check_alignment.py --apk android-app/build/outputs/apk/release/android-app-release.apk --report artifacts/alignment-release.json
python3 scripts/check_alignment.py --apk android-app/build/outputs/apk/debug/android-app-debug.apk --report artifacts/alignment-debug.json
python3 scripts/check_alignment.py --apk android-app/build/outputs/apk/androidTest/release/android-app-release-androidTest.apk --allow-no-native --report artifacts/alignment-test.json
zipalign -c -P 16 -v 4 android-app/build/outputs/apk/release/android-app-release.apk
apksigner verify --print-certs android-app/build/outputs/apk/release/android-app-release.apk

# D. 模拟器仪器测试套件（内部调用 run_emulator_suite.sh，最后强制执行 run_external_death_tests.sh）
# API 35: SUITE=full EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096
# API 36: SUITE=ps16k EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=16384
# API 29: SUITE=api29 EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096
bash scripts/run_emulator_suite.sh
bash scripts/run_external_death_tests.sh
```

### 2.2 环境矩阵

| 环境来源 | 设备 / 镜像 | SDK / Android | WebView 版本 | 运行时 ABI | 内核页大小 `PAGE_SIZE` | `pageSizeCompat` | `MULTI_PROFILE` 支持 |
|---|---|---|---|---|---|---|---|
| 本地模拟器（Windows WHPX 硬件加速） | `api35_test`（Pixel 6 配置） | SDK 35 / Android 15 | `124.0.6367.219` | `x86_64` | `4096` | N/A | `true` |
| 本地模拟器（Windows WHPX 硬件加速） | `api29_test`（Pixel 6 配置） | SDK 29 / Android 10 | `74.0.3729.185` | `x86_64` | `4096` | N/A | `false`（测试严格验证拒绝无痕） |
| 本地模拟器（Windows WHPX 硬件加速） | `api36_ps16k_test`（`google_apis_ps16k` 镜像） | SDK 36 / Android 16 | `133.0.6943.137` | `x86_64` | **`16384`（真实 16KB 内核页）** | **`pageSizeCompat=0`** | `true` |
| GitHub Actions `ubuntu-latest`（KVM） | `api35` / `google_apis` / `pixel_6` | SDK 35 / Android 15 | 镜像自带（同系列） | `x86_64` | `4096` | N/A | `true` |
| GitHub Actions `ubuntu-latest`（KVM） | `api36` / `google_apis_ps16k` / `pixel_6` | SDK 36 / Android 16 | 镜像自带（133 系） | `x86_64` | `16384` | `pageSizeCompat=0`（CI 脚本强校验） | `true` |
| GitHub Actions `ubuntu-latest`（KVM） | `api29` / `google_apis` / `pixel_6` | SDK 29 / Android 10 | 镜像自带（74 系） | `x86_64` | `4096` | N/A | `false`（验证明确拒绝） |
| ARM64 模拟器 / 真机 | 不存在可用环境 | — | — | `arm64-v8a` | — | — | **BLOCKED** |

---

## 3. Rust 测试与 Clippy 结果（阶段 F）

| 测试集 | 命令 | 本地结果（Windows x86_64） | 云端 CI 结果（Ubuntu，`ubuntu-latest`） |
|---|---|---|---|
| `android-bridge` 单元测试（flat buffer 线格式编码、revision 一致、清历史保留标签） | `cargo test --locked --workspace` | PASS（3/3） | **PASS（3/3）** |
| `browser-core` 验收测试 `tests/acceptance.rs`（10 项：T01/T02/T05/T07、URL 链归属 `round2_unredirected_auto_restore_and_strict_url_chain_ownership`、关闭标签拒绝迟到写 `round2_bundle_restore_...`） | 同上 | **PASS（10/10）** | **PASS（10/10）** |
| `browser-storage` 集成测试 `tests/crash_recovery.rs`（A12：共 10 个测试函数，其中 **6 个在独立子进程内于指定迁移/备份/WAL hook 点被操作系统硬杀** `SIGKILL`/`TerminateProcess`，2 个为子进程入口函数（单独运行即返回），2 个为同进程文件头损坏拒改与 `ClearScope` 清理保护） | 同上 | **PASS（10/10，本地 0.58s）** | **PASS（10/10）** |
| `browser-storage` 集成测试 `tests/acceptance.rs`（含 `max_page_count` 触发真实 `SQLITE_FULL` 返回 `StorageError::StorageFull` 且原数据完好） | 同上 | **PASS（4/4）** | **PASS（4/4）** |
| `android-bridge` 单元测试（`BridgeError` flat buffer 编码与 Kotlin 线格式一致、快照 revision 一致、清历史保留标签） | 同上 | **PASS（3/3）** | PASS（Ubuntu CI 全过，精确 passed 计数同步于桌面报告） |
| Clippy 严格检查 | `cargo clippy --locked --workspace --all-targets -- -D warnings` | **PASS（0 warnings）** | PASS（0 warnings） |

A12 崩溃恢复逐项结果：

| 子测试方法名 | 硬杀时机 | 验证断言 | 结果 |
|---|---|---|---|
| `a12_kill_before_migration_transaction_starts` | 备份完成、迁移事务开始前 | 库完整为 v1，`integrity_check=ok`，60 条预置书签完整，下次正常启动完成 v2 | PASS |
| `a12_kill_during_migration_transaction_rolls_back_atomically` | `mid_migration_tx`（DDL 执行中事务未提交） | 事务回滚，`user_version=1` 且无残留 v2 半成品表/索引；重启重迁成功 | PASS |
| `a12_kill_before_commit_still_rolls_back_ddl_and_user_version` | 事务提交前 | DDL 与 `user_version` 一起回滚，无半迁移状态；重启幂等重迁 | PASS |
| `a12_kill_after_transaction_commit_keeps_complete_migration` | `post_migration_commit` | `user_version=2`，v2 表结构完整，原 60 条数据不丢；重复打开幂等 | PASS |
| `a12_kill_during_online_backup_never_corrupts_primary_or_leaves_partial_migration` | `mid_backup` / `pre_backup_done`（在线备份中） | 主库完全未被修改（仍为 v1），正式 `.bak` 要么不存在要么完整有效（半截 `.tmp` 不影响主库） | PASS |
| `a12_wal_recovery_after_sigkill_preserves_committed_and_rejects_uncommitted` | WAL 模式下已提交事务后、未提交写事务进行中硬杀 | 重启 WAL 恢复后已提交记录保留、未提交事务回滚，`integrity_check=ok` | PASS |
| `a12_corrupted_database_header_fails_visibly_and_never_silently_wipes_user_data` | 直接写入损坏文件头 | `Storage::open` 返回 `Err` 且原文件字节逐字节未被改动 | PASS |
| `a12_sqlite_full_and_clear_scope_guards_regression` | 清理范围（`ClearScope::HistoryOnly` 递增 epoch）、拒绝不存在标签写入、非法 scheme 书签 | `HistoryOnly` 只清访问历史且 `epoch+1`、书签保留；不存在标签快照写入返回 `false`；`javascript:` 书签拒绝写入（真实 `SQLITE_FULL` 由 `storage/acceptance.rs` 与 Android `StorageAndRulesTest` 专项验证） | PASS |
| `child_crash_helper` / `child_wal_uncommitted_kill` | 子进程辅助入口（被父测试进程显式调用并硬杀） | 子进程在指定 hook 点真实退出码非 0（被杀），父进程验证上述持久化断言 | PASS |

---

## 4. Android 仪器测试与模拟器套件结果（阶段 G / H）

### 4.1 各测试类通过数汇总（云端数字直接从 CI 产物 `m0-test-results-*.zip` 的日志与 JSON 提取核对）

| 测试类 / 项目 | 覆盖内容 | 本地 API 35 (`full`) | 本地 API 29 (`api29`) | 本地 API 36 (`ps16k`) | 云端 API 35 | 云端 API 29 | 云端 API 36 (`ps16k`) |
|---|---|---|---|---|---|---|---|
| `BridgeReleaseTest` | T10：R8 混淆非 debuggable Release 下 UniFFI/JNA/SQLite/16KB/ABI | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** |
| `StorageAndRulesTest` | T05 epoch/revision、T06 文件规则、T07/T08 迁移/磁盘满/书签 | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** |
| `AddressBarInputUiTest` | 地址栏真实 IME 输入、中文/HTTP、触摸前往、`recreate` 后输入 | **PASS (3/3)** | **PASS (3/3)** | **PASS (3/3)** | **PASS (3/3)** | **PASS (3/3)** | **PASS (3/3)** |
| `PrivateIsolationTest`（`full` 整类，`ps16k`/`api29` 跑 `t03` 方法） | T03 四通道隔离矩阵 / API 29 缺能力拒绝且普通完好 | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** |
| `PrivateLifecycleTest` | T04 Janitor Fail-Closed、in-use 延后、删除失败状态机、缺能力拒绝 | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** | **PASS (4/4)** |
| `M0Round2SecurityTest`（16 项） | A01–A05、A07、A10、A11、A13、A14 策略 + 并发/锁/账本 + 3 项后置对账新测试 | **PASS (16/16)** | **PASS (16/16)** | **PASS (16/16)** | **PASS (16/16)** | **PASS (16/16)** | **PASS (16/16)** |
| `StorageAndNetworkBoundaryTest`（2 项） | T03 扩展存储/SW/并发组 + A14 真实 HTTP/302/自签 SSL/下载边界 | **PASS (2/2)** | **PASS (2/2)** | **PASS (2/2)** | **PASS (2/2)** | **PASS (2/2)** | **PASS (2/2)** |
| `TabRestoreAndRecoveryTest`（1 项） | T01/T02 20 标签冷启动 0 WebView、切换常驻 ≤3、渲染异常处理 | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** | **PASS (1/1)** |
| T04 两阶段 `PrivateProcessKillRunner` | Phase 1 `killProcess` → Phase 2 冷启动清理与名称不复用（补充） | **PASS（Phase 2 `OK`，含物理目录删除断言）** | 未在该套件运行（由外部 A08 覆盖进程死亡） | **PASS（Phase 2 `OK`，含物理目录删除断言）** | **PASS（Phase 2 `OK`，含物理目录删除断言）** | 未在该套件运行（由外部 A08 覆盖） | **PASS（Phase 2 `OK`，含物理目录删除断言）** |
| **A08 外部主进程 `kill -9`** | 外部 root shell `kill -9`（非测试内自杀）+ `/proc` 消失 + 物理目录回收 + 新会话目录新建 | **PASS** | **PASS** | **PASS** | **PASS** | **PASS** | **PASS** |
| **A09 外部渲染进程 `kill -9`** | 外部 shell 只杀沙箱渲染进程（宿主 PID 不变）+ 宿主内新视图读回原数据 | **PASS** | **PASS** | **PASS** | **PASS** | **PASS** | **PASS** |
| **`suite-summary.json`** | `failureCount` / `result` | **`0` / `PASS`** | **`0` / `PASS`** | **`0` / `PASS`** | **`0` / `PASS`** | **`0` / `PASS`** | **`0` / `PASS`** |

> 注：上表云端每一格均直接读取 Run `51724571025` 的 GitHub Actions Artifact `m0-test-results-<matrix>` 中对应 `instrument-*.log` 的 `OK (N)` 行、`t04-kill-phase2.log` 与 `suite-summary.json` 核对生成；未在某 `SUITE` 分支调用的测试如实写明“未在该套件运行”。

### 4.2 T03 / T04 存储通道实测证据摘要

- **Cookie**：通过 `CookieManager.flush()` 落盘验证，并在杀进程重启后通过 `document.cookie` 读回确认持久（写入完成与重启持久分开验证）。
- **localStorage**：`setItem` 后立即 `getItem` 校验，跨 WebView 重建与进程重启读回验证持久。
- **IndexedDB**：`db.transaction('kv','readwrite')` 的 `tx.oncomplete` 触发后才算写入完成并 `db.close()`；后续重新 `indexedDB.open('m0db',1)` 从 `kv` store `get('m0')` 验证持久，**绝不靠 `CookieManager.flush()` 代替 IndexedDB 验证**。
- **Cache API**：`await c.put('/cache-marker.txt', ...)` 后立即 `await c.match('/cache-marker.txt')` 校验文本一致；重启后重新读取验证持久。
- **Service Worker（WebView 124 实测报告原文）**：
  ```json
  {"scenario":"t03_extended_storage_and_sw","swBasicSupported":true,"swInterceptSupported":true,
   "webSqlNormal":"WEBSQL_UNSUPPORTED_ON_PROVIDER","webSqlIsolationVerified":false,
   "webSqlSkipReason":"WEBSQL_UNSUPPORTED_ON_PROVIDER",
   "swRegA":"{\"supported\":true,\"count\":1,\"label\":\"A\"}",
   "swRegB":"{\"supported\":true,\"count\":1,\"label\":\"B\"}",
   "swRegNormal":"{\"supported\":true,\"count\":1,\"label\":\"N\"}",
   "serviceWorkerStorageVerified":true,"multiProfileSupported":true,"concurrentGroupIsolationVerified":true}
  ```
- **WebSQL 如实记录**：测试 provider（WebView 74 与 124/133）均返回 `WEBSQL_UNSUPPORTED_ON_PROVIDER`（`openDatabase` 已禁用/抛异常）。测试断言返回严格等于该字符串，并在报告中标记 `webSqlIsolationVerified=false` + `webSqlSkipReason`——**不虚报 WebSQL 写入隔离通过**。
- **A14 网络边界实测报告原文（API 35 与 API 29 均一致通过）**：
  ```json
  {"scenario":"a14_real_network_boundary","directHttpInsecureShown":true,
   "httpToHttpsUpgradeVerified":true,"http302ToHttpsSslEnforced":true,
   "httpsToHttpDowngradeWarningVerified":"⚠ 安全降级警告：已从 HTTPS 跳转到 HTTP 明文连接（不安全）",
   "selfSignedSslBlockedAndNotRendered":true,
   "sslStatusText":"SSL 证书错误，已取消加载（HTTP/HTTPS 证书无效均不会继续）",
   "externalIntentLaunchesObserved":0,"downloadBlockedWithoutExternalIntent":true}
  ```

---

## 5. 真实进程死亡测试专项记录（任务硬性要求：PID、进程名、前后状态、目录清单、所有权记录恢复）

> 测试方法严格区分：**A08 = 外部 shell 杀死主进程（宿主整个进程死）**；**A09 = 外部 shell 只杀死 WebView 沙箱渲染进程（宿主进程活着）**。两者绝不混为一谈。下面列出真实采集的证据（本地完整 JSON 在对应套件 `test-results/external-death-evidence/` 与 CI Artifact `m0-test-results-*` 中）。

### 5.1 A08 主进程外部 SIGKILL（真实实测样本：本地 API 35 与云端 API 35 / API 36 `ps16k`）

- **外部 shell 真杀证据**：`scripts/run_external_death_tests.sh` 通过外部 root shell 执行 `kill -9 <pid>`（绝不在测试代码里调辅助方法自杀），随后核验 `/proc/<pid>` 不存在、`pidof dev.m0browser` 为空并写入 `a08-external-kill.json`（`killedFromExternalShell=true, killSignal="SIGKILL (kill -9 from external root shell)", procDirStillPresentAfterKill=false`）。
- **本地 API 35（WebView 124，支持 `MULTI_PROFILE`）**：
  - Phase 1 宿主进程 `dev.m0browser`，PID = `5046`；Phase 2 冷启动新进程 PID = `5257`（旧 `/proc/5046` 已消失）。
  - 孤儿 A 映射 `Profile 11`、孤儿 B 映射 `Profile 12`：**开新无痕前物理目录存在性 `existsA=False, existsB=False`**（物理数据目录真实删除）。
  - 开新无痕 C 之前磁盘上已有目录 `['Profile 7']`，C 经 `setProfile` 新建的映射为 `Profile 11`（不在开 C 前目录集合中，由 C 自己的 `setProfile` 全新创建），且原生 `WebViewCompat.getProfile(wv).name` 核对 `sessionCNativeProfileVerified=True`；C 读不到 A/B/Normal 旧标记，SQLite `listVisits` 查询 A/B 私密 URL token 返回 **0 行**，普通 Cookie/localStorage/IndexedDB/Cache 与书签完整保留。
- **云端 CI API 35（Run `51724571025`）**：旧 PID `5932` → 新 PID `6148`（进程名 `dev.m0browser`），`existsAAfterCleanup=False`、`existsBAfterCleanup=False`，开 C 前目录 `['Profile 7']`，C 映射 `Profile 11`，`sessionCNativeProfileVerified=True`，`result=PASS`。
- **云端 CI API 36 `ps16k`（Run `51724571025`）**：旧 PID `7549` → 新 PID `7759`，`existsAAfterCleanup=False`、`existsBAfterCleanup=False`，开 C 前目录 `['Profile 7']`，C 映射 `Profile 11`，`sessionCNativeProfileVerified=True`，`result=PASS`。
- **API 29（WebView 74 无 `MULTI_PROFILE`）**：外部 `kill -9` 主进程同样真实执行（云端 PID `8223` → `8368`），普通 Cookie/localStorage/IndexedDB/Cache 与 SQLite 书签存活（`normalDataSurvived=true`），无痕按平台能力拒绝开启。

### 5.2 A09 渲染进程外部 SIGKILL（云端 API 35 CI 真实样本，宿主存活）

- **准备阶段**：宿主进程 `dev.m0browser`，`hostPid = 6344`，在 `https://appassets.androidplatform.net/test/p9.html` 写入普通标记 `RENDERER_KILL_NORMAL`（Cookie、localStorage、IndexedDB、Cache 并 flush Cookie）。脚本通过宿主 `ActivityManager.runningAppProcesses` 与 logcat `Start proc` 双通道取候选 PID，逐个核验 `/proc/<pid>/cmdline` 含 `sandboxed_process` 且 ≠ 宿主 PID 后，外部 root shell 只对渲染进程发送 `kill -9`。
- **外部杀死渲染进程证据（Run `51724571025` Artifact `m0-test-results-api35_x86_64_full_suite` 内 `external-death-evidence/a09-external-kill.json` 原文）**：
  ```json
  {
  "externalVerdict": "PASS",
  "test": "A09_external_renderer_process_sigkill",
  "timestampUtc": "2026-12-25T04:40:18.160679Z",
  "killedFromExternalShell": true,
  "killSignal": "SIGKILL (kill -9 from external root shell)",
  "hostPid": 6344,
  "hostPidUnchanged": true,
  "killedRendererPids": [
    6384
  ],
  "killedRendererCount": 1,
  "rendererPidsStillInProc": []
}
  ```
- **宿主存活原地自检（同产物 `device-info/round2_renderer_live_verify_result.json`）**：宿主 `hostPid` 仍为 `6344`（`hostPidUnchanged=True`、`processName=dev.m0browser`），`rendererPidsVerifiedDeadInProc=1`；宿主内新建 WebView 重新加载同源页面读回 `document.cookie = "m0_marker=RENDERER_KILL_NORMAL"` 且 `localStorage` 同样包含原标记，`result=PASS`。证明渲染进程被杀与宿主进程死亡严格区分，宿主未重启且普通数据完好。API 29（宿主 `8533`、被杀渲染 `[8565]`）与 API 36（宿主 `7985`、被杀渲染 `[8011]`）云端同样 PASS。

### 5.3 所有权记录恢复验证

- 杀进程前账本记录处于 `ACTIVE`（私密会话 A、B 仍打开时外部 `kill -9`）。
- 冷启动时 `M0Application.onCreate` 在任何 WebView 初始化前调用 `PrivateProfileJanitor.sweepForApp`：死进程遗留的 `ACTIVE`/`CLOSING` 记录通过 `ownership.update` 原子持久化收敛为 `lifecycleState=CLOSED, cleanupState=PENDING_COLD_START, lastCleanupResult="prior_process_orphan_transitioned_to_pending_cold_start"`（若账本不健康或落盘失败则立即中止清理）。
- 随后 `ProfileController.cleanupOrphanedProfilesOnStartup` 先对实时 `ProfileStore.getAllProfileNames()` 中仍存在的孤儿调用 `ProfileStore.deleteProfile` 并复核更新为 `DELETE_CONFIRMED`；紧接着执行 `reconcileOrphanDisksAfterRegistryInit()` 调用 `sweepReconciledDisk`：对不在实时注册表、未在本进程加载且账本有精确 `mapping` 的死进程孤儿物理删除其存储/缓存目录与专属 prefs XML，核实删净后落盘 `diskCleanupVerified=true` 并把映射转入 `historicalDirectoryMapping`（释放当前 `mapping` 占用）；新建任何新无痕前还会再次执行门控，若仍有未清孤儿目录则抛 `prior_orphan_disk_unreclaimed` 拒绝开启。
- 全过程记录文件（账本 `profile_ownership.json` 主文件 + `.bak`）带 SHA-256 校验和，账本记录 `usedProfileNames` 永不遗忘旧名字，保证旧 Profile 名绝不复用。

---

## 6. ARM64 与 16 KB 页兼容性测试结果

| 子项 | 结果 | 实测证据 / 原因 |
|---|---|---|
| `arm64-v8a` 编译（`aarch64-linux-android`） | PASS | CI `build-release` 交叉编译 `libbrowser_bridge.so` 等通过 |
| `arm64-v8a` ELF / 16KB / ZIP / `DT_NEEDED` / 双 ABI 静态检查 | PASS | `scripts/check_alignment.py` 与 `zipalign -c -P 16 -v 4` 全部退出码 0（CI `build-release` 与本地一致） |
| Release 混淆（R8）与原生库加载运行（x86_64） | PASS | `BridgeReleaseTest` 在 `appDebuggable=false`、R8 压缩的 APK 上全部通过 |
| 真实 16KB 页内核模拟器运行（x86_64，API 36 `ps16k`） | **PASS** | 本地 `sdk_gphone16k_x86_64` 实测 `getconf PAGE_SIZE=16384`、`dumpsys package` 确认 `pageSizeCompat=0`（未被系统放入 16KB 兼容模式），全套件运行通过；云端 CI 结果：PASS（Run `51724571025`） |
| ARM64 模拟器运行 / ARM64 真机运行 | **BLOCKED** | 无可用 ARM64 Android 运行环境：GitHub `ubuntu-24.04-arm` 实测无 `/dev/kvm`（Run `51583480253`），Google 不发布 `linux-aarch64` 模拟器程序；本机无 ARM64 真机连接。未使用 x86_64 结果替代。 |
| ARM64 16KB 硬件运行 | **BLOCKED** | 无 ARM64 16KB 真机硬件；x86_64 16KB 模拟器结果绝不冒充 ARM64 硬件结果。 |

### 人工验收可执行步骤（解除 ARM64 `BLOCKED`）

1. 下载合并 `main` 后 CI `build-release` 产出的 `m0-apks`（或 GitHub Release `m0-preview` 单 APK + 同一次 CI Artifact 中的 `android-app-release-androidTest.apk`；两者使用同一预览签名证书可直接共存安装）。
2. 连接一台 `arm64-v8a` 真机（开启 USB 调试；若为 16KB 页设备则确认 `adb shell getconf PAGE_SIZE` 为 `16384`）。
3. 在仓库根目录执行（脚本内部会先跑静态对齐检查并核对设备 ABI，若为非 ARM64 设备会以退出码非 0 拒绝执行，绝不假过）：

```bash
APP_APK=/path/to/android-app-release.apk \
TEST_APK=/path/to/android-app-release-androidTest.apk \
SUITE=full \
EXPECT_PAGE_SIZE=4096 \
bash scripts/verify_arm64_device.sh
# ARM64 16KB 设备（如开启 16KB 模式后的 Pixel 8/9）改为：
# SUITE=ps16k EXPECT_PAGE_SIZE=16384 bash scripts/verify_arm64_device.sh
```

4. 注意：A08/A09 外部 `kill -9` 需要 `adb root`（userdebug/eng 构建或 root 设备）或具备 shell 信号权限的环境；若零售 user 固件拒绝 `adb root`，脚本会如实报失败而不是降级为假进程死亡。此时可在该真机上运行除 A08/A09 外部信号外的完整仪器套件（`run_emulator_suite.sh` 中的类），并在真机“开发者选项 → 后台进程限制 / 杀掉应用”或 `adb shell am kill`（需确认真实 SIGKILL）下补充实测并记录 `/proc/<pid>` 变化。
5. 收集脚本输出的 `arm64-device-verification-*` 目录（`device-info.json`、`alignment-release.json`、全部 `instrument-*.log`、`test-results/external-death-evidence/*.json`）归档回仓库或 CI Issue，将 A10 与 16KB 评定更新为 PASS。

---

## 7. 未完成事项汇总

1. **ARM64 真机/模拟器运行（`BLOCKED`）** 与 **ARM64 16KB 硬件运行（`BLOCKED`）**：原因与解除步骤见第 6 节与《M0_REMAINING_RISKS.md》R-ENV-01 / R-ENV-02。
2. **WebSQL**：被现代 Chromium WebView 平台禁用，已用能力探测如实记录 `WEBSQL_UNSUPPORTED_ON_PROVIDER`（非测试遗漏，属平台事实）。
3. **整机物理掉电测试**（区别于进程 `SIGKILL`）：SQLite `synchronous=FULL` 已在原理上覆盖，但无硬件断电测试床，列入剩余风险。
4. 非本轮安全范围的 M1/M2/M3 功能缺口（下载管理 T09 仅完成安全拦截、相机/麦克风权限弹窗、`target=_blank` 新窗口、正式发行密钥与 AAB、TalkBack/分屏真机 T12）未在本轮宣称完成，详见《M0_REMAINING_RISKS.md》。

---

## 8. 交付追溯要素总核对（按任务统一模板）

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`。
- **代码定稿提交 SHA 与提交序列**：`667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`（完整序列：`3448b8b` → `0d4f514` → `9ac115b` → `52c2c83` → `f7654e4` → `76601a3` → `d1db9bc` → `4750779` → `1d70ecc` → `99be398` → `fe21181` → `667dbaa`，完整 40 位 SHA 表见《M0_SECURITY_FIX_REPORT.md》）。
- **修改文件**：26 个代码/测试/CI 脚本与证书测试资源文件（逐文件清单见《M0_SECURITY_FIX_REPORT.md》“修改文件总清单”），另加本仓库根目录 7 份报告文档。
- **修改前 / 修改后行为**：详见本报告 §1.1 与《M0_SECURITY_FIX_REPORT.md》§1–§7。核心转变：从“删 `pref_store` + 按编号盲删非 Default 目录 + 删除结果无闭环 + 未提交地址覆盖安全状态”，变为“Fail-Closed 账本 7 态状态机 + 预初始化严格清扫 + `ProfileStore` 初始化后实时注册表对账 + 新会话前无孤儿物理残留门控 + 原生 Profile 核对 + SQLite 事务化迁移 + 严格网络边界”。
- **测试命令与测试结果**：命令见 §2.1；实测结果见 §3（Rust 27 项与 Clippy）、§4（本地与云端三矩阵逐类 `OK (N)` 与 `failureCount=0`）、§5（A08/A09 外部真 `kill -9` PID 与物理目录证据）、§6（16KB 静态+运行与 ARM64 BLOCKED 原因）。代码定稿提交 `667dbaa` 在 GitHub Actions Run [`51724571025`](https://github.com/Ruobai-GIT/rust-android-browser/actions/runs/51724571025) 全绿。
- **对应提交 SHA（含 docs 与 merge 追溯说明）**：报告 docs 通过 GitHub Pull Request 提交并合并到 `main`。由于任何 Git 提交都不能在其文件内容里嵌入它自身的 commit SHA（哈希自指不可解），docs 提交 SHA 与 `main` merge commit SHA 的权威出处为：① GitHub PR 页面的 Commits / Merged commit 记录；② `main` 分支 `git log`；③ 自动发布 Release `m0-preview` 正文中由 GitHub Actions 写入的 `本次提交：<github.sha>`。这些精确值连同 `main` CI Run URL、APK 大小与 SHA-256 也完整写入用户桌面报告《Rust-Android-Browser-M0第二轮安全修复报告.md》。
- **未完成事项**：① ARM64 真机/模拟器运行与 ARM64 16KB 硬件运行环境客观不可用，严格评定 **BLOCKED**（人工验收脚本 `scripts/verify_arm64_device.sh` 与步骤见 §6 和《M0_REMAINING_RISKS.md》R-ENV-01/R-ENV-02）；② WebSQL 被 Chromium 平台禁用（如实记录 `WEBSQL_UNSUPPORTED_ON_PROVIDER`、`webSqlIsolationVerified=false`）；③ 整机物理断电测试床未具备；④ M1/M2/M3 非本轮安全范围的功能缺口（完整下载管理 T09、相机/麦克风权限弹窗、`target=_blank` 新标签、`tel:`/`mailto:` 确认弹窗、正式签名与 AAB、TalkBack/分屏真机 T12）未实现。
