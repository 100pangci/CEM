# Phase 4.1 进度（2026-12-04）

- 设备的 Play Chrome `.107` 取得 6 份签名 APK、4 份 DEX 和 6 个 ARM64 ELF 的可复核证据。修复双位数 multidex 未纳入自适应缓存指纹的问题，以及离线适配报告只采纳首个签名结果的问题。依据现有 ABI 和源码证据，普通标签执行及请求后端继续保持关闭；见 [Native 宿主证据与路线决策](evidence/phase41-native-host.md)。
- 统一 Runtime 注册 9 项 DNR 规则管理 API，按实际安装授权和代次拒绝未授权调用。DNR 权限只开放本地规则管理；静态、动态和会话规则不作用于 Chrome 请求。
- 生产 CEM 管理页可打开已启用扩展声明的静态 Popup/Options 页面。此 WebView 不执行扩展脚本、不开放网络和 Runtime RPC，安装失效时销毁会话。它不是 `chrome-extension://` 宿主。
- USB 重连后复跑 ARM64 `.smoke` 与 Chrome OTR 验收。设备上报的 `.107` revision 已对照公开源码；双 World、首次导航/刷新及旧上下文拒绝通过。独立的 CDP Fetch 夹具只拦截临时回环候选，服务端到达为 1 / 0 / 1，不记为 CEM DNR。
- 追加原生扩展入口验收：`.107` 的 DEX 含 `chrome://extensions/` 菜单路由，但真机的一次性无痕与默认标签模型新建测试标签均能提交内部对照页、无法提交扩展管理页（`ERR_INVALID_URL`）。未读已有标签或尝试安装；27 个 APK PAK 的解码对照只在同主版本桌面版检出扩展页标记。详见 [原生入口证据](evidence/phase41-native-host.md#原生扩展管理入口复核)。
- Debug opt-in Worker RPC 增加 `storage.session` 和有限的 `browser` 别名；分 Profile、代次撤销、权限及请求大小负例通过 ARM64 `.smoke`。同轮静态页面与备份恢复夹具亦通过；见 [Runtime 验证](evidence/phase41-runtime.md)。
- 诊断页新增安装库备份和空库恢复。归档仅迁移扩展快照和身份，不恢复启用、授权、签名信任或运行时存储。旧快照迁移按独立用例验收。
- 保持原版 Play Chrome 为目标，不更换浏览器或放宽安全边界。真实普通标签 MV3、六款原版扩展功能、真实 CEM DNR、完整交互扩展页面和浏览器生产性能仍未验收；见[兼容性矩阵](COMPATIBILITY.md)。

---

# Phase 4.0 起步进度（2026-12-03）

## 本批完成

- `ManagerRepository` 将持久化 `UserScriptsRegistry` 接入正式 Runtime。七个 `userScripts` 管理 handler 要求可信扩展上下文、实时安装状态和已授予的 `userScripts` 权限；卸载清除注册状态。`userScripts.execute` 及脚本注入仍关闭。
- 安装快照和用户脚本状态持久化统一为原子重命名；不支持原子移动时失败关闭，避免非原子替换。
- Compatibility report fixture 注入生产使用的 Registry，报告已包含 50 个 wire handler；七个管理方法为 `REGISTERED`，`execute` 为 `NOT_REGISTERED`。
- QuickJS Worker backend 已加入 Android `isolatedProcess` Service，默认/Release 仍关闭。已提交快照经有界 archive 和只读 `SharedMemory` 交付；服务核对调用 UID、隔离 UID 和无 INTERNET 权限。CEM 自有安装快照事件已在 ARM64 真机经 `ExtensionRuntime` 调度通过；尚无 Chrome API RPC 或第三方扩展 Worker 证据。
- Native Worker 的 idle rate-limit 测试采用有界微任务负载稳定触发原有硬阈值；生产阈值没有调整。

## 验证与边界

- 最新源码的 `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 构建成功；JVM 共 593 项（0 失败、0 错误、6 跳过），Lint 0 错误、30 个警告。
- CMake/CTest：`native/build/host` 3/3、`native/build/worker-host` 2/2。
- 2026-12-04 用最新 `dev.cem.probe.smoke` 和测试 APK 在 Android 17 / ARM64 真机复测：CRX、QuickJS 安装快照模块事件、隔离进程 Worker 和页面夹具均通过。Gradle connected 任务本身报告 0 tests，实际结果来自直接 Instrumentation；正式 CEM 和 Play Chrome 的安装路径、版本及更新时间保持不变。详见 [Phase 4.0 Runtime API 与真机 smoke 记录](evidence/phase40-runtime-api.md)。
- 普通 Chrome 标签的可信执行身份链、`USER_SCRIPT` 阶段调度/专属世界、Worker 的 Chrome API RPC、真实 Network Service DNR、六款原样第三方扩展 Chrome 端到端仍未完成。未使用普通标签 URL、MAIN world、系统 VPN 或 DOM 隐藏替代真实宿主能力。
- [后续宿主验收](evidence/phase40-chrome-acceptance.md)：真机 Chrome `.107` 的 6 份 APK 与已审计证据一致，未授权 Shell 文档开立和绑定调用明确被拒绝。新增可信身份来源契约及连接真实 Runtime 的能力门控适配层，7 个身份回归通过；全量 JVM 602 项、0 失败、6 跳过。原样 AdGuard 离线安装器复测通过；新增 DNR 本地 HTTP 到达判据并通过 4 项回环测试。原版 Chrome 普通标签尚无符合契约的来源，真实拦截和第三方执行仍未验收。

---

# Phase 3.2 Runtime 集成进度（2026-12-03）

Phase 3.2 从 `d887d730ce7020347fc36a81c89bb92fa111232e`（`main`，CEM `0.8.0`）开始。正式 `ExtensionRuntime` 已改为单一 `RuntimeApiModule` route 集合，并接入 Storage/I18n/Action/Alarms/ContextMenus 服务；消息事件与 storage access-level 按 endpoint 管理。QuickJS-NG 增加有界静态 ES module 图解析，安装快照 source resolver 接入 Debug opt-in worker backend，Release 仍关闭。Adaptive Host 缓存键增加 base/split DEX 内容 fingerprint，Popup/Options 管理 UI 显示“声明”和“当前可用”状态。

**本轮代码验证已完成，普通 Chrome 标签执行仍未验收。** `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 通过；JVM 589 项、0 失败、0 错误、6 跳过；Debug JNI 四 ABI 构建成功；Native CTest 2/2、APK audit 27 项、Chrome adapter Python 回归 13 项通过。隔离 `deviceSmoke` APK 与 AndroidTest APK 已在 ARM64 真机直接安装并运行，安装快照到 ExtensionRuntime 的 QuickJS 模块事件用例通过。完整结果与设备数据事件见 [Phase 3.2 Runtime 集成记录](evidence/phase32-runtime-integration.md)。

真机基线为 Android 17/API 37/ARM64、Play Chrome `158.0.8127.107`（versionCode `812710704`）。一次针对正式 `dev.cem.probe` 的 `connectedDebugAndroidTest` 结束后，CEM 包和私有数据目录均不在设备上；Gradle XML 报告 0 tests，但当时 instrumentation 流记录的旧 smoke 项为 PASSED。用户选择重装空白 CEM 后，已恢复同签名 `0.8.0`/7；此前两款已启用扩展的私有安装记录和授权已丢失，不能标为保留。解锁后管理面 smoke 确认 CEM 界面可渲染、Shell Binder 调用被拒绝且 Chrome 未受影响。

普通 Chrome Tab → Profile/WebContents/Target/Frame/Document/ExecutionContext 的可信关联和原版 Chrome DNR 请求宿主仍不可用，生产执行 gate 保持关闭。QuickJS 仍是同进程实验后端，未接 `chrome.*` binding、fetch 或独立进程隔离；设备 Worker smoke 只证明 CEM 自有夹具从已提交安装快照进入 Runtime 并执行静态模块事件。解锁后隔离 WebView fixture 的 Popup/Options HTML/CSS/JavaScript smoke 通过，不代表真实扩展 Origin 或页面 API 已可用。六款原样第三方扩展本轮没有在 Chrome 中运行。逐项状态和证据级别见 [Phase 3.2 Runtime 集成记录](evidence/phase32-runtime-integration.md)。

---

# Phase 3.1 进度（2026-12-02）

## Adaptive Host

- 构建身份由包名、版本名/版本码、签名证书 SHA-256、ABI、SDK、64 位状态和 `chrome` Split 加载器可用性组成；缓存键包含全部字段，进程内 LRU 有界且带 TTL。
- 解析结果拆成三个独立轴：`host`（宿主反射结构）、`menu`（三点菜单结构）、`execution`（原生执行，始终 `GATED`）。宿主结构不因菜单可用而放行，原生执行也不因前两者可用而放行。
- 已审计 `.42` 与 `.107`：`.42` 为 `VERIFIED`，`.107` 为 `AUDITED`。`.107` 的菜单锚点为 `rgh`/`cyf`/`dyf`/`bvl`；宿主帧 ID 类为 `wsb`。旧 `.42` DEX 复核发现其 `TabImpl.destroyInternal` 实际为 `(Z)I`，目录原 `INT_BOOL_TO_BOOL` 已修正为 `BOOL_TO_INT`；两构建的宿主帧 ID 类分别为 `tsb`/`wsb`。
- 管理进程上报 `adapter`（仅宿主结构可用时为 `CHROME_158`）、`adapterEvidence`、独立的 `adapterStates` 和 `cacheState`；诊断日志只记录有界枚举，不输出宿主对象或异常文本。
- 离线工具 `tools/chrome_adapter.py` 直接解析有界 DEX 结构并生成脱敏证据，不安装、不加载、不执行 APK；`tools/test_chrome_adapter.py` 覆盖结构解析、缓存键、分组、证据漂移和路径泄漏，CI 入口为 `python3 -I tools/test_chrome_adapter.py -v`。证据见 [`phase31-chrome-adapter-107.json`](evidence/phase31-chrome-adapter-107.json)、[`phase31-chrome-adapter-42.json`](evidence/phase31-chrome-adapter-42.json) 与[说明](evidence/phase31-adapter.md)。
- 本批只证明静态适配结构与离线证据；`.107` 的真机菜单注入、宿主回调与普通标签执行仍需设备验收。生产 Chrome 执行保持关闭。
- **真机验收（2026-12-03）**：同签名覆盖安装 `0.8.0`/7 后，`.107` 三点菜单注入、CEM 面板、既有两款扩展行、权限确认和商店安装表单均通过只读 UI 烟测；诊断页上报 `Adapter: CHROME_158`、`适配证据: AUDITED`、`host/menu: SUPPORTED`、`Menu: CLICKED`、`execution: GATED`。商店详情页自动预填 ID。升级前后四份安装文件 SHA-256 不变。详见[真机验收记录](evidence/phase31-device-acceptance.md)。
- 真机 instrumentation 通过 JNI CRX ID、本地签名 CRX 安装、中文名称解析、QuickJS Worker 隔离/Promise/定时器/事件、Popup/Options 夹具渲染，以及真实商店下载验签。均为 CEM 夹具或安装器证据，不是第三方扩展执行。

---

# Phase 3.0 进度（2026-12-02）

**安装、启用和执行分别验证。** 生产 Chrome 执行保持关闭。Android 17 / ARM64 的 Play Chrome `158.0.8127.42` 已通过 CEM 面板安装和启停两款原样商店扩展；同一设备后来更新到 `158.0.8127.107`，后者不在现有宿主白名单。详见[真机安装证据](evidence/phase30-extension-baseline.md)。

## 本批实际完成（独立模块层）

| 范围 | 状态 |
|---|---|
| 共享契约 | `contract/Ids.kt` 统一 `ProfileKey`、`FrameKey`、`DocumentKey`、`InstallationRef`、`ExecutionScope`、`World` 等身份；`bridge/rpc` 过渡为 typealias。`contract/Capabilities.kt` 提供按构建、场景与证据协商的 Capability Registry，生产默认拒绝。 |
| 安装 | 有界流式 CRX3 验签与解包；CEMSNAP2 每条目 SHA-256（分块边读边算）；旧 CEMSNAP1/CRC 快照继续可读；新导入不再回退到旧严格解析。界限 32 MiB CRX、32 MiB 单条目、192 MiB 总展开、2048 条目、200:1 压缩比、1 GiB 全库。`OfficialCrxInstallTest` 默认跳过。 |
| Manifest | `parseForInstallation` 区分“无效”和“合法但未支持”；仅精确支持的脚本字段进入 `runtimeManifest`。未知顶层字段可安装但不给执行子集。 |
| API 与权限 | `ApiDispatcher` 只接受已校验 Context，按已注册路由、授权与参数数量分发；`storage.local` 增加 `getKeys`。`PermissionManager` 提供站点、安装代际、临时 `activeTab` 语义；Android 授予入口尚未接通。 |
| 消息 | `MessageService` 增加点对点 Port：连接、消息、断开、撤权清理均有界；仅内部可信端点。未接 Runtime IPC。 |
| Worker | `WorkerManager` 可注入后端的生命周期状态机：有界队列、超时、重试、keepalive、晚回调丢弃、Profile 隔离；无真实 JS/Chrome 后端。 |
| DNR | `network/dnr` 独立规则模型、静态/动态/会话规则存储、URL/正则匹配与工作预算、两阶段跨扩展冲突解析；无网络宿主。 |
| 资源 | `ResourceManager` 按安装代际和已授权 Context 提供逻辑 `chrome-extension://` 路径，单次读取 ≤256 KiB；网页访问适配默认拒绝。 |
| Schema | 固定 Chromium `52bdd217…` 的 19 个命名空间与 feature 文件；生成 catalog、TS 声明和 Kotlin 元数据，全部标为 `DECLARED_NOT_IMPLEMENTED`。生成器 23 项回归通过，`verify` 与 `generate --check` 通过。 |
| 管理面 | `ManagerRepository` 使用统一能力注册表；诊断导出全部能力状态。预览新增声明权限、兼容缺口和站点展示，仍只有 `storage` 可授权。 |
| 兼容报告 | `CompatibilityReportTest` 在测试阶段生成 `app/build/reports/cem/compatibility.json`：176 个上游方法中 6 个已注册 Dispatcher 路由，另含能力状态。CI 作为构建产物上传。 |

## 本轮验证结果

- `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 和隔离 `deviceSmoke` APK、AndroidTest APK 构建均成功；JVM 373 项，0 失败、0 错误、6 跳过；Lint 16 个 Warning、0 Error。新增本地化测试覆盖 Android 中文地区目录、逐消息回退、占位符、大小限制及重开快照后保持清单和授权原样。
- 六款原样商店包在 JVM 隔离库通过验签、提交与重读，均默认禁用：AdGuard `5.6.2.9`、Tampermonkey `5.5.1`、Stylus `2.4.18`、Dark Reader `4.9.135`、沉浸式翻译 `1.35.4`、uBlock Origin Lite `2026.1124.1811`。这是安装器证据，不是 Chrome 运行。
- Chromium 固定源文件 `verify_native_sources.py --check` 通过；Schema `verify`、`generate --check` 与生成器测试通过；Node 脚本语法、Android 审计 27 项与 Windows CMake/CTest 1/1 通过。
- 真机隔离烟测通过 JNI、CRX 安装与重读、损坏包拒绝、名称本地化；商店实际返回 AdGuard `5.6.2.11`、Tampermonkey `5.5.1`，两款均可预览。CEM 独立 UI 的两款列表/预览显示中文名称；本地自签夹具通过安装、更新、撤销 `storage`、卸载。覆盖安装 CEM 和取消商店预览前后，既有两款扩展的状态和快照 SHA-256 均不变。
- Play Chrome `158.0.8127.107` 的三点菜单不注入 CEM 项；CEM 诊断为 `Adapter: UNSUPPORTED`、`Menu: UNSUPPORTED`、`UNKNOWN_CHROME_BUILD`。原版 Chrome APK 与浏览数据未替换或清除。修复后的 Chrome 内本地化和“管理”跳转尚未在 `.42` 重测。Phase 3.1 已为该构建加入 `AUDITED` 菜单/宿主适配器；真机菜单注入仍待验证。
- 暂存区空白检查仅报告固定 Chromium 原样文件 `extensions/common/api/events.json` 的末尾空行，保留原样以匹配上游哈希。本地验证结果不代表远端 CI 结果。

## 明确未完成

- **Chrome 生产执行**：普通标签到可信 Profile/Target/Document/ExecutionContext 绑定仍未建立；不发行任何生产 Host 能力。
- Android Runtime IPC 尚未被 Chrome Host Adapter 调用；消息、Worker、DNR 和资源都还没有接入真实浏览器后端。
- 权限：站点、可选权限、`activeTab` 的用户授予/持久化入口未实现；`storage.session`、`sync`、`managed` 未提供。
- `userScripts` 目前只接通七个受权限保护的管理 handler；`execute`、阶段调度和 USER_SCRIPT 执行世界仍未实现。动态脚本、生产 Popup/Options、真实扩展 Origin、自动商店更新也未接通。
- 新的 Play Chrome 补丁构建需重新审计菜单与宿主绑定后才能开放；普通标签执行没有真机通过证据。

---

# Phase 2.6 进度（2026-12-01）

## 本轮状态

- 2026-12-01 真机复检：Android 17 / API 37 / ARM64；Chrome `158.0.8127.42`（`812704204`），PackageManager 安装器报告 `com.android.vending`。按用户指示卸载签名不匹配的 `dev.cem.probe` 后安装本轮 APK（`0.7.0` / versionCode 6），旧包应用数据已清除。经用户确认保存页面输入后重启 Chrome；LSPosed 日志确认 `dev.cem.probe` 在 Chrome 主进程加载（API 102、`scope=stable_browser`、`split_probe=available`、`menu_adapter=ARMED`）。CEM 诊断显示 Host 已上报：API 102、Chrome 158、Split `AVAILABLE`、Adapter `CHROME_158`、Menu `ARMED`、无错误。生产 Runtime 与注入时序仍标为未验证。详见[设备复测记录](evidence/phase26-device.md)。
- 已固定本机 Debug 签名：沿用用户级 Android Debug Keystore；本地 Debug APK 指纹匹配。Gradle 只从用户目录的 `.config/cem/signing.properties` 读取本地凭据；该文件和 Keystore 不在仓库，Debug/`deviceSmoke` 共用该签名，CI 没有本地配置时使用 CI 自己的 Debug 签名。配置见[真机操作](DEVICE_TEST.md)。
- 最近一轮 `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 通过；Debug APK 与 AndroidTest APK 已生成。JVM 单元测试 249 项，0 失败、5 跳过，Lint 通过。设备上新 APK 安装成功；`android-manager-smoke.py` 通过，确认 CEM 界面可启动且 Shell UID 被拒绝。Chrome 重启后模块加载和 Host 注册通过，具体状态见上；普通标签扩展执行仍未验证。此前 APK 审计 27 项、Native 源码 pin 检查、Schema 清单生成、Node/Python 语法检查和 host CMake 构建通过；CTest 使用 Visual Studio 的 `Debug` 配置后 1/1 通过。

## Target 身份关联

- 固定 Chromium revision 的 `DevToolsAgentHost` 声明了 `GetOrCreateFor(WebContents*)`、`GetOrCreateForTab(WebContents*)`、`GetForId()`、`GetId()` 和 `GetWebContents()`；`WebContentsDevToolsAgentHost` 也有按 `WebContents` 查找/创建的接口。这是可继续验证的 C++ 接入候选，不等于目标 APK 提供可供 Xposed 模块调用的稳定 ABI。
- 当前设备 DEX（Chrome 158.0.8127.42）的既有审计确认 Java 包装方法固定使用 world 4，但 CDP `TargetInfo.targetId` 来自 AgentHost ID，仍不含 `WebContents` 身份；该 DEX 证据不能建立 Target/Document 关联。设备 APK 的 Native 动态导出仍未核对，Chromium C++ 头文件也不证明 Xposed 可用的稳定 ABI；没有添加猜测性 JNI、指针映射或按 URL/标题配对，生产执行继续关闭。详见[身份关联审计](evidence/phase25-identity-audit.md)。
- 当前 `ExtensionRuntime` 仍由管理进程持有真实安装库和存储。新增 `RuntimeExecutionBridge` 和认证 Provider/Client IPC，能向受信 Host 传输 Runtime 已匹配的脚本快照与安装代际，并转发受限的 Storage RPC；本地测试覆盖实际安装库、Storage、启用代际、会话清理和禁用撤权。Chrome Host 尚无可信普通 Tab → Target → 文档 → ExecutionContext 关联，生产 Host 能力为空。标准 MV3 Fixture 仍未在普通 Chrome 标签中执行。

模块现已在 Chrome 中加载且 Host 会话已注册；仍需从 LSPosed 管理配置确认模块作用域仅选中 Chrome。新增 Runtime IPC 尚未由 Chrome Host Adapter 调用，可信普通 Tab → Target → Document → ExecutionContext 关联也未建立。生产执行保持关闭；标准 MV3、真实多扩展隔离与撤权仍未通过真机验收。

---

# Phase 2.5 进度（2026-11-30）

Phase 2.5 已开始推进。验收对象仍是未经修改的 Google Play Chrome `158.0.8127.42`（`812704204`），Android 17 ARM64。**CEM 的签名安装后端和临时标签的隔离 RPC 已分别验证；Chrome 生产扩展后端尚未接通。**

## 已实现并验证

| 范围 | 状态与证据 |
|---|---|
| 官方商店与安装 | Chrome 原生扩展面板可从官方详情页预填 ID、下载并显示验签预览；不接管网页自己的安装按钮。公开小样本从手机官方下载、验证 Google 发布证明，经共享 CEM Runtime 提交到临时私有库，重读和启停通过；同版本请求返回 `STORE_NO_UPDATE`。未在真实用户列表安装或运行样本。 |
| 安装安全与资源 | CRX3 在有界私有文件中流式验签，验签完成才解包；快照重读逐条检查路径、长度和校验和，不先复制整份快照。真机回归覆盖本地签名包预览、提交、重读和篡改拒绝。解包资源上限未放宽。 |
| 原版 Chrome 隔离实验 | ARM64 真机新版 `rpc_panel_result=PASSED`。仅在自建临时标签验证双 World、顶层首脚本和重载、隔离世界到 CEM 权限门的 `fixture.echo` 往返、主世界拒绝和租约撤销后拒绝重放。不访问正式安装库，也不向网页或扩展开放任意 CDP。实验后原 CEM APK 按 SHA-256 核对恢复；Chrome APK 路径和 ADB 转发配置核对无变化。 |
| 同进程 CDP 长连接 | 传输层现在只对 WebSocket upgrade 使用 4 秒读取超时；升级后允许合法空闲，不因 4 秒无消息断开。继续复用现有 `CdpClient` 的有界队列、请求关联和 Session 路由；连接断开仍为终态，不重放请求，重连由调用方显式新建。尚未在真机验证长时间空闲、Chrome 重启恢复或与正常 DevTools 并用；生产调用仍关闭。 |
| 身份关联静态审计 | 设备目标 APK 的 DEX 确认二参数 Java 包装方法固定调用 world 4，源码与 APK ABI 不同；这只确认该精确构建的调用形式。world 4 不私有，CDP context 事件也没有 world ID / loader ID，故没有建立生产 Document 身份关联；详见[身份审计](evidence/phase25-identity-audit.md)。 |
| 构建和本地测试 | 实验与常规 Debug APK 均构建成功；JVM 246 项，0 失败、1 跳过，Lint 通过。独立 Chromium ID 切片通过本地 CTest 与真机 JNI 自检；固定上游 Schema 不等于实现 Binding。 |
| Phase 2.5 本地与设备验证 | 本轮 Debug/AndroidTest 构建、JVM 246 项（0 失败、1 跳过）、APK audit 27 项、host CTest 1 项、Node/Python 检查通过。手机现有 CEM 界面/Shell 拒绝烟测通过；隔离包 JNI 与本地 CRX 安装烟测通过并已清理。后续按用户授权卸载旧 `dev.cem.probe` 成功；新 Debug APK 安装被自动审批拦截，未重装，原 ADB 序列号随后不可用。Chrome 未卸载、替换或重启，进程内长连接仍未实测；无远端 Actions 结果。 |

## 尚未完成

- **AdGuard**：官方原版包验签后触发安装资源上限（`LIMIT_EXCEEDED`），未生成预览；未验证实际请求拦截。须补足大包安装能力，以及按扩展与权限归属的浏览器网络规则执行（DNR）。
- **Tampermonkey（油猴）**：官方原版包验签后被严格清单校验拒绝（`MANIFEST_REJECTED:UNSUPPORTED_FIELD,UNSUPPORTED_VALUE`），未生成预览；未验证用户脚本执行。须实现所需清单功能、MV3 Worker、隔离 `userScripts` 和站点授权。
- **生产宿主**：临时标签内的 RPC 不授权普通页面，也未验证真实扩展 Origin、后台生命周期、完整 API、Popup 或 Options。现有生产能力保持关闭。官方网页直接安装与自动更新也未完成。

本轮 P0 后续仍需取得可信且可撤销的正常标签页到 Document 身份关联，再将现有 Runtime 接入实际安装记录；本次静态审计确认固定 world 4 和 CDP 挑战不足以充当该信任根，不得用 URL、标题或 world 数字推定身份。随后按证据推进权限化脚本执行和 `runtime` / `storage.local`。不重复已通过的消息实验，也不以下载、能启用或 Debug 夹具替代验收。AdGuard 的真实请求拦截与 Tampermonkey 的用户脚本仍是后续复杂扩展验收目标。

详见 [真机证据](evidence/phase2-first-slice.md)、[本轮执行后端证据](evidence/phase25-backend.md)、[身份关联审计](evidence/phase25-identity-audit.md)、[Thorium 依赖地图](evidence/phase25-thorium-map.md)、[兼容性矩阵](COMPATIBILITY.md) 和 [真机操作](DEVICE_TEST.md)。APK、原始日志及未脱敏取证留在本地。
