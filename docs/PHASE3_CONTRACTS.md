# Phase 3.0 公共架构契约

本文定义并行模块共用的数据所有权、身份、权限、能力和后端边界。新增模块可以落在现有 `app` Gradle 工程的逻辑包中，不为目录完整度额外拆 Gradle Module。

## 权威所有者

- **安装与扩展目录**：`ManagerRepository` 是用户安装、启停、更新、撤销、卸载的唯一写入入口；`InstallationStore` 是文件化安装快照的持久化所有者。运行时可缓存不可变快照，但缓存不是第二份注册表。
- **配置与授权**：统一 Permission Manager 维护按扩展、Profile、安装代际分区的授权记录。各 API 不自建权限判断或持久化。
- **资源**：Extension Resource Manager 只通过安装记录中的不可变快照句柄读取资源；资源 URL 本身不产生权限。
- **存储**：每个扩展的 `storage.local` 仍由单一 CEM 持久化所有者处理。Context 只通过带身份的 API 调用读写；扩展更新保留数据，卸载清理。
- **宿主观察**：Host Backend 是 Profile、Target、Frame、Document、ExecutionContext 与生命周期证据的唯一来源。Runtime IPC 请求体不得接受网页或扩展自报身份。

## 身份模型

所有键均为不可变值对象，不以 URL、标题、指针地址、进程本地计数或裸数字 ID 代替身份：

- `ExtensionKey = (extensionId)`；
- `InstallGeneration = 单调递增代际`，更新、重新安装、撤权及卸载会使旧运行租约失效；
- `ProfileKey` 区分普通 Profile 与独立 OTR Profile；
- `TargetKey`、`FrameKey`、`DocumentKey`、`ExecutionContextKey` 由可信 Host 绑定，并包含所需的 Browser/Host 会话代际；
- `ExecutionContextLease = (extension, installGeneration, profile, target, frame, document, context, world, expiry, revocation)`，只可由经过验证的 Host 入口签发，调用时重新核对状态。

导航、Document 替换、Frame 迁移、renderer 崩溃、Profile 关闭、安装代际变化和权限撤销均须让相关旧身份/租约拒绝后续调用。Host 无法证明某项身份时，该场景不提供特权执行。

## Capability Registry

能力项是稳定 ID，描述包括实现状态、宿主状态、Chrome 构建适配、依赖、场景、证据和限制。状态至少包含 `NOT_IMPLEMENTED`、`IMPLEMENTED`、`HOST_UNAVAILABLE`、`EXPERIMENTAL`、`VERIFIED`、`UNSUPPORTED`；实现代码存在不得自动提升为 `VERIFIED`。

每次调用声明所需能力集、执行场景与证据版本，由 Registry 逐项评估。撤销全局 `productionExecutionReady` 总闸，不删除每个能力本身要求的身份和权限检查。CDP、Java 与 Native 后端可组合，但每个后端只为自己真实支持并验证的场景声明能力。

## 特权 API 调用契约

一个 API 调用只能从可信绑定的 `ExecutionContextLease` 构造上下文，内部顺序为：

1. 校验租约有效、扩展已启用且安装代际匹配；
2. 从统一 Permission Manager 校验 Manifest 请求、用户授权、当前 Profile/站点及 activeTab 等短期授权；
3. 从 Capability Registry 校验该方法和场景的宿主能力；
4. 执行参数/资源范围校验，并调用显式注册的真实 handler；
5. 以兼容的错误、Promise/Callback 和事件语义返回结果。

缺少权限或宿主实现时返回明确错误，不返回成功占位值。单个 API Handler 不可绕过统一门禁。安装合法性、兼容评估、用户启用和当前可执行性分别建模；缺少 API 不应自动破坏合法安装。

## Host 与 IPC 契约

- Host Adapter 输出可信身份和生命周期事件，并暴露按能力划分的 `ExecutionBackend`、`ResourceBackend`、`RequestBackend`、`WorkerExecutionBackend` 或 `ExtensionPageBackend`。
- 适配器解析以完整构建身份（包、版本名/码、签名证书、ABI、SDK、Split 加载器）为键，并分别报告 `host`、`menu`、`execution` 三个状态。`adapterEvidence` 只表示锚点证据等级（`VERIFIED`/`AUDITED`/`NONE`），`cacheState` 只表示本次解析的 `MISS`/`HIT`/`BYPASS`；三者不得互相推导。
- 原生执行状态当前只能是 `GATED` 或 `UNAVAILABLE`。宿主结构或菜单结构匹配不构成执行许可，执行许可仍由 Capability Registry 和独立验收决定。
- Backend 方法必须携带上述不可伪造的内部身份对象；跨进程编码采用受限 schema，解码端依据认证会话重建身份，不信任调用方字段。
- CDP Transport 只提供传输与协议能力。只有已授权且经 Host 建立 Target/Document 归属的调用方才可使用，CDP 不自动获得普通扩展权限。
- Manager IPC 只负责控制面；网页/扩展 Runtime IPC 是独立权限边界。二者不混用身份或传输授权。

## 安装快照与代际

安装快照不可变并由文件支持。导入时对包、路径、条目、展开字节、压缩比和可用磁盘空间施加有界限制；将文件写入暂存后校验资源哈希，再通过原子目录/索引提交。每个资源读取绑定扩展 ID 与安装代际。失败保留旧代际，启动恢复清理未提交暂存；旧快照仅在活跃读取释放后回收。schema 迁移保留旧用户安装与授权数据，可回滚到上一个可识别代际。

## 消息与事件契约

Event Router 和 Message Service 使用统一的扩展、Profile、Document、Frame、Context 与安装代际寻址。底层发送由 Host 提供的受限 Transport 注入；不得把 CDP 作为唯一传输。投递前校验租约和权限，导航、停用、更新、撤权及卸载时清理监听器、Port、排队消息和旧 Context。异步响应必须有明确超时和来源身份，未监听或失效时按 API 语义返回错误。

## 状态分层

`IMPLEMENTED` 描述 CEM 业务代码；`HOST_UNAVAILABLE` 描述当前宿主无法提供；`EXPERIMENTAL` 描述可运行但未达生产证据；`VERIFIED` 必须附具体 Chrome 版本、ABI、场景和可复核证据。独立 JVM/可信测试 Host、Android 集成、真实 Chrome 扩展的结果分别记录，不相互推导。
