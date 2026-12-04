# 架构：扩展平台与宿主能力分层

## Phase 4.0：用户脚本管理面与执行边界

- `ManagerRepository` 是 `UserScriptsRegistry` 的唯一生产所有者，数据位于 CEM 私有 no-backup 目录。`RuntimeApiModule` 注册七个声明过的管理方法；所有方法都经过可信上下文门控、Dispatcher grant 检查和实时安装授权复核。内容脚本不能借用扩展 Worker/页面的管理权限。
- 注册状态按扩展 ID 持久化，因此扩展升级可保留注册数据；卸载流程在禁用和清理扩展 storage 后 purge。Runtime close 只丢弃内存状态，不删除持久记录。
- 安装授权中的 `userScripts` 仅允许调用已实现的注册/查询/配置方法。`execute` 不存在，普通 Chrome 文档身份、用户脚本阶段调度、`USER_SCRIPT` 专属隔离世界及按站点用户授权仍未实现。不得把持久化成功解释成脚本已注入。
- Debug 的 `cemQuickJsWorker=true` opt-in 将 Worker backend 接到私有 Android `isolatedProcess` Service；Release 和默认构建继续使用 unavailable backend。宿主只通过 Messenger 传递 Worker 命令，并将已提交安装快照编码为有界 archive，经只读 `SharedMemory` 交给服务。服务核对 Binder 调用 UID、独立 Linux UID 和自身无 INTERNET 权限；模块解析仅读取内存快照，不访问扩展路径或宿主文件系统。
- 隔离 Worker 的 ARM64 smoke 已从 CEM 自有已提交 ZIP 夹具快照经 `InstallationStore`、`InstalledWorkerSourceResolver`、`WorkerPlatform` 和 `ExtensionRuntime` 调度模块事件成功。它仍没有 `chrome.*` API RPC、Worker API 事件绑定或 Chrome 页面执行链，不能作为第三方 MV3 Worker 可用证据。
- 安装库与用户脚本状态写盘采用临时文件、同步写入和 `ATOMIC_MOVE`；不支持原子移动时返回失败，保留旧提交，不降级为普通替换。
- `BrowserIdentitySource` 定义未来受验证的浏览器后端须提供的联合证据：真实 WebContents 归属、稳定 Profile 分区、已附加的 Target/Session、已提交 Frame/Document、文档激活代际，以及某一安装代际的独立执行世界。`AttestedBrowserExecution` 将这组证据映射到 Runtime 的不透明文档/上下文句柄，在阶段调度及 RPC 前重验；失活、分离、换文档、上下文变化或断线时撤销。调度阶段还要由来源按实际时序独立确认。
- 适配器默认拒绝，需要固定构建与场景的生产能力证据；当前只由 JVM 夹具使用，不从管理 IPC 接收身份断言，也不接入 Play Chrome。后端仍须证明来源独立可信，并将实际浏览器执行及失效串行化到精确 context。Runtime 调度计划本身不能授权浏览器执行。
- 当前实现、验证和阻塞项见 [Phase 4.0 Runtime API 与真机 smoke 记录](evidence/phase40-runtime-api.md)及 [Play Chrome 宿主验收](evidence/phase40-chrome-acceptance.md)。本批没有提供普通 Chrome 执行、网络拦截或第三方扩展可用性证据。

## Phase 3.0：独立平台与宿主接入并行

- [公共架构契约](PHASE3_CONTRACTS.md)定义管理进程的数据所有权，以及安装身份、授权、资源和宿主证据的边界。`contract/` 已共享 Runtime 与 RPC 身份；Java 观察仍保留不同类型，避免把浏览器对象的观测标识实际当成授权凭据。
- Runtime IPC 单独版本化；文档地址含 Session、Profile、Frame 和 Document。同一文档同一扩展的不同注入阶段复用端点 token。稳定 Profile 分区尚没有可信 Android 映射，管理进程不会把旧的共享存储分区交给第一个来报到的 Profile；旧数据保留。
- Capability Registry 按操作、依赖和场景协商；生产协商要求精确 Chrome 构建、场景和证据。管理端给本地已存在的实现标注 `IMPLEMENTED`，不将其推广为 Host 支持。
- API 分发器仅接受 Runtime 已校验的上下文，使用已注册 handler 和授权表。独立消息与资源授权模块不拥有浏览器连接；不能以其独立测试替代真实 Origin、IPC 或 Chrome 运行时绑定。
- 安装快照是文件化不可变对象。新格式 CEMSNAP2 对每个条目保存 SHA-256，读取时按偏移、长度校验后才返回；旧 CEMSNAP1 继续按 CRC 读取。新导入严格使用安装兼容清单解析；旧解析回退只用于已有的旧格式快照。
- 独立模块按数据所有权分层：`runtime/api`（已注册 Dispatcher 与生成声明）、`runtime/permissions`、`runtime/messaging`（内部 Request/Port，不含 Transport）、`runtime/worker`（可注入后端的生命周期状态机）、`runtime/resource`（逻辑扩展路径）、`network/dnr`（结构化请求的规则引擎）。它们都不创建线程、不打开套接字、不读取 Chrome 或 Android 状态；宿主必须提供可信输入并自行执行结果。
- `CompatibilityReportTest` 将正式注册的 Runtime 路由、Capability Registry 和固定 Schema 交叉核对，生成 `compatibility.json` 作为构建产物。该报告是 Dispatcher 事实，不代表 Chrome 可执行。
- `tools/generate_schema_inventory.py` 从固定 Chromium revision 的 JSON/WebIDL 与 feature 文件生成 catalog、TypeScript 声明和 Kotlin 元数据；所有条目为 `DECLARED_NOT_IMPLEMENTED`，生成结果与固定输入一同校验。

## Phase 2：签名安装与独立执行实验

- `ManagerRepository` 仍是注册表和存储的唯一写入方。SAF 文件按内容识别 CRX3；商店入口只把经过验证的扩展 ID 交给固定官方分发客户端。不从 Manifest 的 `update_url` 选服务器，也不把 CRX 先降级成无签名 ZIP。
- Chrome 的原生扩展面板提供商店安装界面。用户在官方详情页打开面板时，从经过审计的顶层标签 URL 解析扩展 ID 并预填。经认证的 Binder 会话以短调用开始下载、查看预览、确认或取消。下载异步执行，预览与会话和请求关联，确认使用仓库中的同一签名快照。Chrome 只接收预览元数据。
- 验签后的 ZIP 字节使用既有的有界逻辑路径快照。schema 2 记录来源、已验证开发者的公钥指纹、包哈希及商店发布证明指纹；schema 1 继续可读，但没有历史目录/ZIP 或发布身份的区分。更新校验来源、完整开发者指纹、扩展 ID、更高版本和预览时的安装代际；确认后原子换版，不更换扩展存储分区。
- 管理写入经同一 CEM 进程的 `ExtensionRuntime` 提交、启停、撤权和卸载。Runtime 缓存安装身份、代际和清单，不常驻解压快照；更新或撤权撤销旧租约。生产位仍不提供任何已验证注入阶段，管理接线不是 Chrome 执行接线。
- `libcem_crx_id` 不链接 Chrome；其 Chromium ID 切片通过 JNI 在 CEM 进程内独立自检。它不是 CRX 签名验证器或宿主执行后端。
- 同进程传输 `ChromeLocalCdpTransport` 只连接当前进程原本已开启的固定 Chrome DevTools 抽象套接字，并核对内核 peer UID/PID；只对 WebSocket upgrade 设置 4 秒读取超时，成功升级后空闲读取无限等待。`CdpClient` 负责有界入站队列、请求关联、Session 路由和终态断开；不自动重连或重放。当前仍只由 Chrome 面板手动启动的 Debug 固定夹具调用，不接商品化 Runtime、安装快照、网页 IPC 或第三方扩展，也不改变正式版 `HostCapabilities`。正常标签页的宿主 Tab 到 CDP Target 可信绑定、文档身份及重启后的明确重建尚未完成。

## Phase 1.5：管理面与执行面分离

- `ui/` 是 Compose / Material 3 管理应用；Chrome 进程只创建原生 Android 面板，不装载 Compose UI。SAF 文件或目录内容先转为私有暂存 ZIP，逻辑路径、树深、文件数与字节数均受限，不把 URI 当路径。预览锁定读到的快照；确认后通过原有 `InstallationStore` 原子提交。
- `ChromeMenu` 在签名、完整版本、ABI 和 Android 环境门控通过后，对已审计的 Chrome Split 菜单列表插入一项，并在当前 Activity 成功插入后接管该项点击。原生列表 API 通知宿主适配器。未知构建仍可使用独立管理 App。
- `ManagerRepository` 在 CEM 主进程独占扩展注册表和持久化存储。Chrome 端只缓存启用数量、列表元数据与会话状态；不打开第二套注册表、不读写扩展文件和存储。卸载先禁用，再清理分区存储和快照。撤销 `storage` 权限保留已有数据，但改变代际。
- 管理 IPC 是 `HostProvider.call` 的有限控制协议。Chrome 端用 libxposed 的模块 `ApplicationInfo` 验证 provider 包名、UID 和 APK 来源；服务端以 Binder UID/PID、稳定版包名及当前签名公钥认证 Chrome。一个注册会话以 Binder 回调句柄关联，死亡后清除连接状态，恢复时重新认证与注册。目录变化发受控回调；商店下载期间由打开的安装界面定时查询预览状态。Chrome 面板读取分页列表、按安装代际切换启停，并将商店安装交给同一所有者。分页携带目录代际摘要，目录变化时拒绝混合快照，客户端最多重读一次，不自动重试写入。
- 不传输脚本、存储、文档、任意 JS 或 CDP 命令。管理 IPC 连接不是执行通道。部署前须单独建立独立 World、可信 Document/ExecutionContext 映射、受限 RPC，并把命令路由回现有单一所有者。

## Phase 0.5 的实现边界

- `host/Chrome158Bindings` 封存指定 APK 反射签名；`Chrome158Host` 通过主线程既有代理回调关联 Tab / WebContents / Profile / RFH；`JavaExecutionLab` 仅有内置夹具调用。目标 APK 的二参数包装方法在 DEX 中固定 world 4，但该 world 不是私有命名空间，也不能构造 Document 身份。v0.3 只读回归保留，opt-in Debug 不重复注册两套生命周期 Hook。
- `HostContract` 将模块映射键（Browser 会话 UUID、Profile 分区、Tab 代际、WebContents 代际）与宿主 Tab ID、RFH `(childId,routingId)` 区分。进程重启清空模块映射；RFH 不是逻辑 frame 或文档。Java 路线不构造 `DocumentKey` 或 `ExecutionContextKey`；每次观测切换的失效标记只用于拒绝晚回调。URL、标题、指针和计数都不用作文档身份。
- 回调类型区分 `TabObserved` 和 `TabCreated`、`NavigationFinished` 和 `NavigationCommitted`、`PrimaryPageChanged` 和 `DocumentCreated`。标题只触发固定夹具；生产 `HostCapabilities` 为空，不把实验报告转为扩展授权。BFCache / prerender 激活与销毁应由可信的宿主标识或受授权 CDP 会话驱动，再分别复验。
- `bridge/cdp` 只依赖已授权的抽象传输，按请求 ID 和 session 路由；超时、取消、detach 或断连清理，队列按帧数和累计字符限制。断连是终态，恢复必须由调用方重验身份并新建连接，不自动重放。PC 端 CDP 测试脚本独立，不进入 APK。`bridge/rpc` 只允许由可信入口签发并撤销的上下文租约调用无副作用的 fixture echo；与真实 Chrome session/frame/document 的发证尚未接通。

## Phase 0 保留实现

- Phase 0 的 `app/` 是最小探针 APK，无 Activity、Compose、Service 或 JNI。现代 libxposed 入口仍由 `META-INF/xposed` 声明。
- `ChromeModule`：处理 API 102 生命周期、进程/包范围和探针。启动时一次性观察 `Instrumentation.callApplicationOnCreate`，先交回原调用，再用 `Application.createContextForSplit("chrome")` 检查 Split 的 ClassLoader，然后解除启动观察。
- `ChromeHostProbe` / `TabLifecycleProbe`：宿主相关逻辑。v0.3 按审计版本及签名启用 `TabImpl.show`、`WebContentsObserverProxy.titleWasSet` 和主框架导航结束的观察；进程内临时编号用于对照夹具的对象身份，不是运行时 Tab 或文档 ID。最多关联 8 个弱引用，90 秒或 32 条夹具事件后解除观察。
- `tests/desktop-cdp.mjs`：启动临时桌面 Chrome；用独立的测试 HTML 实际观测首个页面脚本的执行结果。脚本直接读取两个 MV3 fixture 的 JS，不读取 Manifest 来驱动调度，不调用 Android 模块。桌面 CDP 不进入 APK。
- `tools/`：离线证据采集，不参与模块运行。

## Phase 1：与 Android 宿主分离的 Runtime

- `runtime/manifest` 在构建 JSON 树前拒绝重复（含转义等价）键和过深嵌套。原 `UnpackedManifestReader` 仍只用于受控目录中的 Manifest 读取，不能独立作为目录并发置换的安全边界。
- `runtime/install` 的本地安装是模块私有快照，不保留外部目录或 ZIP 文件的活引用。更新按安装 ID 显式指定并轮换 revision；声明权限与授权分开。本地 `key` 可用于 ID 派生，不是签名验证。
- `ExtensionRuntime` 只接受可信 Host 的文档观察和准确阶段。基于 Manifest 的 `matches` / `exclude_matches`、`all_frames`、`run_at` 选择脚本，按清单顺序提供至每扩展每文档的独立端点。不调度未知文档、不补过期阶段；导航、禁用、更新、卸载和 session 关闭使旧端点失效。
- RPC 请求只包含有限方法和参数。调度计划自身不授予权限；可信 Host 绑定匹配 session、frame、document 的独立执行上下文后才签发租约，每次请求仍验证来源与安装授权。永久存储使用独立的稳定 Profile UUID，不是进程启动时生成的 ID。当前 Android 观察器与权限端点未接线。无痕文档默认拒绝。
- `content-api.js` 与 Host 的消息函数通过闭包绑定；测试 Host 在不同 JS 全局中执行已安装仓库夹具，验证真实 JS/Kotlin 来回，但 `node:vm` 不构成生产隔离边界。无可用后台接收方时 `runtime.sendMessage` 明确失败。

| 层 | 负责 | 不负责 |
|---|---|---|
| App / 管理层 | 模块状态、用户授权、扩展安装与日志导出；需要时引入 Compose / Material 3 | Chrome 私有类型或 Hook |
| Host Adapter | 版本/签名/能力判定；稳定输出 `ProfileKey`、`TabKey`、`FrameKey`、文档实例和导航事件；隔离世界调度 | 扩展权限规则、API 语义 |
| Bridge | 每文档 channel 生命周期、限流、请求路由、上下文身份绑定 | 从页面请求接受自报身份，转发任意宿主能力 |
| Runtime | Manifest、调度、权限、上下文、消息、存储、资源、后台运行 | DEX 符号、Chromium JNI 指针或 DevTools 细节 |
| WebExtensions | 绑定、参数验证、错误、事件、异步约定和兼容矩阵 | 假装支持未通过测试的 API |

能力按构建实测并按版本许可，不能用 Android API level 或 Chrome 大版本代替。有能力的 Host Adapter 只公布经过验证的能力；缺少 `document_start` 则不得承诺该运行时机。文档键要独立于 tab id / frame id，能力和身份需在文档销毁、导航切换与撤销后释放。模块/运行时隔离失败时拒绝执行扩展，不回落到 MAIN world。

## API Schema 方向

采用固定 Chromium 提交的 schema，优先生成类型、参数填充及 ABI 无关的测试数据。将 `_api_features.json` 和权限/Manifest 特性当作独立约束输入。schema 不是实现：回调与 Promise、错误 `lastError`、事件订阅、权限、origin 与宿主能力都需要独立实现及负例测试。首期如能过宿主门槛，只选最小 `runtime` / `storage.local` / `content_scripts`；没有向下游输出空实现或固定成功。
