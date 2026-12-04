# Phase 4.1：CEM Runtime 集成与验证

## 请求规则与扩展页面

- Runtime Dispatcher 从 50 增至 59 个 wire handler。其中 9 个新增 handler 管理静态 ruleset、独立静态规则、动态规则及 Session 规则。只接受可信扩展上下文；激活、权限检查与卸载清理使用当前已提交的安装状态。`declarativeNetRequest` 可显式授予本地规则管理，不能授权访问站点或 Chrome 网络。生成矩阵的 Dispatcher 注册数不计为 Android 浏览器或 Chrome 验证数。DNR 服务按 CEM 安装维护规则；目前没有可用于真实请求的 Profile/Document 权威来源，也未建立分浏览器 Profile 的部署。
- 管理 UI 对已启用安装提供静态 Popup/Options 入口，读取原样资源路径，以每扩展 synthetic HTTPS Origin 加载。`script-src 'none'` 和 WebView 禁用 JavaScript 同时设置；不开放网络、持久 DOM 存储或扩展 API。一次性启动令牌、当前安装代次与撤销后销毁 WebView 协同工作。这是 CEM 静态预览，不是 Chrome 扩展页面，也不等同于首次打开 Tampermonkey、AdGuard 或 Stylus 的可操作原样 UI。

## 隔离 Worker

Debug 的 `cemQuickJsWorker=true` 将已提交安装快照中的模块交给 `isolatedProcess`。新增受限 RPC：无网络权限的服务进程通过有界请求和响应与 CEM 主进程通信，主进程使用启动时绑定的安装代次与 Profile 调用统一 Runtime，而不是采信脚本自报身份。QuickJS 暴露 6 个 `chrome.storage.local` 方法和 `chrome.runtime.getPlatformInfo`，支持 Promise 与可选 callback；回调错误通过 `runtime.lastError` 暴露。Worker 仍为实验 opt-in；没有 `browser.*`、完整消息/Port、Service Worker Web API 或可运行大型原样扩展的后端，本轮未把它连接到 Chrome 普通文档。

### 资源预算

未放宽实验性的 2 MiB 源图和 16 MiB QuickJS 堆界限。原样 AdGuard `5.6.2.9` 的 `pages/background.js` 单文件已达 9,038,281 字节，单凭扩大模块图上限也无法证明堆峰值、启动耗时或运行兼容性。较大的样本需要先测量安装快照读取、SharedMemory 交付、副本和引擎编译内存，再考虑按扩展的有界分阶段加载方案。Chrome 注入延迟和真实 DNR 请求开销因缺少浏览器后端未测，不以 JVM 匹配耗时替代。

## Android 隔离复跑

2026-12-04，在 Android API 36 / x86_64 模拟器上仅安装 `dev.cem.probe.smoke` 和 `dev.cem.probe.smoke.test`。按[设备测试步骤](../DEVICE_TEST.md#phase-2签名安装及同进程实验)构建 `assembleDeviceSmoke assembleDeviceSmokeAndroidTest`（`cemIsolatedSmoke=true`、`cemQuickJsWorker=true`），直接运行 `adb -s <设备> shell am instrument -w -r -e verifyPages true dev.cem.probe.smoke.test/dev.cem.tests.InstallationSmoke`，重跑得到 `installationSmoke=PASSED` / `INSTRUMENTATION_CODE: -1`。

- `isolatedProcessQuickJsModuleAndEvent=PASSED` 包含已提交快照的模块导入、`storage.local` 写入/回调读回、`runtime.getPlatformInfo` Promise、仅回调期间有效的 `runtime.lastError`、`storage.onChanged` 参数与监听器移除，并断言未开放 `fetch`。第一次烟测发现无监听器的合法通知返回 `EVENT_PERMANENT: no listener`；修正后，已声明且有效的 API 通知无监听器时正常完成，未知事件仍可报告无监听器。
- `webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED` 包含显式脚本夹具的 Popup/Options 和使用生产静态策略的 Popup。后者核对原始标题、扩展专属 URL、关闭 JavaScript 及撤销后销毁 WebView。JNI CRX ID、本地签名导入/重读/篡改拒绝和本地化夹具也通过。
- 这次新代码的运行验证仅覆盖模拟器和 CEM 自有夹具。没有在 ARM64 真机运行本轮 Worker RPC 或页面烟测，也没有在 Play Chrome 中运行第三方扩展。普通 Chrome 注入、DNR 请求延迟和大型 Worker 内存/启动性能没有可用结果。

## 本地构建与测试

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
