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

## 原生扩展管理入口复核

- 已验签的 `.107` `chrome` split 中，SDK `dexdump -d -n` 找到四处 `chrome://extensions/` 字面引用。`ChromeTabbedActivity` 和 `CustomTabActivity` 的分支导航到该 URL、记 `MobileMenuManageExtensions`；另外两处做 URL 检查或路由。说明 **Java 菜单路由代码确实存在**，不是安装、授权、注册表或 WebUI 控制器可用的证明。`libchrome.so` 能读到 `chrome-extension://`、`ExtensionServiceWorker`、`ExtensionInstallForcelist` 等标记，仅为字符串命中，不能给 Play 构建推断 GN 配置或可达性。
- 同一手机运行 `node tests/android-cdp-lab.mjs <设备> --extension-webui`。在获准 USB 调试且解锁时，先核对 Play Chrome 报告的 Target 归属，再只在新建的一次性无痕 context 导航。`chrome://chrome-urls/` 确实提交，`chrome://extensions/` 返回 `net::ERR_INVALID_URL`。没有枚举普通标签，未安装扩展或调整 Chrome flags；只建立了本轮 forward，结束无端口残留。**普通 Profile 未测试**；这组结果不能单独排除仅在普通 Profile 注册的控制器。随后复跑 `--browser-entry` 成功。双 World 和请求夹具第一次复测因手机自动锁屏未创建 Target；再次解锁后，入口探测复现同样导航结果，双 World 在 USB 断开时未跑完，请求夹具未启动。本机 forward 列表无残留；恢复本地 ADB 发现后设备为 `unauthorized`，设备端 reverse 尚无法确认。此前独立通过的双 World 与请求夹具不计为本轮复测。
- [Chrome URL 目录后台](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/ui/webui/chrome_urls/chrome_urls_handler.cc)读取 [WebUIConfigMap](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/content/public/browser/webui_config_map.cc) 中的注册项，以当前 context 判断启用状态；[前端](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/components/webui/chrome_urls/resources/app.html.ts)以普通文本保留禁用项。脚本据此增加精确目录项检查，不把 `extensions-internals` 当成扩展管理页；目录未加载或结构未知时输出 `unobserved`。第一次设备复跑返回 `unobserved`，没有取得目录注册结果。随后将目录载入的判据从设置项换为目录自身项，兼容 URL 末尾的斜杠；该判据经本地主机假 DOM 检查，尚无最终版设备输出。不把目录存在、可点或缺失单独当作扩展运行证明。
- Android 的普通 `VIEW/BROWSABLE` 解析能解析 Chrome Web Store HTTPS，不能解析 `chrome://extensions/`；`chrome://chrome-urls/` 同样不能从外部解析，故此结果仅排除把普通隐式 Intent 当作接入点，不是对浏览器内部 WebUI 的判定。
- [Chrome Web Store 帮助](https://support.google.com/chrome_webstore/answer/1698338?hl=en)说明移动设备即使请求桌面版网站也不能安装扩展；[Chrome 帮助](https://support.google.com/chrome/answer/2664769?hl=en)的手机“添加到桌面”指向同账号电脑上的 Chrome，不是在手机上安装。[Native Messaging](https://developer.chrome.com/docs/extensions/develop/concepts/native-messaging)公开的注册是注册桌面本机宿主，调用方仍须是已装且获权的扩展；[企业扩展设置帮助](https://support.google.com/chrome/a/answer/7532015?hl=en)的该步骤适用 Windows，并不是这台手机的安装接口。

### USB 授权恢复后的默认标签模型复测

重新确认设备为 `device`、已解锁且还是 Play 安装的 `.107`。只通过 `Target.createTarget` 从 `about:blank` 新建一个标签，不传 `browserContextId`，未创建 OTR context、未接管已有标签。[Android Handler](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/devtools/protocol/target_handler_android.cc#89)在这条路径使用第一个 TabModel 的 Profile；常规 [TabModelSelector 初始化](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/android/java/src/org/chromium/chrome/browser/tabmodel/TabModelSelectorImpl.java#168)先用 original Profile 创建普通模型，再构造无痕模型。此观察不签发可用于生产授权的 Profile 身份，也不假设任意 Android 窗口/多 Profile 都有相同模型顺序。

同一新建 Target 上，浏览器确认 `chrome://chrome-urls/` 的新 loader 已提交；随后 `chrome://extensions/` 返回 **`net::ERR_INVALID_URL`**。目标关闭命令成功，仅移除本轮 forward，复查主机 forward 与设备 reverse 均为 0。实验没有读取已存在的普通标签、扩展列表或页面内容，也未改设置、请求外网或尝试安装。无可用管理页，因此**未发生扩展安装或 API 调用**。这条实测独立于前面的 OTR 结果，原始脱敏 JSON 留于本地忽略目录。

### WebUI 资源包对照

按 [GRIT DataPack v5 格式](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/tools/grit/grit/format/data_pack.py)和 [ResourceBundle 压缩标记](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/ui/base/resource/resource_bundle.h)，用 `node tools/chrome-webui-pak.mjs <已提取的资源包>` 解码签名 APK 中的 raw/GZIP/Brotli 资源，再扫描三个固定的前端标记。工具对长度、偏移、alias 指向与解压体积有界校验；解码失败不输出阴性报告。桌面只读对照来自本机原版 Windows Chrome，不启动浏览器、不读取任何 Profile。

| 产物 | PAK 扫描 | URL 目录对照 `chrome-urls-app` | 扩展页 `extensions-manager` / `developerPrivate.getExtensionsInfo` |
|---|---|---|---|
| Play Chrome `.107` ARM64，6 个已验签 APK | 27/27；1,121 项压缩资源成功解码 | 主资源包 ID `41610`、`41612` | 两个标记均未见 |
| Windows Chrome `158.0.8127.108` 的 `resources.pak` | 5,962 项资源；4,426 项压缩资源成功解码 | ID `41610`、`41612` | 前者 `19730`、`19731`；后者 `19731` |

这是手机实际分发资源与支持扩展的桌面分发资源之间的静态差异，和 Java 菜单路由可以共存。它支持“当前 APK 未发现桌面式原生管理页”的判断，**不证明其他未枚举模块永远没有扩展核心，也不是手机普通 Profile 实际安装或执行证据**。本地四项解析回归通过。

### 编译期入口与公开支持范围

- `.107` 对应源码的 [Chrome GN 配置](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/build/config/chrome_build.gni#35)默认 `is_desktop_android = false`；[扩展开关](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/extensions/buildflags/buildflags.gni#48)在 Android 默认禁用 `enable_extensions`，只有 Desktop Android 配置默认补上 `enable_desktop_android_extensions`，进而启用 `enable_extensions_core`。这是 GN 编译条件，不是网页“桌面版网站”或外接显示器窗口布局设置。Google [明确宣传 Googlebook 的 Chrome 支持扩展](https://blog.google/products-and-platforms/devices/googlebook/pre-order-googlebook/)，而 [Android Chrome 的桌面布局说明](https://support.google.com/chrome/answer/13514529?hl=en)没有将该能力承诺给手机。
- [注册 WebUI 配置](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/ui/webui/chrome_web_ui_configs.cc#438)只在 `ENABLE_EXTENSIONS_CORE` 为真时向全局表加入 `ExtensionsUIConfig`。[配置类](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/ui/webui/extensions/extensions_ui.h#24)不覆盖 `IsWebUIEnabled`；[默认实现](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/content/public/browser/webui_config.cc#16)返回 `true`。这排除了“该配置类按 OTR 关闭”的解释，但不等于实测普通标签，也不能从上游默认推定 Google 的全部实际构建参数。
- [企业 ForceInstall 策略模板](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/components/policy/resources/templates/policy_definitions/Extensions/ExtensionInstallForcelist.yaml)确实列出 `android:146-`，并限定仅适用于支持扩展的平台；[真正注册强制安装和 ExtensionSettings handler 的工厂](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/policy/configuration_policy_handler_list_factory.cc#3530)仍要求 `ENABLE_EXTENSIONS_CORE`。策略模板、ELF 字符串或 Android 版本都不能补上未编译的 handler；未对设备设置任何策略。
- [Android DevTools session](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/devtools/chrome_devtools_session_android.cc)没有注册 `ExtensionsHandler`；[`extensions_handler.cc` 的 GN 源项](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/devtools/BUILD.gn#443)在 `!is_android` 下。桌面 [CDP 装载实现](https://chromium.googlesource.com/chromium/src/+/03768130ff041b65ae5b9ec12e4f1902756ffb44/chrome/browser/devtools/protocol/extensions_handler.cc#225)调用既有 Chromium `UnpackedInstaller`，不是给任意 Chrome 安装扩展核心的入口。Play Chrome 的 `Browser`、`Page`、`Fetch` 调试域通过不能推导出这个装载器可用；本轮没有向手机发送装载命令。

综合源码、安装包、设备与官方产品说明，本次没有找到让该普通手机版 Play Chrome 安全加载扩展的已验证入口。不会把 Java 路由、策略模板或 CDP 夹具当作接入成功；除非同一手机的官方构建确实提供原生入口或用户选择另一宿主，否则不开放生产执行。

### 桌面原生扩展运行对照（2026-12-05）

在 Windows 原版 Chrome `158.0.8127.108` 上，用 Node 运行 [桌面对照脚本](../../tests/desktop-native-extension.mjs)（`node tests/desktop-native-extension.mjs "<桌面 Chrome 可执行文件>"`）。脚本只启动一次性 Profile，通过进程私有 CDP pipe 调用 Chrome 自身的 `Extensions.loadUnpacked`。页面来自回环服务器，JS 由 MV3 manifest 调度；没有手工注入、CEM API 模拟、调试 TCP 监听或 Android 连接。

未安装对照页无扩展结果。加载[最小 Storage 夹具](../../tests/fixtures/native-storage/manifest.json)后，两个新文档分别用原生 `chrome.storage.local` 的 Promise 写入、回调读回 `1`、`2`；网页标记的 `chrome.runtime.id` 与装载返回值一致。该次实际运行返回 `result: "pass"`、`nativeExtensionInstalled: true`、`nativeStorageAndCallbackWorked: true`、`usedCemRuntime: false`、`testedAndroid: false`。

较早的 CEM 兼容性夹具虽取得装载 ID，但第二轮未产出结果，未定位失败点。最小对照的通过不覆盖原夹具的 `getManifest`、`storage.onChanged` 或消息断言，也不覆盖手机 Play Chrome 或任何原样商店扩展。

### 手机浏览器 socket 的装载命令复测（2026-12-05）

在 Android 17 / API 37、Play Chrome `158.0.8127.107` 运行 `node tests/android-cdp-lab.mjs "$SERIAL" --extension-entry`。`/json/version` 与 `Browser.getVersion` 一致，浏览器 socket 可达，不存在的命令对照返回 `-32601`。不提供必填安装路径的 `Extensions.loadUnpacked` 同样返回 **`-32601` / `method-not-found`**，未到达路径参数校验。

同日用同版探针配对复跑：桌面 `.108` 的无路径请求返回 **`-32602` / `parameter-validation-reached`**，随后使用真实夹具路径成功装载并读回 `[1, 2]`；手机 `.107` 仍返回 **`-32601`**。这确认该手机的浏览器级 USB CDP 会话没有暴露桌面对照跑通的装载入口。没有枚举或附加页面、读取扩展列表、发送安装路径或修改手机 Chrome 设置。`nativeExtensionInstallationVerified: false`；该结果不证明所有 Android Chrome 构建或其他受支持入口都不存在。Node 语法检查及 12 项协议、资源与 API 回归通过。

12 月 2 日的 [Google Android Chrome 发布公告](https://chromereleases.googleblog.com/2026/12/chrome-for-android-update_02017500733.html)列出分批发布的 `159.0.8154.58`，未宣告手机扩展支持。设备只读包查询仍为 `812710704`（`.107`）；未更新或测试 `.58`。Google 的[商店兼容性说明](https://support.google.com/chrome_webstore/answer/1698338?hl=en)不承诺手机版安装，手机端的[添加到桌面](https://support.google.com/chrome_webstore/answer/2664769?hl=en)指向电脑 Chrome。

## 设备运行与技术路线决策

官方 USB DevTools `--browser-entry` 通过（CDP 1.3），未枚举或接管用户标签。首次 `--multi-world` 在 `Page.navigate` 时超时，USB 同时断连。重连并授权后，`adb forward --list` 与 `adb reverse --list` 均无残留；再跑 `--multi-world` 完整通过，前后均只使用脚本新建的一次性 OTR context。两套命名隔离 World 都在页面首脚本前执行；MAIN 看不到隔离全局和绑定，重放未被接受；刷新和后续导航产生了新文档并拒绝旧上下文。源站收到 A 两次、B 一次，进程退出正常，复查转发列表为空。未枚举普通标签，也未把上述结果视为普通标签或第三方扩展的执行证明。未替换、重签或清除 Play Chrome，也未对正式 CEM 运行 instrumentation。

| 路线 | 已验证及阻塞 | 维护、安全与性能 |
|---|---|---|
| A：Java/JNI + CDP | 精确构建有可审计 Java 锚点，OTR 双 World 与独立请求夹具均通过。未得到普通 WebContents 的 Target 绑定、稳定 Profile、导航代际与扩展上下文授权；无生产请求入口。 | 不将普通标签枚举、URL 匹配或同 UID 当作扩展授权。夹具测的是 CDP / ADB / 设备浏览器 / 回环源站的总时长，不是生产注入或 DNR 开销。 |
| B：原版 Play Chrome Native | 取到当前 ELF 完整指纹、已验证的 JNI 动态入口和动态符号覆盖；没有识别出面向 App 的受支持浏览器对象或 URLLoaderFactory 请求 ABI。 | 版本重发现可以对照 ELF/DEX，但按地址调用未公开对象无法提供可维护、安全的接口或生命周期保证；不开放宿主能力，保持 Chrome 更新。 |
| C：Chromium embedder / fork | 源码有 WebContents/Navigation、DevTools embedder 及扩展请求决策接入点；本轮没有构建或部署替代浏览器。 | 独立 embedder 要接入 Profile、导航、隔离、UI 与更新；fork 更接近 Chromium 扩展语义，但要持续跟进上游、安全补丁与 Android 发布，不能继承 Play Chrome 的应用身份、账号和同步。没有经用户决定不更换目标；不把替代方案当作 Play Chrome 通过。 |

现阶段保留原版 Google Play Chrome 作为产品目标，独立推进经过验证的 CEM Runtime 能力。普通标签的生产执行、真实网络拦截和原样第三方功能仍未通过；USB 重新连接可以重跑夹具，但不会消除浏览器授权入口的阻塞。
