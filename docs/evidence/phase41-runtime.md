# Phase 4.1：CEM Runtime 集成与验证

## 模块内执行宿主（debug-only 实验，2026-12-05 真机验收）

`cemChromeExecLab=true` 的 debug 构建让 LSPosed 模块在 Chrome 进程内直接执行已安装 CEM 扩展的内容脚本。这不是生产路径，也不代表 Google 扩展装载器可用：

- Chrome 自己解析页面、持有站点隔离，模块只通过已审计的 `RenderFrameHost.executeJavaScriptInIsolatedWorld(String, JavaScriptCallback)` 在 Chrome 自己的隔离世界（该 APK 的 DEX 固定 World 4）执行扩展自己的文件。不读取 Cookie、不拦截网络、不改 Chrome 设置、不进入主世界、不按扩展 ID 特判。
- 只为非隐身主框架、已提交的 `http(s)` URL 打开文档；管理器在每次 open/phase/bind/dispatch 时重新校验 URL、profile、document、安装代次，并继续执行既有能力门（实验室能力表全部为 EXPERIMENTAL）。
- 生产构建把 `CHROME_EXEC_LAB` 常量编译为 `false`，能力表仍为 `localPlatform`，时序门仍为空；`CapabilityRegistry.chromeExecLab`、全 timing 与进程内 Profile UUID 分区只在 debug 开关下存在。
- 执行宿主与菜单适配器完全独立：`execution=GATED` 不影响 `exec_host armed`，反之亦然。

真机验收（Android 17 / API 37 / ARM64，Play Chrome `158.0.8127.107` (812710704)，同签名覆盖 `dev.cem.probe`）：

1. 在 CEM 导入 `tests/fixtures/extension-storage`（ID `fdigdodjadaadcmbooofkgbiafnbgjhb`），授予 `storage` 并启用。
2. 冷启 Chrome 打开 `http://localhost:18765/page.html`（`adb reverse` 回环夹具）。LSPosed 日志依次出现 `phase=0.6;event=exec_host;result=armed`、`exec_doc;result=opened`、`exec_phase;timing=document_idle;batches=1;installed=1`、`exec_install;extension=…;scripts=1;executed=1;skipped=0`。
3. 读取 CEM 私有存储 `no_backup/local-storage-v1/<profile-uuid>/ext-<id>/storage.json`，得到 `{"visits":1}`。
4. 导航到第二个文档后再次得到 `executed=1` 与 `{"visits":2}`；第三次为 `{"visits":3}`。页面主世界读取隔离世界写入的 `data-cem-visits` / `data-cem-storage-id`，显示 `CEM visits 3 id fdigdodjadaadcmbooofkgbiafnbgjhb`，证明 `storage.onChanged` 事件已投递（夹具只在收到事件后才写标记）。
5. `testDebugUnitTest` 与 lintDebug 成功；`node --test tests/content-api-test.mjs` 4/4 通过，其中新增「两个安装共用一个隔离世界、各自持有自己的 `chrome` 绑定」用例。

本次验收 APK：`app/build/outputs/apk/debug/app-debug.apk`，SHA-256 `1f6d4871ff47d9080bbfd7a0e44f5214840f1f6665e137ac892a8cd852cd4d40`。首次尝试在 `runtimePhase` 解码处失败（`IPC_RESPONSE`）：客户端的 `installation` 字段要求 UUID，而安装库铸造的 installation id 是 32 位十六进制；改为有界不透明字符串后通过。

仍未证明：chrome.runtime 消息/Port 的完整对接、Service Worker 背景页、CSS 注入、iframe、BFCache、扩展页面（popup/options）在 Chrome 内运行、Incognito、Chrome 升级后的 ABI。host 仍上报 `execution=GATED`，该实验不改变生产能力表。


## 请求规则与扩展页面

- Runtime Dispatcher 从 50 增至 59 个 wire handler。其中 9 个新增 handler 管理静态 ruleset、独立静态规则、动态规则及 Session 规则。只接受可信扩展上下文；激活、权限检查与卸载清理使用当前已提交的安装状态。`declarativeNetRequest` 可显式授予本地规则管理，不能授权访问站点或 Chrome 网络。生成矩阵的 Dispatcher 注册数不计为 Android 浏览器或 Chrome 验证数。DNR 服务按 CEM 安装维护规则；目前没有可用于真实请求的 Profile/Document 权威来源，也未建立分浏览器 Profile 的部署。
- 管理 UI 对已启用安装提供静态 Popup/Options 入口，读取原样资源路径，以每扩展 synthetic HTTPS Origin 加载。`script-src 'none'` 和 WebView 禁用 JavaScript 同时设置；不开放网络、持久 DOM 存储或扩展 API。一次性启动令牌、当前安装代次与撤销后销毁 WebView 协同工作。这是 CEM 静态预览，不是 Chrome 扩展页面，也不等同于首次打开 Tampermonkey、AdGuard 或 Stylus 的可操作原样 UI。

## 标签页异步消息

`AttestedBrowserExecution` 接入 CEM Runtime 的消息监听、发送、应答、无应答与事件取回。每次操作前后都复核同一已认证的页面和执行上下文；若取出事件期间浏览器已换掉上下文，就丢弃该批事件并撤销旧文档，不能转投给新上下文。请求仍由 Runtime 限定为同一安装代次、会话与 Profile，不从消息体取身份。宿主须把取回的事件投递到刚验证的具体上下文，而不是当前任意标签页。

定向 JVM 回归 28/28 通过；新增用例覆盖同安装的请求／应答往返、无关上下文不能取走消息或冒领令牌，以及取回期间上下文更换时不投递旧消息。测试使用内存浏览器身份源与真实 CEM Runtime，未注册 Play Chrome 普通标签页的生产身份来源，也未在手机上开启该接线。

## 隔离 Worker

Debug 的 `cemQuickJsWorker=true` 将已提交安装快照中的模块交给 `isolatedProcess`。新增受限 RPC：无网络权限的服务进程通过有界请求和响应与 CEM 主进程通信，主进程使用启动时绑定的安装代次与 Profile 调用统一 Runtime，而不是采信脚本自报身份。QuickJS 暴露 6 个 `chrome.storage.local` 方法和 `chrome.runtime.getPlatformInfo`，支持 Promise 与可选 callback；回调错误通过 `runtime.lastError` 暴露。Worker 仍为实验 opt-in；没有 `browser.*`、完整消息/Port、Service Worker Web API 或可运行大型原样扩展的后端，本轮未把它连接到 Chrome 普通文档。

### Worker 安装元数据 API

隔离 Worker 现在提供 `chrome.runtime.id`、同步的 `chrome.runtime.getManifest()` 和 `chrome.runtime.getVersion()`，无需 `storage` 授权。ID 由主进程在启动时根据已提交安装绑定；同步方法沿用有界 RPC，每次读取当前安装代次并反序列化独立结果。更新后旧代次请求被拒绝。Manifest 响应仍受既有 256 KiB 上限约束，未开放 `getURL()`、扩展请求或新权限。

JVM 定向回归 18/18、Native Worker CTest 2/2 通过。新回归核对了无储存授权时的身份和版本、代次撤销、QuickJS 中同步调用与深层对象独立性。

真机授权解锁后，仅同签名覆盖 `dev.cem.probe.smoke` 和 `dev.cem.probe.smoke.test`，两次安装均返回 `Success`。直接运行 `InstallationSmoke`，得到 **`isolatedProcessQuickJsModuleAndEvent=PASSED`**、`installationSmoke=PASSED`、`INSTRUMENTATION_CODE: -1`。本次包含从已提交快照启动的 Worker 在顶层同步读取 Manifest 和版本、校验确切安装 ID、重读独立 Manifest 副本，以及无 `storage` 授权的正反例。未开启页面或联网附加测试，未变更正式 CEM 或 Chrome。这不是 Chrome 普通标签接线。

| 本次真机 APK | SHA-256 |
|---|---|
| `app/build/outputs/apk/deviceSmoke/app-deviceSmoke.apk` | `6d7fb4112340470131c4efa37652cd69beecbdca5a95aed8b3742d559f788bf1` |
| `app/build/outputs/apk/androidTest/deviceSmoke/app-deviceSmoke-androidTest.apk` | `1cf1e98a3180044ecc24eb04d5afad856135fdf26c322800d748b727cc3b08f3` |

### 资源预算

未放宽实验性的 2 MiB 源图和 16 MiB QuickJS 堆界限。原样 AdGuard `5.6.2.9` 的 `pages/background.js` 单文件已达 9,038,281 字节，单凭扩大模块图上限也无法证明堆峰值、启动耗时或运行兼容性。较大的样本需要先测量安装快照读取、SharedMemory 交付、副本和引擎编译内存，再考虑按扩展的有界分阶段加载方案。Chrome 注入延迟和真实 DNR 请求开销因缺少浏览器后端未测，不以 JVM 匹配耗时替代。

## Android 隔离复跑

2026-12-04，在 Android API 36 / x86_64 模拟器上仅安装 `dev.cem.probe.smoke` 和 `dev.cem.probe.smoke.test`。按[设备测试步骤](../DEVICE_TEST.md#phase-2签名安装及同进程实验)构建 `assembleDeviceSmoke assembleDeviceSmokeAndroidTest`（`cemIsolatedSmoke=true`、`cemQuickJsWorker=true`），直接运行 `adb -s <设备> shell am instrument -w -r -e verifyPages true dev.cem.probe.smoke.test/dev.cem.tests.InstallationSmoke`，重跑得到 `installationSmoke=PASSED` / `INSTRUMENTATION_CODE: -1`。

- `isolatedProcessQuickJsModuleAndEvent=PASSED` 包含已提交快照的模块导入、`storage.local` 写入/回调读回、`runtime.getPlatformInfo` Promise、仅回调期间有效的 `runtime.lastError`、`storage.onChanged` 参数与监听器移除，并断言未开放 `fetch`。第一次烟测发现无监听器的合法通知返回 `EVENT_PERMANENT: no listener`；修正后，已声明且有效的 API 通知无监听器时正常完成，未知事件仍可报告无监听器。
- `webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED` 包含显式脚本夹具的 Popup/Options 和使用生产静态策略的 Popup。后者核对原始标题、扩展专属 URL、关闭 JavaScript 及撤销后销毁 WebView。JNI CRX ID、本地签名导入/重读/篡改拒绝和本地化夹具也通过。
- USB 重连授权后，下面列出的同一对 APK 在 Android 17 / API 37 / ARM64 真机以同签名覆盖已存在的两个 `.smoke` 包，带 `verifyPages=true` 复跑得到同样的通过标记与 `INSTRUMENTATION_CODE: -1`。未卸载既有包，未安装或 instrumentation 正式 CEM。另打开当时已安装的正式 CEM，核对其界面可渲染、管理 Provider 拒绝 Shell UID；这不是新正式 APK 的覆盖升级验证。
- Worker 与页面烟测使用 CEM 自有夹具；未在 Play Chrome 中运行第三方扩展。普通 Chrome 注入、DNR 请求延迟和大型 Worker 内存/启动性能没有可用结果。

## ARM64 后续交付

Android 17 / API 37 ARM64 上以新构建覆盖同签名的两份 `.smoke` APK，直接运行 `verifyPages=true`，得到 `installationSmoke=PASSED` / `INSTRUMENTATION_CODE: -1`：

- `isolatedProcessQuickJsModuleAndEvent=PASSED`：`browser` 是与 `chrome` 共用的有限 API 别名。`storage.session` 在两个真机夹具 Profile 分区隔离，在安装代次变化后清空，而同 Profile 的 `storage.local` 保留；没有获准 `storage` 的 Worker 看不到命名空间。跨 IPC 的事件、Promise、callback、`lastError` 及超限请求拒绝并且没有写入均覆盖。首轮新增用例发现同进程夹具错误地期待 `browser`，以及超限在 JNI 前拒绝但错误格式不一致；分别修正后通过。
- `installationBackupRestoreAndAuthorityDowngrade=PASSED`：本地签名样本备份后恢复到空库，核对安装身份和 Manifest，重开后仍禁用、无授权、无已验签来源。损坏归档拒绝且库仍空，非空目标拒绝覆盖。SAF 管理界面已接入，但本次 instrumentation 验证的是 `.smoke` 独立库，不是正式设备的 SAF 操作或跨设备整机迁移。
- `webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED`：页面按逐扩展的脚本实验 allowlist 隔离；生产仍静态，用户从管理 UI 每次打开前独立确认。没有证明 WebView 能约束所有脚本网络路径，因此没把扩展 JS 打开到生产。
- 小型 Worker 夹具首轮实测：隔离进程内创建、模块初始化至 ready **21.2 ms**，首个 Messenger API 往返 **2.3 ms**，从 Runtime 投递至观测到 `RUNNING` **353 ms**，队列清空 **414 ms**。后两项带 20 ms 轮询分辨率，包含 Binder 启动/共享内存、调度及 IPC 等，既不是纯引擎开销，也不代表第三方 Worker 性能。大型扩展的内存峰值和 Chrome 生产注入、DNR 性能仍未测。

常规 Debug APK 另在一次性 Android API 36 / x86_64 模拟器实际启动，管理页渲染、Shell Provider 调用被拒绝。进入 **诊断 → 扩展安装库备份** 后，空库正确禁用导出，点击恢复打开 Android 文件选择器；取消后未写入。恢复内容、损坏归档拒绝和非空目标保护由上述 ARM64 smoke 及 JVM 测试覆盖；未在真机模拟提交中途断电。

后续构建的 `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 成功：617 项 JVM，612 通过、5 跳过、0 失败；Lint 0 错误、30 警告。4 项备份 JVM 回归通过，含 CEMSNAP1/schema 1 的迁移；原样 AdGuard 官方包发布证明、快照提交与重读复验通过，未执行。独立 Native Worker CTest 2/2 通过。常规 Debug 不向正式手机安装，4 份 APK 均用既有本地证书验签：

| 最新 APK | SHA-256 |
|---|---|
| `app/build/outputs/apk/debug/app-debug.apk` | `788817f50806cd5bbcfe3ccd37940be499238c689419b9dba5ed1bff86d0cf71` |
| `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `a7cd40f55ad00834671d67760984cedc474d5c0639dbe31a4c4e5dd02377150a` |
| `app/build/outputs/apk/deviceSmoke/app-deviceSmoke.apk` | `83f997ef6d4f2f53dd4637a40c086aad24d91b94701b5b7c56dc70a00164c07f` |
| `app/build/outputs/apk/androidTest/deviceSmoke/app-deviceSmoke-androidTest.apk` | `5b551427fd6245e59bd49af77af968ff0f264b0dde0c39b104b5153edb83cdc4` |

## 首轮本地构建与测试

- JDK 21、Android SDK/Build Tools 36：`assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 成功。JVM 608 项，603 通过、5 跳过、0 失败；Lint 0 错误、30 警告。原样 AdGuard `5.6.2.9` 通过官方发布证明、安装快照提交和重读，共 261 项资源、153,764,035 字节；它没有被执行。
- Dispatcher 生成矩阵：176 个 Schema 方法，53 个有 handler，59 个已注册的 wire handler，6 个既有平台夹具已验证。Android 浏览器宿主与 Chrome 的 wire handler 验证计数均为 0；隔离 Worker 属于 CEM 自有后端。
- Native CTest：主宿主 3/3、独立 Worker 2/2；Python APK 审计 31/31、Chrome 适配 15/15、DNR 回环验收源站 4/4。回环测试只验证服务端判据，不验证 Chrome 拦截。

四份 APK 均通过 `apksigner verify`，证书与[既有本地签名](../DEVICE_TEST.md#本地开发签名)相符。常规 Debug 仅构建与验签，未向手机安装或执行正式包 instrumentation。

| APK | SHA-256 |
|---|---|
| `app/build/outputs/apk/debug/app-debug.apk` | `b75824d20aa36ca518dd77292e3af9edf395d9db9a16f68f00af95f059c9e5f7` |
| `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `243ad2f453428140a9f9c40301e3576ec9b7b1b1779bc701bc32cf7300483e61` |
| `app/build/outputs/apk/deviceSmoke/app-deviceSmoke.apk` | `8baa76fff5f04dd45835cf5c298c8bdfd6036ae0a3e756a4b5df2911c42bd313` |
| `app/build/outputs/apk/androidTest/deviceSmoke/app-deviceSmoke-androidTest.apk` | `33a9da92ad297c07571b5cce4699b4c9ebcd9c59eebe9457976d9b23e4ce10df` |

## 基线远端 CI

`3b6abeb` 的 GitHub Actions 运行 `47336767783` 已成功：Android 与审计、Native、桌面语法三项作业通过。历史 SDK 定位问题未在该次运行复现。该远端结果只覆盖基线，不能替代本轮代码的本地验证或新的远端运行。
