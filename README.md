# CEM — Android Chrome 扩展兼容性研究

目标是在不替换 Chrome APK、不降低浏览器安全机制的前提下，评估在原版 Android Chrome 上实现完整 WebExtensions 的可行性。**当前仅为 Phase 0 探针，不是扩展管理器，也不能安装或运行任何扩展。**

- [源码研究](docs/RESEARCH.md) · [可行性及实测](docs/FEASIBILITY.md) · [架构](docs/ARCHITECTURE.md)
- [兼容性](docs/COMPATIBILITY.md) · [路线图](docs/ROADMAP.md) · [安全边界](docs/SECURITY.md) · [真机操作](docs/DEVICE_TEST.md)

## 本地工作入口

需要 JDK 21、Android SDK Platform 36 和 Build Tools 36。将 `JAVA_HOME`、`ANDROID_HOME` 分别指向自己的 JDK 和 SDK 目录。Windows Git Bash / Linux：

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
```

Windows PowerShell 用 `./gradlew.bat`。当前构建为 v0.3 生命周期探针，APK 生成在 `app/build/outputs/apk/debug/app-debug.apk`。仓库只保留源码和脱敏后的实测证据；`artifacts/` 下的原始报告及 APK 仅留本地。

独立桌面协议验证（Node.js 24+；仅启动临时 Profile，不连接日用 Chrome）：

```sh
node tests/desktop-cdp.mjs '/path/to/chrome'
```

退出 0 仅表示固定断言通过；另外检查 JSON 的 `directPopup.passed`。当前实测为 `false`，说明直接打开弹窗的第一次导航未满足 `document_start`。

本项目不分发 Chrome APK；用专用测试设备上可信渠道安装的 Chrome 采集目标 APK。审计及设备步骤见 [DEVICE_TEST.md](docs/DEVICE_TEST.md)。
