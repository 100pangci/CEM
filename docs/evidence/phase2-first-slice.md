# Phase 2 首批交付：固定上游、Android CRX3 与分发验证

日期：2026-11-29。目标为审计过的 Play Chrome Stable `158.0.8127.42`／`812704204`、ARM64、Android 17/API 37；vendor fingerprint 仍标记 Android 16，因此不向其他 ROM 外推。未改装 Chrome、重签、清除数据、改变 DevTools 状态、使用 Chrome 账号或新增 ADB 转发。

## 证据与判据

| 项 | 结果 |
|---|---|
| 固定源码 | Chromium tag 与设备 revision 同为 `52bdd21723d5db0c9ab11716d38feac74828cf84`。官方 `id_util.cc/.h` 与 `runtime.json` / `storage.json` 原样保留；源码、许可证与字节哈希离线检查通过。 |
| Native | Windows 独立 CMake/CTest 1 项通过；NDK 构建打包 4 ABI。ARM64 真机 `nativeCrxIdSelfTest=PASSED`，实际加载 `libcem_crx_id.so` 并调用 JNI 核对固定值/格式。未加载 Chrome native 对象；完整 Extensions Core／C++ CRX verifier 未独立构建。 |
| 本地签名 CRX3 | 真机 `localSignedCrxPreviewCommitReloadTamper=PASSED`：不提交的预览、初装禁用、持久化重读、篡改拒绝、旧安装不变。验证器采用 Kotlin 有界容器适配及平台 JCA；不是官方 C++ 验证器二进制。 |
| 官方分发请求 | 开发机使用 Google `clients2.google.com/service/update2/crx`，使用实际目标 Android 和浏览器版本参数，不使用 Chrome UA、渠道、品牌或账号。公开样本初装返回 `ok` / `1.11` / 3299 字节，同版本请求返回 `noupdate`。CRX 从响应指定的 `clients2.googleusercontent.com` 获取，SHA-256 与 offer 一致。 |
| 设备验证官方 CRX | 把上一步取得的完整未修改 CRX 作为 Android instrumentation 测试输入。`externallyDownloadedStoreCrxDeviceProofAndPrivateSnapshot=PASSED:1.11`：设备本地验证 Google 生产发布证明、开发者证明和扩展 ID；提交至临时私有快照再重读原 ID，保持禁用；测试结束删除临时快照。 |
| 设备联网安装 | 初测中，Android `netpolicy` 报告 CEM UID 为 `REJECT_ALL`，其默认 HTTPS 报 `STORE_DNS`，通过 Android 活动网络或本地代理报 `STORE_TIMEOUT`。用户授权后，在系统设置中只开启 CEM 的「允许网络访问」，复核 `REJECT_ALL` 已清除，未改 DNS 或代理。重测原有分发客户端：`publicStoreDownloadPublisherProofAndPrivateSnapshot=PASSED:1.11`、`sameVersionStoreCheck=STORE_NO_UPDATE`。安装仅使用临时私有快照，没有写入真实扩展列表。 |
| Chrome 内商店预览 | 解锁后 CEM Launcher 渲染、Shell Binder 拒绝通过。恢复 CEM 联网后，仍运行旧模块的 Chrome 首次获取被拒绝为 `IPC_OWNER_UNVERIFIED`。经用户授权重启 Chrome，打开公开样本的官方详情页，在 **扩展程序 → 安装** 自动预填扩展 ID，点获取后在 Chrome 内看到样本名称、发布签名已验证及「确认安装」。没有点击确认或写入真实扩展列表。 |
| Chrome 内运行 | 同进程 Debug 固定夹具已通过（见下文）；没有第三方扩展在原版 Android Chrome 执行通过。 |
| 官方网页边界 | 商店首页与分类页在所测 Android Chrome 重定向到 `/unsupported`。公开样本详情页可打开，网页自己的操作是“添加到桌面”，不是“添加至 Chrome”。CEM 使用 Chrome 原生菜单，不改写网页按钮。 |

## 共享 Runtime 与目标扩展：真机复验

使用非 Xposed 的 `dev.cem.probe.smoke` 独立 APK，未覆盖常规 `dev.cem.probe`，未重启 Chrome。测试仅用自身临时私有目录，未安装到用户扩展列表或运行第三方代码。

- 公开小样本 v1.11：设备从官方源下载、验签，经 `ExtensionRuntime.installPrepared` 提交并重读，初装禁用，随后启停成功。同版本请求为 `STORE_NO_UPDATE`。这是 CEM 安装后端通过，不是 Chrome 执行后端通过。
- **AdGuard**：官方原样包通过分发哈希、开发者与 Google 发布者验签后，安装预览返回 `LIMIT_EXCEEDED`。本轮未细分是哪一项 ZIP/快照资源上限。
- **Tampermonkey**：官方原样包通过分发哈希、开发者与 Google 发布者验签后，安装预览返回 `MANIFEST_REJECTED`（`UNSUPPORTED_FIELD`、`UNSUPPORTED_VALUE`）。当前严格 MV3 子集没有放宽。
- 两款均未生成预览、未提交安装，未进入浏览器功能验收。Instrumentation 的通过仅代表审计完成和安装库为空，**不代表扩展通过**。两个临时 APK 已卸载，CEM 常规 APK 路径和 Chrome 主 PID 与测试前一致。
- Runtime 接线后的常规构建：240 个 JVM 用例、0 失败、5 跳过，Lint 0 错误、15 警告；独立真机测试双 APK 构建成功。两次均无本轮残留 JVM。

## CRX3 流式验签：真机回归

压缩载荷改用有界私有文件暂存，完整验签成功后才从同一文件描述符解包；安装限制未放宽。Windows 本地 241 个用例、0 失败、5 跳过，Lint 0 错误、15 警告；常规与独立测试 APK 均构建成功，无本轮残留 JVM。

ARM64 真机的本地签名、篡改拒绝与公开小样本 v1.11 提交仍通过。AdGuard 仍为 `REJECTED:LIMIT_EXCEEDED`，Tampermonkey 仍为 `REJECTED:MANIFEST_REJECTED`。两款均未执行。两个独立测试包均已移除，Chrome 主进程未重启，常规 CEM 未覆盖。

## 快照流式重读：真机回归

现有 `CEMSNAP1` 格式不变。重读逐条检查长度、路径和条目 CRC，再核对整个主体的 CRC 和文件末尾；不再复制整份快照到内存。已解码的条目仍在内存中，解包上限不变。JVM 用例新增条目损坏、尾部损坏、截断及追加数据回归，总计 242 个、0 失败、5 跳过，Lint 通过；本轮无残留 JVM。ARM64 独立测试包的本地签名 CRX 预览、提交、重读和篡改拒绝通过，随后移除了两个测试包，没有覆盖常规 CEM 或重启 Chrome。本轮未重测两款目标扩展，没有增加 Chrome 执行能力。

## 隔离消息入口：原版 Chrome 真机通过

同进程 Debug 实验在自建的一次性目标内新增隔离消息入口：核对 CDP 会话、顶层 frame、loader、命名隔离世界和浏览器分配的上下文身份；主世界必须看不到该绑定。入口只接收本次固定测试收据，不连接安装库或扩展 API。导航、上下文销毁、重复上下文会使收据失效。常规 APK 仍不启用实验。

本地 244 个用例、0 失败、5 跳过，Lint 通过；微调发布上下文的顺序后重跑入口定向用例，通过。实验 APK 构建通过，未留下本轮 JVM。

初次部署前 ADB 断开，未触碰设备。手机重新接入后，经用户授权备份常规模块，临时更新 CEM 并重启原版 Chrome。脚本点选菜单中的扩展入口后无法唯一定位实验按钮，**没有触发实验**，不能据此判定隔离消息成功或失败。第一次重启后即刻未观察到 DevTools 套接字；恢复后可观察到，不能把启动时采样算作永久不可用。已重装原 APK 并重启 Chrome，回读 SHA-256 与备份一致；Chrome APK 路径及既有 ADB 转发配置未变，未安装第三方扩展。

2026-11-30：用户手动触发，面板显示 `PASSED`，恢复前 ADB 只读核对到同一结果。所测 Play Chrome ARM64 原版构建中，同进程套接字对端 UID/PID 核对、临时 context、首个顶层文档及重载的双 World 时序、加载后的隔离消息收据和主世界不可见检查均通过；临时 context 清理成功。这不覆盖现有标签、初始弹窗、生产 RPC、MV3 Worker 或第三方扩展。原 CEM 已按 SHA-256 核对恢复，Chrome 已重启，APK 路径、ADB 转发均未改动。

新版 Debug 夹具接入现有 `RpcPermissionGate`：只接受本次隔离世界发出的 `fixture.echo`，使用独立的一次性租约表，不接安装库。新增逻辑的 JVM 和 Lint 已通过（246 项、0 失败、5 跳过，无残留 JVM）。核对手机上安装的 APK SHA-256 与新版实验产物一致后，经 Chrome 原生菜单触发，ADB 读到 `rpc_panel_result=PASSED`。主世界看不到绑定及回复函数，权限门拒绝主世界调用，回复回到原 `uniqueContextId`，撤销租约后重放被拒绝。原 CEM 已按 SHA-256 核对恢复，Chrome 已重启，APK 路径与 ADB 转发配置未变。这是临时实验标签内的双向 RPC，不是生产扩展后端；未安装或执行 AdGuard、Tampermonkey。

## 第三方公开样本

- **Google Account Switcher: Same Tab**，ID `eilepfdjekonjieemdodnokalhncdkfi`，`1.11` / MV3。官方包 `62a3694308903e3d7f2d17c538180f53dfb3d4b8ebd4cdbb0c3a43edd1904a6b`，3299 字节。无额外声明权限，具 Google Accounts 站点的声明式 content script；未执行代码、未访问账号页面。未测扩展行为或兼容性，安装验证只覆盖上述私有快照。
- **Google Docs Offline** 官方分发返回过公开 offer，仅作为协议对照。未运行它；其较新样本需要后台、声明式资源、主机权限、国际化及未支持的 API，不列作兼容扩展。

## 构建及性能

- 常规 v0.7.0 Debug APK：`app/build/outputs/apk/debug/app-debug.apk`，30,300,730 字节（Phase 1.5 本地基线 29,408,134；增加 892,596 字节）。ARM64 `libcem_crx_id.so` 321,440 字节。实验版单独归档在 `artifacts/`，常规版不显示 CDP 按钮。
- 本地 Gradle `assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 在串行复验通过；235 个 JVM 用例，0 失败、5 跳过；Lint 0 错误、15 警告；Python APK 审计 27 个通过。一次并行 Lint 在旧 `ChromeManagerClient.kt` 中报 Kotlin FIR/UAST `Unexpected owner function: null`，串行复验通过，不把首次报错写成通过。CI 配置已更新，托管工作流未执行本改动。
- 真机未完成冷启动对照、首屏、执行延迟、PSS、CPU、多标签页/多扩展或后台性能。没有生产执行后端，不能从包体增长推断网页性能。
