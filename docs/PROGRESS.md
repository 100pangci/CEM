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
