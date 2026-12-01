# Phase 2.6 设备复测（2026-12-01）

## 设备与安装

- Android 17 / API 37 / ARM64。
- Chrome：`158.0.8127.42`，versionCode `812704204`。PackageManager 报告安装器为 `com.android.vending`；这只是安装来源线索，不是签名认证。
- CEM Debug APK：`dev.cem.probe`，versionName `0.7.0`、versionCode `6`。设备原有包与本地开发 APK 的签名不同；经用户明确要求后卸载旧包并安装本轮 APK。旧 CEM 私有数据随卸载清除。Chrome APK、数据和设置未改动。

## Host 与菜单

- `tests/android-manager-smoke.py` 通过：CEM 启动界面正常显示；Shell UID 对 Host Provider 的调用收到明确拒绝；Chrome 未被该烟测触碰。
- 经用户确认已保存页面输入后重启 Chrome。LSPosed 日志确认新安装的 `dev.cem.probe` 在 `com.android.chrome` 主进程加载：API 102、`scope=stable_browser`、Chrome split 可用、菜单 Adapter `ARMED`。四个 Chrome split 类检查在 package class loader 中不可见，在 Chrome split class loader 中可链接。Native startup hook 已按预期移除。
- CEM 诊断页报告 Host 已上报：API `102`，Chrome `158.0.8127.42` / `812704204`，Split `AVAILABLE`，Adapter `CHROME_158`，Menu `ARMED`，无宿主错误。
- 打开 Chrome 溢出菜单中的“扩展程序”后，CEM 面板成功显示；面板提示“未安装扩展。当前宿主不支持运行扩展。”本轮没有向设备安装测试扩展。

## 执行边界

- 重装清除了旧 CEM 私有数据，因此面板显示 0 个扩展。
- 当前生产 `HostCapabilities` 仍为空；Host 诊断明确将生产 Runtime 和注入时序列为未验证。
- 新增 `ChromeManagerClient` Runtime IPC 方法目前只有定义，没有 Chrome Host Adapter 调用点；普通 Tab → Target → Document → ExecutionContext 可信关联仍未建立。标准 MV3 页面脚本、Storage 持久化、跨扩展隔离和撤权均未在普通 Chrome 标签中验收。
- 同版本 Java/Dex 身份审计见[Phase 2.5 身份关联审计](phase25-identity-audit.md)。菜单、Host 注册和 class loader 检查不替代真实扩展执行判据。
