# Phase 4.0：Play Chrome 宿主验收关卡（2026-12-04）

## 当前真机 APK 复核：通过（静态）

- Android 17 / API 37 / ARM64；`com.android.chrome` 为 `158.0.8127.107` / `812710704`，系统记录安装器为 `com.android.vending`。
- 通过 USB ADB 只读复制设备上的 base 和 5 份 split；复制前后的 APK 路径列表一致。`tools/chrome_adapter.py` 对整组 APK 验签并解析适配结构，证书与目录一致；除生成时间外，报告与[既有 `.107` 证据](phase31-chrome-adapter-107.json)一致，包括各 APK 指纹。适配器证据仍为 `AUDITED`，不等同于生产执行。
- `tools/apk_audit.py` 离线处理全部 4 份 DEX。`DevToolsAgentHost`、`ScriptInjectionTracker`、`userScripts`、`user_scripts`、`declarativeNetRequest` 和 `declarative_net_request` 未命中本次 DEX 标记扫描；这只说明相应字符串或定义未命中，不能证明原生、混淆或内联实现不存在，也不能据此签发能力。
- 本轮未启动或重启 Chrome，未改动 Chrome 或正式 CEM 安装，未读取账号、Cookie、同步或浏览数据。设备上没有新增调试转发或扩展执行通道。

## 文档与执行上下文身份：生产仍阻塞

| 关卡 | 本轮结果 |
|---|---|
| 普通 Tab → Profile / WebContents → Target / Session | 未建立可信绑定；精确 APK 中能识别 Java 宿主结构，不等于此关联存在。 |
| Frame → Document → ExecutionContext，含子帧/OOPIF 与重载 | CEM Runtime 的隔离回归通过：同 URL 的不同 frame 有不同端点，同 frame 同 URL 重载撤销旧端点，不影响另一 frame。测试使用可信夹具显式提供的身份，不是浏览器取证。 |
| 生产文档开立、上下文绑定及三个注入时机 | JVM 负例通过：管理端使用的 `CapabilityRegistry.localPlatform` 不允许普通文档、子帧、绑定或 `document_start/end/idle`。当前生产仓库也不提供可信稳定 Profile 分区映射。 |
| CDP host-owned 夹具 | 现有 CDP authority 只允许后端自己创建的临时 Target；不采纳普通 Tab，也不以固定 World、URL 或标题作为身份证据。本轮未把它接到生产 Runtime。 |

新增回归后全量 JVM：595 项，0 失败、0 错误、6 跳过。没有通过这些负例宣称 Play Chrome 正常标签可运行扩展。下一项生产验收需要宿主能提供并撤销从普通 WebContents 到浏览器文档/执行上下文的身份，再对同 URL 并行标签、同 URL 重载、跨站子帧/OOPIF、旧上下文及渲染器恢复逐项复验。

### 普通标签关卡：真机入口检查（2026-12-04）

- 使用当时已运行的 Play Chrome `.107`；前后同一主进程，未导航、未关闭页面、未开启调试端口，也未安装或升级任何 APK。只读取该进程的 CEM 能力诊断，未取得可归属到当前进程的宿主执行记录；日志缺失不证明模块未加载。
- 用 USB ADB 的真实 Shell UID、无会话令牌、无文档或浏览数据调用 CEM Provider 的 `runtimeOpenDocument` 与 `runtimeBind`，两次均明确返回 `SecurityException: CEM host caller denied`。**未授权入口负例通过**；此结果只覆盖首层调用方授权，不证明已认证 Chrome 进程可以获得 Document 或 ExecutionContext。
- **普通标签正例：阻塞，未执行页面用例。** `ChromeManagerClient` 拥有 IPC 封装，但宿主没有调用这些执行入口的接线；即使建立了管理会话，文档/执行能力与稳定 Profile 分区仍未授权。不能比较两个实际同 URL 标签、同 URL 重载、OOPIF 或 renderer 重建。没有改用临时 CDP Target、观察对象、URL、标题或 world 数字替代身份。

### 官方 ADB DevTools 浏览器入口与隔离夹具：真机通过（2026-12-04）

- 锁屏或 Chrome 未在前台时，ADB 动态 forward 可建立，但 `/json/version` 在 HTTP 响应前断开（`socket hang up`）；锁屏时双 World 模式在创建 OTR 目标及布置转发前退出。用户解锁后，通过 Chrome 原有启动入口切到前台，现有 DevTools socket 可达。`--browser-entry` 最终退出 0：Android 17 / API 37、Chrome `.107`、CDP 1.3、浏览器 WebSocket 可达。曾探测 `/json/protocol`，该次未收到响应；最终模式只用 `/json/version` 和 `Browser.getVersion`，不依赖在线 schema。
- 真机 `--multi-world` 有一次在 `Page.navigate` 超时，同时 ADB 无响应；设备连接恢复后确认 forward/reverse 均为空。重跑通过：服务器 `/a` 收到 2 次、`/b` 收到 1 次；两个 World 均先于夹具首脚本运行，各自看不到对方的 JS 全局，主世界拿不到隔离全局及绑定。主世界重放被夹具校验拒绝；同 URL 刷新和随后导航均建立新上下文，旧 `uniqueContextId` 不可执行。一次性 context 已清理，ADB forward/reverse 前后相同。
- 没有枚举、附加或修改普通标签，也没有改变 Chrome 的调试设置、安装或用户数据。用户已授权普通标签验收，但本次通过的是获授权的调试连接和自建 OTR 目标；未取得普通 WebContents 的可信稳定 Profile、文档及安装上下文，不能签发生产普通标签能力。上述 HTTP 次数仅验证夹具导航，不算 DNR。

### 可替换宿主接线：Runtime 夹具通过

- `BrowserIdentitySource` 要求从受认证的浏览器状态同时取得 Profile、WebContents / Target / Session、已提交 Frame / Document 与激活代际，以及安装专属的隔离上下文；不接受管理会话、页面输入或单独的目标 ID 代替证明。`AttestedBrowserExecution` 按固定构建和场景协商能力，默认拒绝，再把证据转换为仅在本适配器内有效的 Runtime 句柄。浏览器后端还必须把实际执行定向至证明中的上下文，并与生命周期失效串行化。
- 7 个本地回归通过：没有证明或能力时拒绝；同 URL 的标签隔离；错误 Target、Session、Frame、激活代际、安装代际、World 及 RPC 事件发送者拒绝；旧上下文、重载、模拟 BFCache 重新激活、模拟 OOPIF 分离、WebContents 失效及断线撤销；拒绝无痕或不稳定的 Profile 证明。测试使用替身浏览器身份来源与真实安装、Storage 和 Runtime，并未在 Chrome 中打开普通标签。
- 此适配层未实例化于生产，也没有改变 Provider 的能力门控。现有 Play Chrome 未取得满足契约的来源，普通标签正例仍阻塞。全量 JVM 602 项，0 失败、0 错误、6 跳过；Debug/AndroidTest 构建成功，Lint 0 错误、30 个警告。
- 公开入口复核：[Chrome 官方 Android 远程调试](https://developer.chrome.com/docs/devtools/remote-debugging)允许获准桌面调试器检查普通标签，但不是按扩展和文档签发生产权限的 Android 应用 API。固定 Chromium 158 的 [`Target.pdl`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/third_party/blink/public/devtools_protocol/domains/Target.pdl) 不含稳定 Profile 或 WebContents 身份；`browserContextId` 不是跨重启 Profile 分区。 [`Page.pdl`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/third_party/blink/public/devtools_protocol/domains/Page.pdl) 的 `loaderId` 属于 frame loader；[V8 `Runtime` 协议](https://chromium.googlesource.com/v8/v8/+/b601a2347f005e8bfadd32f285df97ffba5cf1bd/include/js_protocol.pdl) 的 context `uniqueId` 标识执行上下文，不携带 loader 或文档授权。Chromium embedder 的 [`DevToolsAgentHost`](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.42/content/public/browser/devtools_agent_host.h) 接口能关联 WebContents，但并非已安装 Play Chrome 面向第三方的 Android ABI。未找到满足整条信任链的受支持入口；这不等于证明所有内部实现都不存在。

### 本轮 APK 与隔离进程回归

- 最新 ARM64 隔离 `InstallationSmoke` 在 `dev.cem.probe.smoke` 包通过（`INSTRUMENTATION_CODE: -1`）：签名 CRX、篡改拒绝、安装快照模块事件、Android `isolatedProcess` Worker 均通过。设备锁屏，本轮不跑页面夹具、不尝试解锁；较早的页面结果另见 [Runtime API 记录](phase40-runtime-api.md)。正式 CEM 与 Chrome 的安装路径、版本及更新时间保持不变。
- 产物 SHA-256：常规 Debug `9f3018477c2af26d6a0b261fb6a302bd036fcf38d5f261224d6c390097cebda2`；隔离 `deviceSmoke` `3dfd9ee37009112b6f8bf0c232353199473b185c652cd3cc1f0733070d007379`；隔离 AndroidTest `20281bcb5c44e8b235929fa6d870fb98b35746a2aa180ca0f92187bc34b757a2`。原生 CTest 两组分别通过 3/3、2/2。

## 网络和第三方功能：未验收

Chrome 中的 DNR 需要能够核对请求来源与扩展授权、且可执行决定的浏览器请求入口。当前 `DnrExtensionService.evaluate()` 只返回规则决定，没有生产浏览器调用方；`RuntimeApiModule` 也没有注册 DNR 路由。JVM DNR 用例使用构造的 `RequestDetails`，隔离 instrumentation 的 `compareNetwork` 使用 CEM 自身网络连接，两者均不构成 Chrome 请求拦截证据。仅当接通该入口后，在受控服务器用不同的唯一请求标识记录三组结果：无规则时命中候选与对照请求都到达、扩展开启时仅命中请求未到达且同轮非命中请求仍到达、禁用后命中请求恢复到达。须隔绝缓存和上一轮记录；页面状态和规则引擎日志只是辅助证据。本轮没有执行真实 Chrome HTTP 拦截测试，不能把未发送的请求或静态结果计作拦截成功。新增 `tests/dnr-http-acceptance.py` 回环源站，可在独立维护的受验证浏览器会话上提供三轮带唯一 token 的无缓存页面和资源。`tests/test_dnr_http_acceptance.py` 使用真实回环 HTTP 验证了服务器记录及结论逻辑（4/4），包括控制请求缺失、禁用后未恢复与迟到命中；Python 客户端仅验证判据，不算 Chrome 请求。

安装器独立复测：对本地留存的原样 AdGuard `5.6.2.9`（SHA-256 `8b6e550e…c09e6a4`）运行 `OfficialCrxInstallTest`，Google 商店发布证明校验、临时库提交及重读通过，保留 261 项、153,764,035 字节资源，新安装保持禁用。没有运行扩展代码；仅复测该原样包，其余五款的既有离线安装证据见 [Phase 3 基线](phase30-extension-baseline.md)。本轮未在原版 Chrome 中加载任何第三方扩展，身份、执行、网络和第三方功能关卡仍不满足 v1.0.0 候选版验收条件。
