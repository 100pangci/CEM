# Phase 3.1 真机验收记录（2026-12-03）

设备：Android API 37，ARM64，单台已授权设备。系统 Chrome 由 Play 提供并保持原版。

## 构建与设备

| 项 | 值 |
|---|---|
| Chrome | `158.0.8127.107` / `812710704`（Play Stable） |
| CEM（升级前） | `0.7.0` / 6 |
| CEM（升级后） | `0.8.0` / 7，同签名覆盖安装 |
| APK | `app/build/outputs/apk/debug/app-debug.apk`，含 `libcem_worker.so` 四个 ABI |

## 安装数据保留

覆盖安装前后，对同一设备的四份文件计算 SHA-256，摘要完全一致：

```
0a9c1f99fe7a0b241c115a3a4bd8121fef8d415787b1f3b38dbaa400ec2c169f  extensions/bgnkhhnnamicmpeenaelnjfhikgbkllg/state.json
c3cafa6b21ff7bd89636fa816c561eabf5cd8623c50f3c205cbf3f65d5d0dcd1  extensions/dhdgffkkebhmkfjojejmpbldmpobfkfo/state.json
886aa62111a06d6898be9e8d92b58791bc8d1a81a754f1a7bcb923bffc27fcc8  extensions/bgnkhhnnamicmpeenaelnjfhikgbkllg/snapshot-1.snap
f48f9bce77af480b605789f640f8f9ac4c5079376f28ff765db7460e6c78789d  extensions/dhdgffkkebhmkfjojejmpbldmpobfkfo/snapshot-1.snap
```

升级后 CEM 扩展页显示 AdGuard 广告拦截器 `5.6.2.9` 与篡改猴 `5.5.1`，均为 Chrome 应用商店来源，中文名称由快照内 `_locales` 解析。`local-storage-v1` 在升级前后均为空。

## Chrome 菜单与认证 IPC

冷启动 Chrome 后运行只读 UI 烟测，结果：

```json
{"menuEntry": true, "panel": true, "previouslyInstalledSampleRows": true,
 "permissionConfirmation": true, "storeEntry": true,
 "actualStoreRequest": false, "modifiedExtensionState": false}
```

- 三点菜单出现 CEM 扩展入口，面板通过认证 IPC 读到两份既有安装。
- 权限确认对话框可打开，未保存任何修改。
- 商店安装表单可打开，未发起真实请求，未修改扩展状态。

商店详情页识别：在官方详情页打开面板，提示"可在官方扩展详情页打开此面板安装"；安装对话框输入框预填 `bgnkhhnnamicmpeenaelnjfhikgbkllg`。未点击"获取并预览"。

## 诊断页宿主上报

```
API 版本：102
Chrome：158.0.8127.107（812710704）
Split：AVAILABLE
Adapter：CHROME_158
适配证据：AUDITED
绑定缓存：MISS
execution：GATED
host：SUPPORTED
menu：SUPPORTED
Menu：CLICKED
宿主错误：无
```

`.107` 因此从纯静态 `AUDITED` 增加真机菜单/宿主证据，但执行轴仍为 `GATED`。该结果不等于 CDP、Native 或第三方扩展执行可用。

## 权限设置

AdGuard 权限对话框仅列出 `storage`，说明可授予集合仍以实际注册的 Dispatcher 路由为准；其余 10 项声明权限显示为暂不可用。未保存。

## Android instrumentation

测试包 `dev.cem.probe.test`，与主 APK 同签名，覆盖安装于 `dev.cem.probe`：

```
nativeCrxIdSelfTest=PASSED
localSignedCrxPreviewCommitReloadTamper=PASSED
localSignedCrxLocalizedDisplay=PASSED
quickJsWorkerIsolationPromiseTimerAndEvent=PASSED
installationSmoke=PASSED
```

显式 `-e verifyPages true`：

```
webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED
```

`-e fetchPublic true`：

```
publicStoreDownloadPublisherProofAndPrivateSnapshot=PASSED:1.11
sameVersionStoreCheck=STORE_NO_UPDATE
```

以上 Worker 与页面测试使用 CEM 自有夹具，不代表第三方扩展代码已在 Chrome 中执行。

## 未完成项

- 已安装扩展的商店更新预览在 UI 自动化下未稳定打开对话框，未取得设备端更新预览结果；更新逻辑仅有 JVM 测试。
- 后台每日更新任务默认关闭，未在设备触发。
- 普通 Chrome 标签页的 CDP 执行、Native 执行、Popup/Options 的第三方页面与 Worker 的生产接线均未验证。
- 六款原样扩展未在设备上执行。
