# Phase 1：独立 Runtime 与 Android 验收分开

日期：2026-11-29。基线 `be8c5e1`；没有安装 APK、修改设备转发、连接日用 Chrome 或访问日用页面。`adb devices` 未列出设备。远端最新的已完成 CI 是基线提交的 #46233921856（成功），不是本工作树的远端结果。

## 测试范围

用 JDK 21、Android SDK 36 和 Node.js 24 运行：

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
python -I tools/test_apk_audit.py -q
```

`RuntimeFixtureTest` 从仓库内现有 A/B 和新增 storage 夹具创建临时 ZIP，再通过真实 Kotlin 安装接口导入并启用。调度器只把符合 Manifest 的有序脚本交给本地 Host。Node 分开执行两个原样 A/B 文件、模拟页面首脚本及 storage 夹具；storage 请求往返 Kotlin 权限门，并在模拟 DOM 中核对结果。刷新用新的文档身份；重启步骤重开安装注册表和 storage、重建 JVM 内 Runtime 对象及 Host 会话，验证进程外持久化文件可恢复，**不等于重启 Chrome**。

| 检查 | 测试或边界 |
|---|---|
| A/B 同文档 | 模拟的页面首脚本读到两个 DOM 标记；A/B 全局不互见，MAIN 没有扩展 API。`node:vm` 不是安全沙箱，此结果不证明 Android isolated world。 |
| Storage 与状态恢复 | Promise、回调默认值、`onChanged`、`runtime.id` 和独立的 Manifest 副本；初次、刷新、重建 Runtime 分别显示 `1`、`2`、`3`；停用后旧端点拒绝，卸载后本地数据清理。 |
| RPC 负例 | MAIN、未绑定计划、错误文档、重复使用另一扩展的执行上下文、未知/旧端点、无权限、跨扩展/跨 Profile 读取、伪造身份字段、重复 RPC 字段、关闭 session。只有测试 Host 或 JVM 层对应证据。 |
| 消息 | 无接收方时返回明确错误并在回调期间设置 `lastError`；没有运行后台、成功消息接收或 Port。 |
| 时序 | Host 明确报告实际阶段，重复阶段去重，错过阶段不补注入，同文档事件不重新分配端点。测试只模拟页面生命周期，不覆盖真实 Chrome 的首次导航。 |

## 本机校验结果

- Windows 11 / JDK 21 / Node.js 24：`assembleDebug testDebugUnitTest lintDebug` 成功。JVM 共 197 项：192 通过、5 跳过、0 失败；其中 `RuntimeFixtureTest` 4/4。跳过项需要 POSIX 权限或 `SecureDirectoryStream`；Windows 上不具备安全目录句柄时拒绝 Unpacked 的路径已通过。
- APK 审计 27/27；新增 JS 和既有 CDP 脚本的语法检查通过；Lint 0 错误、8 条警告。新工作树未推送，远端 CI 未运行。

## 未验证或未实现

- APK 内 Transport、可信 Android 文档身份、真实 Android RPC、Android 多 World 复跑、真机安全负例和 Chrome 重启持久化均无新增证据。`HostCapabilities.production` 保持为空。历史单 World 见 [Phase 0.5 Android 取证](phase05-android-cdp.md)。
- 同源直开弹窗 `LocalDOMWindow` 复用仍是已知 `document_start` 缺口，没有用晚注入、强制刷新或改变断言绕过。Android OOPIF、BFCache、Prerender、renderer 重建仍未验收。
- 未做第三方扩展适配、管理 UI/IPC、成功消息与 Port、Chromium Schema 代码生成。当前没有生产 API 承诺。
- 未测 Chrome 冷启动、首屏、PSS、CPU、多标签或后台活动；测试用时不是 Chrome 性能基线。
