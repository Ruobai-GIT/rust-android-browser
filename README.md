# Rust Android 浏览器 · M0 技术验证原型

> **详细进度与验收核对**：见 [`PROGRESS.md`](PROGRESS.md)（对照方案 v0.2 的 M0–M3 里程碑与 T01–T12 逐项列出已完成、部分完成与未实现项，含地址栏“输不了”根因复盘与真机验证记录）。

本仓库是《Rust Android 浏览器方案（v0.2）》的 **M0 技术验证原型**，重点验证方案第 10 节要求的 M0 放行项：

- **T03**：普通窗口与无痕窗口在同一站点上的 Cookie、localStorage、IndexedDB、Cache API 四通道隔离。
- **T04**：无痕会话中杀进程后的冷启动孤儿配置清理、删除失败排队重试且旧名称永不复用、缺少 `MULTI_PROFILE` 时拒绝无痕但保留普通浏览与默认 Cookie。
- **T10**：在 **R8 混淆、非 debuggable** 的 Release APK 上加载 Rust 原生库、完成 UniFFI/JNA 往返、SQLite 持久化读写，并验证 `arm64-v8a` 与 `x86_64` 两种 ABI 的 **16 KB 内存页兼容**。

同时覆盖了方案中的部分 M1/M2 前置项（T01/T02 视图预算与渲染进程恢复、T05 修订号/代次/关闭标签防迟到写入、T06 文件选择回调单次完成与上下文校验、T07 跨语言导航与历史记录规则、T08 数据库迁移备份/幂等书签/磁盘满与事务失败可见）。**T09（下载与运行时媒体权限）和 T11（内容过滤）不在 M0 范围内。**

## Safari 分支的浏览操作

- 在普通起始页，点顶部的九宫格、书本、眼镜和时钟，可原位切换起始页、书签、阅读列表和历史记录。各栏独立保留滚动位置。点九宫格、左下角返回或系统返回可回到起始页。页面菜单在底部地址栏左侧。点个人收藏或书签旁的加号可添加网站。关闭自定提示后，仍可从页面菜单或底部“编辑起始页”更换壁纸、恢复提示，或隐藏不需要的栏目。
- 轻点底部地址栏输入网址或搜索词。普通起始页的麦克风调用系统语音输入，识别结果可以编辑，点“前往”才会提交。语音服务不可用时使用键盘。
- 浏览网页时，地址栏左侧的页面菜单提供前进、分享、书签、文字大小、阅读列表和下载管理。阅读列表在本机单独保存网址和标题，打开时仍需要网络。无痕标签只能读取普通模式的书签、阅读列表和历史记录。
- 向下浏览时，底栏会缩为域名胶囊，点按可展开。轻点右侧双层标签按钮、向上拖动底栏或用双指捏拢页面可进入标签总览。在卡片预览上双指张开或轻点卡片可进入对应标签。短拖、轻捏后松手会回弹。在已放大的网页上，捏拢会先缩小网页，到最小比例再捏一次可进入总览。
- 网页和壁纸延伸到悬浮栏和系统手势区下方。滑到页尾后继续在网页上向上滑，可将最后一行和固定按钮移到地址栏上方。下滑或按系统返回恢复。短网页和内部滚动的网站也能通过地址栏左侧菜单中的“显示网页底部”让位。
- 普通起始页按标签记住所选栏目和列表位置。总览显示对应栏目，不复制书签或历史记录条目。
- 长按标签按钮可新建同模式标签。总览中可切换普通和无痕组，左右滑动卡片可关闭。
- 点按网页中的跨站链接或应用专用链接时，浏览器会查找支持该链接的应用。确认应用名和包名后，点“打开”才会交给对方。若链接提供可用的网页版，可选择继续浏览。普通模式下，点页面菜单中的“打开 App 前询问”可禁止当前网站跳转，再点一次可恢复询问。无痕模式的保护范围限于浏览器内部。

## Safari 分支的内置下载器

在网页中点按文件链接，查看来源、文件名和预期大小后点“下载”。浏览器不会自动安装或打开文件。可从地址栏旁的下载按钮或“页面菜单 → 下载项目”查看任务，在下载设置中调整新任务的默认线程数。确认面板中的调整仅对当前任务生效。

- 每次处理一个文件，默认最多 4 路并发，可选 1–16 路。小文件会减少连接。只有实际返回合法字节范围且能校验文件版本的服务器才使用分段。其他服务器使用单个完整请求。
- 在面板内可暂停、继续、重试或取消，正在传输时显示进度、速度和预计剩余时间。Android 13 及以上可自行开启进度通知。拒绝通知权限仍可在应用内查看。
- 成品保存在系统下载目录。重名由系统区分。点文件可打开，左滑或点删除只移除记录。保存时需要额外的临时空间，下载完成后清理分段。
- 普通任务在应用私有、无备份目录中保存未完成的来源地址和分段。重新打开应用后可手动继续，不会主动联网。服务器不支持续传或文件版本已改变时从头获取。
- 无痕下载只在对应会话可见。关闭最后一个同会话标签会取消未完成任务，已保存至系统下载目录的文件仍会保留。下载服务不转交 WebView 登录信息、Cookie 或授权头。
- 支持可独立获取的 HTTP 和 HTTPS GET 文件链接。HTTP 会显示风险提示，禁止从 HTTPS 降级重定向。依赖登录态、POST 或 blob 的下载和另存到文档提供方暂未支持。

详见 [下载验收测试](android-app/src/androidTest/java/dev/m0browser/test/DownloadTest.kt)。下方固定预览链接跟踪 main，功能分支安装包来自对应的 GitHub Actions 运行。

## 直接安装预览版（单个 APK，无需解压）

- **手机直接下载安装**：[rust-browser-m0.apk](https://github.com/Ruobai-GIT/rust-android-browser/releases/download/m0-preview/rust-browser-m0.apk)
- **Release 页面**：[m0-preview](https://github.com/Ruobai-GIT/rust-android-browser/releases/tag/m0-preview)

每次推送到 `main` 且 `rust-tests`、Release 构建与三台模拟器（API 29、API 35、API 36 16KB）验收全部通过后，CI 会自动把单个可安装 APK 以 `rust-browser-m0.apk` 发布到 `m0-preview` Release。预览包使用固定签名（GitHub Secrets 中的预览 keystore），后续版本可直接覆盖升级。

> Actions 产物列表里的 `m0-apks` 是 GitHub 自动把 CI 内部产物压缩成的 `.zip`（里面除了主安装包 `android-app-release.apk` 还有仪器测试用的 `android-app-release-androidTest.apk`）。**日常安装只需要主 APK `rust-browser-m0.apk`**，不要把 `androidTest` 那个包装到手机上。

## 工程结构

```
.
├── rust/
│   ├── browser-core/        # URL/输入解析策略、标签状态机、视图预算、安全恢复策略（纯 Rust，可在 host 单测）
│   ├── storage/             # rusqlite 存储层：schema v2、迁移前一致性备份、epoch/revision 保护、分页与清理事务
│   ├── android-bridge/      # UniFFI 0.29 导出对象 BrowserBridge（cdylib + rlib）
│   └── uniffi-bindgen/      # 调用 uniffi_bindgen 生成 Kotlin 绑定的 host 工具
├── fixtures/
│   └── navigation.tsv       # Rust 与 Kotlin 共享的 URL 解析样本（避免两端规则漂移）
├── scripts/
│   ├── check_alignment.py   # 检查 APK 内所有 .so 的 ELF PT_LOAD p_align 和 ZIP 16KB 对齐
│   └── run_emulator_suite.sh# CI 模拟器验收脚本（按套件运行 am instrument）
├── android-app/             # Compose + AndroidX WebKit 1.16 + JNA 5.17 的 Android 宿主与仪器测试
└── .github/workflows/m0.yml # GitHub Actions：Rust 测试、Release 构建、三矩阵模拟器验收
```

## 关键设计点

### 1. 普通 / 无痕 Profile 隔离

- 普通标签使用 WebView 默认 Profile；无痕标签在 `new WebView(context)` 之后、**任何 `settings` / `WebViewClient` / `loadUrl` 之前**立即调用 `WebViewCompat.setProfile(webView, session.profileName)`。
- 无痕 Profile 名称严格匹配 `private_<uuid4>`，同一无痕会话内的标签共享一个 Profile，跨会话使用全新名称。
- `ProfileStore.deleteProfile(name)` 只接受 `true`（已提交删除，异步落盘）或 `false`（名称不存在）作为终态；**绝不声称物理擦除磁盘**，UI 文案如实区分“已提交清理”和“已不存在”。
- 清理路径只调用 `ProfileStore.getAllProfileNames()` 与 `deleteProfile(name)`，**绝不调用 `getProfile()` / `getOrCreateProfile()`**，避免把待删除的 Profile 重新加载进内存导致删除失败。
- **进程内已加载实例的删除限制（实测 Chromium 124 源码确认）**：`AwBrowserContextStore` 一旦实例化了某个 Profile（`WebViewCompat.setProfile` 触发），该 `AwBrowserContext` 实例会在整个进程生命周期内驻留；即便 `WebView.destroy()` 之后调用 `deleteProfile(name)`，Chromium 仍抛出 `IllegalStateException("Cannot delete in-use profile ...")`（Chromium 自带 `MultiProfileTest.testCannotDeleteProfileInUse` 即验证此行为）。按方案 §5.5，此时将名称标记为“下次冷启动清理”（`PendingColdStart`），**不计入失败阈值、不暂停新无痕会话**，且名称永不再复用（会话 B 立即获得全新 `private_<uuid4>` 名称并在全部 4 个存储通道上完全干净）。
- 待清理名称与活跃无痕名称持久化在 SharedPreferences（同步 `commit()`）和 `filesDir/pending_profile_cleanup.txt`（`fsync`）中；未在本进程实例化的失败项会在启动时和新会话创建前重试，只有这类持续删除失败连续达到 3 次才暂停新无痕会话并提示更新系统 WebView，普通浏览不受影响。
- **冷启动磁盘兜底清理（`PrivateProfileJanitor`）**：Chromium 用 `app_webview/pref_store` 保存 `profile.list`（名称 → `Profile N` 目录映射）和 `profile.counter`。`JsonPrefStore` 异步批量落盘，SIGKILL（`Process.killProcess`）后磁盘上的计数器与列表可能回滚，而 IndexedDB LevelDB 日志已经落盘——若只依赖 `getAllProfileNames()`，新建配置可能被分配到残留旧数据的 `Profile N` 目录。因此在 `M0Application.onCreate()` 最开头（任何 WebView/`ProfileStore` 初始化之前、且仅主进程）同步扫描并清除非 `Default` 的 `app_webview/Profile <N>`、`cache/WebView/Profile <N>`、对应 `WebViewProfilePrefsProfile <N>*` 偏好文件及过时 `pref_store`；随后再由 `ProfileStore.deleteProfile` 清理可能残留的注册表条目。`Default`（普通浏览 Cookie、缓存、偏好）和非私有命名配置绝不触碰。

### 2. 状态与存储一致性

- Rust `TabStateMachine` 为每次导航分配单调递增 `nav_seq`，视图绑定包含 `(tab_id, view_id, nav_seq)`；过期回调与过期视图绑定一律忽略。
- 重定向在同一 `nav_seq` 内归并，访问历史只记录最终可见确认页一次；子资源 404 忽略，主框架错误、HTTP 404 与 SSL 错误（强制 `handler.cancel()`）不写入历史。
- 只有普通标签写入 SQLite；`clearData` 在事务内递增 `epoch`，清除后迟到的旧 `epoch` 写入被拒绝；已关闭标签只走 `UPDATE` 不会“复活”；迁移前用 SQLite Online Backup API 生成 `.pre-migration.bak`。
- 自动恢复只针对无 userinfo、无 query/fragment 的简单 `https` URL；后台标签超出常驻视图预算（默认 3 个，低内存 1 个）时销毁视图并保留占位元数据。

### 3. 16 KB 页与隐私底线

- 使用 NDK `28.2.13676358` 交叉编译 `arm64-v8a` 和 `x86_64`，Release 开启 `isMinifyEnabled = true`、`isShrinkResources = true`、`isDebuggable = false`。
- `packaging.jniLibs.useLegacyPackaging = false`：`.so` 在 APK 内不压缩并按页对齐；`scripts/check_alignment.py` 同时检查 ELF `PT_LOAD` `p_align >= 16384`、偏移同余和 ZIP local header 数据偏移 16384 对齐。
- JNA `5.17.0` AAR 自带的 `libjnidispatch.so` 同样满足 16KB `PT_LOAD` 对齐。
- 使用系统 `WebView` 绘制渲染：进入无痕或存在可见无痕视图时设置窗口 `FLAG_SECURE`，防止系统最近任务列表截屏泄露，返回普通浏览后清除。
- `allowBackup="false"`，`backup_rules.xml` 与 `data_extraction_rules.xml` 全量排除；`usesCleartextTraffic="true"` 以按方案接受显式 `http://` 链接（WebView 混合内容仍为 `MIXED_CONTENT_NEVER_ALLOW`），加载 HTTP 时状态栏持续提示“HTTP 明文连接（不安全）”；地址栏不使用 `rememberSaveable` 持久化用户正在输入的内容。

## 本地构建

### 环境依赖

- JDK 17 或 21（本项目本机用 JDK 21 验证）
- Android SDK Platform 35、Build-Tools 35.0.0、NDK `28.2.13676358`、Command-line tools
- Rust `1.100.1`（见 `rust-toolchain.toml`），并安装目标：
  ```bash
  rustup target add aarch64-linux-android x86_64-linux-android --toolchain 1.100.1
  ```
- `cargo-ndk` **4.1.2**

> **`cargo-ndk 4.1.2` 参数勘误**：方案文档中写的 `cargo ndk -p 29` 在 `cargo-ndk 4.1.2` 中 `-p` 是 Cargo 的 `--package` 短参数（会报 `error: unknown package: 29`）。指定 Android API level 必须使用 **`-P` / `--platform 29`**。本工程 `build.gradle.kts` 已使用 `--platform 29`。

### 构建命令

配置 `ANDROID_HOME`（或项目根目录 `local.properties` 中的 `sdk.dir`）后：

```bash
# Rust host 单元与验收测试（Linux/macOS/Windows host 均可直接跑）
cargo test --locked --workspace
cargo clippy --locked --workspace --all-targets -- -D warnings

# 打包混淆 Release 与测试 APK（会自动交叉编译双 ABI .so、生成 UniFFI Kotlin 绑定并同步 fixtures）
./gradlew :android-app:assembleRelease :android-app:assembleReleaseAndroidTest

# 16KB 对齐静态验证
python3 scripts/check_alignment.py --apk android-app/build/outputs/apk/release/android-app-release.apk
"$ANDROID_HOME/build-tools/35.0.0/zipalign" -c -P 16 -v 4 android-app/build/outputs/apk/release/android-app-release.apk
```

生成的 APK：

- `android-app/build/outputs/apk/release/android-app-release.apk`（R8 混淆、非 debuggable；CI 与设置了 `M0_KEYSTORE_FILE` 的本机构建使用 GitHub Secrets 中的固定预览密钥签名，未设置时本地回退为 AGP debug keystore；正式上架发布仍需替换为正式发行签名配置与 AAB）
- `android-app/build/outputs/apk/androidTest/release/android-app-release-androidTest.apk`

### 在可清空数据的测试模拟器上运行验收

完整套件会清除测试应用的数据并验证进程终止和恢复。日常使用的手机请勿运行该脚本。使用 GitHub Actions 的模拟器矩阵即可完成本分支的自动验收。

```bash
adb install -r -t android-app/build/outputs/apk/release/android-app-release.apk
adb install -r -t android-app/build/outputs/apk/androidTest/release/android-app-release-androidTest.apk
mkdir -p apks
cp android-app/build/outputs/apk/release/android-app-release.apk apks/
cp android-app/build/outputs/apk/androidTest/release/android-app-release-androidTest.apk apks/
SUITE=full EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096 bash scripts/run_emulator_suite.sh
```

`SUITE` 取值：

- `full`：T10、T05/T06/T07/T08、T03 真实多 Profile 隔离、T04 模拟分支、T01/T02、T04 真杀进程两阶段冷启动验证。
- `ps16k`：在 16KB 页模拟器上验证 T10（`expectPageSize=16384`）、基础规则与 T03/T04 隔离分支。
- `api29`：在 Android 10（默认 WebView 无 `MULTI_PROFILE`）上验证缺能力时的拒绝分支与模拟分支。

## GitHub Actions 覆盖矩阵

工作流 `.github/workflows/m0.yml` 包含四个 Job：

1. `rust-tests`：Ubuntu host 上运行 `cargo test --locked --workspace` 和 `cargo clippy -D warnings`。
2. `build-release`：安装 NDK 28.2 与 `cargo-ndk` 4.1.2，构建 `arm64-v8a` + `x86_64` 双 ABI 混淆 Release 和测试 APK，执行 ELF 16KB + `zipalign -P 16` 检查，上传 APK 与对齐报告（Artifact `m0-apks`）。
3. `emulator-tests`：依赖构建产物，在三个并行模拟器矩阵上安装并实测（含 `AddressBarInputUiTest` 真实输入框点击、模拟软键盘输入 URL/中文/HTTP 并提交、本地 HTTP 明文服务加载），上传测试日志、logcat 与设备信息 JSON（`m0-test-results-<matrix>`）：

第 4 个 Job `publish-preview-apk` 仅在 main 满足发布条件时执行。它会核对预览签名，再将 `rust-browser-m0.apk` 发布到固定 Release `m0-preview`。

三台模拟器都运行 Safari 交互、网页打开应用和下载器测试。API 35 额外保存普通模式下的浅色与深色起始页、标签动效、打开应用确认面板和下载面板截图。下载日志中搜索 `downloadMeasurement` 可查看分段字节范围、峰值并发和断点续传请求量。

可在 `emulator-rerun.yml` 输入 `source_run_id`，关闭系统动画并复用对应构建的签名包。若要同时验证覆盖升级，在 `upgrade_from_run_id` 填入较早的同签名构建 ID。两次构建均需包含尚未过期的 `m0-apks` 产物和兼容的 T04 测试。此时 API 35 会在空模拟器上先安装旧版、写入普通和无痕测试数据，再原地更新到新版，校验应用 UID、普通 Cookie 与无痕隔离。证据保存在 `upgrade.txt`、`upgrade-before.log` 和 `upgrade-after.log`。

| 矩阵 | 系统镜像 | 预期 ABI / 页大小 | 重点验证 |
|---|---|---|---|
| `api35_x86_64_full_suite` | Android 15 `google_apis;x86_64` | `x86_64` / 4096 B | 全套 T10、T03、T04（含真杀进程冷启动）、T01/T02、T05–T08 |
| `api36_x86_64_ps16k` | Android 16 `google_apis_ps16k;x86_64` | `x86_64` / 16384 B | T10 在 16KB 页运行时实际加载原生库并断言 `sysconf(_SC_PAGESIZE)==16384` 且 `dumpsys package` 报告 `pageSizeCompat=0`（排除 Android 16 页大小兼容模式），以及 T03/T04 隔离 |
| `api29_x86_64_no_multi_profile` | Android 10 `google_apis;x86_64` | `x86_64` / 4096 B | 旧系统/缺 `MULTI_PROFILE` 下的无痕拒绝与普通浏览保留，以及确定性模拟分支 |

## 已知限制与后续真机验证

1. **ABI 运行覆盖**：CI 运行时测试目前稳定覆盖 `x86_64`（4096 B 与 16384 B 页）；`arm64-v8a` 已完成交叉编译、APK 内 ELF `PT_LOAD` 16KB 对齐、ZIP 16KB 对齐与双 ABI 打包验证，但尚未在 `arm64` 硬件或模拟器上实际运行。实测当前账号 GitHub runner：`ubuntu-24.04-arm` 无 KVM 且官方模拟器不提供 `linux_arm64` 二进制，`macos-14` 返回 runner label 不支持，`macos-15` 排队不可用，因此已从阻塞矩阵移除失效的 macOS 项。方案 T10 要求的“两种 ABI 均运行”仍需补充 `arm64-v8a` 真机（Pixel 或国产机）运行记录。
2. **WebView 提供程序差异**：模拟器 `google_apis` 镜像自带的 Chromium WebView 版本固定；国内厂商 WebView（部分修改过 `ProfileStore` 或仍不支持 `MULTI_PROFILE`）行为可能不同，必须按方案要求在 Pixel 与至少一款国产真机上复测 T03/T04。
3. **异步落盘非物理擦除**：`deleteProfile` 返回 `true` 仅代表删除请求被接受，磁盘残留清理由 WebView/Chromium 异步完成；原型文案与状态机均不承诺即时物理擦除。
4. **杀进程测试边界**：T04 Phase 1 通过 `Process.killProcess(myPid())` 自杀模拟应用进程死亡（非整机断电）；杀进程前显式 `CookieManager.flush()` 确保普通窗口已确认 Cookie 持久化。
5. **M1/M2 未完成功能**：指定文档目录及摄像头和麦克风授权（T09）、多窗口/分屏旋转下 TalkBack 完整遍历（T12）、内容拦截（T11）尚未实现。
