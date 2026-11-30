# Phase 2.5：Thorium Android 扩展补丁依赖地图

核查日期：2026-11-30。用途是对照 CEM 目标 Play Chrome Stable `158.0.8127.42` 与 Thorium M158 的 Android 扩展实现边界；这份核查不代表 CEM 移植了 Thorium 代码，也不代表官方 Chrome APK 含有可调用的扩展核心。

## 来源与版本

- Thorium 源码仓库：<https://github.com/Alex313031/thorium>
- 固定提交：[`b2882865b505b7f573b531ee4c93992cfe43f4bb`](https://github.com/Alex313031/thorium/commit/b2882865b505b7f573b531ee4c93992cfe43f4bb)，提交说明为 M158 Stable `158.0.8127.41`。
- 主补丁：[`other/android-extensions-support.patch`](https://raw.githubusercontent.com/Alex313031/thorium/b2882865b505b7f573b531ee4c93992cfe43f4bb/other/android-extensions-support.patch)。共 324 个文件，353,334 字节，SHA-256 `45f3c9581173cc89680e6d7040aaf8445635febbc22c1127cced4dab570b11e7`。
- 当前维护分支 `main` 的 HEAD 与上述固定提交相同；最新 [Release `M158.0.8127.41`](https://github.com/Alex313031/Thorium/releases/tag/M158.0.8127.41) 对应该源码，同名补丁与固定提交逐字节相同。核查时没有比固定补丁更新的差异。
- Thorium 仓库保存构建脚本和补丁，不是完整 Chromium 源码树。以下“Chromium 对应文件”依据补丁路径及 hunk 上下文；补丁未被应用到 CEM，也没有对完整 Chromium Checkout 运行 GN 依赖查询。
- CEM 本轮没有复制或编译 Thorium 代码。因而本轮无新增上游代码许可或修改记录；以后若复制 Chromium 源码，须逐文件记录对应 Chromium revision、BSD 3-Clause 许可及本地修改，并核验第三方依赖许可。

## 结论

Thorium 的主要做法是让 Chromium 已有的 Desktop Android 扩展实现参与 Android 构建，同时另加 Android 适配和桌面行为隔离。核心开关从 `is_desktop_android` 派生出 Thorium 构建标志，并令 `enable_extensions_core = enable_extensions || enable_desktop_android_extensions_thorium`。普通 Android Chrome 的 Chromium 默认构建条件不启用该核心；改运行时 Feature 不能恢复未编译进官方 APK 的 C++、JNI、Renderer、Mojo 或资源加载器。

Thorium 的 `EnableExtensionsAndroid` Feature 是**编译进 Thorium 后**对已存在扩展系统的运行时总闸。它在扩展管理与安装策略处停用功能，并由配套 Android opt-in UI 控制。它不是 stock Chrome 的注入式开关。

| 补丁类别与代表文件 | Chromium 对应层及修改目的 | 未修改 Chrome APK 中的状态 | 能否直接移植到 CEM | Host Adapter / CDP 对照 | CEM 策略 |
|---|---|---|---|---|---|
| GN / buildflags：`build/config/chrome_build.gni`、`extensions/buildflags/buildflags.gni`、`extensions/buildflags/BUILD.gn`、`chrome/android/BUILD.gn`、`chrome/browser/BUILD.gn`、`extensions/browser/BUILD.gn` | 构建条件、生成 buildflags、Android APK 目标和依赖图；开启 `ENABLE_EXTENSIONS_CORE` | 这是编译期差异，不能由 Xposed、Feature 或普通运行时 Flag 改写；本机 CEM 无法改变已安装 APK 的对象文件集合 | 不能移植到 APK 之外；应用这些改动需要重建 Chromium/Chrome | CDP 不能补充缺失的 Browser/Renderer 代码 | 仅将它作为 Chromium 组件依赖地图；不修改 Chrome APK、不把 Feature 当作可运行时启用的 CEM 能力 |
| Browser / ExtensionSystem：`extensions/browser/extension_host.cc`、`extension_frame_host.cc`、`api_browser_context_keyed_service_factories.cc`、`extensions/common/extension_features.{cc,h}`、`extensions/common/features/feature.cc`、`extensions/common/manifest_handlers/default_locale_handler.cc`、`chrome/browser/chrome_content_browser_client.cc`、`chrome/browser/profiles/chrome_browser_main_extra_parts_profiles.cc`、`chrome/browser/prefs/browser_prefs.cc`、`chrome/browser/extensions/extension_management.cc`、`extension_util.cc`、`extension_tab_util.cc`、`browser_extension_window_controller.{cc,h}` | BrowserContext/Profile 初始化、ExtensionSystem 服务与工厂注册、Feature/安装策略、扩展页面宿主、窗口与标签语义；Android 空对象保护和 TabList 生命周期适配。ExtensionRegistry 仍是 Chromium 既有组件，本补丁不是独立 Registry 实现 | 上游默认 Android 构建不保证这些扩展服务可用。目标 APK 的静态扫描未发现可供 CEM 调用的 ExtensionSystem 稳定入口；这不构成对所有隐藏或内联实现的否定证明 | 单独复制若干源码不能建立 Chrome 的 BrowserContext、Service Factory、Prefs、Mojo 注册或进程内单例关系 | CDP Target / Page 只可提供有限的调试控制，不等于 ExtensionRegistry、BrowserContext 扩展服务或 tabs API | CEM 只在自身安装库和 `ExtensionRuntime` 中实现受限行为；宿主身份未建立前不分发脚本 |
| API / Schema：`extensions/common/api/schema.gni`、`chrome/common/extensions/api/api_sources.gni`、`tools/json_schema_compiler/cpp_bundle_generator.py`、`chrome/browser/extensions/api/tabs/`、各 API 的 BUILD 文件 | 让已有 API schema、生成绑定及 Browser API 实现进入 Android 构建；有 Android 专属 API 源和编译条件 | schema 文件存在于 Chromium 源码不表示目标 APK 已生成相应 bindings 或服务 | 生成器或 JSON schema 可按版本复用；C++ Browser/Renderer bindings 不能作为孤立 CEM `.so` 安全加载 | CDP 有部分 Target/Page 观察能力；不提供 Chromium 扩展 API 的参数、授权、Feature Availability、事件和 Promise 语义 | 按 API 建能力注册表，复用固定 Chromium schema 作声明/校验依据；只有 Host Adapter 完整实现并通过正负例后才开放 API |
| Renderer / Blink / V8：`extensions/renderer/bindings/api_binding_util.cc`、`chrome/renderer/chrome_content_renderer_client.cc`、`chrome/renderer/sandbox_status_extension_android.cc`、`third_party/blink/renderer/modules/modules_initializer.cc`、`content/child/runtime_features.cc` | 扩展 Renderer 初始化、bindings、Frame/Worker 生命周期，以及将桌面 Android 条件改为 Thorium buildflag；有少量 Android 生命周期/弱引用修补 | 扩展 Renderer 接线属于编译期 Browser/Renderer 集成；CEM APK 没有可验证的同进程初始化入口 | 不能只移植 `Dispatcher`、V8 或 Blink 辅助文件；其依赖 Renderer client、V8/Blink、Mojo 与全局生命周期 | CDP 可以对已授权 Target 建隔离 World、注册 binding 和执行脚本；它不等价 Chromium 扩展 Renderer，也不能直接证明文档 start 覆盖 | 复用 CEM 的独立隔离 World/RPC 实验并先完成 Target/Frame/Document 信任关联；优先可靠 end/idle；不伪装未覆盖的 start |
| Mojo：补丁没有 `.mojom` 接口定义改动 | 扩展 Browser/Renderer 间复用 Chromium 已有 Mojo 协议；Build 目标负责把接口及实现编入对应进程 | 协议源存在不表示目标进程已注册或可跨 CEM/Chrome ABI 调用 | 没有可直接搬入 CEM 的 Mojo 接口变化；也不能只拷贝生成头文件 | CDP 是 DevTools 协议，不是这些扩展 Mojo 服务的等价替代 | 不构造第二套 Chromium Browser/Renderer 全局状态，不调用未验证 Mojo ABI；通过受限 CEM RPC 连接单一安装所有者 |
| Extension Origin / ResourceLoader：补丁没有新增 scheme、ExtensionURLLoaderFactory、CSP 或 WebAccessibleResources 实现 | Thorium 借助被编译进来的 Chromium 扩展 URL、Frame、资源和 CSP 实现获得原生 `chrome-extension://` 语义 | 官方 APK 没有经过验证的 CEM 可用扩展 Origin/loader 注册边界 | 不能将 URL scheme 注册或 WebContents iframe 当作原生扩展 Origin | CDP 不创建 origin、CSP、WebAccessibleResources 或扩展进程语义 | 暂不宣称真实 Extension Origin；若设计 CEM 资源后端，必须单独标注语义差异和访问控制 |
| Service Worker：`content/browser/service_worker/service_worker_context_core.{cc,h}`、`service_worker_version.cc`、`service_worker_usb_delegate_observer.cc` | 这些 hunk 主要把 WebUSB observer 条件扩至 Thorium Android 并加入编译目标；没有实现 MV3 Extension Worker 启动、事件唤醒或调度 | 普通 Service Worker 字符串/代码不等于 Extension Service Worker 注册和权限机制 | 不能由这些修改直接得到 MV3 扩展 Worker | CDP Target 发现和页面注入不能替代扩展 Worker 的持久注册、事件路由、按事件唤醒和空闲终止 | 明确标记 MV3 Worker 未实现；不以常驻隐藏网页模拟标准 Worker |
| Android UI / JNI：`chrome/browser/ui/android/extensions/extension_actions_bridge.{cc,h}`、`extensions_toolbar_android.cc`、`ui/extensions/ExtensionActionsBridge.java`、`toolbar/extensions/ExtensionsMenu*`、`chrome/browser/ui/webui/extensions/` | Chromium 原生工具栏菜单、扩展 Action、清除扩展数据、WebUI 与 JNI Bridge | 这些扩展 UI/桥接依赖 Thorium 浏览器编译目标；stock Chrome 没有给 CEM 调用的稳定菜单 API | Java/C++ JNI 对接必须随匹配的 Chrome Chromium 构建编译，不能单独放入模块 | CDP 不提供原生扩展工具栏、Popup、Options 或 chrome://extensions UI | 继续使用 CEM 的独立管理 UI 与已验证 Chrome 菜单入口；不声称原生扩展 Popup/Options 已兼容 |
| Network / DNR：`extensions/browser/api/web_request/permission_helper.cc`；补丁没有 DNR ruleset matcher、索引或新的请求接入点 | 只调整既有 webRequest 权限代码的 buildflag 条件；未新增规则引擎、请求归属、动作提交或 DNR 优先级实现 | 网络 API 源码存在不等于目标 APK 的 WebRequest/DNR Browser 服务可调用 | 不能移植一个 helper 就得到浏览器请求拦截 | CDP Fetch 可在被调试且明确关联的 Target 上暂停请求，但不覆盖所有请求来源，也不等价 DNR 扩展间优先级、权限和缓存/Worker 语义 | AdGuard 仍须等待真实浏览器请求归属、权限和覆盖率验证；CDP Fetch 只可作为明确标注的实验能力 |
| 桌面 Android 兼容调整：`base/android/device_info.*`、`chrome_browser_field_trials.cc`、Android FeatureList、桌面 NTP/WebUI、渲染进程策略、Vulkan/ANGLE 等 | 在为 Android 编入扩展代码时关闭或重定向不适合手机的桌面 Android 行为，范围跨浏览器 UI、性能和平台特性 | 不属于扩展运行时能力；目标 APK 的实际构建参数仍需设备证据判定 | 不应为了扩展功能机械复制；可能影响 Chrome 行为、性能、站点隔离或 GPU 路径 | 无直接 CDP 等价关系 | 仅记为 Thorium 的构建适配背景；CEM 不更改 Chrome 平台行为 |

以上分类覆盖补丁中的构建、Browser、Renderer、API、Mojo、Origin、Worker、UI/JNI、Network 与平台兼容边界。补丁没有改动 DNR 核心、MV3 Worker 生命周期、扩展 Origin/资源加载器或 Mojo schema；这几项不能因为同属 Thorium 扩展支持补丁，就推定为新增实现。

## 对 CEM 的实现决策

1. Thorium 作为源码依赖地图和行为对照，不作为原版 Chrome 的可运行时替代方案；不复制整套 324 文件补丁。
2. 本轮已完成的同进程长连接修正只改变 CEM 自身传输：upgrade 使用有限 4 秒读取超时，建立后允许空闲。连接复用现有 `CdpClient` 的有界队列和 Session 路由；断开不自动重放。它不增加 Chrome Target 授权，也不打开生产能力。
3. 下一道 P0 宿主门槛仍是可信关联 `WebContents → DevToolsAgentHost/Target → Session → Frame → Document → ExecutionContext`。现有 Java Host 只观测 WebContents/RFH，未取得可验证的 CDP Target 关联；URL、标题、指针或数字 ID 不能替代此绑定。
4. 即使 P0 的受限 Content Script、`runtime.id` 和 `storage.local` 闭环完成，也只能标为 CEM 模拟的 WebExtensions 子集。真实 Extension Origin、MV3 扩展 Worker、浏览器进程 DNR 和原生 Popup/UI 需要 Chromium 编译期集成，CDP 本身不能等价提供。

## 可复核方法与边界

补丁在独立临时目录中只作为文本分析；本报告没有执行补丁内脚本、构建 Thorium 或对 CEM 应用补丁。路径分类根据 patch 中文件名及 hunk 内容；补丁仓库不包含完整 Chromium 源树，因此没有逐个对照同提交 Chromium 文件的全部上下文，也没有运行 `gn desc`。目标 Chrome 的构建默认开关来自固定 Chromium 源码；已审计 APK 的有限 DEX/ELF 扫描是补充证据，不应扩大成“证明整个二进制绝无相关代码”。
