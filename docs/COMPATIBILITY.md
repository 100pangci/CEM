# 兼容性矩阵

术语：**通过**须附对应运行环境；**未验证**表示没有对应环境证据；**未实现**表示没有对外实现；**非目标**不做兼容承诺。源码声明不进入“通过”栏。

## Phase 4.1 · Native 与 Runtime 集成（2026-12-04）

| 能力 | 当前边界 |
|---|---|
| Play Chrome ARM64 Native 适配 | `.107` 的 base + 5 splits 已验签，核对 ELF/DEX 与设备上报的 Chromium revision。USB OTR 双 World 真机复跑通过；Native 扩展管理入口在 OTR 与默认模型新建测试标签均返回 `ERR_INVALID_URL`；APK 资源对照未见扩展页标记；真机浏览器级 CDP 对 `Extensions.loadUnpacked` 返回 `-32601`，未找到受支持的手机安装入口。尚无稳定 Profile/普通标签的执行身份或经验证的 Native 请求 ABI。详情见 [Native 宿主证据](evidence/phase41-native-host.md)。 |
| 隔离 Worker API | Android 17 / ARM64 `.smoke` 通过。Debug opt-in `isolatedProcess` 从安装快照启动，经统一 Runtime 调用 `storage.local`、`storage.session`、`runtime.getPlatformInfo`。`browser` 是有限别名，不含完整消息/Port、Worker Web API 或 Chrome 普通标签接线。 |
| DNR 规则管理 | 9 个静态、动态和 Session 规则管理 handler，要求可信扩展上下文和当前安装授权。原版 Chrome 的 OTR 回环 CDP Fetch 实验通过，但没有接入 CEM DNR 或普通标签请求。 |
| Popup / Options | Android 17 / ARM64 `.smoke` 通过静态 Popup 与隔离脚本夹具。生产 CEM 自有 WebView 使用逐扩展 synthetic HTTPS Origin，确认后仅可静态预览；关闭 JavaScript、网络和特权 RPC。 |
| 安装库备份 / 恢复 | CEM 诊断页通过系统文件选择器导出和恢复。只向空库恢复；保留安装身份与快照，清除启用、权限和不能重新验签的签名来源。不是 Chrome 数据、完整 Runtime 状态或无需重新授权的签名迁移。 |
| 桌面 Chrome 原生 MV3 对照 | Windows 原版 Chrome `158.0.8127.108` 在临时 Profile 通过原生 unpacked 安装、内容脚本和 `chrome.storage.local` 读写。仅最小本地夹具，不计入 [Android 验收](evidence/phase41-native-host.md#桌面原生扩展运行对照2026-12-05)。 |
| 普通 Chrome MV3、第三方功能 | 普通标签执行和网络能力均未在生产构建放行，独立于菜单能力。Dark Reader、Stylus、Tampermonkey、AdGuard、uBlock Origin Lite 与沉浸式翻译均未通过原版 Play Chrome 功能验收。 |
| 模块内执行宿主（debug-only 实验） | 2026-12-05 Android 17 / ARM64、Play Chrome `158.0.8127.107` 真机：`cemChromeExecLab=true` 的 debug 模块在 Chrome 自身隔离世界执行已安装夹具内容脚本，`chrome.storage.local` 读写与 `storage.onChanged` 通过，`visits` 跨三次导航 1→2→3。仅限非隐身主框架 `http(s)`；不改 Chrome APK、Cookie、网络或主世界。生产构建编译为关闭，host 仍报 `execution=GATED`。不构成生产能力或第三方扩展验收。详见 [Phase 4.1 Runtime 证据](evidence/phase41-runtime.md)。 |

隔离烟测、构建和覆盖范围见 [Phase 4.1 Runtime 证据](evidence/phase41-runtime.md)。

## Phase 4.0 起步 · 历史状态（2026-12-03）

| 能力 | 当前状态 | 验收边界 |
|---|---|---|
| `userScripts` 管理 API | 7 个持久化 Dispatcher handler 已注册；要求可信上下文、实时安装授权及 `userScripts` grant | 覆盖 `register`、`update`、`unregister`、`getScripts`、`configureWorld`、`getWorldConfigurations`、`resetWorldConfiguration`。`execute` 未注册；没有脚本阶段调度、USER_SCRIPT 执行世界或普通 Chrome 文档授权。 |
| `userScripts` 状态数据 | JVM 回归通过；生产使用 CEM 私有 no-backup 目录 | 更新保留注册记录；卸载 purge；原子移动不可用时写入失败关闭。未验证 Chrome 重启后的扩展调用或实际脚本运行。 |
| 隔离真机 smoke | Android 17 / API 37 / ARM64 专用 `dev.cem.probe.smoke` Instrumentation 通过 | CEM 自有 CRX、隔离 Worker、Popup/Options 页面夹具通过；不是第三方扩展或原版 Chrome 执行证据。 |
| QuickJS Android Worker | `cemQuickJsWorker=true` 实验 opt-in；ARM64 isolatedProcess smoke 通过 | 已提交安装快照经 `ExtensionRuntime` 调度静态模块事件；服务 UID 与 CEM 不同且无 INTERNET 权限，源码经只读 SharedMemory 交付。无 `chrome.*` RPC、完整 Worker API 或 Chrome 事件绑定。 |
| 普通 Chrome 与网络后端 | 未通过验收，生产 gate 关闭 | 普通标签身份链和 Chrome DNR Network Service 请求拦截仍缺失；真实网络验收须观察受控服务器请求是否到达。 |

详见 [Phase 4.0 Runtime API 与真机 smoke 记录](evidence/phase40-runtime-api.md)及 [Play Chrome 宿主验收关卡](evidence/phase40-chrome-acceptance.md)。


## Phase 3.2 · Runtime 集成状态（2026-12-03）

| 能力 | 当前状态 | 证据与边界 |
|---|---|---|
| 正式 Runtime API | JVM 回归通过；Chrome Host 未接通 | `ExtensionRuntime` 使用单一 `RuntimeApiModule` 路由集合，覆盖 Storage、Runtime、I18n、Action、Alarms、ContextMenus，以及七个 `userScripts` 管理 handler；按安装授权、generation 和 Context 分发。`userScripts.execute` 未注册，普通 Chrome 执行未验证。 |
| Storage / I18n / Action / Alarms / ContextMenus 生命周期 | JVM 回归通过 | 安装代际替换、禁用、撤权和卸载路径进行缓存/服务清理；`storage.session` 按可信 Context 与 access level 限制。Alarms 仅有进程内调度，跨进程持久化未实现。 |
| Message / Port / 事件投递 | Runtime 内部实现，Chrome Host RPC 未接全 | endpoint、请求/Port token 和队列有界，并随安装代际撤销；Host 尚未完整调用这些入口或将所有事件交给扩展 JS。 |
| Popup / Options | 隔离 WebView fixture smoke 通过；生产页面能力保持关闭 | 真机 fixture 的 HTML/CSS/JavaScript 与页面生命周期 smoke 通过；没有已验证的扩展 Origin 或页面 RPC，不能据此声称真实扩展页面可用。 |
| QuickJS 静态模块 Worker | Phase 3.2 实验性 Debug opt-in，Release 关闭 | Phase 3.2 的引擎仍与 CEM 同进程；当时的 ARM64 instrumentation 通过从安装快照经 `ExtensionRuntime` 执行静态模块事件。独立进程验证见上方 Phase 4.0 状态。 |
| Adaptive Host DEX cache key | JVM 回归通过 | base/split APK DEX 内容指纹参与缓存键；摘要失败时绕过缓存。不能替代对新 Chrome 构建的宿主、菜单和执行能力分别验收。 |
| 普通 Chrome 标签执行 | 未验证，生产 gate 关闭 | 尚无普通 Tab → Profile/WebContents/Target/Frame/Document/ExecutionContext 的可信绑定。 |
| Chrome DNR 网络后端 | 未实现 | 没有 Play Chrome Network Service/URLLoaderFactory 请求入口；独立规则引擎不代表 Chrome 网络拦截。 |

Phase 3.2 的设备基线、源码范围、Native 证据和明确阻塞见[集成记录](evidence/phase32-runtime-integration.md)。

## Phase 3.0 · 平台与 Chrome 宿主

| 能力 | 独立模块与可信测试 Host | Android Chrome |
|---|---|---|
| 大包安装、CRX3、文件化快照 | 验证开发者签名和 Google 发布证明后流式解包；预览与提交使用同一份快照。已有安装与授权通过旧格式读取。样本证据见下文。 | Android 17 / ARM64 的 Play Chrome `158.0.8127.42` 内，AdGuard、Tampermonkey 经 CEM 面板真实预览并安装至 CEM 私有库；不等于在 Chrome 加载。 |
| Manifest、Capability Registry、API Dispatcher | 合法未支持声明可保留在安装记录中；精确识别可执行脚本子集。能力按构建、场景与证据协商。 | 仍缺普通标签到可信 Profile、Target、Document 和 ExecutionContext 的绑定。 |
| Content Script、`storage.local` | 可信 Host 按脚本阶段调度。扩展和稳定 Profile 分区；支持 `get`、`getKeys`、`getBytesInUse`、`set`、`remove`、`clear`、`onChanged`。 | 尚未开放生产执行。 |
| 权限 | 统一的授权判定覆盖 Storage，独立测试覆盖站点与临时授权。 | 可选权限、站点授权和 `activeTab` 用户入口尚未接通。 |
| 消息、Worker、DNR | 有独立业务实现和测试。 | 消息和事件尚未接入 IPC；Worker 缺 JS 执行后端；DNR 缺请求归属和拦截后端。 |
| 扩展资源、管理 UI | 内部资源路由绑定安装代际和已授权 Context。界面解析各扩展包的名称与预览简介，预览同时展示声明权限、兼容缺口和站点。 | 原生菜单只在审计过的精确构建上启用。此处本地化不是 `chrome.i18n`；真实扩展 Origin、Popup、Options 和网页资源导航尚未接通。 |
| 动态脚本、`userScripts`、`storage.session`、自动更新 | 尚未接入 Runtime。 | 尚未开放。 |

`testDebugUnitTest` 从当前 Capability Registry、正式注册的 Runtime 路由和固定 Chromium Schema 生成 `app/build/reports/cem/compatibility.json`，报告范围为 Dispatcher。`runtime.getManifest()` 等本地 JS 成员和事件见下方矩阵。完整上游声明见 [生成的 API catalog](../app/src/main/resources/dev/cem/api/catalog.json)。

### 原样商店包

六款原样包（AdGuard、Tampermonkey、Stylus、Dark Reader、沉浸式翻译、uBlock Origin Lite）都在 JVM 隔离库通过验签、快照提交与重读，均保持默认禁用。AdGuard、Tampermonkey 另在 Play Chrome `158.0.8127.42` 通过 CEM 面板安装及切换启用状态。更新到 `158.0.8127.107` 后，原生菜单正确停用；独立 CEM 的商店预览、名称本地化和已有安装数据不受影响。以上**不是** Chrome 加载或功能运行。样本版本、包指纹及操作见 [官方样本与真机证据](evidence/phase30-extension-baseline.md)。

## Phase 2 · Android 交付边界

| 能力 | 状态 |
|---|---|
| ZIP、Unpacked、签名 CRX3 | 可导入严格 MV3 子集；内容只进入 CEM，来源分别记录。CRX2 不支持。 |
| Chrome Web Store | 指定 Chrome 构建的原生扩展面板支持官方详情页预填、链接／ID、获取、预览和确认；结果保存至 CEM 安装库。独立 App 支持分享预填及手动检查更新。官方详情页按钮和 Chrome 执行未接通。 |
| Android Native | Chromium `id_util` 独立原生构建，JNI 仅用于诊断自检；不链接宿主。 |
| 同进程 CDP | Play Stable `158.0.8127.42` ARM64 的 Debug 固定夹具已通过：同进程 UID/PID 核对、临时 context、顶层首脚本与刷新、命名隔离世界消息、主世界不可见。长连接现仅在 upgrade 阶段有 4 秒读取超时，空闲连接不超时；此改动未在设备端复验。生产关闭，不计为扩展执行。 |
| `chrome.runtime` / `chrome.storage.local` | 既有离线测试 Host 已通过；Android Chrome 生产未安装绑定。官方 Schema 提取不等于实现。 |
| 其他 API、资源 origin、Popup、Options、MV3 Worker、消息 | 未实现。第三方扩展在原版 Android Chrome 的真实执行未验证。 |

### 第三方原版扩展的验收边界

| 扩展 | 原样包的静态证据（未执行） | Chrome 中的功能验收 |
|---|---|---|
| AdGuard `5.6.2.9` | MV3 Worker、Popup、`<all_urls>`、55 个 DNR 规则集 | 未通过验收。用受控站点比较命中规则与未命中请求；命中请求不得到达服务端，关闭扩展后应恢复。不以 DOM 隐藏代替网络拦截。 |
| Tampermonkey `5.5.1` | MV3 Worker、Options、`userScripts`、`scripting`、`offscreen` 等 | 未通过验收。通过原版扩展的 UI 安装受控用户脚本，匹配站点应执行，排除站点不应执行；重启后应保留，禁用或撤权后新文档不应执行。不以 CEM 直接注入替代。 |

[Phase 2 真机审计](evidence/phase2-first-slice.md#共享-runtime-与目标扩展真机复验)中，AdGuard 触发旧安装资源上限，Tampermonkey 超出当时的严格清单子集。两项安装限制在 [Phase 3 基线](evidence/phase30-extension-baseline.md)已解决，但浏览器仍未提供经验证的扩展身份、页面权限和生命周期。签名预览、CEM 启停及 Debug 夹具不是功能通过的证据。

## Phase 1.5 · Android 管理面与执行能力

| 功能 | 范围 |
|---|---|
| 独立管理 App | SAF ZIP / Unpacked 文件夹、严格 MV3 子集、同一快照预览与确认、授权、更新、启停、撤销 `storage`、卸载。来源为未签名本地内容。 |
| Chrome 菜单/面板 | Play Chrome Stable `158.0.8127.42` / `812704204`、ARM64、Android 17 已通过原生菜单点击、扩展列表、双向启停和 App 跳转。其余构建降级为独立管理。连接及菜单状态以诊断为准。 |
| 管理 IPC | 需要真实签名与 UID 匹配、libxposed 模块身份和活的 Binder 会话。仅同步元数据、启停和诊断。 |
| 网页执行、匹配与存储调用 | Android 生产未连接；所有 `run_at` 均未在生产放行。本地状态为启用，不等同执行成功。 |
| 不支持 | CRX / 商店、MV2、生产 `chrome-extension://`、Popup、后台、无痕 Runtime 及真实 Chrome 扩展 API。 |

## Phase 1 · 独立测试 Host（不是 Android）

| 能力 | 当前范围 |
|---|---|
| 本地 ZIP / Unpacked | 严格 MV3 子集、本地未签名快照、首次导入后显式启用、禁用、更新、卸载、重开注册表；Unpacked 要求私有 staging 和安全目录句柄，否则拒绝并改用 ZIP。没有 CRX 或商店支持。 |
| Manifest Content Scripts | HTTP(S) `matches` / `exclude_matches`、`all_frames`、JS 文件顺序、ISOLATED；调度区分精确的 `start` / `end` / `idle`，仅在 Host 确认的阶段执行。没有独立证据证明 Android `start`、`end` 或 `idle` 可生产调度。 |
| 未支持的调度项 | CSS、MAIN、`include_globs` / `exclude_globs`、`match_about_blank`、`match_origin_as_fallback` 和单独的 host permissions：Manifest 明确拒绝，不静默缩减。Phase 1.5 的 `icons` 只在管理面解码有界 PNG，不对网页提供资源。 |
| `chrome.runtime` | `id`、`getManifest()`、回调期间 `lastError`；`sendMessage` 无接收方时报错，`onMessage` 仅监听器接口，`connect` 明确报错，无 Port、后台或扩展资源 origin。 |
| `chrome.storage.local` | `get` / `set` / `remove` / `clear` / `getBytesInUse`、`storage.onChanged`；支持 Promise 和 callback；须授权 `storage`。独立于扩展、稳定 Profile 分区；当前不支持无痕。 |

## Phase 0.5 · Android 宿主能力

| 能力 | 实际范围 | 生产启用 |
|---|---|---|
| Tab / Profile / WebContents | Android 17 ARM64 指定构建的普通 Profile、可见夹具及主 RFH；观察到了 Tab 对象，未验证 Tab 创建、销毁或 WebContents 替换的完整覆盖 | 否 |
| 文档身份与生命周期 | 已看到主导航开始/结束、切换 Primary Page、DOM 加载；无可信文档 token，同文档导航、BFCache、prerender、renderer 重建未验收 | 否 |
| Frame 生命周期 | 观察到 RFH 创建与删除；Java 调用通过同源和跨站 iframe，所测跨站 iframe 与顶层共用 renderer，不算 OOPIF | 否 |
| Java 隔离执行 | 固定 World 4；14 次固定回调通过；顶层刷新、跨站顶层导航、frame 独立全局通过 | 否 |
| 多 World / 双向 RPC | Java World 不可选择。官方 ADB CDP 的绑定不等于扩展身份认证或生产 RPC | 否 |
| `document_start` | 官方 USB CDP：一次性 OTR、已接管顶层首次导航和刷新通过；不外推到任意新窗口、默认 Profile 或进程内路径 | 否 |
| `document_end` / `document_idle` | 可观察部分主 DOM 时序，未实现 WebExtensions 调度语义 | 否 |
| 内部 CDP / 网络拦截 | 未实现；外部官方 ADB 是测试传输，不在 APK 内 | 否 |

## Phase 0 历史矩阵

| 对象 | 当时状态 | 判据 |
|---|---|---|
| Play Chrome Stable `158.0.8127.42` / ARM64 APK | 静态审计通过 | 设备当次已安装 base + 5 Split 全部签名通过，证书及版本一致；本构建不依赖独立 Trichrome，AArch64 主库在 base |
| 探针 APK 安装 | Android 17 ARM64 真机和 Android 36 x86_64 模拟器通过 | 仅确认 Android 安装成功，不代表 LSPosed 加载 |
| Windows 桌面 Chrome 158 / CDP 1.3 | 部分实测通过 | 已接管会话的主文档、同源 iframe、OOPIF 与重载通过；直接弹窗首脚本失败 |
| libxposed 102 / 探针加载到 Chrome Stable 主进程 | Android 17 ARM64 真机通过 | 两个 Chrome 主进程都记录了 `module_loaded(api=102)` 和 `package_ready`；不代表页面生命周期可用 |
| 目标版本 Tab/WebContents/RFH/Profile 类解析 | `chrome` Split 加载器 4/4 可解析 | 真机同进程对照：`package_ready` 0/4 可解析，`chrome_split` 4/4 |
| 普通标签页 Tab/WebContents 实例、刷新和切换 | Android 17 ARM64 v0.3 本地 A/B 夹具通过 | A 刷新、从 B 回切 A 均保持对象对；B 为不同对象对；未获取 RFH/Profile 实例 |
| 主框架导航结束 | v0.3 实测关联 1 条 A 回调 | 未验证每次导航的覆盖或提交语义 |
| Android `document_start`、frame/OOPIF 及 renderer 重建 | 未实现 / 未验证 | 桌面结果不计入 Android；用两套 MV3 fixture 与首脚本同步断言 |
| Android 扩展间隔离、经认证的 JS↔Kotlin 接口 | 未实现 | 需要文档绑定、主世界攻击负例、Profile 及权限检查 |
| 账号同步、浏览基线、Chrome 重启之后的稳定性 | 未验证 | 独立测试 Profile；分别比较启用前后 |
| Chrome Beta、Dev、Canary、其他浏览器、低于 API 102 的框架 | 非目标 | 不进入现有作用域或模块 API 不满足 |

| 扩展功能/API | Android 状态 | 备注 |
|---|---|---|
| CRX2/CRX3、ZIP/Unpacked、MV2/MV3 安装、更新、商店流程 | 仅离线 Unpacked Manifest 读取和 MV3 子集校验；安装未实现 | 测试目录中的 Manifest 是夹具，不是 Android 安装验证 |
| Content Scripts、CSS、MAIN/ISOLATED、frame、不同注入时机 | 未实现 | 桌面 CDP 验证不注册真实扩展，不实现 Android Manifest 调度 |
| `runtime`、`storage`、`tabs`、`scripting`、`action`、`i18n`、`permissions`、`extension` | 未实现 | 不暴露空接口 |
| Background/Event Page、MV3 Service Worker、Popup、Options、扩展 origin/CSP | 未实现 | 隔离世界与扩展 origin 不等价 |
| `alarms`、`contextMenus`、`cookies`、`webNavigation`、`commands`、`downloads`、`notifications`、`webRequest`、DNR | 未实现 | CDP `Fetch` 不是扩展网络 API |
| Stylus、Dark Reader、Violentmonkey、Tampermonkey、沉浸式翻译、uBlock Origin Lite、uBlock Origin | 未验证 | 没有任何 Android 安装或功能实测，不按扩展类型猜测支持 |
