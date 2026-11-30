# 可行性与实测

## Phase 2：独立验证，不选生产后端

目标 APK 的 native 导出仍不足以安全连接 Extensions Core；独立 ID 切片不触及 Chrome ABI。同进程调试连接即使成功也只说明既有服务接受可信本地实验，不能取代可信文档、隔离 World 和真实 RPC。商店分发及签名与宿主可分别测试；可下载并通过验签的包仍可能因 Manifest 能力不支持而被拒绝。

## Phase 2.5：传输层推进，不放行生产执行

APK 内现有 LocalSocket transport 已校验 peer UID/PID，并把 4 秒读取超时限制在 WebSocket upgrade；upgrade 后允许空闲。传输仍由 Debug 固定夹具显式调用，且没有建立普通 WebContents 到 CDP Target 的可信关联。此前本地构建与测试通过；本轮后续的目标设备操作中，旧 `dev.cem.probe` 已按用户授权卸载，但新 Debug APK 安装被自动审批拦截，且原 ADB 序列号随后不可用，因此未复验设备长连接、正常 DevTools 并存或 Chrome 重启恢复。身份与 ABI 证据见[依赖地图](evidence/phase25-thorium-map.md)、[身份审计](evidence/phase25-identity-audit.md)和[本轮验证](evidence/phase25-backend.md)。

## Phase 1.5：管理面不依赖生产执行通道

菜单、SAF 安装和管理 IPC 不授予任何 Chrome 执行能力。固定 Java World 4 不能用于多个扩展的特权执行；官方 ADB CDP 已在一个 Android 17 ARM64 构建上验证双 World、两边 binding、MAIN 负例及刷新/导航后的旧上下文失效；这只建立实验条件下的基础结论，不证明 APK 内部授权通道。候选路线和复跑结果见 [Phase 1.5 执行取证](evidence/phase15-execution.md)。目前生产 `HostCapabilities` 为空，不启用任何注入时机。

## Phase 1：Runtime 与 Android 分开验收

本地 Runtime 可在独立测试 Host 验证安装、调度、权限及存储，不等待 Android Transport。当前没有 APK 内授权 Transport、可信 Android 文档身份、真实 JS↔Kotlin 权限通道或生产注入时机；生产 `HostCapabilities` 仍为空。本轮 `adb devices` 无设备，未复跑多 World 或清理旧设备端转发，也未采集性能数据。[本轮证据](evidence/phase1-runtime.md)不替代以下实验记录。

## Phase 0.5 决策：保留两条实验路线，均不进入生产运行时

| 路线 | 本轮结果 | 结论 |
|---|---|---|
| Java RFH | Android 17 ARM64、Play Stable `158.0.8127.42` 上取到普通 Profile、Tab、WebContents、主 RFH 和两个子 RFH。顶层、同源 iframe、跨站同 renderer iframe 经首次与刷新测试；同标签跨站顶层导航另测。7 个文档实例各完成两次回调，页侧主世界均看不到隔离全局。 | Java 调用共享**该 frame 当前文档**的固定 World；不同 fixture frame 首次调用均无旧状态，刷新与跨站顶层重建了执行环境。此为加载后执行，不是 `document_start`；不能按扩展选择 World。见 [Android Java 证据](evidence/phase05-android-java-arm64.json)。 |
| ADB CDP | 官方 USB ADB forward 已连接浏览器级端点。在一次性 OTR 中主动创建、Attach 后再导航，顶层首脚本和刷新通过。 | 只接受测试设备使用；`/devtools/browser` 端点并非隔离应用的凭据，APK 未启动或连接此服务。见 [Android CDP 证据](evidence/phase05-android-cdp.md)。 |
| 宿主生命周期 | 真机观察到导航开始、结束、PrimaryPageChanged、主文档 DOM 加载及 RFH 创建/删除。 | 只覆盖已观测代理；第一次见 Tab 不等于创建，未证实提交、文档销毁、Tab/WebContents 销毁覆盖或 BFCache/prerender 身份。 |
| Native / 进程内 CDP | 未找到满足归属、调用与授权要求的可调用入口。 | 暂不增加 JNI 或自建服务，不移植 ChromeXt 的调试连接或消息认证方式。 |

### 首脚本竞态

桌面 Chrome `158.0.8127.37` 的已接管顶层、同源 iframe、跨站 OOPIF 和刷新通过。**同源直开弹窗仍失败**；跨源直开对照通过。两者均 `waitingForDebugger=true`，但同源首次导航复用初始空文档的 `LocalDOMWindow`，保留原 execution contexts，注册脚本在暂停的新窗口先作用于旧 Document；新 Document 首脚本读到 A/B `null`。跨源对照重建上下文，首脚本 A/B 均为 `ready`。固定 Chromium 实现与对照时序见 [弹窗首导航证据](evidence/phase05-desktop-popup-first-navigation-win32.json)。暂停并不承诺每个新 Document 获得脚本；重载是独立场景，不抵消失败。生产下一步是验证真正的提交后、首脚本前文档接入点；Android 直开、重定向与 renderer 恢复未测。

[本地构建、单测及真机产物记录](evidence/phase05-validation.md)。远端 CI 最近一次已知运行 `46230287784` 因找不到 `sdkmanager` 失败。工作区已修复 SDK 定位并保持构建、单测、Lint、APK 审计及语法检查；未推送，修复后的托管运行尚无结果。桌面行为测试适合拆为单独任务，要求默认 Chrome 沙箱可用；不为 CI 关闭沙箱，也不把已知直开失败改报成功。

## Phase 0 历史基线

**决策：先用 A 验证宿主可见性，用 B 作为独立行为基准；当前不选生产注入路线。** B 已有可复现的首脚本缺口；当前没有证据表明可在 Play Stable ARM64 上实现完整扩展兼容。C、D 不进入实现，除非后续取得明确的宿主接口证据。

| 路线 | 本轮实际结果 | 决定 / 下一道门槛 |
|---|---|---|
| **A · Java** | API 102 探针在 Chrome 主进程加载通过；v0.2 同进程对照中，回调加载器 0/4 可解析，`chrome` Split 加载器 4/4 可解析。v0.3 真机确认普通标签的 Tab/WebContents 对象、A 刷新时的对象复用、从 B 切回 A，以及一条主框架导航结束回调。 | 继续验证文档身份与生命周期。`executeJavaScriptInIsolatedWorld(String, JavaScriptCallback)` 签名不支持指定 world ID，不能据其静态存在承诺每扩展一个 world 或 `document_start`。 |
| **B · CDP** | Windows Chrome 158 的临时 Profile：导航前注册后，顶层/同源 iframe/跨站 OOPIF/刷新及已接管弹窗重载首脚本通过。两隔离全局、限定 world binding、同 payload 主世界事件拒绝、单个 loopback Fetch/Network 事件关联通过。**直接打开弹窗失败：报告 `waitingForDebugger=true`，首脚本读到 A/B 都为 `null`。** | 支持实验用途，不可承诺所有新文档 `document_start`。没有 Android 内部 transport、往返 Kotlin、与浏览器 DevTools 并发、目标重启、性能或 Chrome 更新后验证。不得开放模块调试端口或把暂停所有页面当发布方案。 |
| **C · Native** | 真实 Play ARM64 主库 `libchrome.so` 在 base，导出 `JNI_OnLoad` 和 20 个 `Java_J_N_*`，无 `.symtab` 或匹配 `DevToolsAgentHost` / `extensions::` 的去修饰导出。只确认导出面与打包方式；没有 native hook、Mojo 调用或 renderer 注入。 | 暂停。只有存在可验证的文档/renderer 观察接口、其所有权和 Profile/进程沙箱边界明确时才继续；读出 JNI 入口不等于可重用任意内部函数。 |
| **D · 移植** | 源审计和 APK 导出面用于比较；没有构建或装载独立 Chromium 扩展库。 | 不选作主路线。独立 `.so` 不能默认共享 Chromium 浏览器对象、服务注册、renderer bindings、Mojo 消息类型/版本或服务状态。任何验证先从公开稳定边界与最小组件开始，不能用固定偏移/部署重复单例代替接口。 |

## 可复现命令与范围

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug --console=plain
node tests/desktop-cdp.mjs '/path/to/chrome'
```

- 构建 Windows / JDK 21 / AGP 9.2.0 / Gradle 9.5.0 / SDK 36。本机初次 Gradle 默认 daemon 中途退出（`Gradle build daemon disappeared unexpectedly`）；限制并发、增加 JVM 堆并进程内编译后通过，并已用项目默认配置复验。3 个 Kotlin 单测通过；Android Lint 0 错误、6 警告（工具链/目标版本、备份声明和应用图标）。CI 配置未在托管环境运行。
- v0.1 探针 APK（仅本地归档）的 SHA-256 为 `7ad1bbf07f8ee3b87433a4b9f47f964441a5a6f4ba9542011cc7c3e429b0844e`。APK v2 签名校验成功，在 Android SDK 36 Google APIs x86_64 临时 AVD 上安装返回 `Success`。该 AVD 没有 LSPosed，这不证明模块加载，也不证明 Chrome 原有功能不受注入影响。
- `python -I tools/test_apk_audit.py` 的 27 个测试通过。用真机样本与 `dexdump` 交叉验证时修正了 DEX 四组成员列表的差分索引解析，并增加回归测试。Play ARM64 6 份 APK 均验证通过；也重跑了历史 SDK 样本与配套 Trichrome，两份 APK 签名均通过。原始 JSON 报告含本机路径，仅留本地；公开摘要见[源码与安装包证据](RESEARCH.md)。工具只解析 ARM64 ELF；x86_64 样本的 native 结论来自单独运行的 `llvm-readelf`。
- [桌面协议实验结果](evidence/desktop-cdp-chrome158-win32.json)：Chrome `158.0.8127.37`、CDP `1.3`、Node 24。用当前文档的唯一 context ID 验证重载后的事件，避免拿旧上下文事件充数。复测 `acceptedBindingEvents=16`、`rejectedBindingEvents=1`，直接弹窗仍失败。程序退出 0 表示其固定断言通过；需另外读取 `directPopup.passed`，`false` 是技术验收失败，不是可忽略的跳过。
- 两个 MV3 fixture 只复用了原始脚本字节；测试不解析 Manifest，未在 Android 安装扩展。首脚本同步发出测试事件并读取 DOM 回执，之后重复读取同一快照；不是以消息到达日志推断早于首页面脚本。`Page.createIsolatedWorld` 的单独通过仅证明可后置创建，不证明注入时机。
- 单个测试请求只验证暂停、无改写继续和事件关联，不验证 Service Worker、缓存、重定向、跨进程授权、并发冲突、`webRequest` 或 DNR。无 Android 性能数据。

## Phase 0 真机结果与剩余门槛

Play Stable `158.0.8127.42` ARM64 的设备当次 APK 集合已取证，6 份均签名验证通过；静态证据与 Chrome 133 x86_64 历史样本分开。真机 API 102 探针加载通过；[v0.2 冷启动日志](evidence/device-arm64-phase0-split-probe.txt)证明同进程中 `chrome` Split 加载器 4/4 可解析、回调加载器 0/4。v0.2 本地归档 APK 的 SHA-256 为 `6f3bcf5ad91361dafd047e35bfd465419ddeae9bc558acb8edce34e02d229492`；4 个 Kotlin 单测通过，Android Lint 0 错误、6 警告。v0.2 验证到 Chrome 启动和类可解析，未验证宿主对象获取或 Chrome 功能回归。

v0.3 使用实际 APK 中签名明确的 `TabImpl.show(int)`、`WebContentsObserverProxy.titleWasSet(String)` 和 `didFinishNavigationInPrimaryMainFrame(NavigationHandle)`，不依赖混淆名。`getFromWebContents(WebContents)` 在本构建的 `dexdump -d` 中只有类型转换、读字段、返回，不创建观察代理。v0.3 签名校验、安装及[真机观察点注册](evidence/device-arm64-phase0-lifecycle-arming.txt)已验证；5 项 Kotlin 单测通过，Lint 0 错误、6 警告。首次本地页面试验因设备锁屏等待 A 请求超时。

**解锁后的 v0.3 真机复测通过。** [证据](evidence/device-arm64-phase0-lifecycle.json)：HTTP 夹具收到 A 两次、B 一次。A 首次和刷新后的 `Tab/WebContents` 编号均为 `1/2`，B 为 `3/4`；从 B 切回 A 再次观测到 `1/2`。A 的对象对关联到 1 条主框架 `navigation_finished`；这不表示每次导航均捕获，也不代表确认提交、文档身份、`document_start` 或执行 JavaScript。适用范围仅为本构建、普通模式、两个本地页面，无 Chrome 功能回归、跨进程 frame 或 renderer 重建证据。ADB 转发已撤销。
