# CEM — Android Chrome 扩展兼容性研究

目标是在不替换 Chrome APK、不降低浏览器安全机制的前提下，在原版 Android Chrome 上实现 WebExtensions。**Phase 1.5 提供 Android 本地扩展管理与指定 Chrome 构建的菜单适配；仍不能在原版 Android Chrome 中运行扩展。** 安装或启用扩展不等于在网页中运行。

独立 JVM + Node 测试 Host 使用 Manifest 驱动仓库自带的 MV3 夹具，覆盖本地安装、调度、`runtime.id` / `getManifest()`、`storage.local` 和撤销。测试 Host 不连接 Chrome，且只用于受信任夹具。详见 [Phase 1 证据](docs/evidence/phase1-runtime.md)。

- Android 17 / Play Chrome `158.0.8127.42` ARM64：真实 RFH Java 调用、返回值和单个固定隔离 World 已用本地夹具验证。
- Android 官方 USB ADB CDP：一次性无痕上下文的已接管顶层页面通过首脚本测试；不是 APK 内传输。生产能力保持关闭。详见[实测](docs/FEASIBILITY.md)及[复现命令](docs/DEVICE_TEST.md)。

- [源码研究](docs/RESEARCH.md) · [可行性及实测](docs/FEASIBILITY.md) · [架构](docs/ARCHITECTURE.md)
- [兼容性](docs/COMPATIBILITY.md) · [路线图](docs/ROADMAP.md) · [安全边界](docs/SECURITY.md) · [真机操作](docs/DEVICE_TEST.md)

## 安装与管理扩展

1. 安装下方路径的 Debug APK，打开启动器中的 **CEM**。管理本地扩展不需要 LSPosed。
2. 选 **安装扩展程序**，通过系统选择器选 ZIP，或选含根目录 `manifest.json` 的 Unpacked 扩展文件夹。
3. 查看 MV3 清单、站点匹配规则和权限，确认安装。新安装默认禁用。列表支持启用/禁用、更新、卸载、查看详情和撤销 `storage` 权限。扩展文件保存在 CEM 私有快照中；没有 CRX 或 Chrome Web Store 支持。
4. 如使用 Chrome 入口，在 LSPosed 中启用 CEM，只选择 Google Chrome Stable 作用域并重启 Chrome。对目标构建，三点菜单增加 **扩展程序**，打开轻量面板并可转入 CEM。若入口缺失，使用独立应用的诊断页检查宿主状态；无需降级 Chrome。

宿主适配范围、验收证据和失败边界见 [兼容性](docs/COMPATIBILITY.md)、[真机操作](docs/DEVICE_TEST.md) 和 [Android 管理面验收](docs/evidence/phase15-product.md)。无痕、扩展 Popup、后台与生产 JS/RPC 不对外提供。

## 本地工作入口

需要 JDK 21、Android SDK Platform 36、Build Tools 36，以及用于 Runtime 夹具测试的 Node.js 24。将 `JAVA_HOME`、`ANDROID_HOME` 分别指向自己的 JDK 和 SDK 目录。Windows Git Bash / Linux：

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
```

Windows PowerShell 用 `./gradlew.bat`。默认构建为 v0.6.0，仍保留历史生命周期探针；Debug APK 生成在 `app/build/outputs/apk/debug/app-debug.apk`。只有单独构建的 opt-in Debug APK 才会开启 Android Java 执行夹具。仓库只保留源码和脱敏后的实测证据；`artifacts/` 下的原始报告及 APK 仅留本地。

独立桌面协议验证（Node.js 24+；仅启动临时 Profile，不连接日用 Chrome）：

```sh
node tests/desktop-cdp.mjs '/path/to/chrome'
```

退出 0 仅表示固定断言通过；JSON 的 `directPopup.passed` 在同源直开弹窗实测中仍为 `false`。跨源对照通过；见[首导航证据](docs/evidence/phase05-desktop-popup-first-navigation-win32.json)。

本项目不分发 Chrome APK；用专用测试设备上可信渠道安装的 Chrome 采集目标 APK。审计及设备步骤见 [DEVICE_TEST.md](docs/DEVICE_TEST.md)。
