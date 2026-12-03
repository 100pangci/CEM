# CEM — Android Chrome 扩展兼容性研究

目标是在不替换 Chrome APK、不降低浏览器安全机制的前提下，在原版 Android Chrome 上实现 WebExtensions。**Phase 3.2 开发中：正式 Runtime API 集成、受限 QuickJS 模块 Worker 与 Adaptive Host 缓存身份继续推进；原版 Android Chrome 中运行第三方扩展尚未放行。** 安装或启用扩展不等于在网页中运行。Play Chrome `158.0.8127.107` 的菜单入口与认证 IPC 已在真机验证；扩展执行仍保持关闭。见 [公共架构契约](docs/PHASE3_CONTRACTS.md)、[Phase 3.2 集成记录](docs/evidence/phase32-runtime-integration.md)、[适配说明](docs/evidence/phase31-adapter.md) 与 [官方扩展样本清单](docs/evidence/phase30-sample-inventory.json)。

独立 JVM + Node 测试 Host 使用 Manifest 驱动仓库自带的 MV3 夹具，覆盖本地安装、调度、`runtime.id` / `getManifest()`、`storage.local` 和撤销。测试 Host 不连接 Chrome，且只用于受信任夹具。详见 [Phase 1 证据](docs/evidence/phase1-runtime.md)。

- Android 17 / Play Chrome `158.0.8127.42` ARM64：真实 RFH Java 调用、返回值和单个固定隔离 World 已用本地夹具验证。
- Android 官方 USB ADB CDP：一次性无痕上下文的已接管顶层页面通过首脚本测试；不是 APK 内传输。生产能力保持关闭。详见[实测](docs/FEASIBILITY.md)及[复现命令](docs/DEVICE_TEST.md)。

- [源码研究](docs/RESEARCH.md) · [可行性及实测](docs/FEASIBILITY.md) · [架构](docs/ARCHITECTURE.md)
- [当前进度](docs/PROGRESS.md) · [兼容性](docs/COMPATIBILITY.md) · [路线图](docs/ROADMAP.md) · [安全边界](docs/SECURITY.md) · [真机操作](docs/DEVICE_TEST.md)

## 安装与管理扩展

1. 安装下方路径的 Debug APK。在 LSPosed 中启用 CEM 的 Google Chrome Stable 作用域，重启 Chrome。在受支持的构建上，打开 Chrome 三点菜单，进入 **扩展程序 → 安装**。
2. 可先在 Chrome 打开官方商店详情，再打开安装界面自动填入该扩展的 ID。也可以在安装界面粘贴详情链接或输入 ID。点击 **获取并预览**，查看来源、版本、站点范围和权限后，在同一个 Chrome 窗口中 **确认安装**。商店包保存到 CEM 安装库，新装默认停用。网页上的官方安装按钮和 Chrome 扩展运行时尚未接通。
3. 启动器中的 **CEM** 提供 ZIP、签名 CRX3 和含根目录 `manifest.json` 的 Unpacked 文件夹导入，以及已安装扩展的手动更新。独立管理不需要 LSPosed。Android 分享只预填草稿。手动商店更新仍需确认，并重新验证发布证明、开发者身份和版本。

宿主适配范围、验收证据和失败边界见 [兼容性](docs/COMPATIBILITY.md)、[真机操作](docs/DEVICE_TEST.md) 和 [Phase 2 真机证据](docs/evidence/phase2-first-slice.md)。无痕、扩展 Popup、后台与生产 JS/RPC 不对外提供。

## 本地工作入口

需要 JDK 21、Android SDK Platform 36、Build Tools 36、NDK `28.2.13676358`、CMake `3.22.1`，以及用于 Runtime 夹具的 Node.js 24。将 `JAVA_HOME`、`ANDROID_HOME` 指向已有工具链。Windows Git Bash / Linux：

```sh
./gradlew --no-daemon -Pkotlin.compiler.execution.strategy=in-process assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug
python -I tools/verify_native_sources.py --check
python -I tools/generate_schema_inventory.py verify
python -I tools/generate_schema_inventory.py generate --check
python -I tools/test_generate_schema_inventory.py -v
python -I tools/test_chrome_adapter.py -v
python -I tools/verify_worker_sources.py --check
node tests/content-api-test.mjs
```

`testDebugUnitTest` 同时生成 `app/build/reports/cem/compatibility.json`，用固定 Chromium Schema、Capability Registry 和 Runtime 实际注册路由生成本地 API 兼容报告。真实商店包安装回归默认跳过，按 `OfficialCrxInstallTest` 文档显式提供本地 CRX 路径后才运行，不下载、不入库。

Windows PowerShell 用 `./gradlew.bat`。默认构建为 v0.8.0，Debug APK 生成在 `app/build/outputs/apk/debug/app-debug.apk`。Java 和同进程 CDP 实验各需单独构建显式开启；日常使用选默认构建。仓库只保留源码和脱敏后的实测证据；`artifacts/` 下的原始报告及 APK 仅留本地。

独立桌面协议验证（Node.js 24+；仅启动临时 Profile，不连接日用 Chrome）：

```sh
node tests/desktop-cdp.mjs '/path/to/chrome'
```

退出 0 仅表示固定断言通过；JSON 的 `directPopup.passed` 在同源直开弹窗实测中仍为 `false`。跨源对照通过；见[首导航证据](docs/evidence/phase05-desktop-popup-first-navigation-win32.json)。

本项目不分发 Chrome APK；用专用测试设备上可信渠道安装的 Chrome 采集目标 APK。审计及设备步骤见 [DEVICE_TEST.md](docs/DEVICE_TEST.md)。
