# Phase 2.5：执行后端首轮改动与验证

日期：2026-11-30。目标仍为未经修改的 Play Chrome `158.0.8127.42` / `812704204`、Android 17 ARM64。此记录描述 CEM 传输层与本地 CI 验证，不构成正常 Chrome 标签页扩展执行通过。

## 已完成

- `ChromeLocalCdpTransport` 仍只连接同一 Chrome 进程已有的抽象 DevTools socket，并校验 socket peer 的 UID/PID。没有发现/启动 DevTools 服务、修改浏览器设置、打开转发或扩展可用的 CDP 命令入口。
- 4 秒读取超时现在只用于 HTTP/WebSocket upgrade；upgrade 完成后设置为无限空闲读取，避免正常空闲的 CDP 连接在 4 秒后被误判断开。
- WebSocket 子集改名为 `ChromeDevToolsWebSocket`；消息帧仍受 1 MiB 上限、严格升级响应和 UTF-8 校验约束。
- 继续复用 `CdpClient`：有界入站队列、请求 ID 关联、Session 路由、取消/超时和终态断开；没有新增自动重连或命令重放。Chrome 重启后需由调用方显式建立新连接，并重新验证全部身份映射。
- 生产 `HostCapabilities` 与正常标签页执行路径保持关闭。管理 App 仍是安装库和持久化数据的唯一所有者。

## 本地验证

已执行仓库 CI 工作流中的本地步骤：

```text
assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug
python -I tools/test_apk_audit.py -v
python -I tools/verify_native_sources.py --check
python -I tools/generate_schema_inventory.py
cmake --build native/build/host --parallel
ctest --test-dir native/build/host --output-on-failure
node --check tests/desktop-cdp.mjs
node --check tests/android-cdp-lab.mjs
python -I -m py_compile tests/android-host-lab.py tests/android-lifecycle-lab.py tests/android-manager-smoke.py
```

结果：Gradle 构建成功；JVM 报告共 246 项，0 失败、0 错误、1 跳过；离线 APK 审计 27 项通过；独立 Chromium ID host CTest 1/1 通过；Schema 清单生成、Node 语法检查及 Python 编译检查通过。`app/build/outputs/apk/debug/app-debug.apk` 与 AndroidTest APK 均成功生成。以上是本地验证；本轮没有触发远端 GitHub Actions。

## 设备验证

目标设备已授权 ADB，Android API 37；Play Chrome 为 `158.0.8127.42` / `812704204`。现有 CEM `0.7.0` 管理页启动成功，界面烟测及 Shell UID 被 Provider 拒绝的检查通过；UI 显示生产 Runtime/Host 能力尚未验证。

尝试用本轮 Debug APK 更新现有 `dev.cem.probe` 时，Package Manager 返回 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（签名不匹配）。没有卸载或覆盖原有 CEM。为保留用户数据，改用 `cemIsolatedSmoke` 独立包：本地签名 CRX 预览、提交、重读、篡改拒绝及 `libcem_crx_id` JNI 自检在设备通过。测试后卸载了本轮新装的 `dev.cem.probe.smoke` 和测试 APK；原有 `dev.cem.probe` 与 Chrome 均保留，未重启 Chrome、未建立 ADB 转发。

## 未验证与下一道门槛

由于新 Debug APK 无法更新现有模块，**本轮修改后的长连接传输没有在 Chrome 进程内进行真机验证**。长时间空闲连接、Chrome 重启重建、与正常 DevTools 并存、普通 Tab 到 Target 关联，以及任何第三方扩展执行仍未验证。需使用与设备现有 CEM 相同的签名安装更新，或由用户决定如何处理签名不匹配的现有安装；不能通过卸载来默认丢弃其数据。

## 后续状态（2026-11-30）

用户随后明确允许在无法匹配签名时删除手机上的 CEM 并重装。`adb uninstall dev.cem.probe` 返回 `Success`；之后构建的 Debug APK 已生成，但 `adb install` 被 Claude Code 自动审批拦截，原因是需要明确批准对具体包 `dev.cem.probe` 的安装。没有尝试其他安装路径。该包当前未由本轮重新安装；随后原 ADB 序列号报告设备不可用，因此无法继续设备检查。Chrome 未执行卸载、替换或重启操作。新 APK 仅保留在本地构建目录。

生产接线的首要缺口仍是由可信 Host 建立并撤销 `WebContents → CDP Target → Session → Frame → Document → ExecutionContext` 关系。不能用 URL、标题、对象地址或猜测的数字 ID 授权扩展。必须先证明一个不会把任意 Target/CDP 命令暴露给扩展的绑定方法，再接入 `ExtensionRuntime` 和管理进程的脚本/存储通道。
