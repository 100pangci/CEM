# 架构：先测宿主能力，再建设运行时

## 当前已实现

- `app/`：单一最小 Android 应用包；`META-INF/xposed` 声明现代 libxposed 入口。无 Activity、Compose、Service 或 JNI。当前不接管 Chrome 的功能。
- `ChromeModule`：处理 API 102 生命周期、进程/包范围和探针。启动时一次性观察 `Instrumentation.callApplicationOnCreate`，先交回原调用，再用 `Application.createContextForSplit("chrome")` 检查 Split 的 ClassLoader，然后解除启动观察。
- `ChromeHostProbe` / `TabLifecycleProbe`：宿主相关逻辑。v0.3 按审计版本及签名启用 `TabImpl.show`、`WebContentsObserverProxy.titleWasSet` 和主框架导航结束的观察；进程内临时编号用于对照夹具的对象身份，不是运行时 Tab 或文档 ID。最多关联 8 个弱引用，90 秒或 32 条夹具事件后解除观察。
- `tests/desktop-cdp.mjs`：启动临时桌面 Chrome；用独立的测试 HTML 实际观测首个页面脚本的执行结果。脚本直接读取两个 MV3 fixture 的 JS，不读取 Manifest 来驱动调度，不调用 Android 模块。桌面 CDP 不进入 APK。
- `tools/`：离线证据采集，不参与模块运行。

## Phase 1 的模块边界（未实现）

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
