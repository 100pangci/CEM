# 源码与官方安装包证据

## Phase 4.0：Android Chromium 扩展路线的证据边界（2026-12-03）

- Chromium [build flags 文档](https://chromium.googlesource.com/chromium/src/+/refs/heads/main/extensions/docs/buildflags.md) 与仓库固定源码共同表明，Extensions Core 涉及构建期 Android Desktop 开关；这不是普通 Play Chrome 可动态打开的运行时能力。改 CEM 侧 flag 不能补回 Play APK 未编入的 Browser/Renderer/Network Service 组件。
- Chromium Android 内部分支的 [`ScriptInjectionTracker`](https://chromium.googlesource.com/chromium/src/+/refs/heads/lkgr-android-internal/extensions/browser/script_injection_tracker.cc) 可供研究脚本注入生命周期和跟踪职责；它属于 Chromium 源码实现证据，不证明目标 Play APK 存在可调用入口，也不能证明 CEM 已取得普通 Tab 的文档授权。
- [Thorium Android README](https://github.com/Alex313031/Thorium/blob/main/README.md) 与 [Thorium Android 发布仓库](https://github.com/Alex313031/Thorium-Android) 可作为独立 Chromium fork 路线的线索。其 Android 扩展声明依赖浏览器自身构建和集成；未在本仓库重建其补丁栈，也没有把 README 声明当作未修改 Play Chrome 的运行验证。
- CEM 当前仍以未经修改的 Play Chrome 为目标，因此继续要求可信 Tab/Profile/Target/Frame/Document/ExecutionContext 关联、Renderer 注入、权限与网络服务接线逐层取证。临时 CDP target、world 数字或反射对象关联都不能单独建立生产授权。
- 本批新增 Runtime `userScripts` 管理状态 API，并将 opt-in QuickJS Worker 接入 Android `isolatedProcess`。ARM64 真机 CEM 自有快照 smoke 证明服务 UID 隔离、无 INTERNET 权限校验及模块事件调度；尚未实现 `chrome.*` RPC、USER_SCRIPT 世界、阶段调度、普通标签注入或 DNR Network Service 后端。完整边界与真机夹具证据见 [Phase 4.0 记录](evidence/phase40-runtime-api.md)。

## Phase 2：固定版本和移植范围

设备 `/json/version` 报告的 revision 与 `158.0.8127.42` tag 对应同一提交 `52bdd21723d5db0c9ab11716d38feac74828cf84`。文件、许可证及字节 SHA-256 见 [上游清单](../native/third_party/chromium/UPSTREAM.json)。构建只用本地副本；`tools/verify_native_sources.py` 可离线检查，不同步整个仓库。

- `components/crx_file:id_util` 的两个 C++ 文件保持原样，Chromium `base`/`crypto` 接口用独立最小适配层补足。在 CEM APK 中不加载 Chrome C++ 对象。独立 CRX 验证器原文件还需要 protobuf-lite、Chromium base/crypto 及文件 I/O；此轮验证器是以 `crx3.proto` 和 `crx_verifier.cc` 为依据的 Kotlin/JCA 适配，不是官方 C++ 链接产物。
- [固定构建配置](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/build/config/chrome_build.gni#37) 默认 `is_desktop_android=false`；[扩展开关](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/extensions/buildflags/buildflags.gni#48) 对 Android 禁用 `enable_extensions`，Desktop Android 单独在构建期启用 `enable_extensions_core`，不是已安装 Chrome 的运行时开关。这是上游默认值，不等同于实测 APK 的完整构建参数。
- [Common](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/extensions/common/BUILD.gn#277) 是 Chromium 静态库；[Renderer](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/extensions/renderer/BUILD.gn#14) 的 `Dispatcher` 与 bindings 依赖 Content、Blink/V8、Mojo 与 renderer client 初始化；Browser 侧需 BrowserContext、prefs、registry、进程管理和 Mojo 注册。本地没有完整 Chromium checkout / GN 输出目录，未执行 `gn desc/refs/path`；这里只记录固定 GN 文件的静态依赖证据。目标 ARM64 ELF 无可链接的对应 `extensions::` 动态出口（静态结果见下）；本轮未验证内部对象布局、动态 JNI 注册或独立 ABI 互通。
- 补查手机上同一 Play 构建的 base 和 5 个 split（base SHA-256 与留档一致），共扫描 9 个 DEX/ELF 条目。`split_chrome.apk` 含 `chrome://extensions` 字符串；扩展 Java 包唯一匹配的类型定义是 `ExtensionsUrlOverrideRegistryManager`，匹配的方法引用为 `onUrlOverrideEnabled`、`onUrlOverrideDisabled` 和 `destroy`。`libchrome.so` 中有 `chrome-extension://` 和 `ExtensionServiceWorker` 字符串。本轮在扫描范围未命中 `declarativeNetRequest`、`declarative_net_request`、`userScripts`、`user_scripts` 或 `webstorePrivate`。URL 覆盖回调、域名和 Worker 字符串不是安装、网络规则或 Worker 注册入口；静态标记缺失也不能证明底层代码全部不存在，未据此调用私有 JNI 或开放能力。
- 已固定官方 `runtime.json` 和 `storage.json`，离线脚本提取签名清单；未移植官方 JS 绑定生成器、FeatureProvider 或 renderer bindings。清单中的 API 数量不是运行支持数量。
- 官方公开分发走 `manifest_fetch_data.cc` 的 `x=id=…&v=…&uc` 编码和 update2 v2 XML 形状；与 `webstore_installer.cc` 带 `response=redirect` 的浏览器路径分开。CEM 报实际 Android 和从 PackageManager 读取的目标浏览器版本 `prodversion`，作为兼容性选择输入；省略产品、品牌、渠道、Chrome UA 和登录凭据，不假装桌面浏览器以取得其他 offer。

## Phase 1：宿主接入判据

已复核项目内 [Phase 0.5 传输取证](evidence/phase05-android-cdp.md)。既有 ADB 成功不能推出进程内路径；同 UID 通过 socket 检查也不证明端点属于 CEM 或将权限限制在单个扩展文档。没有独立证据证明可保证所有权、调用方受限和不扩大调试暴露，本轮不启用该路，不修改认证、不新增私有 JNI 或 ABI 接入。`LocalDOMWindow` 复用造成的同源直开首次注入缺口原样保留。

ID 可参考固定版本的 [Chromium `crx_file::id_util`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/components/crx_file/id_util.cc)：SHA-256 前 128 位以 `a`–`p` 编码；公钥 ID 和未签名本地内容可信度必须独立。API 目前为手写子集；固定 schema 可用于生成声明和参数校验，不能生成授权、持久化或消息接收行为。

## Phase 0.5：目标 APK 和固定版本的差异

- 固定 [`158.0.8127.42`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/)：[Java 接口](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/content/public/android/java/src/org/chromium/content_public/browser/RenderFrameHost.java#267) 有 `int worldId`；[JNI 实现](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/content/browser/renderer_host/render_frame_host_android.cc#307) 把它交给 RFH，调用要求浏览器 UI 线程及已提交 frame。实际 `split_chrome.apk!classes.dex` 的双参方法实现则调用 `J.N.VIJOO`，参数含固定 World `4`。模块只走已验证的 Java 方法，不直接调用 `J.N` 或 native 指针。`split_on_demand.apk` 有三个直接调用该方法的 Chrome 代码位置（`gge`、`oz9`、`sfc`）；不能把这个 World 当作 CEM 独占，也不能据此确认这些功能在夹具中被调用。
- 实际 DEX：`TabImpl.getId/getProfile/getWebContents/isIncognito`、`Profile.isOffTheRecord`、`WebContents.getMainFrame/isDestroyed/isIncognito` 保留。`RenderFrameHostImpl.e()` 形状为检查 native 引用后取提交 GURL；`RenderFrameHost.c()` 与固定版本的 frame 枚举对应。二者只在经版本、签名、ABI、SDK 判定的夹具适配器使用；实际运行再次确认它们返回符合预期的夹具 URL 和两个子 RFH。`getGlobalRenderFrameHostId()` 返回 `tsb(a,b)`，构造函数依次写入 child ID 和 routing ID；这个 pair 不是 OS PID，不是文档 token。
- [固定观察器源](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/content/public/android/java/src/org/chromium/content/browser/webcontents/WebContentsObserverProxy.java) 支持派发对象观察器。目标 DEX 中观察器基类归并/混淆成抽象类 `w8v`，不是可用标准 Java Proxy 实现的接口；现有 `getFromWebContents` 仅读字段，不新建代理。当前复用其现有回调，未在目标 ClassLoader 中生成子类，未依赖混淆的观察器注册 ABI。`TabModel.getProfile` 存在；未确认 selector 的稳定入口或 `WindowAndroid` 一对多映射。`NavigationHandle` 提交/同文档标志在目标 APK 无相应稳定 getter；未据布尔字段布局假定语义。
- [Android DevTools 传输取证](evidence/phase05-android-cdp.md) 区分了 ADB Unix socket、浏览器级 CDP 以及 Chrome 进程内缺失的隔离 Transport；不是 ChromeXt 代码移植。历史 Phase 0 证据保留如下。

- 桌面 Chrome 精确标签 `158.0.8127.37` 同样包含 [弹窗时强制在现有上下文执行](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.37/third_party/blink/renderer/core/inspector/inspector_page_agent.cc#703)，以及 [初始 Window 复用判定](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.37/third_party/blink/renderer/core/loader/document_loader.cc#2687)与[实际 `ClearForReuse()` 分支](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.37/third_party/blink/renderer/core/loader/document_loader.cc#2884)。证据文件同时保留此前固定 main 提交的行号，以便对照。
- CDP 的事件/命令类型优先从固定的公开协议 JSON 生成；当前 Kotlin 客户端只手写信封和会话路由，命令参数/结果仍为 JSON 对象。应先为实际可用的 `Target` / `Page` / `Runtime` 子集生成类型，再逐项验证 Android APK 所支持的版本和行为，避免把 schema 存在性当成能力。

## Phase 0 历史依据

取证日期：2026-11-29。证据分四层：**源码/构建定义**、**实际 APK 静态证据**、**临时桌面实测**、**Play Stable ARM64 真机**。它们不能互相代替。构建默认值也不是 Google 私有发布构建参数的证明。

## 官方 APK：目标与补充样本

### Play Stable ARM64：`158.0.8127.42` / `812704204`

从 Android 17（API 37）ARM64 真机的同一次安装只读提取。`pm list packages -i` 记录 `installer=com.android.vending`；采集前后 APK 路径和版本一致。设备列出 base 和 5 个 Split（`chrome`、`config.en`、`config.ja`、`config.zh`、`on_demand`）。`apksigner` 验证 6 份的 v3 签名均通过，证书 SHA-256 一致：`f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83`。`base.apk` 的 SHA-256 是 `da1882b276deb01e1789fcd136e4c1eaf3cf7e355974989e892cee66103b3f3a`。其余哈希及扫描明细可按[真机操作手册](DEVICE_TEST.md)生成。原始报告含本机路径，不随仓库分发。这里的 Split 完整性以设备**当时已安装**的集合为准，不代表 Play 所有可选模块均存在。

| 证据 | 已验证结论与边界 |
|---|---|
| 编译后 `AndroidManifest.xml` 和设备 `dumpsys package` | base 设置 `android:isolatedSplits=true`；`chrome`、`on_demand` 为 feature split，后者的 `uses-split` 指向 `chrome`。这能解释 base ClassLoader 的潜在可见性限制，运行时仍需实测。此安装没有声明 Trichrome 静态库依赖，主库实际在 `base.apk`；不能把历史 SDK 的打包方式套用到本构建。 |
| `split_chrome.apk!classes.dex`，审计工具与 SDK `dexdump` 交叉核对 | `Tab`、`Profile`、`WebContents`、`RenderFrameHost`、`DevToolsServer` 是类定义；`Tab` 和 `TabImpl` 有 `getWebContents(): WebContents`。`RenderFrameHost` 与 `RenderFrameHostImpl` 定义 `executeJavaScriptInIsolatedWorld(String, JavaScriptCallback): void`；签名没有可传入的 world ID，既不能据此认定每个扩展可选 world，也不能认定 `document_start` 可达。`split_on_demand.apk` 对该方法名只有字符串证据。没有验证任何对象获取或方法调用。 |
| `base.apk!classes.dex` 和 `base.apk!lib/arm64-v8a/libchrome.so` | base 有 `J.N` 和部分 `org.chromium.mojo.bindings` 类定义。`llvm-readelf` 确认主库为 AArch64，Build ID `6619401f464f3172c4140d5d1f537b04dd060a4b`；`.dynsym` 有 1059 条（含未定义项），导出 `JNI_OnLoad` 和 20 个 `Java_J_N_*`，未见 `.symtab`、去修饰后匹配的 `DevToolsAgentHost` 或 `extensions::` 导出。没有恢复 JNI 注册表、Mojo 服务接线或 renderer 初始化路径。 |
| 扩展残留候选 | `split_chrome.apk` 有 `chrome-extension://` 字符串；未找到 `ExtensionService` 候选定义或字符串。一次字符串/导出筛查不能证明扩展核心存在，也不能排除隐藏、内联、重命名的实现。 |

**真机加载器对照已验证。** v0.1 在两个 Android 17 ARM64 的 Chrome 主进程里确认 API 102 回调，`PackageReadyParam.classLoader` 四项均为 `not_visible`（[v0.1 日志](evidence/device-arm64-phase0-callbacks.txt)）。v0.2 冷启动时在同一个新主进程复现上述四项失败，然后通过 `Application.createContextForSplit("chrome").classLoader` 读到 `Tab`、`WebContents`、`RenderFrameHost` 和 `Profile` 四项全部 `linkable`，一次性启动观察也成功解除（[v0.2 日志](evidence/device-arm64-phase0-split-probe.txt)）。日志实际由 `LSPosedFramework` Android tag 承载。Chrome 启动到正常 Activity；v0.2 未获取候选类实例、未调用候选方法、未执行 JavaScript，也未验证浏览或同步回归。

**v0.3 真机对象对照。** [A/B 夹具记录](evidence/device-arm64-phase0-lifecycle.json)显示：A 首次与刷新后的 `Tab/WebContents` 对象编号均为 `1/2`，B 为 `3/4`，切回 A 时再次观察到 `1/2`。同进程还观察到 1 条与 A 对象对关联的 `didFinishNavigationInPrimaryMainFrame` 回调。`stage` 取自观察时已识别的夹具标题，不能据其判断回调对应首次提交还是刷新提交。对象复用不等于文档身份相同；本轮未验证提交标志、RFH/Profile 实例、执行 JavaScript 或 `document_start`。

### 历史对照：官方 SDK Chrome `133.0.6943.137` x86_64

以下是电脑现有官方 Android SDK `system-images;android-36;google_apis;x86_64` 临时 AVD 的内置 Chrome。它来自 SDK 镜像，`pm list packages -i` 报 `installer=null`；版本代码 `694313738`，实际主 ABI `x86_64`。不外推到版本 158 或 ARM64 上。

| 样本 | SHA-256 | 签名证据 |
|---|---|---|
| `Chrome.apk` (`com.android.chrome`) | `04052228ab8204e643cc7af6c7c53ada529fd98479d3ce6e5ff872a918e7a349` | APK v3 通过，证书 SHA-256 `f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83` |
| `TrichromeLibrary.apk` | `2a58eda6dd7239f1fcff7efeb8835f973d52539c237fc5c65aacfa833259069d` | APK v3 通过，证书 SHA-256 `b6198a8d5689b62b96a0aa3829ce2cc67d59497f78c469f8792b2cd9255490a1` |

- **Split/Trichrome：** 该样本 `pm path com.android.chrome` 只返回一个 APK。其 `AndroidManifest.xml` 行 160 的 `uses-static-library` 宣告 `com.google.android.trichromelibrary`，版本 `0x2962630a`（694313738），`certDigest` 匹配库的签名证书而非 Chrome 自身证书。`dumpsys package` 的 `usesLibraryFiles` 指向实际加载的库 APK；按包名 `pm path` 在此样本没有列出共享库。主库在 Trichrome，而不在 Chrome base。后续判断 APK 缺库/缺类必须先核对这类独立包，不能只检查 base。
- **DEX：** SDK build-tools 36 `dexdump` 检查 `classes.dex` 至 `classes6.dex`。`classes5.dex` 确认 `org.chromium.chrome.browser.tab.Tab`、`org.chromium.chrome.browser.profiles.Profile`、`org.chromium.content_public.browser.WebContents`、`org.chromium.content_public.browser.RenderFrameHost`、`org.chromium.chrome.browser.DevToolsServer` 类定义，也存在 `WebContentsImpl`、`RenderFrameHostImpl`。`classes.dex` 有短描述符 `LJ/N;`；不能依短名推断其映射。扫描未发现 `executeJavaScriptInIsolatedWorld` 的原名方法定义，不能据此证明改名、删除或存在等价 API 中的任何一种，也未验证对象获取或运行时可调用性。
- **Native：** `TrichromeLibrary.apk!lib/x86_64/libmonochrome_64.so`（195,564,144 字节）由 `llvm-readelf` 确认为 X86-64。实际有 `.dynsym`（893 条含未定义项等）和公开 `JNI_OnLoad`，未看到 `.symtab`；对动态符号去修饰后仍未匹配 `DevToolsAgentHost` 或 `extensions::` 导出。`JNI_OnLoad` 是入口证据，不是特定 JNI 注册表、Mojo 版本、renderer 初始化路径或扩展残留的证据。没有检查 ARM64 库；没有匹配导出不能排除库中存在私有、改名或内联实现。
- **该历史样本未实测：** 完整 Java 运行时调用、DevTools host attach 生命周期、Mojo 互通、renderer 启动和扩展残留可调用性。历史 SDK 样本的签名与 SourceStamp 校验并非当前 Play 安装证据。

## Chromium：构建开关、进程层与可重用边界

固定 `main` 提交 [`c0b8fa385c912c12698a49b9e82f792df7fbb6e0`](https://chromium.googlesource.com/chromium/src/+/c0b8fa385c912c12698a49b9e82f792df7fbb6e0)，许可证为 [Chromium BSD 3-Clause](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/LICENSE)，第三方文件须单独核查。

| 分类 | 源码事实与验证边界 |
|---|---|
| 普通 Android 源码路径 | `content_full_java` 有 [WebContents](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/content/public/android/java/src/org/chromium/content_public/browser/WebContents.java#L165-L190) 和 [RenderFrameHost](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/content/public/android/java/src/org/chromium/content_public/browser/RenderFrameHost.java#L225-L275)，包括执行 JS/显式隔离 world 及受接口和进程归属约束的 Mojo。Chrome 层有 [DevToolsServer](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/android/java/src/org/chromium/chrome/browser/DevToolsServer.java#L29-L103)，Android 调试 socket 与 native Agent Host 不构成稳定 Java attach API。历史 x86_64 样本只证实上节列出的类型，不证明新 Stable 运行能力。 |
| Desktop Android 才开启的 Android 扩展核心 | [`buildflags.gni:48–73`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/buildflags/buildflags.gni#L48-L73) 将 `enable_desktop_android_extensions` 置为 `is_desktop_android`，`enable_extensions_core` 为后者与完整扩展开关的逻辑或；[`chrome_build.gni:35–37`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/build/config/chrome_build.gni#L35-L37) 默认未启用。Android 专属 [UI/桥接 targets](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/browser/ui/android/extensions/BUILD.gn#L128-L172) 含生成 JNI、C++ enum/features，不是桌面所有 API；[`_api_features.json`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/common/api/_api_features.json#L10-L22) 与权限 feature 表分别裁定。 |
| 默认普通 Android 编译排除 | Android `enable_extensions=false`；普通 Android 的 `enable_extensions_core=false`。[`chrome/browser/BUILD.gn:2124–2131`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/browser/BUILD.gn#L2124-L2131) 与 [browser client](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/browser/chrome_content_browser_client.cc#L682-L719) 将扩展粘合层置于 core 门控。Renderer client 的 [扩展初始化](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/renderer/chrome_content_renderer_client.cc#L420-L433)、[RenderFrameCreated](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/renderer/chrome_content_renderer_client.cc#L701-L710) 与 [三种文档注入时机](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/renderer/chrome_content_renderer_client.cc#L1539-L1572) 同样编译门控。改运行时 flag 不会加载没编译的代码；这是默认构建证据，不是 Play 打包证明。 |
| 潜在可复用 | Android Java 生命周期和 document/frame 对象、原生 DevTools [Agent Host 相关实现](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/content/browser/devtools/devtools_agent_host_impl.cc#L462-L475) 及普通过程内 JS 隔离值得验证，但只有具备目标 APK/运行证据并满足权限边界才启用。历史 SDK 样本的同版本 [RenderFrameHost 源](https://chromium.googlesource.com/chromium/src/+/133.0.6943.137/content/public/android/java/src/org/chromium/content_public/browser/RenderFrameHost.java#239) 存在 `executeJavaScriptInIsolatedWorld`，原名不在已扫描 DEX 方法表里，是源码与二进制不等价的具体例子。 |
| 需要独立实现或明确禁用 | 安装/签名、Manifest、扩展权限和身份、事件与存储、扩展 origin/资源装载、MV3 worker、扩展 API。扩展网络代理不是裸 Network service：[`web_request_api.cc`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/browser/api/web_request/web_request_api.cc#L781-L797) 在 browser 端依附 [`URLLoaderFactory`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/services/network/public/mojom/url_loader_factory.mojom#L66-L90)；协议绑定存在并不表示有授权、调用端生命周期或 ABI 接缝。 |

扩展原生组件并非独立接入层：[`extensions/browser/BUILD.gn:84`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/browser/BUILD.gn#L84) 与 [`extensions/renderer/BUILD.gn:9–14`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/renderer/BUILD.gn#L9-L14) 是 source set；[`extensions/common/BUILD.gn:20–34`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/common/BUILD.gn#L20-L34) 有静态库。Renderer [`Dispatcher:292–318,388`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/renderer/dispatcher.cc#L292-L318) 管 worker、scheme 和 frame 状态。开发 component build 的 [`EXTENSIONS_EXPORT`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/common/extensions_export.h#L8-L24) 不是发布版稳定 ABI。对象布局、C++ 运行时、单例共享与 Mojo 协议注册均未验证；仅抽取 `.so` 不足以恢复这些调用方。

schema 可用于生成：[`extensions/common/api/BUILD.gn:41–86`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/extensions/common/api/BUILD.gn#L41-L86) 展示 API JSON/types 及 feature 生成；[`tabs.json`](https://github.com/chromium/chromium/blob/c0b8fa385c912c12698a49b9e82f792df7fbb6e0/chrome/common/extensions/api/tabs.json#L1-L48) 是类型与接口证据，不是 Android 可用性证据。

## ChromeXt 与 Kiwi

ChromeXt [`v3.9.1 / 80d244c`](https://github.com/JingMatrix/ChromeXt/tree/80d244c86c06a9a45b23937fd5f9ebab825453b6)，2026-10 发布、11 月仍有仓库活动，GPL-3.0。以下 `*.kt` 位于固定提交 `app/src/main/kotlin/org/matrix/chromext/`。

| 审计项 | 源码证据与取舍 |
|---|---|
| 版本、混淆 | [`Chrome.kt:64–74`](https://github.com/JingMatrix/ChromeXt/blob/80d244c86c06a9a45b23937fd5f9ebab825453b6/app/src/main/kotlin/org/matrix/chromext/Chrome.kt#L64-L74) 读包名/版本；`utils/Reflect.kt:10–39`、`proxy/UserScript.kt:23–95` 依赖符号锚点和 R8 顺序启发式；不继承其混淆查找，版本逻辑独立封装。 |
| Tab、WebContents、生命周期 | [`hook/UserScript.kt:29–78`](https://github.com/JingMatrix/ChromeXt/blob/80d244c86c06a9a45b23937fd5f9ebab825453b6/app/src/main/kotlin/org/matrix/chromext/hook/UserScript.kt#L29-L78) 观察 Tab delegate 导航，`Chrome.kt:183–200` 保存弱引用；不是基于文档 id 的 WebContents 生命周期层。 |
| JS 执行、CDP | `proxy/UserScript.kt:147–157` 主路径是 `javascript:` URL，`Chrome.kt:225–302` 对 iframe 或 fallback 用 CDP；[`devtools/WebSocketClient.kt:17–45,82–93`](https://github.com/JingMatrix/ChromeXt/blob/80d244c86c06a9a45b23937fd5f9ebab825453b6/app/src/main/kotlin/org/matrix/chromext/devtools/WebSocketClient.kt#L17-L45) 连接 page target，不见 browser-level Target 树递归管理；不是可靠首脚本/OOPIF 方案。 |
| 双向消息 | `assets/scripts.js:216–242` 用 console 消息和源码锚点，`hook/UserScript.kt:58–78` 接收，`Listener.kt:170–185` 回注 JS；这不是浏览器认证的扩展身份通道，不移植。 |
| 菜单与存储 | `hook/PageMenu.kt:103–190,602–649` 连接菜单及版本相关锚点；`script/SQLite.kt:20–21,61–64`、`script/Manager.kt:179–193`、`Listener.kt:319–343` 实现脚本存储和时机。复用生命周期意识、存储职责划分，不复用实现代码；未来按扩展/文档/Profile 和权限建模。 |
| 多标签 | [`Chrome.kt:202–223,304–343`](https://github.com/JingMatrix/ChromeXt/blob/80d244c86c06a9a45b23937fd5f9ebab825453b6/app/src/main/kotlin/org/matrix/chromext/Chrome.kt#L202-L223) 加 `devtools/Inspect.kt:40–72`，是当前 Tab 弱引用与按 URL 枚举/广播，存在同 URL 多 Tab 歧义；不用 URL 作身份。 |

Kiwi [`src.next / 7be7edd`](https://github.com/kiwibrowser/src.next/tree/7be7edd1532148f22103cb4c5a1964d96297836f) README 宣告 2025 年 1 月后停止维护；最后可见 release 标称 `137.0.7337.0`，与 overlay 内版本文件不能直接对应。Next 顶层 BSD 3-Clause；旧 `src` 有额外署名条款和文件级 MPL-2.0 头。旧 [`extensions/buildflags/buildflags.gni:8`](https://github.com/kiwibrowser/src/blob/86afd150b847c9dd6f9ad3faddee1a28b8c9b23b/extensions/buildflags/buildflags.gni#L8) 启用 Android 扩展，Next [`chrome/browser/extensions/BUILD.gn:18,294–295`](https://github.com/kiwibrowser/src.next/blob/32dfc33c10e6b7b2d56c36922577ec26f8ebebb3/chrome/browser/extensions/BUILD.gn#L18) 保留扩展构建集成。它说明 **编译进浏览器** 的路线可参考，不支持向未编译这些组件的 APK 无缝移植。未分发或复制上游实现，未运行 ChromeXt、Kiwi。

## CDP 与框架

- CDP 固定 [`ce722882`，BSD 3-Clause](https://github.com/ChromeDevTools/devtools-protocol/tree/ce722882bee61612660eb40f513fca67585890da)。[`browser_protocol.json:29351–29379`](https://github.com/ChromeDevTools/devtools-protocol/blob/ce722882bee61612660eb40f513fca67585890da/json/browser_protocol.json#L29351-L29379) 说明 `Target.setAutoAttach` 需递归应用并显式恢复；[`23707–23743`](https://github.com/ChromeDevTools/devtools-protocol/blob/ce722882bee61612660eb40f513fca67585890da/json/browser_protocol.json#L23707-L23743) 描述新文档脚本的承诺**在注册后**生效。不能把 `waitingForDebugger` 等同已覆盖第一次导航；弹窗有实测反例。
- [`js_protocol.json:2802–2832,3600–3672,3768–3799`](https://github.com/ChromeDevTools/devtools-protocol/blob/ce722882bee61612660eb40f513fca67585890da/json/js_protocol.json#L3600-L3672) 中，binding 可按 world name 限定，事件只给数字 context id；不能跨 session、导航、进程信任数字 ID，`removeBinding` 仅撤事件订阅而非删除 JS 函数。`Runtime.evaluate` 的上下文选择也需避免在上下文迁移后误投。`Fetch.requestPaused` 的 `networkId` 可选且与 `Fetch.requestId` 不同；参见 [`browser_protocol.json:13193–13256`](https://github.com/ChromeDevTools/devtools-protocol/blob/ce722882bee61612660eb40f513fca67585890da/json/browser_protocol.json#L13193-L13256)。
- libxposed [Maven Central](https://repo.maven.apache.org/maven2/io/github/libxposed/api/maven-metadata.xml) 最新公开 AAR 为 `io.github.libxposed:api:102.0.0`，Apache-2.0；101.0.0/101.0.1 可解析，旧 API 100 有 tag 而未见 Central 制品。[API 102 加载 ABI](https://github.com/libxposed/api/blob/102.0.0/api/src/main/java/io/github/libxposed/api/package-info.java#L10-L55) 是无参 `XposedModule`、framework attach 后回调和 `META-INF/xposed` 元数据，`compileOnly` 不能打入 API 类。API 100 构造契约不同；[API 102 禁止 legacy 混用](https://github.com/libxposed/api/blob/102.0.0/api/src/main/java/io/github/libxposed/api/XposedInterface.java#L37-L58)。
- [LSPosed/LSPosed](https://github.com/LSPosed/LSPosed) GPL-3.0；公开 v1.9.2 [管理器实现](https://github.com/LSPosed/LSPosed/blob/v1.9.2/app/src/main/java/org/lsposed/manager/util/ModuleUtil.java#L292-L302) 是早期 API 100 证据。社区发布页声称 LSPosed 2.1.0 build 7769 实现 API 102，未取得对应公开 GitHub release/源码；[Vector v2.2](https://github.com/JingMatrix/Vector/releases/tag/v2.2) 的发布说明和可追溯源码支持 API 102，可作为候选，不是本项目的真机验证结果。按设备实际 API 选择，不按名称或 APK 安装结果推断。
- 官方 [ChromiumDash](https://chromiumdash.appspot.com/fetch_releases?channel=Stable&platform=Android&num=6) 在取证时已列 Android `159.0.8154.33` 和较早的 `158.0.8127.92`，分批发布以设备包为准。[Chrome for Testing 下载目录](https://googlechromelabs.github.io/chrome-for-testing/last-known-good-versions-with-downloads.json) 无 Android 资产，[Chrome 官网](https://www.google.com/chrome/mobile/) 链接 Play；未找到相应的官方当前 Stable ARM64 APK 直链。未用第三方下载站代替。GitHub 批量请求遇 429，从 Gitiles 固定提交或原始协议 JSON 补取；浏览器文档站未取得部分动态正文，不作为实测证据。
