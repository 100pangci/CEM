# Phase 2 进度（2026-11-30）

本阶段到此暂停。验收对象仍是未经修改的 Google Play Chrome `158.0.8127.42`（`812704204`），Android 17 ARM64。**CEM 的签名安装后端和临时标签的隔离 RPC 已分别验证；Chrome 生产扩展后端尚未接通。**

## 已实现并验证

| 范围 | 状态与证据 |
|---|---|
| 官方商店与安装 | Chrome 原生扩展面板可从官方详情页预填 ID、下载并显示验签预览；不接管网页自己的安装按钮。公开小样本从手机官方下载、验证 Google 发布证明，经共享 CEM Runtime 提交到临时私有库，重读和启停通过；同版本请求返回 `STORE_NO_UPDATE`。未在真实用户列表安装或运行样本。 |
| 安装安全与资源 | CRX3 在有界私有文件中流式验签，验签完成才解包；快照重读逐条检查路径、长度和校验和，不先复制整份快照。真机回归覆盖本地签名包预览、提交、重读和篡改拒绝。解包资源上限未放宽。 |
| 原版 Chrome 隔离实验 | ARM64 真机新版 `rpc_panel_result=PASSED`。仅在自建临时标签验证双 World、顶层首脚本和重载、隔离世界到 CEM 权限门的 `fixture.echo` 往返、主世界拒绝和租约撤销后拒绝重放。不访问正式安装库，也不向网页或扩展开放任意 CDP。实验后原 CEM APK 按 SHA-256 核对恢复；Chrome APK 路径和 ADB 转发配置核对无变化。 |
| 构建和本地测试 | 实验与常规 Debug APK 均构建成功；JVM 246 项，0 失败、5 跳过，Lint 通过。独立 Chromium ID 切片通过本地 CTest 与真机 JNI 自检；固定上游 Schema 不等于实现 Binding。 |

## 尚未完成

- **AdGuard**：官方原版包验签后触发安装资源上限（`LIMIT_EXCEEDED`），未生成预览；未验证实际请求拦截。须补足大包安装能力，以及按扩展与权限归属的浏览器网络规则执行（DNR）。
- **Tampermonkey（油猴）**：官方原版包验签后被严格清单校验拒绝（`MANIFEST_REJECTED:UNSUPPORTED_FIELD,UNSUPPORTED_VALUE`），未生成预览；未验证用户脚本执行。须实现所需清单功能、MV3 Worker、隔离 `userScripts` 和站点授权。
- **生产宿主**：临时标签内的 RPC 不授权普通页面，也未验证真实扩展 Origin、后台生命周期、完整 API、Popup 或 Options。现有生产能力保持关闭。官方网页直接安装与自动更新也未完成。

恢复开发时，优先验证浏览器请求层和 MV3 Worker／`userScripts` 的真实宿主能力；不再重复已通过的消息实验，也不以下载、能启用或 Debug 夹具替代验收。最终标准是在同一原版 Chrome 上，AdGuard 规则命中的请求实际被拦截，Tampermonkey 的用户脚本在匹配页面实际运行，并通过未命中／排除对照。

详见 [真机证据](evidence/phase2-first-slice.md)、[兼容性矩阵](COMPATIBILITY.md) 和 [真机操作](DEVICE_TEST.md)。APK、原始日志及未脱敏取证留在本地。
