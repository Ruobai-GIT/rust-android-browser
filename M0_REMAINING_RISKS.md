# M0 剩余风险与未完成事项（第二轮安全修复后）

> - **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（修复代码定稿于 `fix/m0-security-round2`；具体 CI 与合并 SHA 见《M0_REGRESSION_REPORT.md》）
> - **评估阶段**：M0 第二轮安全修复与完整回归之后（进入 M1 前的基线评估）
> - **最终验收总判定原则**：只允许 `PASS` / `BLOCKED` / `FAIL`。由于 ARM64 真机/模拟器运行环境与 ARM64 16KB 硬件环境当前不可用，且部分需求超出 M0 技术验证范畴（下载、权限授予、TalkBack 全遍历、正式签名等），**M0 第二轮安全验收的最终总评定不能写无条件的 PASS**（详见下表与各报告“最终验收评定”章节）。

---

## 1. 环境与硬件验证类剩余风险（导致 `BLOCKED` 的直接原因）

### R-ENV-01 ARM64（arm64-v8a）真机运行与 ARM64 模拟器运行未执行 —— 状态：BLOCKED
- **事实证据**：
  1. 本开发机为 Windows `x86_64` 主机（已通过 WHPX 成功运行本地 x86_64 的 API 29 / 35 / 36 模拟器做回归），没有连接的 ARM64 真机（仅 x86_64 模拟器连接），且 Google 官方不提供 `windows-aarch64` 的 Android 模拟器宿主程序，因此本机无法执行 ARM64 架构的原生代码。
  2. GitHub 官方 ARM64 运行器标签 `ubuntu-24.04-arm` 已用临时探测分支实测（Run `51583480253`）：`uname -m = aarch64`、页大小 4096，**但 `/dev/kvm` 不存在**，无法硬件加速运行 Android 模拟器。
  3. Google 官方 Android SDK 仓库元数据（`repository2-1.xml` / `repository2-3.xml`）确认：**Google 不发布 `linux-aarch64` 架构的模拟器可执行文件**（仅提供 `linux-x64`、`darwin-x64`、`windows-x64`）。因此在 Linux ARM64 运行器上无法运行 Google 官方 x86_64/ARM64 Android 系统镜像模拟器。
- **已完成的部分**：ARM64 交叉编译（`aarch64-linux-android` 生成 `libbrowser_bridge.so`）通过；`arm64-v8a` 全部 3 个原生 `.so`（共 6 个 `.so` 含 `x86_64` 双 ABI，具体数量以 CI `artifacts/alignment-release.json` 实测清单为准：`libbrowser_bridge.so`、JNA `libjnidispatch.so`、`libandroidx.graphics.path.so`）的 ELF64 `e_machine=183`、PT_LOAD 16KB 对齐、`p_vaddr/p_offset` 同余、ZIP STORED 16KB 偏移对齐、`DT_NEEDED` 依赖闭包检查全部 PASS。用户此前在 ARM 真机上已手动验证“能安装并输入网址打开网页”（覆盖原生库基本加载，但不是自动化测试报告）。
- **影响**：不能把 x86_64 模拟器运行结果外推为 ARM64 上的 `MULTI_PROFILE`、`pref_store` 行为、Chromium 124/133 隔离与 SQLite 行为完全一致；厂商 ARM WebView 差异亦未实测。
- **解除阻塞的可执行步骤**（在连接了 ARM64 真机的电脑上）：
  1. 从全绿 CI 下载 `m0-apks` 中的 `android-app-release.apk` 与 `android-app-release-androidTest.apk`（两个包使用同一固定预览签名，可直接同装）。
  2. 手机开启“开发者选项 → USB 调试”，用数据线连接电脑，确认 `adb devices -l` 显示 `device` 状态且 ABI 为 `arm64-v8a`（`adb shell getprop ro.product.cpu.abi`）。
  3. 在仓库根目录运行（Git Bash / Linux / macOS）：
     `APP_APK=/path/to/android-app-release.apk TEST_APK=/path/to/android-app-release-androidTest.apk SUITE=full EXPECT_PAGE_SIZE=4096 bash scripts/verify_arm64_device.sh`
     （若手机页大小为 16KB，设置 `EXPECT_PAGE_SIZE=16384`；脚本会先验证 `getconf PAGE_SIZE` 与 `pageSizeCompat=0`，不符合立即退出失败，不会假装通过。）
  4. 脚本自动执行静态 ELF 检查、安装、全部仪器测试类以及 A08/A09 外部真实 `kill -9`（若手机未 root，`adb root` 失败时脚本会如实失败并说明非 root 限制，绝不降级为“假杀渲染进程”）。
  5. 收集脚本生成的 `arm64-device-verification-*` 目录（含 `device-info.json`、`alignment-release.json`、全部仪器测试日志、`test-results/device-info/*.json`、`external-death-evidence/*.json`）作为 ARM64 运行证据归档。

### R-ENV-02 ARM64 16 KB 页大小硬件运行未执行 —— 状态：BLOCKED
- **已完成的部分**：
  - 所有原生 `.so` 的 16KB `PT_LOAD` 对齐、同余与 ZIP 16KB 对齐静态检查通过（同时覆盖 `arm64-v8a` 与 `x86_64`）。
  - 在 GitHub Actions API 36 `google_apis_ps16k`（**真实 16KB 内核页大小**的模拟器镜像，实测 `getconf PAGE_SIZE = 16384`、`pageSizeCompat=0`）上以 `x86_64` 架构真实运行全部仪器测试（非 page-size compat 模式）。
- **未完成的原因**：任务明确要求“不允许冒充真正的 16 KB 页面运行验证”，而 `google_apis_ps16k` 镜像是 `x86_64` 架构；目前没有 ARM64 16KB 硬件或可用的 ARM64 16KB 模拟器运行环境。
- **解除阻塞步骤**：准备一台内核配置 `CONFIG_ARM64_16K_PAGES=y`、出厂或开启 16KB 页模式的 ARM64 设备（如 Pixel 8/9 系列开启 16KB 开发者选项后重启），确认 `adb shell getconf PAGE_SIZE` 输出 `16384`，然后执行上面 R-ENV-01 的步骤并传 `SUITE=ps16k EXPECT_PAGE_SIZE=16384`。

---

## 2. 软件与平台行为层面的剩余风险（均已采取缓解措施，记录供 M1/M2 跟踪）

### R-SW-01 未知 WebView 主版本（非 124 / 133）下手动磁盘清理按 Fail-Closed 关闭
- **现状**：`PrivateProfileJanitor` 的手动物理目录清理仅在 `pref_store` 严格有效 **且** WebView major version ∈ `{124, 133}` 时放行。
- **影响**：用户真机若使用 Chrome Stable/Beta 提供的更新 WebView（如 130、131、137 等），冷启动清理器的手动磁盘删除闸门会关闭，不会手动物理删除 `Profile N` 目录。
- **现有缓解**：
  1. 对于已在本进程加载过（in-use）的会话，本来也只能等冷启动后通过 `ProfileStore.deleteProfile(name)` 官方 API 清理；官方 API 在冷启动后通过 Chromium 自己内存中的 `name -> path` 映射精确删除对应目录（同步 `DeleteContext`）。
  2. 即使极端情况下 `pref_store` 回滚导致旧目录不在当前 Chromium 注册表，后置注册表对账（`sweepReconciledDisk`）仍可在**已验证 WebView 版本**下依据账本创建期差分确认的精确 `mapping` 和实时 `getAllProfileNames()` 缺席证明物理回收它；若因某种原因仍清不掉，`acquireOrCreateSessionForTab` 在分配前检测到 `pendingPhysicalOrphanDirectories()` 非空会直接拒绝开启新无痕，且 `setProfile` 后的目录差分检查也会阻止加载已存在的目录——**双保险保证新会话绝不读取残留目录中的旧数据**。
- **后续建议（M1）**：每升级目标 WebView 验证版本时，核对对应 Chromium 版本的 `aw_browser_context_store.cc` 与 `pref_store` schema，将经过验证的主版本加入 `DEFAULT_VERIFIED_WEBVIEW_MAJOR_VERSIONS` 并跑对应 API 镜像回归。

### R-SW-02 账本与 `pref_store` 不一致或账本损坏时进入严格保护态，需要用户重启或升级 WebView
- **现状**：若账本主文件与 `.bak` 备份同时损坏（极罕见，如存储介质物理故障），`ProfileOwnershipStore.snapshot().healthy = false`：
  - 新建无痕会话被明确拒绝（`ownership_ledger_unhealthy`），防止在不知道哪些 Profile 属于谁的情况下误删或串用数据；
  - 清理器手动磁盘清理与 `cleanupOrphanedProfilesOnStartup` 全部拒绝执行删除。
- **影响**：普通浏览完全可用；无痕浏览在账本恢复健康前暂停（Fail-Closed 的预期行为）。
- **当前限制**：应用内暂未提供“手动重置所有权账本（同时安全提示不会删除未知 Profile 目录）”的用户界面入口；目前只能清除应用全部数据恢复。建议在 M1 设置页中提供明确说明后果的恢复入口。

### R-SW-03 人为破坏 `pref_store`（非默认值省略而是 JSON 结构损坏）时孤儿目录按 Fail-Closed 保留并拒绝开新无痕 —— 有意设计的安全取舍
- **现状**：若 `pref_store` 文件被人为破坏到 `list` 结构损坏、条目含非法 `path`、`counter` 为字符串/负数，且对应记录已不在 `ProfileStore.getAllProfileNames()` 中，则无论预初始化 `sweepOnColdStart` 还是后置 `sweepReconciledDisk` 都会拒绝物理删除这些 `mapping` 目录。
- **与“默认值 `counter` 缺省”场景的严格区分**：
  - Chromium `JsonPrefStore` 对默认值 `counter=0` 不序列化所产生的 `{"profile":{"list":[]}}`（文件存在、`list` 严格合法、仅缺 `counter`）以及尚未生成 `pref_store` 的情况，**后置 `sweepReconciledDisk` 在实时注册表交叉确认无此名字、账本持有精确 `mapping` 时会正常物理清理**（本轮已修复此前在此场景下的残留漏报，见《M0_ROUND2_AUDIT_REPORT.md》R2-P1-13）。
  - 只有超出上述正常序列化形态的**真实结构损坏**才触发本条的拒删保护。
- **缓解（防数据泄露而非防空间占用）**：`ProfileController.acquireOrCreateSessionForTab` 在分配任何新无痕名字前检查 `pendingPhysicalOrphanDirectories()`，只要存在未清掉的先前世代孤儿目录就抛出 `PrivateSessionException("prior_orphan_disk_unreclaimed")` **明确拒绝开启新无痕**（界面给出可读原因提示）；普通浏览完全可用，`Default` 与非私有 Profile 绝不触碰。用户清除损坏的 `pref_store` 或重启使 `pref_store` 恢复合法后，后置对账即可恢复清理。

### R-SW-04 Service Worker 在厂商定制 WebView 或特殊域策略下的注册差异
- **现状与实测结果**：在 WebView 124（API 35）与 WebView 74（API 29）上实测 `swBasicSupported=true`、`swInterceptSupported=true`；普通组 N、并发私密组 A、并发私密组 B 均各自通过 `navigator.serviceWorker.register('/test/sw.js', { scope: '/test/' })` 成功注册 1 个 Service Worker（`count:1`），并通过 `ServiceWorkerControllerCompat` 验证注册与存储隔离（`serviceWorkerStorageVerified=true`）。多 Profile 关闭后重开隔离场景在 API 35/36 真实执行；在 API 29 上因不支持 `MULTI_PROFILE` 验证无痕明确拒绝。
- **边界**：Service Worker 脚本通过测试拦截器返回，不访问外部网络；真实公网第三方站点 SW 依赖外网证书与响应头，未做外网依赖测试（避免网络抖动造成假失败）。

### R-SW-05 跨进程实例并发持有同一 `ProfileStore` 多 Profile 加载的边界
- **现状**：本应用 `M0Application` 配置为单进程主应用（未声明多进程 Activity/Service），清理器在非主进程直接返回。`ProfileOwnershipStore` 和清理器均带跨进程文件锁；若未来引入 `:privileged_process0` 等独立 WebView 子进程，已加载 Profile 的 `in-use` 生命周期仅在各自进程内跟踪，跨进程映射对账需结合 `ownerProcessInstanceId` 存活状态（检查 `/proc` 或进程锁）进一步增强。

---

## 3. 非 M0 范围但影响后续 M1/M2/M3 里程碑的已知缺口（与本轮安全修复分开陈述）

以下项目**属于功能未实现或验证广度不足**，不是本轮 P0/P1 安全回归遗漏，但它们决定整体路线图状态，不能混入“M0 全绿”表述：

1. **M1 日常浏览缺口**：
   - `onCreateWindow`（`target="_blank"` 弹窗/新标签）当前仍拒绝开启新窗口（返回 `false`）。
   - 网页点击 `tel:` / `mailto:` 当前策略是一律拦截（安全优先，无“用户确认后交给系统”的确认对话框）。
   - T02 中 POST 表单不自动重发依赖当前自动恢复范围严格限定为“简单无 query HTTPS GET + 非重定向 + 用户发起”（本轮进一步收紧了非手势 JS 导航与重定向后的自动恢复），尚未做真实 POST 表单服务端端到端不重复提交测试。
   - 性能指标仅有首屏耗时局部字段，未生成正式的 P50/P95 内存与启动耗时预算报告。
2. **M2 隐私与文件缺口**：
   - **下载管理（T09）未实现（安全拦截已显式落地）**：本轮已显式设置 `setDownloadListener`（提交 `d1db9bc`）**阻止一切自动下载**（不落公共存储、不自动拉起外部下载/安装 Intent，状态栏明示“已阻止自动下载文件”）。完整用户确认后的 HTTPS 下载管理属于 M2 T09 功能，尚未实现。
   - **运行时权限（相机/麦克风）授予流程未实现**：网页权限请求当前一律 `deny()`（安全上不泄露，但网页扫码/会议不可用）。
   - **T06 真实系统 SAF 文件选择器端到端 UI 测试未做**（当前为 `FileChooserRules` 状态机测试）。
   - 像素级/厂商 ROM 级防截屏与最近任务卡片遮罩在部分厂商 ROM 上的实际表现未做 Pixel + 国产双真机 T12 遍历。
3. **M3 发布缺口**：
   - 当前使用**预览自签证书**（`CN=M0 Browser Preview`），不是正式发行密钥，也没有 Play App Signing / AAB 流程。
   - TalkBack 完整无障碍遍历（部分控件 `contentDescription` 仍是英文测试标识）、字体放大、分屏完整 T12 未验收。
   - 第三方开源许可证汇总与隐私政策文档尚未生成；数据库整机断电（掉电而非进程 SIGKILL）测试未做。
4. **测试专用接口说明**：
   - `TestPages.setTestResponseOverrideForInstrumentation` 为 `internal`（Kotlin 模块内可见，Java/Kotlin 字节码非 public API 面），默认值为 `null`，生产代码从不设置它；只有 androidTest 在受控用例期间临时设置并在 `finally` 中恢复为 `null`。
   - Rust 侧 `Storage::open_with_hook` 位于内部 crate `browser-storage`，不通过 UniFFI 导出，生产 `Storage::open` 传入 `hook = None` 时没有任何 hook 分支行为。基线已有的 `create_legacy_v1_for_test`、`inject_transaction_failure_once`、`set_max_page_count_for_test` 同样属于 `browser-storage` 内部 crate 测试辅助函数，未暴露给 JS 或 Web 内容。

---

## 4. 任务 10 个最终验收项目的逐项结论（`PASS` / `BLOCKED` / `FAIL`）

| 验收项目 | 评定 | 依据（详见《M0_REGRESSION_REPORT.md》与《M0_TEST_COVERAGE_MATRIX.md》） |
|---|---|---|
| PrivateProfileJanitor 安全性 | PASS | Fail-Closed 账本 + 7 态状态机 + `OWNERSHIP_UNKNOWN` 粘性保护 + `pref_store` 严格解析与永不改写；A01–A05、Janitor 安全用例与后置注册表对账/历史映射释放测试在 API 29/35/36 实测全过；`pref_store` 缺省 `counter` 回滚场景由后置对账在实时注册表交叉确认下精确清掉物理孤儿目录（预初始化路径仍 0 删除） |
| Profile 生命周期 | PASS | 创建前账本落盘、`setProfile` 早于任何页面加载、目录差分防复用污染、Activity 重建绑定与数量唯一（A07）、删除矛盾结果闭环（A06）、进程死亡冷启动恢复（A08）在支持 `MULTI_PROFILE` 的模拟器与 API 29（明确拒绝能力缺失）实测通过 |
| 普通与无痕隔离 | PASS | Cookie / localStorage / IndexedDB / Cache 四通道、Service Worker 注册、并发无痕会话组 A/B、关闭后新建会话隔离在 API 35/36（支持多 Profile）实测通过；WebSQL 在现代 WebView 上实测为平台禁用（如实记录 `WEBSQL_UNSUPPORTED_ON_PROVIDER`，不伪称写入成功）；API 29 明确拒绝无痕且普通数据完好 |
| 真实进程死亡 | PASS | A08 外部 shell `kill -9` 主进程（非测试内自杀）、A09 外部 shell `kill -9` 沙箱渲染进程（宿主 PID 不变、被杀 `/proc` 消失、宿主内新视图 Cookie+localStorage 数据完好）在 API 29/35/36 全部实测通过；A08/T04 已加严为**显式断言孤儿物理目录与缓存被实际删除、`diskCleanupVerified=true` 且新无痕目录在 `setProfile` 前不存在**，并留存 PID、进程名与目录清单 JSON；另有 Rust `crash_recovery.rs` 10/10 测试函数全过（其中 6 个崩溃点为独立子进程被操作系统真实硬杀后重开恢复） |
| ARM64 兼容性 | BLOCKED | ARM64 交叉编译、全部 `arm64-v8a` `.so` 的 ELF `e_machine=183` / PT_LOAD 16KB 对齐 / 同余 / ZIP 16KB / `DT_NEEDED` 闭包静态检查 **PASS**；但 ARM64 模拟器运行与 ARM64 真机运行均无可用环境（GitHub ARM runner 无 `/dev/kvm` 且无 `linux-aarch64` 模拟器），按任务规定标 **BLOCKED**，附 `scripts/verify_arm64_device.sh` 人工验收脚本 |
| 16 KB 页面环境 | BLOCKED（其中 x86_64 16KB 模拟器与静态对齐为 PASS） | 全部原生库静态 16KB 对齐与 CI `zipalign -P 16` PASS；API 36 `google_apis_ps16k` x86_64 模拟器（真实 `PAGE_SIZE=16384`、`pageSizeCompat=0`）全套件运行 PASS；**ARM64 16KB 硬件运行无环境**，按任务硬规定不虚报 PASS，整体项标 **BLOCKED**（如只评 x86_64 16KB 则 PASS） |
| Rust/Kotlin 一致性 | PASS | UniFFI 类型化错误传播、SQLite 事务回滚、`epoch`/`revision`/`viewId` 迟到写入拒绝、导航 `known_urls` URL 链与 `nav_seq` 轮次归属、非手势 `in_page`/`restore` 不计自动恢复、旧轮 `onPageStarted`/`commit`/`title` 拦截（A13）与提交前不改写 `lastTopUrl` 全部测试通过 |
| SQLite 崩溃恢复 | PASS | Rust 集成测试 10/10 PASS（迁移前/事务中/提交前/提交后/在线备份中/WAL 未提交写时子进程硬杀、`SQLITE_FULL`、文件头损坏保留原文件不静默清空）；Android T08 事务失败与 `max_page_count` 真实 `SQLITE_FULL` 测试通过 |
| 网络安全边界 | PASS | 明文 HTTP 明示不安全徽章、HTTP→HTTPS 升级后安全提示恢复、HTTPS→HTTP 降级警告（含“降级”字样）、服务端 302 到无效证书仍强制取消不显示安全连接、自签证书 `handler.cancel()` 且正文不渲染、`intent:`/`tel:`/`mailto:`/`file:`/`content:`/`javascript:` 全部拦截、外部 Intent 0 自动启动、下载自动保存显式拦截 |
| Release 构建 | PASS | `assembleRelease`（R8 混淆、`debuggable=false`）、`assembleReleaseAndroidTest`、`assembleDebug` 构建通过；ELF/ZIP 16KB/`DT_NEEDED`/双 ABI 严格脚本（去掉 `\|\| true`）通过、`zipalign -P 16` 通过、CI 固定预览签名证书 SHA-256 与 APK 签名一致、合并 `main` 后 `publish-preview-apk` 自动更新 Release `m0-preview` |

> **总验收结论（严格遵循任务要求）**：任务要求“所有必要验收项目 PASS 才算 M0 安全验收 PASS”，而 **ARM64 运行** 与 **ARM64 16 KB 硬件运行** 因客观无可用环境为 `BLOCKED`。因此本轮正式结论为：**未发现未解决的 P0/P1 实际代码缺陷；软件层面可验证项全部 PASS；M0 完整安全签核结论为 `BLOCKED`（仅受限于 ARM64 真机/16KB 硬件验收环境，待按第 1 节人工步骤实测归档后可解除）**，不使用“基本通过”或“理论上没问题”。


---

## 5. 本报告追溯要素（按任务交付模板）

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（基线 CI Run `51573323248` PASS）。
- **修改文件**：本报告对应修复涉及的文件清单见《M0_SECURITY_FIX_REPORT.md》“修改文件总清单”表（26 个代码/脚本/配置/测试资源文件），其中与上述软件风险直接相关的为 `ProfileOwnershipStore.kt`、`PrivateProfileJanitor.kt`、`ProfileController.kt`、`BrowserHost.kt`、`M0Application.kt` 与 `M0Round2SecurityTest.kt`、`PrivateLifecycleTest.kt`、`Round2ProcessDeathTest.kt`。
- **修改前行为 vs 修改后行为（风险视角）**：修改前存在把 Chromium 内部文件损坏当作可自动清理信号、误删非私有 `Profile N`、把 `counter` 回滚导致的物理孤儿遗弃在磁盘并发生新会话撞号污染的风险；修改后所有未确认归属的目录一律保留（Fail-Closed），确有权属依据的孤儿在实时注册表交叉确认后精准物理回收，清不掉则拒绝开新无痕而非冒险复用。剩余软件风险均为显式保护的副作用或明确的里程碑边界，不存在已知的误删普通 Profile 或跨会话泄露路径。
- **测试命令与测试结果**：命令与实测结果详见《M0_REGRESSION_REPORT.md》§2–§6 及《M0_TEST_COVERAGE_MATRIX.md》（本地 API 29/35/36 模拟器矩阵 + GitHub Actions CI 矩阵）。
- **未完成事项（即本报告全部未闭环项）**：R-ENV-01（ARM64 真机/模拟器运行，`BLOCKED`）、R-ENV-02（ARM64 16KB 硬件运行，`BLOCKED`）以及 §3 列出的 M1/M2/M3 非本轮安全范围功能缺口（下载管理、权限弹窗、SAF 端到端 UI、正式签名与 AAB、TalkBack/分屏真机 T12 等）。
- **对应提交 SHA**：全部修复提交序列（含完整 40 位 SHA）列于《M0_SECURITY_FIX_REPORT.md》顶部提交表；最终代码定稿提交、docs 提交、PR 合并 commit 与 CI Run URL 记录于《M0_REGRESSION_REPORT.md》§1。
