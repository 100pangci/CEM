# Phase 4.1：原版 Chrome Native 宿主证据

基线：`3b6abeb0af831db955601d3f067d6b60cf52802f`。下述 Play Chrome 证据来自 2026-12-04 的 Android 17 / API 37 / ARM64 设备，不包含设备序号、安装路径、账号或浏览数据。

## 当前安装包与动态 ABI

从 `com.android.chrome` 的 PackageManager 记录得到 `158.0.8127.107` / `812710704`、安装器 `com.android.vending`；`usesLibraryFiles` 未列出独立的 Trichrome APK。只读复制 base、`chrome`、`on_demand`、`config.en`、`config.ja`、`config.zh`，前后 `pm path` 一致。6/6 APK 验签通过，与[精确版本适配证据](phase31-chrome-adapter-107.json)的包指纹和目录签名一致。4 个 DEX 均成功解析：base 的 `classes.dex` 和 `assets/webapk8.dex`、`chrome` 和 `on_demand` 各自的 `classes.dex`；三个语言 split 无 DEX。Java 适配仍是 `AUDITED`，不代表生产执行。

ARM64 ELF 均来自 base。主库 `libchrome.so` 为 AArch64 / `ET_DYN`，207,227,464 字节，GNU Build ID `12bc2fc5eb8176410e9dff1799a0dc9304705c30`，未压缩内容 SHA-256 `538a21c5d15e5c21ee99b760d2482217c37e445799001a63b1914c731b3e301f`。独立使用 NDK `llvm-readelf --notes` 对流式输入交叉验证，Build ID 一致，并报告 AArch64 BTI 属性。`.dynsym` 完整扫描了 1,059 条表项；353 个默认或 protected 可见的全局/weak 函数定义中，350 个名称以 `Java_` 开头，`JNI_OnLoad` 有动态定义。此次扫描的 `WebContents`、`RenderFrameHost`、`NavigationHandle`、`DevToolsAgentHost`、`DevToolsSession`、`BrowserContext`、`Profile`、`ScriptInjectionTracker`、`URLLoaderFactory`、`NetworkService`、`ExtensionsBrowserClient`、`ExtensionSystem` 均未命中这一类动态定义；另外五个库中也未命中。**未命中只限定动态 ABI**，不能证明无静态注册 JNI、剥离的内部实现、混淆符号或内联代码；命中也不证明具体接口可以安全调用。

同批其余库的 GNU Build ID：`libarcore_sdk_c.so` → `4d3a6ac0dd6254fd61ca668897f079df`；`libchromium_android_linker.so` → `5fdfd5dddb595893ffb531b6aba9f9126f0f71d4`；`libcrashpad_handler_trampoline.so` → `1df3bbb78d09c33e6d79566a07eecb4681ea562f`；`libelements.so` → `a42036e73a1d88779ccf5b2cab231744`；`liboptimization_guide_internal.so` → `42ef7a5a281aac819ac5a7babebcee77874727a0`。

复现：按[设备采集步骤](../DEVICE_TEST.md)使用新目录采集，运行 `python -I tools/apk_audit.py --build-tools <SDK构建工具目录> --out <新报告路径> '<采集目录>/*.apk'`。查看 `apks[].native.arm64.libs[]` 的 `build_id`、`sha256`、`dynamic_symbols.scan_complete` 和 `dynamic_symbols.host_export_name_matches`。`sha256` 只在完整 ZIP 读取后报告；GNU Build ID 从有界 `PT_NOTE` 解析，无 section header 也能检查；损坏或冲突的 note 不签发 ID。Build ID、ELF 哈希与 DEX 指纹用途不同，均不能签发浏览器运行能力，也没有把大库的全量散列加入 Chrome 启动路径。

## Chromium 源码映射

可复核的公开源码是同一 `158.0.8127` 分支的 `158.0.8127.42`（`52bdd21723d5db0c9ab11716d38feac74828cf84`，见 [UPSTREAM.json](../../native/third_party/chromium/UPSTREAM.json)）。没有取得可核对的 `.107` 精确源码，不能把 `.42` 的源码当作 `.107` 二进制或 ABI 证明。

- [`DevToolsAgentHost`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/content/public/browser/devtools_agent_host.h) 的 `GetOrCreateForTab(WebContents*)` 和 `GetWebContents()` 可在拥有 Chromium embedder 的情况下关联浏览器对象；不是 Play Chrome 提供给另一个 Android App 的 Native ABI。
- [`Target.pdl`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/third_party/blink/public/devtools_protocol/domains/Target.pdl)、[`Page.pdl`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/third_party/blink/public/devtools_protocol/domains/Page.pdl) 和 [V8 `Runtime` 协议](https://chromium.googlesource.com/v8/v8/+/b601a2347f005e8bfadd32f285df97ffba5cf1bd/include/js_protocol.pdl) 提供 Target、Session、Frame、loader 和执行上下文 `uniqueId`，没有提供稳定 Chrome Profile → WebContents → 已提交/恢复文档 → 安装专属上下文的完整授权证明。Java 观察器也未提供与 CDP Target 的共同身份。
- [`Fetch.pdl`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/third_party/blink/public/devtools_protocol/domains/Fetch.pdl) 与 [`fetch_handler.cc`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/content/browser/devtools/protocol/fetch_handler.cc) 定义调试会话暂停、继续或取消请求；接口不授予扩展身份或 DNR 权限。Chromium 内部 [`RulesetManager`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/extensions/browser/api/declarative_net_request/ruleset_manager.cc) 依赖浏览器构造的 `WebRequestInfo` 和实际应用 `RequestAction` 的调用方，不能从外部规则匹配器推断连接存在。

## 设备运行与技术路线决策

本轮官方 USB DevTools `--browser-entry` 通过（CDP 1.3），未枚举或接管用户标签。`--multi-world` 只尝试一次性 OTR 夹具，在 `Page.navigate` 时超时并同时失去 USB 设备连接；脚本无法通过 ADB 完成清理，桌面 `adb forward --list` 无条目，设备侧的 reverse 与临时 context 清理待重连复核。此前 [Phase 4.0 的 OTR 通过记录](phase40-chrome-acceptance.md)不替代本轮重跑结果，且两者均不构成原版 Chrome 普通标签的执行证明。未替换、重签或清除 Play Chrome，也未对正式 CEM 运行 instrumentation。

| 路线 | 已验证及阻塞 | 维护、安全与性能 |
|---|---|---|
| A：Java/JNI + CDP | 精确构建可审计 Java 锚点；官方调试入口可达，前轮验证 OTR 命名隔离 World。未得到普通 WebContents 的 Target 绑定、稳定 Profile、导航代际与扩展上下文授权；无生产请求入口。 | 只保留当前安全、可独立上线的管理与实验边界。继续用明确授权、临时目标的测试验证协议；不将普通标签枚举、URL 匹配或同 UID 当作扩展授权。未测注入与请求开销。 |
| B：原版 Play Chrome Native | 取到当前 ELF 完整指纹、已验证的 JNI 动态入口和动态符号覆盖；没有识别出面向 App 的受支持浏览器对象或 URLLoaderFactory 请求 ABI。 | 版本重发现可以对照 ELF/DEX，但按地址调用未公开对象无法提供可维护、安全的接口或生命周期保证；不开放宿主能力，保持 Chrome 更新。 |
| C：Chromium embedder / fork | 源码有 WebContents/Navigation、DevTools embedder 及扩展请求决策接入点；本轮没有构建或部署替代浏览器。 | 独立 embedder 要接入 Profile、导航、隔离、UI 与更新；fork 更接近 Chromium 扩展语义，但要持续跟进上游、安全补丁与 Android 发布，不能继承 Play Chrome 的应用身份、账号和同步。没有经用户决定不更换目标；不把替代方案当作 Play Chrome 通过。 |

现阶段保留原版 Google Play Chrome 作为产品目标，独立推进经过验证的 CEM Runtime 能力。普通标签的生产执行、真实网络拦截和原样第三方功能仍未通过；USB 重新连接可以重跑夹具，但不会消除浏览器授权入口的阻塞。
