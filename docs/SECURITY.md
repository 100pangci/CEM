# 安全模型与边界

## Phase 1.5 管理面

- CEM 是记录、快照、授权和持久化数据的单一所有者，不共享应用私有目录。安装前绑定预览与确认的同一份快照；暂存 ZIP 和不可知的 SAF document ID 不直接变为本地路径。Unpacked 目录通过有界 ZIP 适配，不以 `File` 跟随外部路径。更新需要目标安装和更高版本，未签名内容不能因此认证发布者。
- 导出的 Provider 没有任意 URI/文件访问，仅支持认证后的固定 Binder 操作。认证基于 Binder UID/PID、PackageManager 的单包身份及审计所得 Play Chrome 当前签名的 SPKI 指纹；不信任请求里的包名、进程名或扩展身份。它信任已签名 Chrome 应用的 UID，**不**把它当作网页身份或可独立证明在跑 LSPosed 的防篡改证明。
- Chrome 侧核对 libxposed 给出的模块包名、UID 和源 APK；通知回调只接受该 UID，死亡通知只清理旧会话。控制面最多一个 Chrome 会话、两个并发调用、八条摘要/页；面板切换状态前核对安装代际。超时不重放写请求；文件系统调用不可强制回滚，界面应重新读取权威状态。
- 不上传诊断。用户主动导出仅包含版本/ABI、扩展数量、预定义状态及错误码，不包含网页、扩展标识或内容、站点模式、设备型号、账号、Cookie、外部 URI 或令牌。管理频道不传脚本、网页请求和运行时持久化值，也不会扩大 DevTools 或其他应用的权限。

## Phase 1 独立 Runtime

- 安装和存储需要调用方提供私有路径与单一运行时所有者。注册表使用有界本地快照与原子替换，不在磁盘解压不可信路径。未签名 ZIP / Unpacked 的 Manifest 公钥只用于派生 ID，不能认证发布者。
- 只有已启用且由可信 Host 关联到文档的隔离端点能发请求。实际存储命令还需 `storage` 授权；顶层 RPC JSON 不接受任何身份字段。停用和更新即时撤销 Kotlin 端旧租约；卸载先停用再清理存储。物理停止仍在执行的代码需 Host 支持，不等于撤销 RPC。
- `node:vm` 仅分隔本项目 fixture 的 JS 全局，不是 Node 沙箱；禁止用该测试 Host 执行未知扩展。测试中的 MAIN 负例不是 Android 来源认证的证据。Phase 1 当时的 APK 没有新增调试监听、私有调试会话、网页或 IPC 入口；Phase 1.5 的管理 IPC 不进入 Runtime。

## Phase 0.5 实验新增边界

- 只有带 `-PcemHostLabToken` 的 Debug APK 能进入 Java 执行实验；默认 Debug 和 Release 的 token 均为空。此开关不是扩展认证机制，不生成网页可用的特权接口。固定脚本在调用前再次核对 RFH 的已提交夹具 URL、普通模式、对象归属及主线程；renderer 内也复核完整 URL 和夹具状态。输出只含固定枚举，不记录 JS 原始回调字符串或宿主 ID。观察、待处理调用与执行次数均有界，超时停用。
- ADB CDP 只在独占开发机/测试设备使用，必须使用 Chrome 自带的授权路径。在一次性 OTR 中只连接刚建的测试 target，不枚举既有页面。临时 PC loopback 转发仍是**本机完整浏览器调试权限**，不是网页或应用认证；关闭连接并撤销正反向转发，禁止作为模块传输。APK 不监听、不转发也不启停 DevToolsServer。
- 夹具 DOM 事件与属性只测时序或隔离，不认证扩展身份；真实 Java 回调也不等于任意异步可信消息。离线 RPC 权限门的通过不能代替对 `Runtime.bindingCalled`、Frame/Document/Profile 映射和权限撤销的真实 Android 验证。

## 常规 APK / Phase 0 探针的边界

- 历史 Phase 0 的 `dev.cem.probe` 是开发探针，无导出组件、网络权限、调试服务器、网页桥、脚本执行或扩展安装功能。Phase 1.5 沿用包名，新增上文所述管理组件；Debug 签名不能作为正式发布签名。
- 由设备所有者显式启用作用域 `com.android.chrome`。模块还要求首个包和进程名都精确匹配 Stable 主进程；不会在系统服务、其他 Chrome 渠道或 renderer 中执行探针逻辑。作用域不是包签名认证：只在确认 Play 安装来源的隔离测试设备启用；不要把包名用作未来特权判据。
- 类查找用 `Class.forName(name, false, loader)`，不初始化或调用候选 Chrome 类，不扫描私有成员。v0.2 只在 Chrome 主进程对 Android 公开的 Application 启动回调注册一次性观察，保持原调用和异常行为，用同一个应用的公开 Split Context 查询已有 `chrome` Split；不扩展作用域，不保留 Application 或 Split Context。找不到源码名称时记录 `not_visible`，不尝试混淆映射。日志不记录页面 URL、账号、Cookie、网页内容或私有路径。
- v0.3 的 Tab 探针只对本次审计的版本/签名和 64 位 Stable 主进程开放，不取无痕页对象。普通页标题仅在内存内与固定测试值比较；输出只含测试枚举和进程临时编号，不持久化 Chrome 对象、标题、URL 或导航参数。计时器和事件上限都会撤掉观察。固定标题只是测量过滤条件，不是授权机制。真机夹具的 HTTP 只绑定电脑 loopback，用单个 ADB reverse 到手机 loopback，结束撤销。
- 桌面 CDP 实验仅控制自己启动的临时 Profile 和两个 loopback origin。调试端口是随机的 loopback 端口，不是应用级认证；同机进程仍有可能访问。不得指向日用 Profile，不移植该端口到 Android 模块，不用于共享/远程环境。测试负例只用无业务含义的固定字符串。
- APK/Split 视为不可信数据，不安装或运行它们来做静态审计。APK 签名校验与证书指纹是不同证据；来源仍需用可信 Play 设备或独立可信指纹链确认。不要公开 APK、含设备路径的报告或未清洗的系统日志。

## 实现前的放行条件

1. **身份以宿主绑定为准。** 扩展 ID、标签页、frame、文档实例及 Profile/无痕不能由 JS 请求体自证。绑定必须有宿主侧原始上下文映射，并在导航、跨进程 frame 迁移、renderer 崩溃、卸载和权限撤销时失效；拒绝未知、过期和无法唯一映射的上下文。任何 page-world 桥不得直达特权 RPC。
2. **权限每次调用检查。** API 能力、当前用户授权、host 权限、目标文档、来源和 Profile 均校验；默认拒绝。设计请求体与响应大小、频率、超时及并发限制；禁止把任意 JS、路径、Intent、反射及网络代理直接交给扩展。
3. **隔离与 origin 是两回事。** Isolated World 隔离 JS 全局，不隔离 DOM、布局、用户操作或页面事件，不赋予 `chrome-extension://` origin、CSP、跨域权限或独立存储。扩展页面、远程代码限制、CSP 和可访问资源不得用网页 origin 的替身冒充。
4. **不削弱 Chrome。** 不关闭沙箱或站点隔离，不全局放宽 CORS/CSP，不转发 Chrome 的完整调试权限，不访问日用 Profile，不移植未证实为兼容的 Chromium 私有 ABI。宿主能力不完整时显式禁用该功能，而不是放大权限。
5. **安装器按不可信内容处理。** 离线确认 CRX3 容器、签名及 ID 绑定，拒绝错误签名、路径穿越、符号链接、超额解压和重复/冲突路径。Unpacked、开发 ZIP 与可信签名 CRX 明确分组；更新需验证同一发布身份、权限差异并支持回退。

## 拒绝测试

必须至少覆盖：主世界伪造 `extensionId` 或 `frameId`；导航后重放；OOPIF/同源子 frame 越权、跨扩展与无痕数据泄漏；卸载与权限撤销后的请求；被网页伪造的 DOM 事件；损坏或超额的安装包；Chrome 更新后禁用宿主适配器。桌面测试只包含其中一小部分，不能替代 Android 验收。
