# Phase 0.5 · 构建与验收记录

2026-11-29，本机 Windows 11，JDK 21 / Gradle 9.5.0 / Android Platform 36 + Build Tools 36.0.0 / Node 24.12.0。

| 检查 | 结果 |
|---|---|
| `./gradlew assembleDebug testDebugUnitTest lintDebug --console=plain` | 通过；113 项 JVM 单测（其中 19 项 CDP、50 项 RPC、39 项 Manifest），0 失败、0 跳过；Lint 0 错误、8 条警告 |
| `python -I tools/test_apk_audit.py` | 27 项通过 |
| `node --check` | 桌面与 Android CDP 夹具通过；Android Python 夹具语法通过 |
| 远端 GitHub Actions | 已知最新运行 `46230287784` 在 `sdkmanager: command not found` 失败；修复只在工作区，未推送，托管环境未重跑 |
| 默认 `app/build/outputs/apk/debug/app-debug.apk` | 构建、签名校验通过，宿主实验关闭 |
| 另行构建的 opt-in Debug APK | 构建、签名校验通过；不随仓库分发 |

[JVM RPC 负例](../../app/src/test/java/dev/cem/bridge/rpc/)用模拟可信入口覆盖 MAIN、伪造 ID、跨 session/frame/document/profile/安装、撤销、畸形、超限、重放和频控；受测处理器只有无副作用的 fixture echo。不是 Android JS↔Kotlin 的生产走通证据。Kotlin CDP 客户端以进程内假 Transport 验证相关性、取消、超时、事件、断开与有界队列；官方 ADB 证据属于独立 Node 夹具。

- [ARM64 Java](phase05-android-java-arm64.json)：来自实际安装的 opt-in 夹具构建（SHA-256 `0b8c63ce17317d60832e00ed183939bee3633bc55c5332bc55a511a1d481e9bd`）；14 个回调、7 个页面断言通过。最终集成 APK 在设备离线后重建，未再安装。无 CPU、PSS 或端到端首屏性能基线。
- [ARM64 官方 CDP](phase05-android-cdp.md)：单 World 复跑通过；双 World 复跑 USB 断开，未完成验收。设备离线后未切回默认 APK，连接后先核对本轮设备端 reverse 并回装常规 APK。
- [桌面首导航](phase05-desktop-popup-first-navigation-win32.json)：两次固定断言通过；同源直开失败，保留失败字段。跨源直开是通过的对照，不等于同源已解决。
