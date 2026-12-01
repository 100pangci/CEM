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
