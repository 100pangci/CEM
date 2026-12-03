# Phase 3.2 Runtime 集成进度（2026-12-03）

本轮从 `d887d730ce7020347fc36a81c89bb92fa111232e`（`main`，CEM `0.8.0`）开始。设备为 Android 17 / API 37 / ARM64、Play Stable Chrome `158.0.8127.107`（versionCode `812710704`）、CEM `0.8.0`，LSPosed 守护进程运行中。初始只读基线后，按用户授权进行了 CEM/独立烟测包安装；Chrome APK、版本和浏览数据未修改。设备验证造成的 CEM 数据影响单独记录在下方。

## 代码层推进

| 能力 | 当前证据层级 | 本轮结果 |
|---|---|---|
| 正式 API Dispatcher | JVM 回归通过；Chrome Host 未接通 | `ExtensionRuntime` 从唯一 `RuntimeApiModule` 注册 route；替换旧的内联 `storage.local` 路由。包括 `storage.local/session`、`runtime`、`i18n`、`action`、`alarms`、`contextMenus`。API 错误码、安装授权与可信扩展 Context 判定进入正式分发。 |
| Storage、I18n、Action、Alarms、ContextMenus | JVM 回归通过 | Runtime 持有一份服务实例；extension generation 替换/禁用时清理 session 和代际状态，卸载时清除两种 Storage 区域；I18n 快照按安装代际失效。Alarms 接入有界调度器并路由到可用的受信端点/Worker 生命周期。持久 alarm 仍在没有持久化适配器时明确失败。 |
| Message / Port / Event | Runtime 内部接线，Chrome IPC 未接通 | Request/Port opaque token 与安装代际关联；endpoint 事件队列有条数和字节上限，Session Storage 事件按目的 Context 的访问级别重新检查。Chrome Host 没有调用这些 API 的完整双向 RPC。 |
| API JS 元数据 | Host IPC 数据结构已扩展，未在 Chrome 执行 | 每个 endpoint 的注册 surface 和有界 i18n 快照已进入执行批次 IPC。普通 Chrome 页面依然没有可验证的 Target/Document/ExecutionContext 身份和正式 API bootstrap。 |
| QuickJS-NG 模块 | Native、JVM、隔离 Android smoke 通过 | QuickJS 静态 ES module 依赖解析限制在当前安装包、拒绝裸/越界 specifier、动态 import 和 import attributes；模块数上限 128、模块图源码合计 2 MiB。Native CTest 覆盖图预算、顶层 await、路径逃逸和错误分支；真机集成 smoke 从已提交安装快照经 `ExtensionRuntime` 执行模块事件。 |
| Worker Runtime | 实验性可选接线，生产默认关闭 | `-PcemQuickJsWorker=true` 只影响 Debug 构建；Release 固定关闭。resolver 核对真实安装 ID、generation、启用状态和快照路径。Native 引擎仍处于 CEM 管理进程，尚未完成 Android `isolatedProcess` 服务，也没有 `chrome.*` API/Web API binding；设备 smoke 不代表第三方 Worker 可用。 |
| Chrome Host cache | JVM 回归通过 | base/split APK 内 DEX 条目生成有界、路径无关摘要并进入 Adaptive Host 缓存键；摘要缺失时绕过缓存，host/menu/evidence 状态继续独立解析。 |
| Popup / Options | 隔离 WebView fixture smoke 通过；生产页面能力关闭 | 页面清单声明和当前可用状态分开显示。真机 smoke 覆盖 fixture HTML/CSS/JavaScript 和页面生命周期；manager 安全策略仍关闭生产页面打开，现有 WebView 不带 `chrome.*` RPC。 |
| 普通 Chrome Tab 执行 | `HOST_UNAVAILABLE` / 生产 gate 关闭 | 现有适配器未能可信关联普通 Tab 的 Profile → WebContents → Target → Document → ExecutionContext；不使用 URL、标题、固定 World ID 或猜测指针补链。 |
| DNR 网络后端 | `HOST_UNAVAILABLE` | 规则引擎仍是独立实现；原版 Play Chrome 没有 CEM 可依赖的请求归属及 Network Service/URLLoaderFactory 拦截接入。没有以 DOM 隐藏、独立 HTTP 或 VPN 代替。 |
| UserScripts、Cookies、tabs、scripting 等 browser-backed APIs | 未接生产 Host | 固定 Chromium schema 仍只提供声明；没有可信真实浏览器后端的 API 不注册为可用能力。 |

## 验证状态

- `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 成功；JVM 589 项、0 失败、0 错误、6 跳过；Android Debug JNI 四种 ABI 构建成功。`native/worker` CMake/CTest 2/2 通过；`tools/test_apk_audit.py -v` 27 项、`tools/test_chrome_adapter.py -v` 13 项通过；`git diff --check` 通过。
- `-PcemIsolatedSmoke=true assembleDeviceSmoke assembleDeviceSmokeAndroidTest` 构建成功。手动安装 `dev.cem.probe.smoke` 和其测试 APK 后，直接运行 `adb shell am instrument -w -r dev.cem.probe.smoke.test/dev.cem.tests.InstallationSmoke`，设备输出 `nativeCrxIdSelfTest=PASSED`、`localSignedCrxPreviewCommitReloadTamper=PASSED`、`localSignedCrxLocalizedDisplay=PASSED`、`quickJsRuntimeSnapshotModuleAndEvent=PASSED`、`installationSmoke=PASSED`。该隔离包不读取正式扩展库、不启动 Chrome。
- 较早的正式包 `connectedDebugAndroidTest` 任务结果为 `BUILD SUCCESSFUL`，但 Gradle XML 是 `tests="0"`；设备 test log 中旧 smoke 输出通过。任务结束后，`dev.cem.probe` 包及 `/data/user/0/dev.cem.probe` 均不存在。CEM manifest 为 `allowBackup=false`，安装库位于 `noBackupFilesDir`，无法自动恢复。用户选择重装空白 CEM；同签名 `0.8.0`/versionCode 7 已恢复。此前两款已启用扩展的私有安装记录与授权已丢失。Chrome 仍为 `158.0.8127.107` / `812710704`。
- 解锁设备后，隔离包运行 `adb shell am instrument -w -r -e verifyPages true dev.cem.probe.smoke.test/dev.cem.tests.InstallationSmoke`，输出 `webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED`。这是 CEM 自有 WebView fixture 的页面渲染与生命周期证据；没有验证真实扩展 Origin 或 `chrome.*` 页面 API。随后 `tests/android-manager-smoke.py` 输出 `cemLauncherRendered=true`、`shellBinderCallerRejected=true`、`chromeUntouched=true`，确认正式 CEM 可渲染且管理 Binder 拒绝 Shell 调用。AdGuard、Tampermonkey、Dark Reader、Stylus、沉浸式翻译和 uBlock Origin Lite 原样包本轮均未在 Chrome 中执行。

## 下一阶段阻塞

1. 在可信 Host 契约中取得普通标签、Frame、Document 和 JS execution context 的不可伪造关联；扩展卸载/导航/renderer restart 后撤销对应租约。
2. 完成 QuickJS `isolatedProcess` 执行和 IPC；随后才可实现有权限的 `chrome.runtime`/storage/message 与网络受限 fetch binding。
3. 建立原版 Chrome 的 DNR 请求入口或选择可维护的 Chromium browser/embedder 后端。
4. 完成页面 `chrome-extension://` 等价 Origin 和安全消息接口；现有合成 HTTPS Origin 不会被冒充为 Chrome 扩展主体。
5. 设备 UI 页面 smoke 需在用户解锁后另行执行；仅使用隔离 `.smoke` applicationId，并手动 `adb shell am instrument` 启动。不要对需要保留数据的正式 `dev.cem.probe` 运行 Gradle connected AndroidTest。兼容性报告仍逐项区分源码、Dispatcher 注册、独立测试、Android 和 Chrome 生产证据。
