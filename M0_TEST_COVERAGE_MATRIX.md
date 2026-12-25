# M0 第二轮测试覆盖矩阵（A01–A14 与全面回归）

> - **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（基线 CI Run `51573323248`）
> - **目标分支**：`fix/m0-security-round2`
> - **被测代码提交 SHA**：见《M0_REGRESSION_REPORT.md》中的实际 CI Run 与 `head_sha`（本文件在阶段 J 定稿时填入精确 SHA 与真实通过数量）
> - **严格纪律**：本矩阵不使用“理论覆盖”代替实测。凡是因环境限制未能在真实 ARM64 硬件或 ARM64 模拟器上运行的项目，一律标 **BLOCKED**；模拟器不具备 `MULTI_PROFILE` 能力的 API 29 上，该能力本身被真实测试为“明确拒绝且普通浏览正常”。

---

## 1. 任务编号映射说明（原需求部分文本截断处推断）

原始任务消息中测试编号表部分文字被截断，A01–A14 的对应关系按保留的关键字与上下文还原如下（并在报告中明确披露推断依据）：

| 编号 | 原始残留文本 | 本任务采用的明确含义 | 是否推断 |
|---|---|---|---|
| A01 | `A`（第一行编号残片）+ 上下文 `pref_store 缺失` | **`pref_store` 缺失**（Fail-Closed，禁止目录清理） | 上下文明确 |
| A02 | `A02`（或第二行 `A`）+ `pref_store 损坏` | **`pref_store` 损坏**（JSON 语法损坏、尾随垃圾、非对象根节点） | 上下文明确 |
| A03 | `A03 、 Profile 映射不完整`（另含字段缺失、`counter` 损坏） | **`profile.list` 映射不完整 / JSON 字段缺失 / `profile.counter` 缺失或类型损坏** | 上下文明确 |
| A04 | `A04`（紧跟的截断行 `Profile 保护`，结合前文 Default 保护） | **`Default` 与非私有命名 Profile 保护（含符号链接攻击）** | 依据前文保护规则补全 |
| A05 | `A05 、 多无痕会话并发` | **多无痕会话并发隔离与独立状态机**（本类含多 Profile 并发状态机用例；另在 Janitor 测试中加入 `profile.counter` 与未知 WebView 版本门禁） | 上下文明确 |
| A06 | `A06`（截断为 `...ile 删除失败`） | **`Profile` 删除失败**（false 仍在列表、非 in-use 异常累计阈值暂停、in-use 延后到冷启动） | 由 `ile 删除失败` 明确推断 |
| A07 | `A07 、 Activity 重建` | **Activity 重建（`ActivityScenario.recreate()`）后 Profile 绑定保持且无重复 WebView** | 上下文明确 |
| A08 | `A08 、 ... 死亡`（结合第四节“主进程真正终止”） | **主进程真实终止（外部 shell `kill -9` 真杀主进程，非测试内自杀辅助方法）** | 结合第四节补全 |
| A09 | `A09 、 真实 WebView 渲染进程死亡` | **真实 WebView 沙箱渲染进程死亡（外部 shell 精确获取渲染 PID 并 `kill -9`，宿主 PID 不变）** | 上下文明确 |
| A10 | `A10` + 第五节 `ARM64 运行` | **ARM64 运行**（ABI/ELF/加载/原生运行） | 结合第五节推断 |
| A11 | `A11`（紧跟 `16 KB 页面环境`） | **16 KB 页面环境**（ELF PT_LOAD、ZIP 对齐、真实 16KB 运行时 `PAGE_SIZE` 与 `pageSizeCompat=0`） | 上下文明确 |
| A12 | `A12`（结合第八节 SQLite 故障恢复） | **SQLite 崩溃恢复**（迁移前/中/提交前后/备份中/WAL 中子进程硬杀） | 结合第八节推断 |
| A13 | `A13 、 迟到导航回调` | **迟到导航回调**（旧轮次 `onPageStarted`/`commit`/`title` 不得覆盖新导航） | 上下文明确 |
| A14 | `...TPS 安全边界测` | **HTTPS / 网络协议安全边界测试**（HTTP、HTTPS→HTTP 降级、HTTP→HTTPS、SSL 错误、外部协议、JS 导航、下载） | 由 `TPS 安全边界测` 推断 |

> **A05 编号特殊说明**：任务原表 `A05| 多无痕会话并发` 在草稿中归属明确。为避免漏测，多无痕并发既有模拟状态机测试（`concurrentIndependentSessions...`）也有真实多 Profile 并发存储隔离测试（`StorageAndNetworkBoundaryTest.t03_extended_storage...`）。未知 WebView 版本与 `counter` 回滚测试同样作为独立 `@Test` 执行，不因编号合并而删减。

---

## 2. A01–A14 逐项覆盖矩阵

> **图例**：`PASS (N)` 表示该环境实际运行 N 个测试方法/场景且全部通过（非测试辅助方法模拟，外部 A08/A09 由 shell `kill -9` 真杀 OS 进程）。`N/A` 表示测试自身验证的能力在该平台客观不存在（如 API 29 无 `MULTI_PROFILE`），测试已转为严格验证“拒绝开启无痕 + 普通浏览完好”并通过。本地与云端最终验收均运行包含提交 `667dbaa`（完整 SHA `667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`；核心生产逻辑在 `fe21181` 落地，`667dbaa` 将沙盒对账测试的 WebView 版本显式固定为已验证的 133 并新增 WebView 74 拒删断言）的最终修复代码树。历史说明：`99be398`（Run `51611490930`）虽显示 CI 全绿，但独立复核抓取其设备目录快照证实存在 `pref_store` 缺省 `counter` 下物理孤儿目录残留的假阳性，该缺陷已由 `fe21181` 修复并加严断言（测试跨版本确定性在 `667dbaa` 完善）（详见《M0_ROUND2_AUDIT_REPORT.md》R2-P1-13）。

| 编号 | 测试目标 | 测试类 / 方法 / 脚本 | 本地 API 35 (full, WV 124) | 本地 API 29 (api29, WV 74) | 本地 API 36 (ps16k, 16KB, WV 133) | 云端 GitHub CI（`667dbaa`，Run `51724571025`） | 核心严格断言摘要 |
|---|---|---|---|---|---|---|---|
| A01 | `pref_store` 缺失禁止目录清理 | `M0Round2SecurityTest#a01_prefStoreMissingForbidsAllDirectoryDeletion` | PASS (full) | PASS (api29) | PASS | PASS（`M0Round2SecurityTest` `OK (16)`，16 项全过） | `prefStoreStatus == MISSING`；`manualDiskSweepAllowed == false`；删除 0 项；`Profile 4` 与 `Default/Cookies` 字节不变 |
| A02 | `pref_store` 损坏禁止目录清理 | `M0Round2SecurityTest#a02_corruptPrefStoreNeverDeletesAnyProfile`（4 组损坏样本） | PASS (full) | PASS (api29) | PASS | PASS（`M0Round2SecurityTest` `OK (16)`，16 项全过） | 每组 `status == INVALID`、删除 0 项、`Profile 5/blob.txt` 保留、`pref_store` 未被删除或改名 |
| A03 | Profile 映射不完整 / 字段缺失 / `counter` 损坏 | `M0Round2SecurityTest#a03_missingFieldsCounterCorruptionAndWrongTypesAreRejected`（14 种非法样本 + 合法对照） | PASS (full) | PASS (api29) | PASS | PASS（`M0Round2SecurityTest` `OK (16)`，16 项全过） | 14 种非法样本全部 `INVALID` 且 0 删除、保护目录文件保留；正样本 `counter == 7` 且 `nonPrivatePaths` 精确匹配 |
| A04 | Default、非私有 Profile、符号链接与归属冲突保护 | `a04_defaultNonPrivateNamedAndSymlinkAttacksNeverDeleteProtectedData` + `diskCleanupSurvivesRegistryConfirmedAndUnflushedPrefStoreRollback` | PASS (full) | PASS (api29) | PASS | PASS（`M0Round2SecurityTest` `OK (16)`，16 项全过） | 归属冲突显式持久化粘性 `OWNERSHIP_UNKNOWN` 且不可洗白；符号链接只删链接自身，`Default/Cookies` 不变；`DELETE_CONFIRMED` 未核验物理残留被清理，`Profile 9` 非私有目录与 `Default` 完整保留 |
| A05 | 多无痕会话并发隔离与账本/锁/版本门禁 | `concurrentIndependentSessions...`、`ledgerCorruption...`、`concurrentLockBusy...`、`a05_counterSemantics...` + `StorageAndNetworkBoundaryTest#t03_extended...` | PASS（多 Profile 并发四通道 + SW） | PASS（明确拒绝无痕 + 状态机并发与保护全过） | PASS / PASS（多 Profile 并发四通道 + SW） | PASS（状态机 `OK (16)` + `StorageAndNetworkBoundaryTest` `OK (2)`） | 并发组 A/B 不同 Profile 名；同组共享、跨组四通道互不含对方标记；关闭 A 后 B/Normal 完好；未入账目录、`ACTIVE` 记录、账本损坏、锁占用、未知 WebView 版本全部 0 删除 |
| A06 | Profile 删除失败与恢复记录 | `PrivateLifecycleTest#t04_simulatedDeleteFailureQueuedRetriedAndNeverReused`、`t04_inUseIllegalStateDefersToColdStartWithoutPausingOrReusingNames` | PASS (`PrivateLifecycleTest` 4/4) | PASS (`PrivateLifecycleTest` 4/4) | PASS（4/4） | PASS（`PrivateLifecycleTest` `OK (4)`） | `false` 仍在列表 → `DELETE_FAILED` + `ClosedSessionPendingRetry`（绝不判 `AlreadyAbsent`）；同一名字 3 次非 in-use `IllegalStateException` → 暂停新无痕；in-use 异常 6 次不暂停转 `PENDING_COLD_START`；名称不复用 |
| A07 | Activity 重建 Profile 绑定一致且无重复 WebView | `M0Round2SecurityTest#a07_activityRecreationPreservesCorrectProfileBindingWithoutDuplicateWebView` | PASS（真实 `recreate` + 原生 Profile 校验） | PASS（显式断言无 `MULTI_PROFILE` 并记录） | PASS | PASS（`OK (16)`） | 新旧 Host 不同；旧 Host `liveWebViewCount()==0`；该私有 tab 存活 WebView 恰好 1 个；原生 `WebViewCompat.getProfile(wv).name` 与 `inst.profileName` 均等于原 `profName`；`ROTATION_PRIVATE_MARK` 存在；关闭后 `CLOSED` |
| A08 | 主进程真实终止（外部 `kill -9`）与冷启动恢复 | `scripts/run_external_death_tests.sh` A08 + `Round2RealDeathRunner` phase 1/2 + `PrivateProcessKillRunner` | PASS（`kill -9` 外部主进程 + T04） | PASS（外部 `kill -9` 主进程） | PASS（外部 kill -9 + 账本/目录恢复） | PASS（外部 `kill -9`：PID `5932`→`6148`，`existsA=False`、`existsB=False`，C 目录 `Profile 11` 开前不存在，原生 Profile 核对 `True`） | 外部 root shell `kill -9` 后 `/proc/<pid>` 消失且 `pidof` 为空；新 PID ≠ 旧 PID；普通 Cookie/localStorage/IndexedDB/Cache 与 SQLite 书签完好；**物理断言加严**：开新无痕 C 之前孤儿 A/B 的 `mapping` 数据目录与缓存目录物理上均不存在且 `diskCleanupVerified=true`（非 `OWNERSHIP_UNKNOWN` 时）；开 C 前磁盘 `Profile *` 快照不含 C 最终 `mapping`；`WebViewCompat.getProfile(wv).name == profC`；新无痕不含 A/B 秘密标记且 SQLite 历史查询秘密 token 为 0 行 |
| A09 | 真实 WebView 渲染进程死亡（宿主存活） | `scripts/run_external_death_tests.sh` A09 + `Round2RealDeathRunner` `renderer_hold` 存活进程原地验证 | PASS（渲染 PID 真死、宿主不变、数据可读） | PASS（同上） | PASS（渲染真死、宿主不变、数据可读） | PASS（外部 `kill -9` 渲染 PID `[6384]` 后 `/proc` 消失，宿主 PID `6344` 不变且新视图读回原 Cookie/localStorage） | 渲染 PID（`cmdline` 含 `sandboxed_process`）被杀后 `/proc` 消失；宿主 `hostPid` 不变；宿主内新视图读取原 Cookie 与 `localStorage` 均包含原标记；输出 `round2_renderer_live_verify_result.json` |
| A10 | ARM64 运行 | `scripts/check_alignment.py`（静态 ARM64 ELF）+ `scripts/verify_arm64_device.sh` + `M0Round2SecurityTest#a10_a11_...` | 静态 PASS / ARM64 运行 `BLOCKED` | 静态 PASS / ARM64 运行 `BLOCKED` | 静态 PASS / ARM64 运行 `BLOCKED` | 静态 PASS / ARM64 运行 **BLOCKED** | 静态：`arm64-v8a` 所有 `.so` ELF64 `e_machine == 183`、`abi_match=true`、`DT_NEEDED` 闭包完整；运行：无 ARM64 模拟器或 ARM64 真机环境（附一键真机脚本，拒绝非 `arm64-v8a` 环境运行） |
| A11 | 16 KB 页面环境 | `scripts/check_alignment.py` + CI `zipalign -c -P 16` + `BridgeReleaseTest(expectPageSize=16384)` + `pageSizeCompat=0` 检查 + `a10_a11_...` | 16KB 静态对齐 PASS（内核页 4096） | 16KB 静态对齐 PASS（内核页 4096） | **PASS（真 16KB 内核页 16384 + `pageSizeCompat=0` 运行）** | 16KB 静态对齐与 `zipalign -P 16` PASS；云端 API 36 `ps16k` 真 16KB 页运行 `pageSizeCompat=0` 且套件 `failureCount=0`（**ARM64 16KB 硬件仍 BLOCKED**） | 所有 64 位 `.so` `p_align >= 16384`、同余、ZIP STORED 16KB 偏移、`DT_NEEDED` 闭包通过；x86_64 API 36 `ps16k` 模拟器 `getconf PAGE_SIZE=16384` 且 `pageSizeCompat=0`；ARM64 16KB 硬件无环境不虚报 |
| A12 | SQLite 崩溃恢复 | `rust/storage/tests/crash_recovery.rs`（10/10 函数 PASS，其中 6 项在独立子进程指定 hook 点被 OS 硬杀后验证主进程重开恢复）+ `StorageAndRulesTest` T08（含真实 `SQLITE_FULL`） | `StorageAndRulesTest` 4/4 PASS；Rust 本地 host `crash_recovery` 10/10 PASS | `StorageAndRulesTest` 4/4 PASS | 4/4 PASS | Rust `rust-tests` + `rust-tests` clippy **PASS** | 迁移前/中/提交前后/备份中/WAL 未提交硬杀后 `integrity_check` 正常、`user_version` 为合法 1 或 2、无半截 DDL、60 条书签完整、`.bak` 有效且重开幂等；文件头损坏返回 `Err` 不改写原文件；`SQLITE_FULL` 类型化报错 |
| A13 | 迟到导航回调与 URL 链归属 | `M0Round2SecurityTest#a13_lateNavigationCallbacksAndTitlesNeverOverwriteNewNavigation` + Rust `acceptance.rs` | PASS | PASS | PASS | PASS（`M0Round2SecurityTest` `OK (16)`，16 项全过） | 旧轮 `onPageStarted` `dispatch=false`、commit/title 不改写新导航；同轮服务端 302 后续 `onPageStarted`（`c.test/final`）正确归入当前 `seq` 的重定向 hop，而旧轮 `a.test/slow` 迟到 start 被拒绝；Rust `confirmedUrl` 与 title 保持最新轮 |
| A14 | HTTPS / 网络协议安全边界 | `M0Round2SecurityTest#a14_networkSecurityBoundarySslCancelAndExternalSchemes` + `StorageAndNetworkBoundaryTest#a14_real_network_...` + `AddressBarInputUiTest` | PASS (`StorageAndNetworkBoundaryTest` 2/2) | PASS (`StorageAndNetworkBoundaryTest` 2/2) | PASS（2/2） | PASS（`StorageAndNetworkBoundaryTest` `OK (2)` 与 `AddressBarInputUiTest` `OK (3)` 在 API 29/35/36 全过） | HTTP 明文真实渲染但带不安全徽章；HTTP 页手势点击升级到 HTTPS 后 `webView.url`/`confirmedUrl`/`HTTPS 加密连接` 三者一致；服务器 302 跳自签 HTTPS 仍被 `handler.cancel()` 拦截不渲染不标安全；HTTPS→HTTP 显示含“降级”警告；非 http(s) 协议全拦截；JS 外部协议与下载外部 Intent 启动增量均为 0 |

| 补充 R2-DISK-1 | 后置注册表对账容忍 `counter` 默认值省略但绝不放宽预初始化门禁 | `M0Round2SecurityTest#reconciledDiskSweepHandlesMissingDefaultCounterWithoutWeakeningColdStartGate` | PASS | PASS | PASS | PASS（`M0Round2SecurityTest` `OK (16)`） | 同一缺 `counter` 的 `pref_store`：先断言 `sweepOnColdStart` 返回 `INVALID` 且 0 删除；再断言 `sweepReconciledDisk` 只删孤儿 `Profile 5`（存储+缓存），未入账 `Profile 6` 与 `Default` 完好，`pref_store` 字节不变，`historicalDirectoryMapping` 保留；仍在实时注册表的记录拒删；5 种 JSON/`list`/`counter` 损坏样本 0 删除；未知 WebView 版本 0 删除 |
| 补充 R2-DISK-2 | 已核实物理删除的历史记录不阻碍未来编号复用 | `M0Round2SecurityTest#diskVerifiedHistoricalRecordsNeverBlockFutureRecycledDirectoryNumbers` | PASS | PASS | PASS | PASS（`M0Round2SecurityTest` `OK (16)`） | 历史 `diskCleanupVerified=true` 记录不再产生争用，未来复用 `Profile 3` 的真实孤儿记录不会被误标 `OWNERSHIP_UNKNOWN` 且目录被正常清除；历史记录保持 `DELETE_CONFIRMED` 与 `diskCleanupVerified=true` |
| 补充 R2-DISK-3 | 新会话分配前强制回收孤儿，清不掉则拒绝开新无痕 | `M0Round2SecurityTest#profileControllerReconcilesOrphanDisksBeforeAllocatingNewPrivateSession` | PASS | PASS | PASS | PASS（`M0Round2SecurityTest` `OK (16)`） | 控制器在分配新名字前自动物理回收先前世代孤儿目录；当孤儿因 `pref_store` 损坏无法安全回收时抛 `PrivateSessionException` 且 `code == "prior_orphan_disk_unreclaimed"`，孤儿文件原样保留，不产生额外 `ProfileStore` 注册项 |

## 3. 既有回归测试类与本轮覆盖说明

| 测试类 | 覆盖目标 | 运行套件 | 断言状态 |
|---|---|---|---|
| `BridgeReleaseTest` | T10：混淆非 debuggable Release 下 JNA/UniFFI 往返、类型化错误、SQLite 持久化、运行时页大小与 ABI | API 29 / 35 / 36(16KB) | 原断言保持并强化（严格校验传入的 `expectPageSize` 与 `expectAbi`） |
| `StorageAndRulesTest` | T05 revision/epoch/关闭标签拒绝写入、T06 文件选择器规则、T07/T08 导航 fixture 一致性、迁移/磁盘满/书签幂等 | API 29 / 35 / 36(16KB) | 未降低断言 |
| `AddressBarInputUiTest` | 地址栏网址/中文/HTTP 输入、触摸点击前往、`recreate()` 后输入（用户“输不了网址”回归保护） | API 29 / 35 / 36(16KB) | 未降低断言 |
| `PrivateIsolationTest` | T03 四通道（Cookie、localStorage、IndexedDB、Cache）普通 vs 同组无痕 A vs 新无痕 B 隔离 | API 29 / 35 / 36(16KB) | 未降低断言；API 29 真实验证无 `MULTI_PROFILE` 拒绝 |
| `PrivateLifecycleTest` | T04 Janitor Fail-Closed 保护测试、in-use 延后清理、删除失败状态机、缺 `MULTI_PROFILE` 拒绝；Phase 1 落盘旧映射，Phase 2 断言旧物理目录/缓存被实际删除且新会话映射不在开新会话前已存在的目录集合中 | API 29（4 个类内方法）/ 35（4 + 2 阶段真杀）/ 36(16KB) | 基线 T04 中“冷启动删除未映射 Profile 目录/删除 pref_store”的预期本身违反 Fail-Closed，已替换为严格 Fail-Closed 断言；Phase 2 本轮进一步**加严**了物理目录消失与无脏复用断言（非放松） |
| `TabRestoreAndRecoveryTest` | T01/T02 20 标签冷启动 0 WebView、视图预算 ≤3、渲染进程回调行为 | full / ps16k / api29 | 保留；新增 A09 外部 `kill -9` 真实渲染进程死亡测试补足“只调测试钩子”的缺口 |
| T04 旧两阶段 Runner `PrivateProcessKillRunner` | 进程自杀 + 冷启动清理（作为补充回归保留） | API 35 / 36 | 保留运行；另由 `Round2RealDeathRunner` 在外部 shell 下执行真正的外部 SIGKILL（A08），明确区分两者 |

---

## 4. 自动化未能覆盖、已如实标为 BLOCKED / 未完成的项目

1. **ARM64 真机运行（A10 运行部分）**：本机 `adb devices -l` 为空；GitHub `ubuntu-24.04-arm` 运行器实测无 `/dev/kvm`（Run `51583480253`）且 Google 官方不提供 Linux ARM64 模拟器二进制。提供 `scripts/verify_arm64_device.sh` 供用户接 ARM64 真机一键执行并自动导出证据。
2. **ARM64 16KB 页真机运行（A11 ARM64 运行部分）**：x86_64 `google_apis_ps16k`（API 36，实测 `PAGE_SIZE=16384`、`pageSizeCompat=0`）验证通过只能证明 16KB 兼容性与 x86_64 运行时，不能替代 ARM64 16KB 硬件。
3. **Service Worker 与 WebSQL 实测结论**：WebView 74（API 29）、WebView 124（API 35）与 WebView 133（API 36）实测均支持 `SERVICE_WORKER_BASIC_USAGE` 与 `SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST`，普通组 N 与并发私密组 A、B 各自成功注册独立 Service Worker（各 `count=1`，`serviceWorkerStorageVerified=true`）。WebSQL 在这三个 WebView 版本上均被 Chromium 平台禁用，脚本显式探测并严格断言返回值等于 `WEBSQL_UNSUPPORTED_ON_PROVIDER`（设备报告 `webSqlIsolationVerified=false`、`webSqlSkipReason` 如实说明），**不虚报 WebSQL 写入隔离通过**。

---

## 5. 本报告追溯要素（按任务交付模板）

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（基线 CI Run `51573323248` PASS）。
- **被测最终代码提交 SHA**：`667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`（核心生产逻辑提交 `fe21181df82af1ef482e5b75ca7d631c6332e14b`）（分支 `fix/m0-security-round2`；云端分支代码验证 Run 为 [`51724571025`](https://github.com/Ruobai-GIT/rust-android-browser/actions/runs/51724571025)（`head_sha=667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`）；合并 `main` 后的 CI 与发布追溯见《M0_REGRESSION_REPORT.md》第 1、4 节。本矩阵 §2 云端列对应该最终验证 Run 的实测结果）。
- **修改文件（测试相关）**：`android-app/src/androidTest/java/dev/m0browser/test/M0Round2SecurityTest.kt`（13 → 16 个 `@Test`，新增 3 个后置对账/历史映射释放/分配前门控测试）、`PrivateLifecycleTest.kt`（T04 记录旧映射并新增 Phase 2 物理目录删除与新映射全新创建断言）、`Round2ProcessDeathTest.kt`（A08 Phase 2 新增清理后开新会话前的物理目录消失、`diskCleanupVerified` 及 C 映射新建断言和 `WebViewCompat.getProfile` 校验）、`StorageAndNetworkBoundaryTest.kt`（本轮 T03 扩展与 A14 真实网络边界测试）。
- **修改前 vs 修改后行为（测试有效性）**：修改前（`99be398`）A08/T04 只断言注册表 `getAllProfileNames()` 不含孤儿名、账本状态非 `ACTIVE` 及新会话读不到标记，**没有断言孤儿物理目录已经从磁盘消失**，因此在 `pref_store` 缺 `counter` 导致物理目录 `Profile 1/2` 残留、随后新会话 C 复用了刚清失败/撞号后留下的目录结构时仍报 `PASS`（假阳性）。修改后测试必须证明物理目录真的被清掉、且新会话目录是在 `openTab` 调用时才新建出来的——该断言已在对旧逻辑的实测中成功暴露过失败（证明其可失败、非恒真断言）。
- **测试命令**：
  - 本地/CI 模拟器全套件：`SUITE=full EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096 bash scripts/run_emulator_suite.sh`（API 35）；`SUITE=api29 EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096 bash scripts/run_emulator_suite.sh`（API 29）；`SUITE=ps16k EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=16384 bash scripts/run_emulator_suite.sh`（API 36 16KB）。
  - 外部真 `kill -9` 单独复跑：`bash scripts/run_external_death_tests.sh`（由套件最后自动调用，需 `adb root`）。
  - Rust host：`cargo test --locked --workspace --verbose`、`cargo clippy --locked --workspace --all-targets -- -D warnings`。
- **测试结果**：本地 API 35 / API 29 / API 36 与云端 CI 的逐类 `OK (N)` 计数和 `suite-summary.json` 均记录于《M0_REGRESSION_REPORT.md》§3–§4；所有 ARM64 运行与 ARM64 16KB 硬件相关单元格严格标 **BLOCKED**。
- **未完成事项**：ARM64 真机/模拟器运行（A10 运行部分）与 ARM64 16KB 硬件运行（A11 硬件部分）因客观无环境为 `BLOCKED`（人工验收脚本与步骤见《M0_REMAINING_RISKS.md》R-ENV-01/R-ENV-02）；WebSQL 被平台禁用（已如实记录 `webSqlIsolationVerified=false`）；M1/M2/M3 非本轮功能验证缺口见《M0_REMAINING_RISKS.md》§3。
