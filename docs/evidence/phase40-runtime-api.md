# Phase 4.0：Runtime 管理 API 与隔离真机 smoke（2026-12-03）

## 本批实现

- `RuntimeApiModule` 在 production `ManagerRepository` 中接入持久化 `UserScriptsRegistry`，状态保存在应用私有 `noBackupFilesDir/user-scripts-v1`。
- 注册 `userScripts.register`、`update`、`unregister`、`getScripts`、`configureWorld`、`getWorldConfigurations`、`resetWorldConfiguration` 七个管理方法。每次调用都检查 `userScripts` 授权和当前安装状态；管理方法只允许可信扩展上下文。权限撤销或扩展禁用会让后续操作失败。
- `userScripts.execute` 未注册。当前没有可信普通标签的 Document 身份、`USER_SCRIPT` 专属执行世界或脚本阶段调度；保存注册信息不代表脚本已执行。
- `userScripts` 纳入可请求的可执行权限集合，使安装者能显式授予这些已实现的管理方法。这个权限不开放脚本注入能力。
- 卸载时先禁用扩展、清理对应 storage，再清除用户脚本注册状态；运行时关闭只释放内存状态。安装快照与用户脚本状态文件都只接受原子重命名，文件系统不支持时失败并保留旧提交。
- Compatibility report 测试现在显式注入与 production 相同的 Registry 路由；Worker idle rate-limit 测试改用定时器加有界微任务负载，仍验证同一生产硬阈值，没有降低安全限额。
- QuickJS Debug opt-in 改用不导出的 Android `isolatedProcess` 服务，默认和 Release 仍关闭。Messenger 命令按 owner UID 检查；服务启动 Worker 前确认自身 UID 与 owner 不同且无 INTERNET 权限。宿主将已提交的源码快照编码为有版本的 `CEMW` archive，通过只读 `SharedMemory` 传递；服务只从有界内存映射解析静态模块，不接受文件系统路径。archive 上限为 2 MiB + 32 KiB，模块图最多 128 项，源码合计不超过 2 MiB。

## 验证结果

- 最新源码的 `./gradlew --no-daemon --max-workers=1 --console=plain assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug` 成功：JVM 共 593 项，0 失败、0 错误、6 跳过；Lint 30 个警告、0 错误。常规 Debug APK SHA-256：`086e4e860b785502a4c5c31537b77bafeaa016a522a9bdc65dec9582c8242be8`。
- Compatibility report：176 个上游 schema 方法、44 个有 handler 的 schema 方法、50 个注册 wire handler；七个 `userScripts` 管理方法显示 `REGISTERED`，`userScripts.execute` 显示 `NOT_REGISTERED`。报告中 Android Host 和 Chrome device verified 数仍为 0。
- Windows Debug CMake/CTest：`native/build/host` 3/3、`native/build/worker-host` 2/2。此前只含空回调的 idle timer 负载在串行环境仍未超过 16,384 次/秒阈值；增加每次定时器排入 16 个有界微任务后，限流用例在两个构建目录均通过。
- `-PcemIsolatedSmoke=true -PcemQuickJsWorker=true assembleDeviceSmoke assembleDeviceSmokeAndroidTest` 成功。目标包和测试包分别为 `dev.cem.probe.smoke`、`dev.cem.probe.smoke.test`。先前 Gradle connected 任务报告 0 tests，不计作通过；本次使用 `adb install -r -t` 覆盖隔离包，再运行 `adb shell am instrument -w -r -e verifyPages true dev.cem.probe.smoke.test/dev.cem.tests.InstallationSmoke`。
- 2026-12-04 在 Android 17 / API 37 / ARM64 真机复测，返回 `INSTRUMENTATION_CODE: -1`。输出 `nativeCrxIdSelfTest=PASSED`、`localSignedCrxPreviewCommitReloadTamper=PASSED`、`localSignedCrxLocalizedDisplay=PASSED`、`quickJsRuntimeSnapshotModuleAndEvent=PASSED`、`isolatedProcessQuickJsModuleAndEvent=PASSED`、`webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED` 和 `installationSmoke=PASSED`。隔离项覆盖直接 backend 调用，以及通过 `ExtensionRuntime` 从已提交的 ZIP 夹具快照调度模块 Worker 事件。
- 真机仅使用 CEM 自有 CRX、Worker 与页面夹具，未导入第三方扩展、未测试网络拦截，未对正式 `dev.cem.probe` 执行 instrumentation。测试前后正式 CEM 和 Play Chrome 的安装路径、版本及更新时间一致，Chrome 仍为 `158.0.8127.107` / `812710704`。本次未启动 Chrome 或操作其账号、同步及浏览数据。
- 本次实测隔离 APK SHA-256：`d4f66057c76d85bf87d5fb59b98f8c9cb46410e1b0ae0fb1f9832b12641f9042`；配套 AndroidTest APK SHA-256：`20281bcb5c44e8b235929fa6d870fb98b35746a2aa180ca0f92187bc34b757a2`。

## 尚未验收

普通 Chrome 标签仍缺少可信的 Profile/Target/Frame/Document/ExecutionContext 身份链；用户脚本注册尚无调度和执行世界。QuickJS 已通过 Android `isolatedProcess` 夹具验证，但没有完整 Chrome API RPC。DNR 尚未接入 Chrome Network Service；必须用受控服务器是否收到请求作为网络拦截验收标准。六款原样第三方扩展均未通过本批 Chrome 端到端验收，不满足 v1.0.0 候选版的功能验收条件。
