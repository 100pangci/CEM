# 兼容性矩阵

术语：**通过**须附对应运行环境；**未验证**表示没有对应环境证据；**未实现**表示没有对外实现；**非目标**不做兼容承诺。源码声明不进入“通过”栏。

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
