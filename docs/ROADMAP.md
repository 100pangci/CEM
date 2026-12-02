# 里程碑与退出条件

## Phase 3.0：分层验收

1. 平台基础：统一共享身份、安装记录与权限入口；按能力和场景协商，不等待一条宿主路线完整可用。
2. 独立业务：通过真实签名样本验证安装与迁移，以及清单、Schema、Storage、消息、Worker、资源、脚本和规则引擎的模块验收；每个模块单独记载实际覆盖面。
3. 平台集成：将上层业务接入真实 Runtime、权威目录与管理诊断。接线尚缺时，独立模块仍可交付，但不记为平台集成完成。
4. Android 与原样扩展：保持浏览器的认证与隔离边界。在设备上分别记录 APK/IPC 集成、Chrome 能力验证、原样扩展安装和实际运行。当前主要宿主门槛仍是可信 Profile、Target、Document 和 ExecutionContext 关联；不是离线模块的前置条件。

## Phase 2：分阶段验收

- **2A**：优先复用锁定的 Chromium ID 切片，CRX3 签名逻辑与底层密码库分开。待完成独立 CRX 官方验证器本体、正式 schema/JS binding 生成及 Chromium GN 依赖树构建验证。
- **2B**：同进程 CDP 固定夹具已在真机通过；传输现将 4 秒读取超时限制在 WebSocket upgrade，随后保持合法空闲，断开不重放，显式新建连接才可恢复。仍只由 Debug 夹具调用。生产须先建立可信的 Tab/Profile/Frame/Document/ExecutionContext 映射和受限 RPC，再接入单一安装库与 Runtime；当前不能用 URL、标题或数字 ID 关联普通标签。未知构建仍保持禁用。Thorium M158 补丁依赖地图见 [Phase 2.5 证据](evidence/phase25-thorium-map.md)。
- **2C**：Chrome 原生菜单支持从当前官方详情页预填 ID，在 Chrome 内获取、预览和确认；仓库与独立 App 的预览和更新共用。真机已通过公开小样本的官方下载、签名预览及隔离 Runtime 提交；两款目标扩展尚未通过安装预览。大包下一步需要有界的磁盘后备快照以减少解包和重读的内存开销，而不是直接提高内存上限。自动检查、维护策略和商店网页自己的安装按钮仍未实现。
- **2D**：真实扩展运行、资源 origin、Popup、Options、MV3 Worker 和消息生命周期仍未实现。AdGuard 放行需要真实浏览器请求归属及 DNR；Tampermonkey 放行需要真实 Worker 和按站点授权的 `userScripts`。不以下载、管理启用或 Debug 脚本替代闭环。

## Phase 0：历史交付

1. 建立可复现的源码证据、构建身份和实际 APK/Split 证据之间的边界；保留失败记录。
2. 交付只读 LSPosed 探针、离线 APK 审计、独立桌面 CDP 夹具，先量出宿主能力。交付不声称安装或运行扩展。
3. 已采集并验证 Play Stable `158.0.8127.42` ARM64 的 base 和已安装的 5 个 Split。已在 ARM64 真机确认 API 102 回调、隔离 Split 加载器，并用本地 A/B 夹具验证 Tab/WebContents 实例获取、刷新和标签回切。下一步验证每个导航的文档身份边界、销毁和重建，再单独验证注入时机；仍需按 [真机操作手册](DEVICE_TEST.md) 比对 Chrome 功能基线。

退出条件：能对一个具体的 Play Stable 构建同时给出来源、版本、签名、Split、架构和首次运行探针证据。若拿不到设备或 APK，此里程碑保留为未完成，不能凭桌面替代。

## Phase 0.5：宿主原型（部分通过）

- Java RFH 固定 World 与官方 USB ADB CDP 顶层夹具已有 ARM64 真机证据；常规 APK 默认不激活实验。
- 下一道门槛是能在不开放完整调试权限的情况下获得经授权的私有 Transport，并用真实 doc/frame/session 关联上下文，测量导航、BFCache、prerender、renderer 崩溃与恢复和分区隔离。必须单独验证未接管目标的第一次导航。
- Java APK 固定 World 已确认与 Chrome 自身调用共享入口，不选作通用扩展隔离后端。若生产传输不满足约束，继续找宿主侧时序接入点，而不是修改 Chromium 安全检查。

## Phase 1：Runtime 子集已接通，Android 未放行

本轮独立于 Android 实现本地扩展快照、安装生命周期、Manifest 调度和最小 `runtime` / `storage.local`，由独立 Host 验证仓库夹具。Runtime 完整验收还缺真实消息接收方及 Port、更多 Manifest 字段、管理 UI / 经认证 IPC、真实第三方扩展验证。

Android 放行须确认受官方支持且明确授权的接入边界、可信文档身份、多隔离 World，以及宿主保护的有限双向消息。不能使用会扩宽调试服务权限的方案，也不能将已有实验、普通脚本注入或晚注入当成生产支持。

- 两个未修改 MV3 本地扩展，从解析 Manifest 到 `document_start` 实际调度；实现 `runtime` 的明确子集与 `storage.local` 的扩展/Profile 分区。用夹具页面同步读到的先后顺序验证，不只看日志。
- 页面刷新、标签切换、新标签、同源 iframe、跨站 OOPIF、renderer 重建和 Chrome 重启重复测试。对已提交、回退缓存恢复、预渲染、销毁分别定义语义，不复用过期身份。
- 扩展间互不可见，主世界无法冒用特权接口；从未启用时的 Chrome 行为、同步、无痕下载等基线对比。真机性能至少量首屏延迟、RAM、CPU、后台耗电，不用桌面 timing 推断。

## Phase 1.5：管理面先行，执行面单独放行

- **Level 1**：独立管理、SAF 安装、授权、启停、卸载和诊断已交付。精确构建的 Chrome 原生菜单与面板在 ARM64 真机通过重复打开、横屏、进程重启及启停同步。其余设备和浏览器场景仍按真机矩阵验收。
- **Level 2**：认证的管理 IPC 属控制平面；应用内 Transport、每扩展独立 World、可信生命周期和真实 RPC 仍需单独解决。先验证可靠的 `document_end` 或 `document_idle`；对不支持的 `document_start` 不补时注入。
- **Level 3**：实际 Android Chrome 由 Manifest 调度标准 MV3，存储跨刷新/重启持久、跨扩展隔离、失去权限后不能继续调用。必须用 UI 安装原样夹具，之后再固定版本验证第三方扩展。

## 之后：逐批扩展，不伪造成功

- 安装与签名：研究 CRX2，优先验证 CRX3、扩展 ID、更新、卸载、Manifest MV2/V3 与权限差异。Chrome Web Store 流程在接口与服务政策明确后研究。
- 能力拆分：CSS 与三个注入时机、`tabs`、`scripting`、`action`、`i18n`、`permissions`、`extension`；再做资源 origin/CSP、扩展页面、Background/Event Page 和 MV3 worker 事件唤醒。一项能力未通过就不发布为已支持。
- 扩展到 alarms、contextMenus、cookies、webNavigation、commands、downloads、notifications、webRequest、DNR。必须先证实 Android 宿主有正确的网络请求归属和权限钩点；CDP Fetch 不直接等价。
- 真实版本测试：Stylus、Dark Reader 起步，之后 Violentmonkey、Tampermonkey、沉浸式翻译、uBlock Origin Lite、uBlock Origin。逐项固定版本、Manifest、依赖 API、请求范围、实测结果。敏感扩展在安全负例和权限审计完成前不试。
- 版本策略：按 Chrome 渠道/完整版本、证书与 ABI 建验证矩阵；每次 Stable 升级先跑 Canary 级探针和隔离验收，失败时默认安全停用。CI 构建/静态检查/单元测试，真机另设显式发布门槛。
