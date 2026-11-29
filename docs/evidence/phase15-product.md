# Phase 1.5：Android 管理面验收

环境：Windows 11 / JDK 21 / SDK 36 / Node.js 24；真机 Android 17（SDK 37）ARM64、API 102、Play Chrome Stable `158.0.8127.42` / `812704204`。测试 Debug 包 `dev.cem.probe` v0.6.0（5），未使用 Java 夹具 token。序列号、UID/PID、站点、Chrome 用户数据和设备侧文件路径不进入本记录。

## 管理 App 和 IPC

| 验收项 | 真机结果 |
|---|---|
| 独立启动 | APK 安装成功，Compose 首页可见。第一次未收到宿主报告时显示未连接；PackageManager 显示 Chrome 安装，并明确不等于连接。 |
| ZIP 安装 | 系统 SAF 打开原样 `extension-storage` ZIP；看到 MV3 `1.0`、`storage` 默认未勾选和 `document_idle`。主动勾选后确认安装，默认停用，手动打开启用开关后计数为 `1/1`。 |
| Unpacked 安装 | SAF 选择只含原样 `extension-a` 的文件夹，系统确认该目录权限；清单预览保留 `document_start`，安装后记录出现、默认停用。总计 `2/1`。 |
| 管理变更 | 安装和启用的权威状态在应用进程重建及 `adb install -r` 后保留；撤销 `storage` 后授权按钮消失，启用状态不变。通过对目标记录的显式更新，将测试 ZIP `1.0` 更新至 `1.1`，继续显示两项、一个启用。通过卸载确认移除目录夹具，列表只剩 ZIP 夹具。 |
| Chrome 注册诊断 | Chrome 实际新进程加载 API 102 模块，CEM UI 显示宿主已上报、Chrome 完整版本、Split AVAILABLE。强制结束测试 Chrome 后宿主未上报，重新启动后恢复。 |
| 调用方鉴权负例 | 真实 ADB Shell 调用 `HostProvider.list` 被拒绝：`SecurityException: CEM host caller denied`。`tests/android-manager-smoke.py` 通过。 |
| 诊断导出 | 真实系统 SAF 保存 JSON 成功，`cem.diagnostics/2` 解析通过；未包含测试扩展 ID、名称、站点匹配规则或设备型号；明确标记 Android Chrome 没有扩展运行。 |
| Chrome 原生菜单 | 初版反射误匹配继承的 `Tab`/`WebContents` 访问器，改用已审计的 DEX 描述符后冷启动达到 `ARMED`。首轮打开仍失败，因为 `ayf` 是 Chromium `ListModelBase`。改用原生 `size`、`get` 和带通知的 `add` 后，真机三点菜单报告 `INSERTED`，在 `com.android.chrome:id/app_menu_list` 看到 `CEM (1)`，点击后报告 `CLICKED` 并显示 Chrome 内原生面板。 |
| 最终菜单样式与重开 | 最终签名 Debug APK 中，中文深色显示「扩展程序 (1)」，英文浅色显示「Extensions (1)」。拼图图标跟随菜单着色，条目在原生列表顶部，重复打开仅出现一次。旋转为横屏后，英文条目仍唯一并可打开面板。Chrome 原有工具栏及新标签项保持可见，点击原生「设置」进入 Chrome 设置页。 |
| 面板与 App 同步 | Chrome 面板读到真实已安装的测试扩展和启用状态，并显示当前宿主不支持运行扩展。从面板停用后点「管理」，独立 App 打开扩展列表并显示停用。在 App 启用后回到 Chrome，重新打开三点菜单得到启用数量 `1`，面板中的开关也已启用。面板「安装」打开系统 SAF 文件选择器，取消后未写入安装记录。卸载测试扩展后，菜单不再显示数量，面板显示真实空态。 |

## 构建和校验

`./gradlew --offline --console=plain assembleDebug assembleRelease testDebugUnitTest lintDebug` 通过。JVM 测试共 223 项，218 通过、5 跳过。Lint 为 0 错误、15 警告。APK 审计测试 27 项通过，JS/Python 语法检查和 `git diff --check` 通过。

| 产物 | 签名 | SHA-256 |
|---|---|---|
| `app/build/outputs/apk/debug/app-debug.apk` | Android Debug，`apksigner verify` v2 通过，1 位签名者 | `b927e42c3b0667a895b982806986dca55760168b7cdcdae95a14520c61e05e7c` |
| `app/build/outputs/apk/release/app-release-unsigned.apk` | 未签名 | `0a638a0a8417d6dfb06dc0042f05135e9ce7c2e2ac577c4767ee5ba2fb5a1b99` |

托管 CI `46251692898` 通过的是基线提交 `690fa47`。当前工作树的验证在本地完成。真机上的本轮夹具、导出文件与临时 UI dump 已清理，ADB 正反向转发为空，主题、App 语言和旋转设置已恢复。

## 执行实验

本轮在真实 Chrome 的官方 ADB 实验中，双隔离 World、每个 World 的 binding 事件、MAIN 重放拒绝、刷新和导航后旧上下文失效已通过；详见 [执行证据](phase15-execution.md)。实验不安装扩展、不是 CEM Runtime。没有任何扩展在真实 Android Chrome 中通过 CEM 执行；生产能力和扩展 API 均不放行。

## 未验收的能力

未测不同设备/ROM、旧版 Android、定制 Chrome 渠道、跨用户或工作资料。未测试所有 Chrome 菜单路径、同步、性能压力和更新后的兼容性。没有私有 Transport、真实文档/World/RPC 的生产接线，无痕、Popup、后台、CRX 和商店未实现。
