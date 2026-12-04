# Phase 4.1：原版 Chrome Native 宿主证据

基线：`3b6abeb0af831db955601d3f067d6b60cf52802f`。下述 Play Chrome 证据来自 2026-12-04 的 Android 17 / API 37 / ARM64 设备，不包含设备序号、安装路径、账号或浏览数据。

## 当前安装包与动态 ABI

从 `com.android.chrome` 的 PackageManager 记录得到 `158.0.8127.107` / `812710704`、安装器 `com.android.vending`；`usesLibraryFiles` 未列出独立的 Trichrome APK。只读复制 base、`chrome`、`on_demand`、`config.en`、`config.ja`、`config.zh`，前后 `pm path` 一致。6/6 APK 验签通过，与[精确版本适配证据](phase31-chrome-adapter-107.json)的包指纹和目录签名一致。4 个 DEX 均成功解析：base 的 `classes.dex` 和 `assets/webapk8.dex`、`chrome` 和 `on_demand` 各自的 `classes.dex`；三个语言 split 无 DEX。Java 适配仍是 `AUDITED`，不代表生产执行。

ARM64 ELF 均来自 base。主库 `libchrome.so` 为 AArch64 / `ET_DYN`，207,227,464 字节，GNU Build ID `12bc2fc5eb8176410e9dff1799a0dc9304705c30`，未压缩内容 SHA-256 `538a21c5d15e5c21ee99b760d2482217c37e445799001a63b1914c731b3e301f`。独立使用 NDK `llvm-readelf --notes` 对流式输入交叉验证，Build ID 一致，并报告 AArch64 BTI 属性。`.dynsym` 完整扫描了 1,059 条表项；353 个默认或 protected 可见的全局/weak 函数定义中，350 个名称以 `Java_` 开头，`JNI_OnLoad` 有动态定义。此次扫描的 `WebContents`、`RenderFrameHost`、`NavigationHandle`、`DevToolsAgentHost`、`DevToolsSession`、`BrowserContext`、`Profile`、`ScriptInjectionTracker`、`URLLoaderFactory`、`NetworkService`、`ExtensionsBrowserClient`、`ExtensionSystem` 均未命中这一类动态定义；另外五个库中也未命中。**未命中只限定动态 ABI**，不能证明无静态注册 JNI、剥离的内部实现、混淆符号或内联代码；命中也不证明具体接口可以安全调用。

同批其余库的 GNU Build ID：`libarcore_sdk_c.so` → `4d3a6ac0dd6254fd61ca668897f079df`；`libchromium_android_linker.so` → `5fdfd5dddb595893ffb531b6aba9f9126f0f71d4`；`libcrashpad_handler_trampoline.so` → `1df3bbb78d09c33e6d79566a07eecb4681ea562f`；`libelements.so` → `a42036e73a1d88779ccf5b2cab231744`；`liboptimization_guide_internal.so` → `42ef7a5a281aac819ac5a7babebcee77874727a0`。

复现：按[设备采集步骤](../DEVICE_TEST.md)使用新目录采集，运行 `python -I tools/apk_audit.py --build-tools <SDK构建工具目录> --out <新报告路径> '<采集目录>/*.apk'`。查看 `apks[].native.arm64.libs[]` 的 `build_id`、`sha256`、`dynamic_symbols.scan_complete` 和 `dynamic_symbols.host_export_name_matches`。`sha256` 只在完整 ZIP 读取后报告；GNU Build ID 从有界 `PT_NOTE` 解析，无 section header 也能检查；损坏或冲突的 note 不签发 ID。Build ID、ELF 哈希与 DEX 指纹用途不同，均不能签发浏览器运行能力，也没有把大库的全量散列加入 Chrome 启动路径。

## Chromium 源码映射

首次只比对同一分支的 `158.0.8127.42`（`52bdd21723d5db0c9ab11716d38feac74828cf84`，仍是 [UPSTREAM.json](../../native/third_party/chromium/UPSTREAM.json) 的独立代码来源）。USB 重连后，`.107` 的 `Browser.getVersion` 报告 `03768130ff041b65ae5b9ec12e4f1902756ffb44`；该值已解析到[公开 Chromium 提交](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44)。以下是本次按设备上报 revision 复核的源码，不等同于对 Play 构建选项、布局或导出 ABI 的证明。

- [`TabAndroid::GetProfile()`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/android/tab_android.cc#874) 返回 Chrome 内部的 Profile；[`DevToolsAgentHost`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/content/public/browser/devtools_agent_host.h#94) 的 `GetOrCreateForTab(WebContents*)`、`GetWebContents()`、`GetBrowserContext()` 提供 embedder 内部对象关联，但本次 ELF 没有发现对应的动态导出。
- [`Target.pdl`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/third_party/blink/public/devtools_protocol/domains/Target.pdl) 的 `TargetInfo.browserContextId` 为 optional；[`target_handler.cc`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/content/browser/devtools/protocol/target_handler.cc#1619) 对新建调试 context 返回 `BrowserContext::UniqueId()` 并处理连接退出后销毁。[`BrowserContextImpl`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/content/browser/browser_context_impl.h#210) 在每个实例构造时新建 `UnguessableToken`，再转为 `unique_id_`；它不是 Profile 持久分区标识。CDP 的 Frame、loader 和执行上下文 `uniqueId` 并未签发普通 WebContents 或具体扩展的授权，Java 观察器也未提供与 CDP Target 的共同身份。
- [`fetch_handler.cc`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/content/browser/devtools/protocol/fetch_handler.cc) 处理调试会话暂停、继续或取消请求；不授予扩展身份或 DNR 权限。Chromium 内部 [`RulesetManager`](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/extensions/browser/api/declarative_net_request/ruleset_manager.cc) 依赖浏览器构造的 `WebRequestInfo` 和实际应用 `RequestAction` 的调用方，不能从外部规则匹配器推断连接存在。

## 真机 CDP 请求夹具

`node tests/android-cdp-lab.mjs <设备> --request-fixture` 在同一 `.107` 上通过。实验先核对一次性 Target 的 `browserContextId` 与本轮创建的 OTR context 一致；仅对回环源站随机路径中的精确候选 URL 调用 CDP `Fetch.enable` / `Fetch.failRequest`，从未设置通配范围，也没有接管用户标签或转发其他请求。首次因 `/json/version` 超时未启动；另一次 USB 断连中止了导航；再次重连复跑通过，确认 forward/reverse 无残留。

| 轮次 | 页请求 | 候选到达 | 对照到达 | 端到端时长（单样本） |
|---|---:|---:|---:|---:|
| 未开启 Fetch | 1 | 1 | 1 | 91 ms |
| 启用精确匹配 | 1 | 0 | 1 | 82 ms |
| 关闭 Fetch | 1 | 1 | 1 | 100 ms |

拦截轮明确收到一次 `requestPaused`，并在页面观察到候选网错。**这是 CDP 调试传输的真实 Chrome 请求实验，不调用 CEM DNR，也不提供扩展授权、普通 Profile 身份或生产 DNR 性能。** `AttestedBrowserExecution` 现将嵌套 frame 的证据和单隔离 World 的普通顶层需求分开；能力门未因本实验而放行。

## 设备运行与技术路线决策

官方 USB DevTools `--browser-entry` 通过（CDP 1.3），未枚举或接管用户标签。首次 `--multi-world` 在 `Page.navigate` 时超时，USB 同时断连。重连并授权后，`adb forward --list` 与 `adb reverse --list` 均无残留；再跑 `--multi-world` 完整通过，前后均只使用脚本新建的一次性 OTR context。两套命名隔离 World 都在页面首脚本前执行；MAIN 看不到隔离全局和绑定，重放未被接受；刷新和后续导航产生了新文档并拒绝旧上下文。源站收到 A 两次、B 一次，进程退出正常，复查转发列表为空。未枚举普通标签，也未把上述结果视为普通标签或第三方扩展的执行证明。未替换、重签或清除 Play Chrome，也未对正式 CEM 运行 instrumentation。

| 路线 | 已验证及阻塞 | 维护、安全与性能 |
|---|---|---|
| A：Java/JNI + CDP | 精确构建有可审计 Java 锚点，OTR 双 World 与独立请求夹具均通过。未得到普通 WebContents 的 Target 绑定、稳定 Profile、导航代际与扩展上下文授权；无生产请求入口。 | 不将普通标签枚举、URL 匹配或同 UID 当作扩展授权。夹具测的是 CDP / ADB / 设备浏览器 / 回环源站的总时长，不是生产注入或 DNR 开销。 |
| B：原版 Play Chrome Native | 取到当前 ELF 完整指纹、已验证的 JNI 动态入口和动态符号覆盖；没有识别出面向 App 的受支持浏览器对象或 URLLoaderFactory 请求 ABI。 | 版本重发现可以对照 ELF/DEX，但按地址调用未公开对象无法提供可维护、安全的接口或生命周期保证；不开放宿主能力，保持 Chrome 更新。 |
| C：Chromium embedder / fork | 源码有 WebContents/Navigation、DevTools embedder 及扩展请求决策接入点；本轮没有构建或部署替代浏览器。 | 独立 embedder 要接入 Profile、导航、隔离、UI 与更新；fork 更接近 Chromium 扩展语义，但要持续跟进上游、安全补丁与 Android 发布，不能继承 Play Chrome 的应用身份、账号和同步。没有经用户决定不更换目标；不把替代方案当作 Play Chrome 通过。 |

现阶段保留原版 Google Play Chrome 作为产品目标，独立推进经过验证的 CEM Runtime 能力。普通标签的生产执行、真实网络拦截和原样第三方功能仍未通过；USB 重新连接可以重跑夹具，但不会消除浏览器授权入口的阻塞。
