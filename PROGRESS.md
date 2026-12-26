# Rust Android 浏览器 · 当前开发进度报告

> **2026-12-26 · feat/safari-ui 分支补充**
> 本分支已接入 Safari 风格浏览界面和应用内多线程下载。T09 的下载部分支持用户确认、分段校验、重名保存、进度通知、暂停续传和取消。无痕任务按会话隔离，保存到系统下载目录的成品会保留。详见 [使用说明与限制](README.md#safari-分支的内置下载器) 和 [模拟器测试](android-app/src/androidTest/java/dev/m0browser/test/DownloadTest.kt)。下文记录 12 月 24 日的 M0 基线，其中“下载未实现”和“阻止一切下载”仅适用于该基线。指定文档提供方、登录态或 POST 下载及摄像头和麦克风授权仍未实现。

> **记录时间**：2026-12-24（UTC）  
> **对应方案**：《Rust-Android-浏览器方案.md》v0.2（工程设计稿；**原方案文件未做任何修改**）  
> **代码仓库**：<https://github.com/Ruobai-GIT/rust-android-browser>（分支 `main`；本轮修复分支 `fix/m0-security-round2`）  
> **最新验证提交**：见第 0 节（M0 第二轮安全修复：代码定稿 `667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`，合并入 `main` 后的精确 merge commit SHA 以 PR 页面及 Release `m0-preview` 正文记录的提交 SHA 为准（提交内无法预知其自身哈希）；上一轮 M0 基线 `1b94b898`、地址栏修复基线 `0841abc`）  
> **全绿 CI 记录**：GitHub Actions Run [`51568819863`](https://github.com/Ruobai-GIT/rust-android-browser/actions/runs/51568819863)，**6/6 Job 全部 `success`**（`FINAL_CONCLUSION=success`）  
> **真机反馈**：用户已在真机上确认 **“可以输入了”**（地址栏网址/关键词输入与打开恢复可用）。  
> **结论速览**：**M0 技术验证已通过核心验证项并在固定 Release 发布预览包；M1 日常浏览已完成大部分主干功能，部分子项仍未做或只在模拟器部分覆盖；M2 的文件选择规则、无痕生命周期已验证主干，下载与运行时权限未实现；M3 发布前条件（T09、T12、双 ABI 真机、正式签名等）尚未达成。**

---

## 0. 最新进展：M0 第二轮安全修复与完整回归（2026-12-24）

> 本节为最新一轮安全审计与修复进度，优先于下文基于 `0841abc` 编写的历史快照阅读。完整证据见仓库根目录新增的 6 份 M0 第二轮报告。

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（`main` HEAD，基线 CI Run `51573323248` 全绿）。
- **对应提交 SHA 与工作分支**：`fix/m0-security-round2`，代码修复提交序列 `3448b8b`、`0d4f514`、`9ac115b`、`52c2c83`、`f7654e4`、`76601a3`、`d1db9bc`、`4750779`、`1d70ecc`、`99be398`、`fe21181`，以及最终物理孤儿对账修复 `fe21181`、跨版本测试确定性收尾 `667dbaa`（代码定稿完整 SHA `667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`）；报告 docs 提交与 PR 合并 SHA 见《M0_REGRESSION_REPORT.md》。
- **已完成的最高优先级与全面安全修复**：
  1. **Fail-Closed 所有权账本 `ProfileOwnershipStore` + 7 态状态机**：独立 JSON 账本带 SHA-256 校验、`fd.sync()` 后回读校验、原子 `Os.rename` + 目录 `fsync`、`.bak` 已知良好备份、跨进程 `FileChannel.lock`；`OWNERSHIP_UNKNOWN` 粘性不可洗白；`usedProfileNames` 永久只增不减保证 Profile 名绝不复用。
  2. **`PrivateProfileJanitor` 彻底重构**：永不删除或改写 Chromium `pref_store`（不再清零 `profile.counter`）；严格 `inspectPrefStore`（缺失/损坏/字段缺失/counter 非整数/重名重路径一律 `INVALID`）；主进程名核对 + 非阻塞排他锁 + 账本健康 + 死进程状态先落盘 + 仅放行已验证 WebView 主版本（124/133）+ 账本精确 `mapping` 归属；符号链接只删链接本身，绝不触碰 `Default` 和非私有 Profile；支持 `DELETE_CONFIRMED && !diskCleanupVerified` 物理残留闭环与 `pref_store` 异步滞后回滚按账本精确映射核验。
  3. **`ProfileController` 与 WebView 生命周期**：账本先落盘后分配；`setProfile` 严格早于任何页面加载/JS；`Profile *` 目录差分防 SIGKILL 回滚复用脏目录（同进程 Activity 重建复用原映射）+ **新无痕分配前物理孤儿门控**（清不掉先前世代孤儿目录则抛 `prior_orphan_disk_unreclaimed` 拒绝开新无痕，杜绝撞号污染注册表）；`deleteProfile` 结果用 `getAllProfileNames()` 闭环复核（矛盾结果绝不判成功）；Activity 重建 `destroyedForHost` 防旧回调覆盖、旧 Host 只释放自身视图、真实桥存在才 `reconcileWithOpenTabs`。
  4. **SQLite 崩溃恢复与迁移安全**：WAL + `synchronous=FULL` + 5s busy timeout；迁移前 `quick_check`；在线备份写 `.tmp` 校验 `user_version` 后原子改名；DDL 与 `user_version` 同一事务提交；数据库头损坏显式报错不静默清空用户数据。`crash_recovery.rs` 10 个测试函数全部 PASS（其中 6 个崩溃点由独立子进程在指定 hook 处触发 `SIGKILL`/`TerminateProcess` 后被操作系统硬杀、父进程验证重开恢复；另含数据库文件头损坏逐字节不改写保护、`ClearScope` 清理范围与清理 epoch 保护及 2 个子进程入口），真实 `SQLITE_FULL` 由 `storage/acceptance.rs` 与 Android `StorageAndRulesTest` 验证。
  5. **Rust/Kotlin 状态一致性与网络边界**：`NavRound.known_urls` 严格 URL 链归属、`InputSource.InPage` 非手势不自动恢复、`NavigationCallbackTracker` 拦截旧轮迟到 start/commit/title、`lastTopUrl` 只记已提交 URL（修复 HTTPS→HTTP 降级警告丢失与文件选择器 `topOrigin` 被未提交地址污染）、非 http(s) 协议全拦截、SSL 错误强制 `cancel`、显式 `DownloadListener` 拦截自动下载。
- **修改文件清单**：共 26 个代码/测试/CI 脚本文件（完整清单见《M0_SECURITY_FIX_REPORT.md》“修改文件总清单”），外加根目录 7 份报告 Markdown；另新增 `historicalDirectoryMapping` 字段与后置对账测试断言（`ProfileOwnershipStore.kt`、`PrivateProfileJanitor.kt`、`ProfileController.kt`、`BrowserHost.kt`、`M0Round2SecurityTest.kt`（13→16 项）、`PrivateLifecycleTest.kt`、`Round2ProcessDeathTest.kt` 等）。
- **修改前 vs 修改后行为（重点差异）**：基线 `1b94b898` 删除 `pref_store`、盲删非 `Default` 的 `Profile N`、删除返回无闭环、SQLite 直接覆盖 `.bak`；中间态 `99be398` 虽已不盲删，但在 `pref_store` 缺省 `counter` 时遗留物理孤儿目录仍报测试 PASS（假阳性）并在新会话 `setProfile` 撞号重试时污染 Chromium 注册表。修改后：预初始化严格 Fail-Closed，后置注册表对账在实时注册表交叉确认下清掉孤儿物理目录，清不掉则拒绝开新无痕，A08/T04 显式断言物理目录消失与 C 目录全新创建。
- **测试命令与测试结果**：
  - 本地 Windows x86_64：Rust `cargo test --locked --workspace` 全过、`cargo clippy ... -D warnings` 0 告警；本地 WHPX 模拟器 API 35（WebView 124，`full`）、API 29（WebView 74，`api29`）、API 36 `google_apis_ps16k`（WebView 133，真实 `PAGE_SIZE=16384` 且 `pageSizeCompat=0`）三个矩阵在最终代码上全部实测 **`failureCount=0 / PASS`**（含加严后的 A08 外部 shell `kill -9` 主进程、A09 外部 shell `kill -9` 渲染进程而宿主存活原地验证、T04 物理目录清理断言、16 项 `M0Round2SecurityTest`）。完整测试命令见《M0_REGRESSION_REPORT.md》§2.1。
  - 云端 GitHub Actions 与合并详情：代码定稿提交 `667dbaa` 通过 `workflow_dispatch` 验证于 Run [`51724571025`](https://github.com/Ruobai-GIT/rust-android-browser/actions/runs/51724571025)；随后经 Pull Request 合并入 `main`，触发 push 到 `main` 的完整 CI（含 `publish-preview-apk` 自动发布）。
  - Release 预览 APK 直链：<https://github.com/Ruobai-GIT/rust-android-browser/releases/download/m0-preview/rust-browser-m0.apk>（固定预览证书 SHA-256 `4733acb721a44b28029cadd6dfafb26e8d98f8930136ab95eb0cecb28a498609`；Release 正文由 CI 自动写入对应 `main` 提交 SHA，APK 文件本身 SHA-256 与精确更新时间以桌面交付报告中的实测核对记录为准）。
- **M0 安全验收最终结论（严格 PASS / BLOCKED / FAIL）**：
  - PrivateProfileJanitor 安全性：**PASS**；Profile 生命周期：**PASS**；普通与无痕隔离：**PASS**；真实进程死亡：**PASS**；Rust/Kotlin 一致性：**PASS**；SQLite 崩溃恢复：**PASS**；网络安全边界：**PASS**；Release 构建：**PASS**。
  - ARM64 兼容性：**BLOCKED**（静态交叉编译与 ARM64 原生库 16KB 对齐/依赖闭包 PASS，但 ARM64 模拟器/真机运行无可用环境）。
  - 16 KB 页面环境：**BLOCKED（整体项）**（静态对齐与 x86_64 真 16KB 页模拟器 `pageSizeCompat=0` 运行 PASS；ARM64 16KB 硬件运行无环境）。
  - **总评定：`BLOCKED`（仅因 ARM64 运行与 ARM64 16KB 硬件验收环境客观缺失；未发现未解决的 P0/P1 代码缺陷）。** 已提供一键真机人工验收脚本 `scripts/verify_arm64_device.sh` 供连接 ARM64 设备后解除阻塞。

---

## 1. 一页速览

| 维度 | 当前状态 | 关键证据 / 边界 |
|---|---|---|
| 整体阶段 | **M0 完成；M1 大部分完成；M2 部分完成；M3 未开始** | 对照方案 §10 里程碑表逐项核对，详见第 4、5 节 |
| 地址栏输入与打开 | ✅ **真机用户已确认可用 + 模拟器自动化全过** | `AddressBarInputUiTest` 3/3 在 API 29 / 35 / 36 全部通过；用户反馈“可以输入了” |
| 技术栈 | Kotlin + Jetpack Compose（Material3）+ 系统 WebView（AndroidX WebKit）+ Rust + UniFFI 0.29 + JNA | 首版只维护一套 WebView 渲染实现，未引入 GeckoView |
| Release 构建形态 | R8 混淆 + 资源压缩 + **非 debuggable**（`isDebuggable = false`） | 包名 `dev.m0browser`，`minSdk=29`，`targetSdk=35`，`versionName=0.1.0` |
| 安装包 ABI | `arm64-v8a` + `x86_64`（64 位双 ABI） | 原生 `.so` 16KB ELF `PT_LOAD` 对齐 + APK ZIP 16KB 对齐检查通过 |
| 签名方式 | **固定预览签名密钥**（存于 GitHub Secrets） | 证书 SHA-256 `4733acb721a44b28029cadd6dfafb26e8d98f8930136ab95eb0cecb28a498609`；后续 CI 版本可直接覆盖升级 |
| 最新可直接安装的 APK | `m0-preview` Release 中的 `rust-browser-m0.apk`（单文件，非 zip） | 直链：<https://github.com/Ruobai-GIT/rust-android-browser/releases/download/m0-preview/rust-browser-m0.apk> |
| 最新全绿 CI 包 SHA-256 | `ab737d412dcb74c45cbb3352b93107087eadd29af356edf89537b0553aff83e2` | 大小 `22,112,342` 字节（约 21.08 MiB）；本机副本已放在 `C:\Users\Administrator\Downloads\rust-browser-m0.apk` |
| 未完成的核心功能 | 下载管理、相机/麦克风运行时授权、弹窗新标签、内页 `tel:`/`mailto:` 确认、内容过滤 | 见第 6、10 节 |
| 尚未覆盖的验证环境 | `arm64-v8a` 真机完整自动化套件、Pixel 与国产真机 T03/T04、TalkBack/分屏/无障碍完整遍历、整机断电测试 | 见第 8、10 节 |

---

## 2. 构建、下载与安装说明

### 2.1 为什么之前下载到的是 `.apks` / zip 压缩包

GitHub Actions 的 `upload-artifact` 会把上传的一组 CI 内部产物**自动打包成 `.zip`**。早期 `build-release` 上传的 `m0-apks` 产物里包含：

- `android-app-release.apk`：**真正要安装使用的浏览器主 APK**；
- `android-app-release-androidTest.apk`：仅供自动化仪器测试使用的测试包（**不要装到手机上当浏览器用**）；
- `alignment-release.json`：16KB 对齐检查报告。

因此下载下来解压看到的是两个 APK（像 `.apks`）。现在已经为日常使用单独提供**未压缩的单个 `.apk`** Release 资产 `rust-browser-m0.apk`，直接下载即可安装，不需要解压。

### 2.2 下载与升级规则

- **固定下载链接**（永远指向最近一次全绿构建）：
  `https://github.com/Ruobai-GIT/rust-android-browser/releases/download/m0-preview/rust-browser-m0.apk`
- **自动发布机制**：工作流 `.github/workflows/m0.yml` 的第 4 个 Job `publish-preview-apk` 只有在 `rust-tests`、`build-release` 和全部 3 个 `emulator-tests` 矩阵都 `success` 后才运行。它会先用 `keytool` 与 `apksigner` 校验产物签名证书指纹与预览密钥一致，再用 `softprops/action-gh-release@v2` 覆盖更新 `m0-preview` Release 中的 `rust-browser-m0.apk`。
- **签名一致性**：
  - GitHub Secrets 中保存了 `M0_KEYSTORE_BASE64`、`M0_KEYSTORE_PASSWORD`、`M0_KEY_ALIAS`、`M0_KEY_PASSWORD`。CI 构建时还原到临时目录并通过环境变量 `M0_KEYSTORE_FILE` 注入 Gradle `signingConfigs.debug`，使**主 APK 和 androidTest APK 使用同一把固定预览密钥**（测试包与被测包签名必须一致才能安装运行）。
  - 本机本地构建如果设置了相同的 `M0_KEYSTORE_FILE` 等环境变量（预览密钥本地备份位于 `D:\devtools\m0-preview-signing\`），打出来的包与 CI 签名一致，可以互相覆盖升级；未设置这些变量时本地默认退回 AGP debug keystore，**那种本地包与 CI 包签名不同，混装前需先卸载**。
  - **重要一次性迁移提示**：从旧版（GitHub 早期每次临时生成 debug 密钥的包）换到当前固定预览签名版时，第一次需要卸载手机上旧的 `dev.m0browser` 再安装；换到固定预览签名之后，后续版本直接覆盖安装即可。发布正式版（Play AAB 或正式签名 APK）前需要再决定是否保留预览签名。

### 2.3 本机交付文件位置

| 用途 | 路径 | 说明 |
|---|---|---|
| 当前推荐安装包（CI 全绿官方包） | `C:\Users\Administrator\Downloads\rust-browser-m0.apk` | 提交 `0841abc` 对应 CI 构建产物，SHA-256 `ab737d41…f83e2` |
| 同内容兼容文件名副本 | `C:\Users\Administrator\Downloads\rust-browser-fixed.apk`、`rust-browser-fixed-local.apk` | 已统一替换为同一份 CI 包，避免旧文件混淆（旧的 0KB 空文件与旧签名包已覆盖） |
| 本进度文档（本机便捷版） | `C:\Users\Administrator\Downloads\Rust-Android-浏览器-当前进度.md` | 与仓库根目录 `PROGRESS.md` 内容一致 |
| 原始方案文档 | `C:\Users\Administrator\Downloads\Rust-Android-浏览器方案.md` | **保持原样未修改** |

---

## 3. 工具链与依赖版本（已锁定）

| 组件 | 当前版本 / 配置 | 来源 |
|---|---|---|
| Rust 工具链 | `1.100.1`（`clippy`、`rustfmt`，targets：`aarch64-linux-android`、`x86_64-linux-android`） | `rust-toolchain.toml` |
| `cargo-ndk` | `4.1.2` | CI 预编译二进制；本地 `D:\devtools\cargo\bin\cargo-ndk.exe` |
| Android NDK | `28.2.13676358` | `android-app/build.gradle.kts` |
| `compileSdk` / `targetSdk` / `minSdk` | `35` / `35` / `29`（Build-Tools `35.0.0`） | `android-app/build.gradle.kts` |
| Gradle / AGP | Gradle `8.13`（CI）/ AGP `8.13.2` | `build.gradle.kts`、`.github/workflows/m0.yml` |
| Kotlin / Compose Compiler 插件 | `2.2.21` | `build.gradle.kts` |
| Compose BOM / Material3 | BOM `2024.12.01` | `android-app/build.gradle.kts` |
| AndroidX Core / Activity / Lifecycle | `core-ktx 1.15.0` / `activity-compose 1.9.3` / `lifecycle-* 2.8.7` | `android-app/build.gradle.kts` |
| AndroidX WebKit | `1.16.0` | `android-app/build.gradle.kts` |
| UniFFI / JNA | UniFFI `0.29.4` / JNA `5.17.0`（`@aar`） | `Cargo.toml`、Gradle 依赖 |
| `rusqlite` / `libsqlite3` | `rusqlite 0.32.1`（features `bundled`, `backup`） | `Cargo.toml` |
| `url` / `serde` / `thiserror` / `uuid` | `url =2.5.9` / `serde =1.0.217` / `thiserror =2.0.11` / `uuid =1.11.0` | `Cargo.toml`（精确锁定） |

**方案勘误已在工程落实**：方案 §9 示例中的 `cargo ndk -p 29` 在 `cargo-ndk 4.1.2` 中 `-p` 是 `--package` 的短参数；工程 `build.gradle.kts` 已改用 `--platform 29`（等价 `-P 29`），并在 `README.md` 中记录了该勘误。

**R8 混淆与测试共存配置**（`android-app/proguard-rules.pro`）：

- 业务代码（Compose UI 树、ViewModel 内部逻辑等）保留 R8 混淆与裁剪；测试直接引用的入口类（`MainActivity`、`M0Application`、`dev.m0browser.browser.**`、`dev.m0browser.test.**`）和 UniFFI/JNA/Kotlin/AndroidX 类有针对性 keep 规则。
- AGP 将主 APK 的 `mapping.txt` 通过 `-applymapping` 传给测试 APK 的 R8，保证两端类名映射一致；同时对 Kotlin/AndroidX 等共享运行时保持原名原签名，规避 `residualsignature` 参数重排导致的链接错误。

---

## 4. 里程碑对照（方案 §10）

| 阶段 | 方案放行条件 | 当前状态 | 判定说明 |
|---|---|---|---|
| **M0 技术验证** | Compose 容器、UniFFI 往返、SQLite 写读、普通与无痕同站点对照；优先跑 **T03、T04、T10**，记录可用设备范围，决定无痕覆盖策略 | ✅ **核心项通过（带明确环境边界）** | T03、T04、T10 在 API 29 / 35 / 36(16KB) x86_64 模拟器全部通过；T10 的 `arm64-v8a` 完整自动化运行验证与国产真机 T03/T04 复测尚未做。无痕覆盖策略已明确：依赖 `MULTI_PROFILE` 能力探测，缺失时明确拒绝无痕并保留普通浏览 |
| **M1 日常浏览** | 地址栏、多标签、书签、历史、恢复、系统返回与外部链接；**T01、T02、T05、T07、T08** 通过 | 🟡 **大部分完成（部分子项/场景未全覆盖）** | T05、T07、T08 在 Rust host 与 Android Release 实测通过；T01/T02 核心逻辑（20 标签冷启动只建 1 视图、切换两轮常驻 ≤3、崩溃处理回调、标签顺序保留）通过，但渲染进程退出测试走的是测试钩子 `handleRendererGoneForTest` 而非真实杀渲染进程，POST 不重发有策略约束但缺端到端表单测试；外部链接、返回键主干已实现，内页 `tel:`/`mailto:` 确认与新窗口新标签未实现 |
| **M2 隐私与文件** | 无痕生命周期、权限、上传、下载；**T03、T04、T06、T09** 在目标设备复测通过 | 🟡 **隐私主干完成，文件/权限未达标** | T03、T04 通过；T06 文件选择回调规则状态机测试通过（未跑真实系统 SAF 选择器 UI 端到端）；**T09（下载 + 权限授予流程）未实现**，因此 M2 不能判定放行 |
| **M3 发布** | 签名、无障碍、性能、备份检查和发布说明；**T01–T10 回归 + T12** 通过（启用过滤才要求 T11） | ❌ **未达到** | 预览签名已固定但非正式发行密钥与 AAB 流程；T09 未实现；T12（TalkBack 完整遍历、分屏、无障碍、隐私边界实机核查）未完成；`arm64-v8a` 真机回归未跑；首屏耗时/总内存仅有局部采集未做正式预算报告 |

---

## 5. 验收场景 T01–T12 逐项核对

> 状态说明：✅ = 当前覆盖范围内自动化验证通过；🟡 = 部分实现或部分验证通过（列出缺口）；❌ = 未实现 / 未验证。  
> 下表“验证环境”如无特殊说明，均指 `.github/workflows/m0.yml` 中的三台 GitHub Actions x86_64 模拟器，运行的是**开启 R8 混淆的 Release APK + 混淆 Release androidTest APK**。

| 编号 | 方案合格标准摘要 | 当前状态 | 已做的验证与代码依据 | 尚未覆盖的缺口 |
|---|---|---|---|---|
| **T01** | 20 个符合自动恢复条件的普通标签冷启动只启动当前页；切换两轮常驻视图符合预算（前台 1 + 最近后台 2 = 3，低内存 1）；记录进程内存与首屏耗时 | 🟡 **核心逻辑通过，指标采集不全** | `TabRestoreAndRecoveryTest` 在独立 SQLite 库预置 20 个可自动恢复普通标签后重开：冷启动 `hasView` 全为 `false`（0 WebView）；`selectTab` 初始选中后仅 1 个存活 WebView；连续两轮切换 20 个标签 `liveWebViewCount() <= 3`（实测最大 3）；切换后 20 个标签 ID 顺序完全不变。Rust `select_views_to_keep` 实现默认上限 3、低内存上限 1。代码另有 `lastSelectedLoadStartedMs` / `lastSelectedFirstPaintMs` 首屏耗时统计字段 | 测试站点为本地 `WebViewAssetLoader` HTTPS origin，非外网真实网络站点；**未采集切换过程总内存（PSS/RSS）与正式首屏 P50/P95 报告**；低内存预算 1 只在 Rust 单测覆盖，未在设备构造低内存配置实测 |
| **T02** | 模拟渲染进程退出，强制结束应用并重启；仅替换受影响视图，无连续重载，普通标签顺序保留，POST 不重发，无痕页不恢复 | 🟡 **部分通过** | Rust `t01_t02_view_budget_and_renderer_gone_rules` 验证 `on_renderer_gone` 状态迁移、60 秒窗口内只自动恢复一次、非安全恢复 URL 转手动重试；设备端 `TabRestoreAndRecoveryTest` 调用 `handleRendererGoneForTest` 验证后台视图销毁不影响前台、前台视图处理不丢标签列表；T04 杀进程重启验证普通标签保留、无痕页不恢复（冷启动后旧无痕标签不存在、新会话从空状态开始） | 渲染进程退出用的是宿主侧测试钩子（直接调用与 `onRenderProcessGone` 相同的 `handleRendererGone(view)` 处理函数），**没有实际杀死 WebView 沙箱渲染进程触发系统 `onRenderProcessGone` 回调**；未做真实表单 POST 后不自动重发的端到端测试（当前自动恢复范围限定为无 query/fragment、无 userinfo 的简单 HTTPS GET） |
| **T03** | 普通窗口写入 Cookie、localStorage、IndexedDB、Cache 标记；同轮无痕 A 共享、不读普通；关全部无痕后开无痕 B 读不到 A 或普通标记 | ✅ **在支持 MULTI_PROFILE 的模拟器全过；API 29 验证拒绝分支** | `PrivateIsolationTest` 在 `https://appassets.androidplatform.net/test/isolation.html` 上用 JS 读写 Cookie、localStorage、IndexedDB、Cache API 四通道：普通写 `NORMAL_T03_VALUE` → 无痕 A1 先读后写确认四通道全空 → A1 写 `PRIVATE_A_T03` → 同会话 A2 共享可见 → 关闭全部无痕 → 开全新 Profile 名称的无痕 B **写入前先读四通道全空**，普通窗口标记完整保留。`WebViewCompat.setProfile` 严格在 `settings`/Client/`loadUrl` 之前调用。API 35 与 API 36 16KB 全隔离矩阵通过；API 29（WebView 74 无 `MULTI_PROFILE`）验证拒绝无痕（`multi_profile_unsupported`）且普通页标记不丢 | **未在 Pixel 与至少一款国产厂商真机上复测**（方案 §10 明确要求）；模拟器 WebView 版本为 Google 官方 `google_apis` 镜像自带版本（74 / 124 / 133），厂商魔改 WebView 的 `ProfileStore` 行为未实测 |
| **T04** | 无痕中杀进程、模拟删除失败、模拟缺少多 Profile；冷启动重试清理，旧名称不复用，普通登录不丢，应用库/日志/最近任务无私密标记 | ✅ **模拟器验证通过** | **真杀进程两阶段**（`PrivateProcessKillRunner` + `Process.killProcess(myPid())`，Phase 1 预期进程死亡，Phase 2 冷启动验证 `OK (t04_phase2_verifyColdStartAfterKillProcess)`）：杀进程前已关闭但处于 `PendingColdStart` 的旧无痕名未被复用，新无痕会话使用全新 `private_<UUID>` 且四通道存储无旧标记，普通 Cookie 保留（`normal_cookie_preserved: true`）。`PrivateLifecycleTest` 4 项测试覆盖：冷启动 `PrivateProfileJanitor` 清理未登记残留目录并保留 `Default`；本进程已实例化 Profile 的 `Cannot delete in-use profile` 延后到冷启动且不暂停新会话；连续删除失败排队重试且名称不复用；模拟缺 `MULTI_PROFILE` 拒绝无痕且保留普通浏览。无痕窗口设置 `FLAG_SECURE` 防最近任务截屏，非无痕清除。应用主代码无 URL/标题日志输出（仅 `M0Application` 与 `PrivateProfileJanitor` 打计数/异常日志） | 杀进程方式是应用自杀（`Process.killProcess`），**不是整机断电**；杀进程前测试显式调用了 `CookieManager.flush()`；`PrivateProfileJanitor` 在启动时同步删除非 `Default` 目录属于应对 Chromium `pref_store` 异步落盘回滚的工程兜底（详见 6.3 节），需在更多真机 ROM 上确认副作用 |
| **T05** | 先写修订 2 再交付修订 1、清除后交付旧代次快照、关页后交付迟到结果；较新标题不回滚，已清数据/关闭标签不复活，过期访问不写入 | ✅ **通过（host + 设备 Release）** | Rust `storage/tests/acceptance.rs::t05_revision_epoch_and_closed_tab_guards`、`browser-core/tests/acceptance.rs::t05_view_binding_and_stale_seq_protection`；Android `StorageAndRulesTest.t05_oldRevisionEpochAndClosedTabWritesRejectedOverUniffi` 通过真实 UniFFI 调用验证 SQL `WHERE revision < :revision AND epoch = (SELECT epoch ...)` 拒绝旧写入、关闭标签只 UPDATE 不 INSERT、清除 `epoch` 递增使旧任务失效。额外修了桥层内存 revision 与磁盘 revision 同步问题（提交 `d748fbb`）并有单测 `repeated_snapshot_saves_keep_memory_and_storage_revisions_consistent` | 无明显缺口（多线程高并发压测未单独做，SQLite 写入由 Rust 互斥锁串行化） |
| **T06** | A 页选文件期间切到 B 页、A 跳转、旋转、取消或连续发起两次选择；过期请求不泄露文件，新请求不接收旧结果，每个回调完成一次 | 🟡 **规则状态机通过，未做真机系统选择器 UI 实测** | `FileChooserRules.kt` 绑定 `request_id / tab_id / view_id / nav_seq / topOrigin`；`BrowserHost` 的 `onShowFileChooser` 接管回调（返回 `true`）并通过 `ActivityResultContracts.StartActivityForResult()` 拉起系统选择器，取消/切页/跳转/新请求会先给旧回调发一次 `null`。`StorageAndRulesTest.t06_fileChooserCallbacks_completeOnceAndNeverLeakAcrossTabsOrNavigations` 覆盖 A→B 切换、连续两次请求、导航后 `navSeq` 变化、`viewId` 变化（模拟旋转）、重复交付去重、拒绝 `file:///data/data/...` 私有路径等 6 组断言 | 测试直接驱动 `FileChooserRules` 状态机，**没有在模拟器/真机上真实弹出系统文件选择器并返回 URI 做端到端测试**；URI 的 MIME/数量/实际可读性校验主要依赖 `isSafeNonPrivateUri` 与传入的 `uriChecker`，系统临时读取权限持久化与多文件细项未做设备实测 |
| **T07** | 两端跑共享样本，再跑两次重定向、快速 A 到 B、子资源 404、主框架失败、失效证书；策略一致，最终页最多一条访问，不混淆标题与地址，证书错误中止 | ✅ **通过** | `fixtures/navigation.tsv` 共 **28 条**跨语言共享样本（域名补 HTTPS、中文搜索编码、`javascript:`/`file:`/`content:`/`intent:`/`tel:`/`data:`/`blob:` 等拒绝、内嵌账号密码拒绝、非法端口/控制字符拒绝、`localhost:8080` 与 IP 端口处理、空白 noop 等）。Rust `run_navigation_fixtures` 与 Kotlin `bridge.resolveInput` 在 `StorageAndRulesTest.sharedNavigationFixtures_matchRustAndKotlinResults` 跑同一份 TSV 断言 100% 一致。`acceptance.rs` + `StorageAndRulesTest` 验证重定向归并只记最终确认页 1 次、快速 A→B 旧回调不污染历史、子资源 404 忽略、HTTP 404/主框架错误不记历史、SSL 错误 `handler.cancel()` 且不记历史、无痕标签不产生访问记录 | 设备端历史/SSL 测试主要通过 `applyPageEvent` 输入模拟事件序列；`TestPages.kt` 准备了 `redirect/one`、`http404.html`、`subresource404.html` 等页面，但未单独跑真实外网失效证书握手测试 |
| **T08** | 迁移旧版本数据库、模拟磁盘满、事务失败和重启；旧数据可恢复，书签不重复，失败可见，无私密记录 | ✅ **通过** | `storage/tests/acceptance.rs::t08_migration_backup_idempotent_bookmarks_pagination_and_disk_full` 与 `StorageAndRulesTest` 验证：迁移前 SQLite Online Backup API 生成 `.pre-migration.bak` 并在事务内迁移；重复保存书签幂等不重复；注入事务失败返回类型化 `BridgeException.StorageWriteFailed` 且无部分写入；用 `PRAGMA max_page_count` 构造真实 `SQLITE_FULL` 返回 `BridgeException.StorageFull`；UI 状态栏提示“保存书签失败（当前更改未保存）”；无痕写入抛 `PrivateWriteDenied` | 旧版本 schema 样本目前主要是 v1 → v2 测试库，后续 schema v3+ 升级时需继续扩充迁移基线 |
| **T09** | 下载同名文件、另存到文档提供方、取消任务；拒绝摄像头和麦克风权限后网页仍可浏览 | ❌ **未实现** | 仅实现了“拒绝权限”的安全默认分支：`onPermissionRequest { request?.deny() }`、`onGeolocationPermissionsShowPrompt` 直接 `false`，因此拒绝摄像头/麦克风/定位后网页不会被授予权限（普通网页浏览本身继续可用）。**未实现** `DownloadManager` 下载（未设置 `setDownloadListener`）、`ACTION_CREATE_DOCUMENT` 另存为、blob/POST 下载处理、同名改名、下载进度查询与取消界面；也未实现“用户同意后授予摄像头/麦克风并申请 Android 运行时权限”的流程 | 整个 T09 功能块待开发（对应方案 §7 表格前 3 行及权限授予流程） |
| **T10** | 两种 ABI 运行混淆后的 Release，做 Rust 调用及数据库写读，检查 16KB 兼容；原生库和绑定加载成功，提交对齐检查和设备运行记录 | 🟡 **`x86_64`（4KB 与 16KB 页）完全通过；`arm64-v8a` 静态对齐全过、真机已能跑主界面，但缺真机完整自动化记录** | `BridgeReleaseTest` 在非 debuggable R8 混淆 Release 上通过 JNA 加载 `libbrowser_bridge.so`、执行 UniFFI `resolveInput`/`openTab`/`beginNavigation`/`applyPageEvent`/`saveBookmark`/`listBookmarks`/SQLite 关闭重开持久化，并验证类型化错误 `BridgeException.TabNotFound`。断言 `Os.sysconf(_SC_PAGESIZE)` 等于期望值（API 36 为 **16384**）且 `dumpsys package` 报告 **`pageSizeCompat=0`**（排除 Android 16 16KB 兼容模式假通过）。`check_alignment.py` 与 `zipalign -c -P 16 -v 4` 静态检查 `libbrowser_bridge.so`、JNA `libjnidispatch.so`、Compose `libandroidx.graphics.path.so` 全部 ELF `PT_LOAD >= 16384` 且 ZIP 偏移 16KB 对齐。用户已在 ARM 真机上安装并确认能输入网址（说明 `arm64-v8a` 原生库在真机上已能实际加载运行） | **GitHub `ubuntu-24.04-arm` runner 无 KVM 且官方模拟器不提供 `linux_arm64` 二进制，macOS arm64 runner label 实测不支持/排队不可用，因此 `arm64-v8a` 未在 CI ARM 模拟器运行**；`arm64-v8a` 真机上完整跑 `BridgeReleaseTest` / T03 / T04 并导出 `device-info` JSON 的自动化记录仍缺失 |
| **T11** | 同一批请求在关闭/开启过滤时各跑三轮，记录命中/误拦、P95 和页面加载差异；登录支付误拦则默认关闭 | ❌ **未实现（方案标注为可选项）** | `shouldInterceptRequest` 当前只用于 `WebViewAssetLoader` 本地测试页面分发，未接入 `adblock-rust` 或自定义规则引擎。方案 §10 明确“只有启用过滤时才要求 T11”，因此不阻塞无过滤版 M3 | 如未来做过滤，需按方案在后台线程编译规则、只读无锁上下文匹配、缺失来源/类型字段时跳过依赖规则并统计漏拦 |
| **T12** | 中文输入时重定向，旋转分屏，TalkBack 遍历控件，检查备份与最近任务；编辑不中断，焦点可达，界面无裁切，隐私边界符合第 5、6 节 | 🟡 **部分覆盖** | **中文输入与编辑保护**：改用 `TextFieldValue` 保存光标与 IME 组合文本，预填/全选只在“刚获得焦点”时发生，失焦与重定向不覆盖输入；`AddressBarInputUiTest` 输入中文关键词提交跳转通过。**旋转/Activity 重建**：`addressBarStillWorksAfterActivityRecreation` 调 `scenario.recreate()` 后重建视图绑定并输入新网址加载通过。**备份排除**：`allowBackup="false"` 且 `backup_rules.xml`、`data_extraction_rules.xml` 对 root/file/database/sharedpref/external 全量 `exclude`（代码与打包资源核查，未用 `adb backup`/设备迁移实测）。**最近任务**：无痕窗口 `FLAG_SECURE`（代码级检查，未截图实测任务卡片） | **未做**：① 真实拼音 IME 组合输入过程中发生网页重定向的竞态测试（自动化用的是 `performTextInput` 注入已提交文本）；② 分屏（multi-window）切换测试与 `onMultiWindowModeChanged` 重算隐私标志（当前 `updateSecureWindowFlag` 注释提到复核，但只在 `onResume` 与状态回调里调用，未覆写 `onMultiWindowModeChanged`）；③ **TalkBack 实机遍历**（部分按钮只有 `contentDescription` 测试 ID 如 `address_bar`/`new_normal_button`，TalkBack 会直接朗读这些英文 ID 而非中文语义标签，**这是正式版前需要修的无障碍问题**）；④ 深色主题/大字体缩放下“界面无裁切”截图验证（底部按钮行用了 `horizontalScroll`，极端大字体下需横向滚动） |

---

## 6. 已实现功能与架构现状（对照方案各章节）

### 6.1 模块分工与工程结构（对照方案 §3、§6）

代码已按方案分层落地（仓库根目录 `D:\AI\GONGZUOQU\CODEX\rust-android-browser`）：

```text
rust-android-browser/
├── rust/
│   ├── browser-core/          # 纯 Rust：URL/输入解析(navigation.rs)、标签与导航状态机(state.rs)、恢复/视图预算策略(policy.rs)
│   ├── storage/               # rusqlite 存储层：schema v2、迁移前一致性备份(.pre-migration.bak)、epoch/revision 乐观并发、书签与历史分页、清除事务
│   ├── android-bridge/        # UniFFI 0.29 导出 BrowserBridge（cdylib + rlib），flat_error 类型化 BridgeError，DTO 转换
│   └── uniffi-bindgen/        # host 端 Kotlin 绑定生成器 runner
├── android-app/src/main/java/dev/m0browser/
│   ├── M0Application.kt       # 进程启动最早执行 PrivateProfileJanitor（冷启动兜底清理），后台单线程初始化共享 SQLite BrowserBridge
│   ├── MainActivity.kt        # Compose 主界面：顶部地址栏、状态栏、WebView 容器、标签面板、书签/历史面板、底部操作栏、外部 Intent
│   ├── BrowserViewModel.kt    # 订阅 host/bridge 状态，后台协程查书签历史（Dispatchers.IO），桥未就绪时暂存用户输入（pendingUserInput）
│   └── browser/
│       ├── BrowserHost.kt     # WebView 生命周期与实例表、导航事件回传 Rust、预算回收、渲染进程退出处理、文件选择回调、安全设置
│       ├── ProfileController.kt # 无痕会话生命周期、Profile 命名与去重、PendingColdStart / PendingRetry / PausedNeedsUpdate 状态机、能力探测
│       ├── PrivateProfileJanitor.kt # 冷启动磁盘残留 Profile 目录/pref_store 清理（保留 Default）
│       ├── FileChooserRules.kt  # 文件选择 request_id/tab_id/view_id/nav_seq/origin 一次性回调状态机
│       └── TestPages.kt       # WebViewAssetLoader 本地 HTTPS 测试源（p0.html..pN.html、隔离探针、重定向、404、SSL 说明页）
├── fixtures/navigation.tsv    # Rust 与 Android 共用 28 条输入解析样本
├── scripts/check_alignment.py # 16KB ELF PT_LOAD 与 ZIP 偏移对齐检查脚本
├── scripts/run_emulator_suite.sh # CI 模拟器分套件测试与失败收集脚本
└── .github/workflows/
    ├── m0.yml                 # 主 CI：4 个 Job（rust-tests / build-release / emulator-tests×3 / publish-preview-apk）
    └── emulator-rerun.yml     # 手动 workflow_dispatch：复用已构建 APK 重跑模拟器（注意：其矩阵仍写着 api35 ps16k 旧配置，未同步主工作流的 API 36 修正，下次使用前需对齐）
```

**跨语言职责边界**（与方案 §3 表格一致）：

- 标签 ID、顺序、选中项、模式、确认地址、`nav_seq` 与视图绑定由 Rust `BrowserCore` 持有；Compose 只订阅快照。
- `view_id` 每次建 WebView 重新分配，`nav_seq` 每轮主框架导航递增；`unbindView(tabId, viewId)` 在桥层核对 `view_id` 匹配后才解绑，旧 Activity 释放旧视图不会误删新 Activity 已绑定的视图。
- 书签、历史、普通标签恢复信息全部存于应用私有目录 `filesDir/browser.db`（SQLite），Cookie 不进 Rust/SQLite。
- 数据库初始化与查询放在后台线程（`Dispatchers.IO` / `bridgeExecutor`）；WebView 操作强制主线程（`BrowserHost.ensureMainThread()`）。Rust 不持有 Activity 或 View 引用。
- 导出错误为类型化 `BridgeException`（`InvalidInput`、`StaleBinding`、`TabNotFound`、`InputRejected`、`PrivateWriteDenied`、`StorageFull`、`DatabaseBusy`、`MigrationFailed`、`StorageUnavailable`、`StorageWriteFailed`），使用 `#[derive(uniffi::Error)] #[uniffi(flat_error)]`，序列化格式与 Kotlin `ErrorTemplate`（is_flat=true）逐字节对齐。
- 界面已实现的交互功能：多标签新建/切换/关闭、普通与无痕标签分组列表、“一键关闭全部无痕标签”、平板横屏常驻标签栏（`screenWidthDp >= 600` 且横屏时显示 `LandscapeTabStrip`）、本地书签新增与列表打开、本地历史列表打开、按范围清除数据（清历史保留当前打开普通标签、清已保存标签、清全部浏览数据且书签需显式选择才删、清全部书签）。

### 6.2 地址栏、导航与安全基线（对照方案 §4、§8）

**已实现：**

- **输入解析**：空白 noop；裸域名/IP/localhost 补 HTTPS；中文或普通文字按搜索引擎模板 URL 编码（不做联网联想）；显式不支持的协议（`javascript:`、`file:`、`content:`、`intent:`、`ftp:`、`data:`、`about:`、`blob:`、`tel:`、`mailto:` 等）直接拒绝并在状态栏提示原因，绝不退化成搜索；拒绝控制字符、userinfo（账号密码）、非法端口（非数字、超 65535）。
- **HTTP 与 HTTPS**：支持显式 `http://`（`usesCleartextTraffic="true"`），状态栏持续提示“当前页面使用 HTTP 明文连接（不安全）”；混合内容 `MIXED_CONTENT_NEVER_ALLOW`；HTTP 地址不作为自动恢复 URL（`restore_url` 只存简单 HTTPS）。
- **搜索模板**：`fixtures/navigation.tsv` 和 Rust `SearchEngine` 支持 DuckDuckGo / Google / Bing。**注意一处实现差异**：为了兼顾共享测试样本，Rust `DEFAULT_ENGINE_ID` 与 fixtures 仍保留 `duckduckgo`，但 **UI 地址栏默认搜索 `BrowserHost.DEFAULT_SEARCH_ENGINE_ID` 已改为 `"bing"`**（原因：DuckDuckGo 在中国大陆网络环境下通常不可达，用户输入中文关键词若走 DDG 会表现为“搜不出来”）。外部链接 `ACTION_VIEW` 与普通网页跳转解析仍传 `duckduckgo`，但由于都是完整 URL（`load` 分支），不会触发搜索 URL 拼接。
- **历史与导航确认**：使用 `view_id` + `nav_seq` + `onPageStarted`/`onPageCommitVisible`/`onPageFinished` + `redirectUrls` 集合判断归属；同一轮重定向只给最终确认页记一条访问；子资源 404 忽略；HTTP 主框架错误、主框架加载失败、SSL 错误、无痕导航均不写入历史；标题只作显示，地址栏显示 `confirmedUrl`。
- **安全设置**：`WebView.setWebContentsDebuggingEnabled(false)`；`javaScriptEnabled = true`、`domStorageEnabled = true`；`allowFileAccess = false`、`allowContentAccess = false`、`allowFileAccessFromFileURLs = false`、`allowUniversalAccessFromFileURLs = false`；不向网页注入任何 `addJavascriptInterface`；`onReceivedSslError` 强制 `handler.cancel()`；`setSaveFormData(false)`、`webView.isSaveEnabled = false`；未在代码或日志中打印网页 URL / 标题。
- **外部 `ACTION_VIEW` 入口**：Manifest 声明 `http`/`https` 的 `VIEW`/`BROWSABLE` intent-filter；外部传入内容经 `resolveInput(..., "external_view")` 严格校验（拒绝非网页地址、带凭据地址和一切非 http/https 协议），通过后**新建独立普通标签**打开（不能指定无痕或已有标签，不能指定本地文件）。
- **Activity 生命周期与恢复（本次新修）**：
  - 每个 `MainActivity` 拥有自己的 `BrowserHost`，绑定到应用级共享的真实 SQLite `BrowserBridge`；首次冷启动桥未就绪时暂用独立内存桥占位（配 `placeholderBridgeRef` 与 `placeholderHost` 管理生命周期），桥就绪后 `switchHost` 一次性切换，绝不出现“回调已同步切到真桥后又被 `return placeholder` 覆盖”的问题（`hostReplaced` 守卫 + 返回值取自当前 `host`）。
  - 切换/恢复 host 时根据真实桥快照恢复选中标签（无选中但有普通标签则选第一个普通标签，完全无标签则自动新建一个普通标签），保证用户打开 App 永远不会卡在“0 标签空壳”。
  - `onDestroy` 一律释放本 Activity 创建的 WebView 并 `saveNormalTabsNow()`（`unbindView` 的 `view_id` 保护确保不影响新 Activity 视图），避免旋转/深色模式切换后旧视图残留在旧容器或泄漏渲染进程。
  - `BrowserViewModel.attachHost` 切换 host 时立即用 `h.currentSnapshot()` 更新 `_uiState`，不再等下一次事件才刷新界面。

**部分实现 / 与方案有偏差（如实列出）：**

1. **地址栏位置与方案不同**：方案 §3 建议“手机默认使用底部地址栏”。为了彻底避开软键盘遮挡与 `imePadding` 布局问题，当前实现把 `AddressBar` 固定在**屏幕顶部**（带 `safeDrawingPadding().imePadding()`），底部保留 `BottomActionBar`（后退、刷新、标签数、普通+、无痕+、关闭全部无痕、收藏 ☆、书签/历史）。这是原型阶段为输入可用性做的主动取舍。
2. **页面内 `tel:` / `mailto:` 未做确认跳转系统应用**：`shouldOverrideUrlLoading` 对非 `load` 决策一律拦截并提示“页面跳转已被安全策略拦截”，因此网页里点电话/邮箱链接目前不会弹系统确认框（安全上更保守，但缺方案要求的“确认后交给系统”便利路径）。
3. **`onCreateWindow` 弹窗未创建新标签**：当前 `onCreateWindow` 对非用户手势弹窗提示“已拦截非用户手势触发的弹窗”，即使用户手势触发也返回 `false` 并提示“弹窗窗口未在 M0 打开，请在当前标签继续操作”。因此方案要求的“有手势的新窗口创建同模式同 Profile 新标签并显示独立来源”尚未实现（部分网银/登录 OAuth 弹窗站点可能受影响）。
4. **第三方 Cookie 与 Safe Browsing 未显式配置**：代码未显式调用 `CookieManager.setAcceptThirdPartyCookies` 或 Safe Browsing 开关，当前行为取决于系统 WebView 默认策略。方案 §8 建议“默认限制第三方 Cookie、启用可用的 Safe Browsing”，正式版前建议显式配置并测试登录兼容性。
5. **返回键行为未覆盖全部方案分支**：当前 `onBackPressed` 顺序为：`addressEditing` → 收起键盘并恢复当前确认 URL；`showTabsPanel` / `showLibraryPanel` → 关闭面板；`viewModel.back()`（WebView 历史后退）→ 成功则消费；否则 `super.onBackPressed()` 退出。**未实现**全屏视频退出分支（当前也未实现全屏视频回调 `onShowCustomView`），**未实现**“返回打开此页的父标签（opener）”逻辑（`openTab` 未传 `opener_id`）。
6. **占位页恢复限制较严**：自动恢复 URL 限定为无 userinfo、无 query、无 fragment 的 HTTPS 地址（`policy.rs`）。因此带 `?` 参数的网页、HTTP 网页、重定向后的非简单地址在冷启动或视图回收后不会自动加载，而是显示“后台标签处于占位状态（按需加载）”并提供“重新打开此页”按钮（点按钮或直接在地址栏回车即可打开）。这是按方案防敏感参数与表单重放的保守设计，但用户可能会把“冷启动看到占位页”理解成“页面丢了”。

### 6.3 无痕会话与隐私边界（对照方案 §5）

- **Profile 分配与隔离**：开启无痕前检查 `WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)`；不支持则抛 `PrivateSessionException("multi_profile_unsupported", "当前系统 WebView 不支持独立多 Profile…")`，普通浏览完全不受影响。支持时同一轮无痕会话共享一个 `private_<uuid4>` Profile；新 `WebView` 在任何配置/恢复/导航之前立即 `WebViewCompat.setProfile`；绑定失败销毁 WebView 并回滚标签注册。
- **持久化阻断**：Rust `TabStateMachine` 对无痕标签拒绝历史写入、标签快照保存、书签保存（`PrivateWriteDenied`）；无痕不进入 `rememberSaveable`；关闭表单数据与 WebView 状态保存。无痕模式下 UI 禁用新增书签按钮（`enabled = !isPrivate`）。
- **关闭与删除语义（基于实测 Chromium 行为做了精确区分）**：
  - 实测 Chromium（含 API 35 的 Chromium 124）源码与行为：`AwBrowserContext` 一旦在本进程通过 `setProfile` 实例化，**在本进程生命周期内一直驻留**，即使 `WebView.destroy()` 后立刻 `ProfileStore.deleteProfile(name)` 也会抛 `IllegalStateException("Cannot delete in-use profile ...")`（Chromium 自带 `MultiProfileTest.testCannotDeleteProfileInUse` 验证了这一点）。
  - 因此 `ProfileController` 把 `deleteProfile` 失败分为两类处理：
    1. **本进程已加载导致的 `in-use` 拒绝**：记入 `PendingColdStart`（同步 `commit()` 到 SharedPreferences + 写 `filesDir/pending_profile_cleanup.txt` 并 `fsync`），**不增加失败计数、不暂停新无痕会话**；本进程内新会话立即分配全新 UUID 名称（`neverReuseNames` 保证任何路径都不复用旧名称）。下一次冷启动时旧 Profile 未在内存实例化，先由 `PrivateProfileJanitor` 清磁盘目录、再由 `ProfileStore.deleteProfile` 删注册项，真正完成清理。
    2. **非 in-use 的真实删除失败**：进入重试队列，未在启动时清理成功的持续失败累计达到 **3 次**才进入 `PausedNeedsUpdate`（暂停新无痕会话并提示更新系统 WebView），普通浏览始终可用。
  - UI 文案如实区分“已提交删除（磁盘异步清理中）”与“名称已不存在”，**绝不承诺立即物理擦除磁盘**。清理过程从不调用 `getProfile`/`getOrCreateProfile` 去“碰”待删对象，也不调用默认 `CookieManager` 全局清除。
- **冷启动磁盘兜底（`PrivateProfileJanitor`）**：在 `M0Application.onCreate()` 最开头、任何 WebView 或 `ProfileStore` 初始化之前、仅主进程同步执行。原因是 Chromium 的 `app_webview/pref_store`（记录 `profile.list` 与 `profile.counter`）异步批量落盘，`SIGKILL` 后计数器可能回滚，而 IndexedDB LevelDB 日志已落盘，若不清理目录，Chromium 重启后可能把新 Profile 分配到残留旧数据的 `Profile <N>` 目录。Janitor 清除非 `Default` 的 `app_webview/Profile <N>`、`cache/WebView/Profile <N>`、`WebViewProfilePrefsProfile <N>*` XML/.bak 及过时的 `pref_store`；**绝不触碰 `Default`**（普通窗口 Cookie/缓存/配置完整保留）。

---

## 7. 真机“网址输不了”问题复盘（2026-12-24 已解决）

### 7.1 问题现象与用户确认

- **现象 1（构建产物形态）**：用户看到 GitHub 构建出来的是 `m0-apks`（解压后两个 APK），提出“怎么是apks”。
  - 处理：解释 GitHub CI artifact 自动 zip 打包机制；配置固定预览签名；在 `main` 分支全绿后自动发布单文件 `rust-browser-m0.apk` 到固定 Release `m0-preview`；本地 `Downloads` 中的旧空文件/异签名文件已统一替换，消除点错旧包的风险。
- **现象 2（地址栏输入失败）**：用户安装测试后反馈“我刚才测试网址输了不了”。
  - 最终结果：完成修复并通过 API 29 / 35 / 36 全部 UI 自动化测试后，用户真机复测确认 **“可以输入了”**。

### 7.2 根因清单（共 7 类问题叠加）

1. **`MainActivity` 初始化“假桥覆盖真桥”竞态（最核心，解释了“第一次能用、切后台/旋转后又输不了”）**
   - 旧代码 `createOrReuseHost()` 先 `host = placeholder`（内存 `createInMemory()` 桥），再注册 `app.getBrowserBridge { ... host = realHost ... }` 回调，最后 `return placeholder`。
   - `M0Application.getBrowserBridge()` 在 `sharedBridge` 已存在时**在当前线程同步执行回调**：回调里刚把 `host` 设为 `realHost`，函数返回 `placeholder` 后外层 `host = createOrReuseHost()` 又把它**覆盖回内存占位桥**。
   - 表现：Activity 因旋转、深色模式切换、语言切换、后台回收重建（或测试类里跑第二个测试方法）后，UI 的 `host` 连到 `selectedTabId` 永远为 `null` 的空壳内存桥，真实网页即使加载在别的 host 上也看不见，输网址没有任何可见反应。
   - CI 上该 bug 以“`AddressBarInputUiTest` 第 1 个 HTTP 测试通过、第 2 个测试卡在 `real bridge ready and initial tab present` 30 秒超时”的形式在三台模拟器上同时暴露（Run `51565353187`）。
2. **手指点击“前往”按钮时的失焦覆盖竞态（真人手指操作才容易踩中，早期模拟器 `performClick` 没暴露）**
   - 旧版输入框在失焦时把 `isEditing` 置 `false`，`LaunchedEffect(selectedTabId, selectedUrl, isEditing)` 一检测到 `!isEditing` 就立刻把输入框文字重置回 `selectedUrl`。
   - 手指**按下**“前往”按钮（touch-down）时焦点转移触发输入框失焦，文字立刻被刷掉；手指**抬起**（touch-up）触发按钮 `onClick` 时，提交的已经是旧网址或空字符串。
   - 修复：`LaunchedEffect` 的 key 不再包含 `addressEditing`（用 `rememberUpdatedState` 读取最新编辑态），只在标签切换或 `confirmedUrl` 真正变化且非编辑态时同步；`onSubmit` 在本地先取 `addressValue.text` 快照再清焦点。自动化测试改用 `performTouchInput { click() }` 注入真实 touch-down/up 事件验证该路径。
3. **软键盘遮挡地址栏 + 地址栏放在底部**：原输入框在底部工具栏且无 `imePadding()`，键盘弹出后把输入框或按钮盖住。修复为把 `AddressBar` 移到根 `Column` 顶部，加 `.safeDrawingPadding().imePadding()`，`windowSoftInputMode="adjustResize"`。
4. **中文 IME 组合输入被 `String` 状态与焦点回调打断**：改用 `TextFieldValue` 保留光标/选区/组合区间；仅在焦点从 `false → true` 跳变（`gainedFocus`）时全选 `selectedUrl`，重复 focus 回调不再覆盖用户已输入内容；按 IME Go / 点“前往” / 按系统返回键时主动 `clearFocus` 并隐藏键盘。
5. **网址加载进隐藏 WebView（白屏假死）**：`ensureViewForTab` 新建的 WebView 默认 `visibility = GONE`，原先只有 `selectTab` 会调 `renderSelectedTab()`；如果当前标签没有可用视图或选中态不一致，`submitAddressInput` 直接把 URL 加载进隐藏视图。修复为提交时确保标签选中（`bridge.selectTab`）、`applyViewBudget()`、`renderSelectedTab()` 设 `VISIBLE` + `bringToFront()`、`webView.requestFocus()` 后再 `loadUrl(url)`，并把“正在打开/正在搜索/加载错误码/HTTP 提示”写到顶部状态栏。
6. **默认搜索引擎与 HTTP 明文策略冲突**：
   - UI 默认搜索引擎改为 `bing`（解决国内 DuckDuckGo 不可达导致“搜了没反应”）。
   - `AndroidManifest.xml` 原 `usesCleartextTraffic="false"` 与方案 §4.1“接受 HTTP 并明示不安全”直接矛盾，导致用户输 `http://` 时 WebView 直接拒绝加载；已改为 `true`（保持混合内容禁止，HTTP 加载时显示明文风险），并新增本地 `ServerSocket` HTTP 服务测试在 Android 10/15/16 实测 `http://` 页面加载与警告提示。
7. **顺带修复的桥初始化时序与错误编码问题**：
   - `BrowserViewModel.submitInput` 在真实桥还在后台初始化时不再直接丢弃输入，而是存入 `pendingUserInput` 并提示“浏览器内核初始化中，马上为你打开…”，桥就绪或 `attachHost` 后由 `flushPendingInput()` 补发。
   - `BridgeError` 改为 `#[uniffi(flat_error)]`，修复混淆 Release 下跨 UniFFI 传类型化异常时 Kotlin 端 `BufferUnderflowException`。

### 7.3 新增的防回归测试（`AddressBarInputUiTest.kt`，3 个 `@Test`）

| 测试方法 | 覆盖内容 |
|---|---|
| `userTypesUrlIntoAddressBarAndPageLoadsInVisibleWebView` | 等真实桥就绪并断言选中标签存在于真实 SQLite 桥 → 点击 `address_bar`、清空、输入 URL、断言输入框文字等于 URL → `performImeAction()` → 主线程断言选中 WebView `visibility == VISIBLE` 且 `url`/`confirmedUrl` 匹配目标 URL → 新建普通标签输入“安卓浏览器”断言文本未被清空 → 用真实触摸事件点击 `address_go`（“前往”）→ 断言跳转必应搜索 URL |
| `cleartextHttpUrlTypedInAddressBarLoadsAndShowsInsecureWarning` | 在 App 进程内启动 `127.0.0.1` 本地 HTTP `ServerSocket` → 输入 `http://127.0.0.1:<port>/plain` 断言输入框文字正确 → IME Go 提交 → 断言 WebView 可见且 URL 为该 HTTP 地址 → 断言状态栏显示“HTTP 明文连接” |
| `addressBarStillWorksAfterActivityRecreation` | 首次断言选中标签在真实 SQLite 桥 → 调用 `rule.activityRule.scenario.recreate()` 模拟 Activity 重建（旋转/配置变化）→ 等重建后新 host 就绪并再次断言在真实 SQLite 桥 → 输入 `https://appassets.androidplatform.net/test/p6.html` 并 IME Go → 断言可见 WebView 加载目标 URL 且标签 ID 属于真实桥 |

---

## 8. CI 验证矩阵与运行证据

### 8.1 最新全绿 Run `51568819863` 概况

- 触发提交：`0841abc`（`main`）
- 持续时间：约 10 分钟（2026-12-24 10:47–10:57 UTC）
- Job 结果：
  1. `rust-tests`：✅ `cargo test --locked --workspace`（host 共 **15 个 `#[test]` 测试函数**：`browser-core` 8 个、`storage` 4 个、`android-bridge` 3 个，部分函数内部循环跑多条 TSV 样本）+ `cargo clippy --locked --workspace --all-targets -- -D warnings` 全部通过。
  2. `build-release`：✅ 交叉编译 `arm64-v8a` 与 `x86_64`（`cargo ndk ... --platform 29`），生成 UniFFI Kotlin 绑定并同步 `navigation.tsv`，构建 R8 混淆非 debuggable 的 Release 与 Release androidTest 两个 APK；`check_alignment.py` 与 `zipalign -c -P 16 -v 4` 全过。
  3. `emulator-tests`（3 个并行矩阵）：✅ 全部通过，`fail-fast: false`，测试脚本保证**跑完该套件内所有测试类后才汇总失败退出码**，避免只报第一个失败掩盖后面的问题。
  4. `publish-preview-apk`：✅ 证书 SHA-256 校验通过后，将单文件 `rust-browser-m0.apk` 发布到 `m0-preview` Release。已从不带认证态的公网直链重新下载验证：HTTP `200`，`Content-Type: application/vnd.android.package-archive`，大小 `22,112,342` 字节，签名证书与预期预览密钥一致，本地重跑 `check_alignment.py` 返回 `"ok": true`。

### 8.2 三台模拟器环境与实测清单

| 矩阵名 | Android / SDK | 镜像 target | ABI / 页大小 | WebView 版本 | `MULTI_PROFILE` | 页大小兼容检查 | 通过测试方法数 |
|---|---|---|---|---|---|---|---|
| `api29_x86_64_no_multi_profile` | Android 10 / API 29 | `google_apis` | `x86_64` / **4096 B** | `com.google.android.webview 74.0.3729.185` | `false`（真实缺能力） | 4KB 原生运行 | **13 个**全部通过 |
| `api35_x86_64_full_suite` | Android 15 / API 35 | `google_apis` | `x86_64` / **4096 B** | `com.google.android.webview 124.0.6367.219` | `true` | 4KB 原生运行 | **15 个**（含真杀进程 Phase 2）全部通过 |
| `api36_x86_64_ps16k` | Android 16 / API 36 | `google_apis_ps16k` | `x86_64` / **16384 B** | `com.google.android.webview 133.0.6943.137` | `true` | **`pageSizeCompat=0`**（确认未落入 16KB 兼容模式） | **13 个**全部通过 |

**各套件执行的测试类与结果**：

| 测试类 / 用例 | 测试内容 | API 29 (`api29`) | API 35 (`full`) | API 36 (`ps16k`) |
|---|---|---|---|---|
| `BridgeReleaseTest` | T10：混淆非 debuggable Release 上 JNA/UniFFI 调用、类型化错误、SQLite 写读重开持久化、16KB 断言 | OK (1) | OK (1) | OK (1) |
| `StorageAndRulesTest` | 28 条共享 TSV 两端一致性、T05、T07+T08、T06 规则状态机 | OK (4) | OK (4) | OK (4) |
| `AddressBarInputUiTest` | 地址栏输入 URL / 中文点前往 / HTTP 明文加载 / `recreate()` 后输入 | OK (3) | OK (3) | OK (3) |
| `PrivateIsolationTest`（或 `t03` 单方法） | 支持 `MULTI_PROFILE` 时测 T03 四通道隔离矩阵；API 29 测拒绝无痕且普通标记保留 | OK (1)（走 `t03` 单方法，实测拒绝分支） | OK (1)（T03 全隔离矩阵） | OK (1)（走 `t03` 单方法，实测 T03 全隔离矩阵） |
| `PrivateLifecycleTest` | T04 冷启动 Janitor、in-use 延后清理、删除失败重试不复用名称、缺能力拒绝 | OK (4) | OK (4) | OK (4) |
| `TabRestoreAndRecoveryTest` | T01/T02 20 标签冷启动 0 WebView、两轮切换 ≤3 常驻、崩溃处理回调 | 未在该套件跑 | OK (1) | 未在该套件跑 |
| T04 两阶段真杀进程（`PrivateProcessKillRunner` + `t04_phase2_verifyColdStartAfterKillProcess`） | Phase 1 自杀进程，Phase 2 冷启动验证孤儿清理、名称不复用、新会话四通道干净、普通 Cookie 保留 | 未在该套件跑 | Phase 1 预期崩溃退出（`shortMsg=Process crashed`），Phase 2 **OK** | 未在该套件跑 |

### 8.3 方案 §10 要求的设备覆盖差距

方案要求首轮覆盖 **Android 10、12、14、16 和发布时最新稳定版**，且选 **Pixel 真机 + 至少一款国产厂商真机**，分别覆盖支持/缺失 `MULTI_PROFILE` 的 WebView。

当前实际覆盖：

- ✅ Android 10（API 29，WebView 74 无 `MULTI_PROFILE`）模拟器
- ✅ Android 15（API 35，WebView 124）模拟器
- ✅ Android 16（API 36，16KB 页，WebView 133）模拟器
- 🟡 用户个人手机（ARM 真机）：已实测“能安装并输入网址打开页面”，具体机型、Android 版本、WebView 包名/版本、`MULTI_PROFILE` 支持情况尚未记录进仓库测试报告
- ❌ Android 12（API 31/32）、Android 14（API 34）模拟器/真机未跑
- ❌ Pixel 实体机 T03/T04/T10 复测未跑
- ❌ 国产厂商真机 T03/T04 复测未跑（尤其需要验证厂商定制 WebView 对 `MULTI_PROFILE`、`ProfileStore.deleteProfile` 和 `PrivateProfileJanitor` 的行为）

---

## 9. 构建过程中排掉的工程坑（供后续维护参考）

1. **UniFFI 错误类型编码（`BufferUnderflowException`）**：早期 `BridgeError` 用普通 `#[derive(uniffi::Error)]`（enum 形参编码），在混淆 Release 下 Kotlin 抛异常解码触发 `BufferUnderflowException`。改为 `#[uniffi(flat_error)]` 并写 Rust 字节布局测试对齐 Kotlin `ErrorTemplate` 解码格式后稳定通过。
2. **`cargo-ndk 4.1.2` 短参数冲突**：`-p` 是 Cargo `--package`，Android API level 必须用 `--platform 29`（或 `-P 29`）。
3. **CI 模拟器镜像稳定性**：
   - `api35` 的 `google_apis_ps16k` 镜像在 GitHub runner 上启动阶段 `system_server` 出现约 25%–50% 的 ART 崩溃率；已将 16KB 页矩阵迁到 **API 36 `google_apis_ps16k`**，并设置 `disable-animations: false`。
   - macOS arm64 模拟器路线实测不通：`ubuntu-24.04-arm` 无 KVM 且官方模拟器无 `linux_arm64` 可执行文件；`macos-14` 报 runner label 不支持，`macos-15` 长时间排队。已从主阻塞矩阵移除不可用的 arm64 模拟器项（`README.md` 如实说明 `arm64` 运行覆盖缺口）。
   - Android 16 16KB 设备上非对齐 native 库可能被系统静默放进 `page-size compat mode` 运行而不报错；CI 通过 `dumpsys package` 断言 `pageSizeCompat=0` 防止“假 16KB 通过”。
4. **主线程死锁与测试线程 WebView 跨线程调用**：
   - 仪器测试线程与主线程互相 `CountDownLatch.await` 曾导致死锁；`M0TestSupport` 统一约定：回调式 `evaluateJavascript` 在主线程发起但 latch 在等待线程 await，`runOnMainSync` 在异常时原样抛出原始 `Exception`/`Error` 不包一层 `RuntimeException`。
   - 测试轮询 lambda 里直接在 `Instr:` 线程读 `webView.url` 会抛 `All WebView methods must be called on the same thread`，且会被 `waitUntil` 重试吞掉直到超时；所有 WebView 属性读取已统一包在 `M0TestSupport.runOnMainSyncReturn { ... }` 内。
5. **签名一致性**：
   - GitHub hosted runner 默认 AGP debug keystore 每台机器随机生成，导致每次 CI 产物签名不同、用户无法覆盖安装（报签名冲突）。
   - 已生成固定 RSA-2048 PKCS12 预览密钥，通过 GitHub Secrets（SealedBox 公钥加密写入）保存 4 个 `M0_KEYSTORE_*` Secret，CI 还原临时 keystore 同时签主 APK 与测试 APK，`publish-preview-apk` 用去冒号归一化后的 SHA-256 对比 `keytool` 与 `apksigner` 输出，防止“私钥不一致却把包发出去”。
6. **Release 混淆后测试编译链接**：测试 APK 单独过 R8，引用被混淆重排签名的类会出现 `NoSuchMethodError`；已通过 `-applymapping` 配合对 `kotlin.**`/`androidx.**` 等共享运行时包 `keep { *; }` 解决。

---

## 10. 已知限制、风险与与方案的偏差汇总

1. **预览签名 ≠ 正式发布签名**：当前签名密钥自签 CN=`M0 Browser Preview`，用于原型预览和覆盖升级；正式发布需要生成独立的正式发行密钥（妥善离线备份，丢失无法给已安装用户覆盖升级）、配置 Play App Signing / AAB 或各渠道签名 APK，并附第三方开源许可证清单、隐私说明与 WebView 更新指引（目前仓库尚未生成完整的许可证汇总与隐私政策文档）。
2. **`arm64-v8a` 运行证据只有真机手动可用性，没有自动化测试报告**：用户真机能打开和输入说明 `arm64` `.so` 可加载，但 T03/T04/T10 尚未在 ARM 真机上自动跑一遍并导出 `device-info` JSON。
3. **厂商 WebView 差异风险**：国内部分 ROM 自带 WebView 对 `MULTI_PROFILE`、`ProfileStore` 或后台渲染进程管理有修改；方案明确要求 Pixel + 至少一款国产真机复测 T03/T04，未完成前不能对“所有安卓机都支持独立无痕”做承诺。
4. **冷启动 `PrivateProfileJanitor` 的清理力度（已在 M0 第二轮安全修复中彻底改写，以下为最新事实，取代 `0841abc` 时期的旧行为描述）**：清理器**绝不删除 `pref_store`**，也**绝不扫描删除所有非 `Default` 目录**。预初始化 `sweepOnColdStart` 仅在账本健康、精确 `mapping` 归属明确、无冲突且 `pref_store` 严格 `VALID`、WebView 主版本 ∈ `{124, 133}` 时才清理对应孤儿目录；`ProfileStore` 初始化后由后置对账 `sweepReconciledDisk` 在实时注册表交叉确认下回收先前世代孤儿目录。未入账目录与非私有命名 Profile 永不自动删除，因此未来即便引入“无痕会话跨进程恢复”也不会误删普通命名 Profile（但仍须将跨进程存活会话记录标为 `ACTIVE`/`loadedProcessInstanceId` 保护）。`Default` 目录与登录态在 T04/A08 中验证 `normal_cookie_preserved: true`。
5. **弹窗、支付/登录跳转兼容性**：`onCreateWindow` 当前直接拒绝开新窗口（返回 `false`），部分需要弹窗授权的网站流程走不通；`tel:`/`mailto:` 在网页内点击会被直接拦截。
6. **下载功能（T09 管理器尚未实现，但安全拦截已在 `d1db9bc` 落地）**：`WebView` 现已显式设置 `DownloadListener`（提交 `d1db9bc`）**主动阻止一切自动下载**（不写公共存储、不拉起外部下载/安装 Intent，并在状态栏提示已阻止），修复了早期版本默认行为依赖 WebView 厂商实现的不一致问题；完整用户确认后的 HTTPS 下载管理属于 M2 T09 功能，仍未实现。
7. **媒体权限当前一律拒绝**：摄像头、麦克风、定位在网页侧申请时直接 `deny()`。好处是安全且隐私零泄露；代价是网页视频会议、扫码、网页录音功能不能用。
8. **无障碍标签用了测试 ID**：地址栏与部分按钮的 `contentDescription` 设成了英文测试标识（`"address_bar"`、`"address_go"`、`"tabs_button"`、`"new_normal_button"`、`"new_private_button"`），方便自动化定位，但对开启 TalkBack 的用户不友好（会朗读英文 ID 而不是“地址栏/前往”）。正式版前应改用 Compose `testTag` 做自动化定位，把 `contentDescription` 还给用户可读的中文语义描述（或两者并存）。
9. **辅助工作流 `emulator-rerun.yml`**：`api36_x86_64_ps16k` 目标已同步为 API 36 `google_apis_ps16k`（提交 `52c2c83`）；目前其 `disable-animations` 仍为 `true`（主工作流 `m0.yml` 为 `false`），其余矩阵与页大小期望参数一致，不影响本次验收结论。

---

## 11. 下一步建议（按优先级排序）

### P0 — 补齐真机可信度（对应 M0/M1 放行缺口）

1. **在用户的真机上跑一遍完整仪器测试并导出报告**（在电脑上用 `adb install -r -t` 装同预览签名的主 APK 与 CI 构建出的 `android-app-release-androidTest.apk`，跑 `BridgeReleaseTest`、`PrivateIsolationTest`、`PrivateLifecycleTest`）。这样可以拿到 `arm64-v8a` 真机上 T03、T04、T10 的正式 `deviceInfoJson` 记录，填补 T10“双 ABI 均运行”的硬缺口。跑之前先确认手机机型/WebView 是否支持 `MULTI_PROFILE`。
2. **记录真机设备信息**：机型、Android 版本、WebView 包名与版本、ABI、页大小、`MULTI_PROFILE` 支持情况、常驻视图数。
3. **把 `contentDescription` 与 `testTag` 分离**：测试改用 `onNodeWithTag(...)`，界面的 `contentDescription` 换成中文可读标签，顺手修掉 TalkBack 朗读英文 ID 的问题。
4. **同步 `emulator-rerun.yml` 矩阵**：将 ps16k 改为 API 36 `google_apis_ps16k`，加 `disable-animations: false` 与 `pageSizeCompat=0` 检查。

### P1 — 补齐 M1 日常浏览体验

1. **新窗口（`onCreateWindow`）支持**：对有用户手势的 `target="_blank"` 创建同模式、同 Profile（无痕会话继承当前 `session`）的新标签，并在标签上显示来源提示；非用户手势弹窗继续拦截。
2. **网页内 `tel:` / `mailto:` 确认**：主框架用户手势点击时弹原生确认框，用户确认后再 `startActivity` 交给系统，其余外部协议继续拒绝。
3. **第三方 Cookie 与 Safe Browsing 显式策略**：默认限制第三方 Cookie（同时评估必须跨站登录场景的兼容性），启用 WebView Safe Browsing，补充对应回归测试。
4. **补真实渲染进程被杀测试**：用 `adb shell kill` 杀 WebView 沙箱渲染进程 PID（而非只调宿主处理函数），验证系统 `onRenderProcessGone` 回调链路与“无连续重载”。
5. **补 Android 12（API 31/32）与 Android 14（API 34）模拟器矩阵**，扩大系统版本覆盖。
6. **（可选 UX 改进）地址栏位置偏好确认**：当前地址栏固定在顶部与方案 §3“底部地址栏”建议不同，可与用户确认偏好后再决定是否调整（若改回底部，必须保留 `imePadding()` 与失焦不清空逻辑）。

### P2 — 完成 M2（T09 下载与权限 + T06 真选择器实测）

1. **实现下载（T09）**：设置 `setDownloadListener`，仅把用户确认、可独立获取的 HTTPS GET 交给系统 `DownloadManager`（保存到公共 Downloads，文件名过滤分隔符与控制字符、重名自动改名、可查进度、失败显示原因、不自动打开/安装）；无法确认可独立重取的登录态/POST/blob 下载如实提示“暂不支持直接下载”，绝不把 Cookie/授权头转交外部应用。另存为 `content://` 走 `ACTION_CREATE_DOCUMENT` + 应用自身 `ContentResolver` 流写入（注意系统 `DownloadManager.setDestinationUri` 不支持 SAF `content://`）。按方案规定无痕首版关闭下载。
2. **实现受控权限授予**：摄像头/麦克风仅限 HTTPS，逐项弹窗展示请求来源与权限类型，依次取得“用户站点同意”和“Android 运行时权限”，回调前复核页面 `topOrigin` 是否仍匹配；未知/过期请求一律拒绝。实现后再跑 T09 后半段验收。
3. **T06 真机文件选择器端到端测试**：使用 UI Automator / 预置 MediaStore 测试图片在真实系统选择器中选文件，验证选完文件跳转/取消/旋转后的交付行为。

### P3 — 发布准备（M3）

1. 无障碍（TalkBack 遍历、字体放大布局检查、分屏 `onMultiWindowModeChanged` 下 `FLAG_SECURE` 即时复核）、备份排除实测、最近任务隐私截图检查。
2. 性能与内存基线报告：20 标签场景采集 `dumpsys meminfo` PSS、首屏耗时分布、视图常驻数。
3. 生成正式发行签名密钥（离线安全保管）与签名 AAB/APK 流程；整理第三方许可证清单（注意方案 §2 提到的参考项目许可：Candy Browser 为 PolyForm Noncommercial 1.0.0 非商业限制、EinkBro 为 GPL-3.0；**本项目代码为独立实现，未复制第三方应用源码**，当前 `Cargo.toml` 声明 crate license 为 `Apache-2.0`，正式发布前需确认项目整体许可证声明与所有依赖传递许可证一致），编写隐私说明与 WebView 更新指引。

---

## 12. 关键提交历史（`main` 分支最近推进脉络）

| 提交 | 说明 | 对应解决的问题 |
|---|---|---|
| `611fee3` | `feat: M0 prototype with UniFFI bridge, multi-profile isolation and CI acceptance` | 初始 M0 原型落地（Rust core/storage/UniFFI 桥 + Compose/WebView 宿主 + CI 雏形） |
| `2fc12d6`、`d748fbb` | 保持共享运行库不被混淆重排签名；核心 revision 与存储快照 revision 同步 | 解决测试 APK 链接问题、T05 连续保存时 revision 不一致 |
| `31cad30`、`bfe77c8`、`0b83294` | `BridgeError` 改 `flat_error`；`PrivateProfileJanitor` 冷启动磁盘兜底；本进程 in-use Profile 删除延后到冷启动且名称永不复用；`profileController` 线程安全懒初始化；16KB 矩阵迁到 API 36 `ps16k` 并校验 `pageSizeCompat=0` | 使 Run `51555837930` 首次实现全绿（T03/T04/T10/T01/T02/T05–T08 在 API 29/35/36 全部通过） |
| `9fddadb` | 地址栏第一轮改造：`TextFieldValue`、顶部地址栏 + `imePadding`、`submitAddressInput` 显示选中 WebView、UI 默认搜索改 Bing、桥初始化期间排队输入、状态栏提示 | 修复基础输入、键盘遮挡、隐藏 WebView 加载问题（Run `51560001176` 原有测试全过，新增 `AddressBarInputUiTest` 因子线程读 `webView.url` 失败） |
| `5bc6838` | 失焦不重置文字、提交后清除焦点；允许明文 HTTP（`usesCleartextTraffic="true"`）并更新 README；CI 使用 GitHub Secrets 固定预览签名；新增 `publish-preview-apk` 自动发布单文件 APK 到 Release；测试增加真实触摸点击、中文/HTTP 输入断言 | 固定签名与单 APK 分发落地（Run `51565353187` 构建全过，但暴露出 Activity 重建后连到内存假桥的根因） |
| `6879e13` | CI 证书比对去掉 `keytool` SHA-256 输出中的冒号 | 修复发布前签名指纹比对格式差异 |
| **`0841abc`** | **修复 `createOrReuseHost` 同步回调后被 `return placeholder` 覆盖回内存假桥的根因；Activity `onDestroy` 无条件释放自身 WebView 并保存快照；新 Activity 从真实桥快照恢复/创建标签；`BrowserViewModel.attachHost` 立即同步快照；新增 `scenario.recreate()` 后输入网址测试与“选中标签必须在真实 SQLite 桥”断言** | **Run `51568819863` 全部 6/6 Job 全绿，自动发布单文件预览 APK；用户真机复测确认“可以输入了”** |

---

## 13. 附：本机开发环境速查（Windows，非默认 PATH）

后续在这台机器上继续本地编译时，使用以下环境变量（注意 NDK/LLVM/Rust 都不在系统默认 PATH 中）：

- `JAVA_HOME`：`D:\devtools\jdk-21.0.5+11`
- `ANDROID_HOME` / `ANDROID_SDK_ROOT`：`D:\devtools\sdk`
- `ANDROID_NDK_HOME`：`D:\devtools\sdk\ndk\28.2.13676358`
- `CARGO_HOME`：`D:\devtools\cargo`；`RUSTUP_HOME`：`D:\devtools\rustup`
- Rust 工具链 bin：`D:\devtools\rustup\toolchains\1.100.1-x86_64-pc-windows-gnullvm\bin`（同时设 `RUSTC` 为该目录下 `rustc.exe`）
- `llvm-mingw`：`D:\devtools\llvm-mingw-20261215-ucrt-x86_64\bin`（链接器 `x86_64-w64-mingw32-clang.exe`）
- `cargo-ndk.exe` 位置：`D:\devtools\cargo\bin\cargo-ndk.exe`（另在 `D:\AI\GONGZUOQU\CODEX\tmp-cargo-bin\cargo-ndk.exe` 放了一份副本；该 `tmp-cargo-bin` 目录曾被外部清理过一次，若丢失可从 `D:\devtools\cargo-ndk-bin\cargo-ndk-x86_64-pc-windows-msvc-v4.1.2\cargo-ndk.exe` 复制恢复）
- Gradle：`D:\devtools\gradle-8.13\bin\gradle.bat --no-daemon --console=plain`；本机仓库镜像 init 脚本：`D:\devtools\m0-local-init.gradle`（阿里云镜像加速）
- 本地预览签名环境变量（需要产出与 CI 同签名的包时设置）：
  - `M0_KEYSTORE_FILE=D:\devtools\m0-preview-signing\m0-preview.p12`
  - `M0_KEYSTORE_PASSWORD`、`M0_KEY_ALIAS`（值为 `m0preview`）、`M0_KEY_PASSWORD`：见 `D:\devtools\m0-preview-signing\secrets.json`（**不要把该文件内容提交进 Git 仓库**）
- 本地常用命令：

  ```powershell
  # 1. 构建 Release 主 APK 和测试 APK
  D:\devtools\gradle-8.13\bin\gradle.bat --no-daemon --console=plain -I D:\devtools\m0-local-init.gradle :android-app:assembleRelease :android-app:assembleReleaseAndroidTest
  # 2. 16KB 对齐检查
  python scripts\check_alignment.py --apk android-app/build/outputs/apk/release/android-app-release.apk
  # 3. Rust 测试（host target x86_64-pc-windows-gnullvm，需配好上面的 llvm-mingw 链接器环境变量）
  cargo test --locked --target x86_64-pc-windows-gnullvm --workspace
  ```

- **Git 代理**：本机 git 已配置 `http://127.0.0.1:7897` 代理，`git push origin main` 可直接使用。命令行 `curl.exe` 不会自动读取 git 代理，下载 GitHub Release / Actions 日志等跳转 Azure 的大文件时需显式加 `--proxy http://127.0.0.1:7897 --max-time 120`（PowerShell `Invoke-RestMethod` 访问 GitHub API JSON 可直接使用）。

---

*本报告基于提交 `0841abc` 的实际源码、Run `51568819863` 的测试日志/设备报告以及用户真机反馈整理。未运行或只做了部分验证的项目均已明确标注，未将“代码里写了”等同于“验收通过”。*


---

## 14. 本轮（M0 第二轮安全修复）报告追溯要素汇总（按任务统一交付模板）

- **审计基线 SHA**：`1b94b898cf25443fff9f63f7727224df1ab5a82e`（基线 CI Run `51573323248` PASS）。
- **修改文件**：26 个代码/测试/CI 脚本文件（完整逐文件路径、变更性质与归属修复项见《M0_SECURITY_FIX_REPORT.md》“修改文件总清单”）+ 仓库根目录 7 份报告文件（`M0_ROUND2_AUDIT_REPORT.md`、`M0_SECURITY_FIX_REPORT.md`、`M0_PROFILE_OWNERSHIP_DESIGN.md`、`M0_TEST_COVERAGE_MATRIX.md`、`M0_REGRESSION_REPORT.md`、`M0_REMAINING_RISKS.md`、`PROGRESS.md`）。
- **修改前 / 修改后行为**：见本文件第 0 节“修改前 vs 修改后行为”及《M0_SECURITY_FIX_REPORT.md》§1–§7（P0 Janitor/账本、P1-A 生命周期、P1-B 存储隔离、P1-C 状态一致性、P1-D SQLite 崩溃恢复、P1-E 网络安全、§7 ARM64/16KB）。
- **测试命令**：
  - Rust：`cargo test --locked --workspace --verbose`；`cargo clippy --locked --workspace --all-targets -- -D warnings`。
  - 构建与静态检查：`:android-app:assembleRelease :android-app:assembleReleaseAndroidTest :android-app:assembleDebug`；`python3 scripts/check_alignment.py ...`；`zipalign -c -P 16 -v 4 ...`；`apksigner verify --print-certs ...`。
  - 模拟器与真实杀进程：`SUITE=full EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096 bash scripts/run_emulator_suite.sh`、`SUITE=api29 ...`、`SUITE=ps16k EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=16384 ...`（每个套件末尾自动调用 `scripts/run_external_death_tests.sh` 执行外部 `kill -9` A08/A09）。
  - 完整逐行命令见《M0_REGRESSION_REPORT.md》§2.1。
- **测试结果**：本地三套 WHPX 模拟器矩阵在最终代码上 `failureCount=0 / PASS`；云端代码定稿验证 Run `51724571025`（`head_sha=667dbaa`）已实测全绿（`rust-tests`、`build-release`、API 29/35/36 `emulator-tests` 全部 `success`），合并入 `main` 后的 push CI 按同一工作流执行；PR 合并 commit SHA 由 GitHub PR 历史与 Release `m0-preview` 正文权威记录，`m0-preview` APK 精确 SHA-256、更新时间与 CI 逐类计数见《M0_REGRESSION_REPORT.md》§1–§6 及桌面交付报告。
- **未完成事项**：ARM64 真机/模拟器运行（`BLOCKED`）与 ARM64 16KB 硬件运行（`BLOCKED`）缺少可用环境（解除步骤见《M0_REMAINING_RISKS.md》R-ENV-01/R-ENV-02 与 `scripts/verify_arm64_device.sh`）；WebSQL 被 Chromium 平台禁用；非本轮范围的 M1/M2/M3 功能缺口（下载管理 T09、运行时权限授予弹窗、`target="_blank"` 新标签、`tel:`/`mailto:` 确认弹窗、正式发行密钥与 AAB、TalkBack/分屏真机 T12）未实现。
- **对应提交 SHA**：完整提交序列表见《M0_SECURITY_FIX_REPORT.md》顶部；代码最终修复提交 `667dbaa5ba8b66a00cd621d02b6c9de4b9c519c5`，docs 定稿提交与 `main` 合并 commit SHA 见《M0_REGRESSION_REPORT.md》第 1 节。
