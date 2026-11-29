# Phase 1.5：执行通道证据与 E1/E2 工程可行性

日期：2026-11-29。基线提交 `690fa47`，工作树包含主代理的并行改动；本文件只记录本轮执行证据，不改动宿主、Runtime 或认证实现，也未提交。

本轮口径：

- **E1**：官方 ADB CDP 执行通道的设备实测，重点是两个隔离 World、`document_start`、MAIN 负例、刷新与资源清理。
- **E2**：同进程接口与 libxposed 服务的工程可行性，按源码/API 核验；未实现、未安装新 APK、未做认证绕过。

## 结论摘要

| 项 | 结果 |
|---|---|
| E1 · 多 World | **通过**。Android 17 / Play Chrome `158.0.8127.42` ARM64，一次性 OTR context 内两个隔离 World、首脚本前注入、A/B 互不可见、MAIN 重放拒绝、刷新后新文档重注入均通过。 |
| E1 · 生产可用性 | **不通过**。官方 ADB 路径需要 USB/ADB 授权与浏览器级调试权限；没有扩展身份、按扩展/文档授权或连接级令牌。只能作为独立测试传输，不能进入 APK 生产路径。 |
| E2 · 同进程 Java RFH | **不可行**。固定 World 4，公开签名无法选择 World；无用户/扩展授权和文档身份；不能承诺多 World 或 `document_start`。 |
| E2 · 同进程官方 DevTools socket | **仅条件性实验**。源码上同 UID 可从 Chrome 进程内通过原有 `CanUserConnectToDevTools` 认证连接，保持站点隔离；但仍是完整浏览器调试权限，无按扩展授权，且不得为启用它而启动/修改调试服务。未实现、未真机验证。 |
| E2 · libxposed 服务 | **只能作控制面**。API 102 只提供远端只读偏好/文件，不是通用 RPC 或执行通道；`XposedProvider` 默认 exported 且无权限，任何调用方可注入 binder。不能作为授权根或 JS↔Kotlin 消息通道。 |
| 总体 | **没有找到可生产放行的执行通道。** 继续使用外部 CDP 作实验；生产门槛与判据见下文。 |

## 设备与环境

- 设备：Android 17 / SDK 37，ARM64。
- Chrome：`com.android.chrome` `158.0.8127.42`（versionCode `812704204`），安装方为 Google Play。
- 设备已解锁、亮屏；测试前后 `inputRestricted=false`。
- 测试前 `adb forward --list` / `adb reverse --list` 均为空；测试后仍为空。
- Node.js `v24.12.0`，ADB `1.0.41` / `37.0.1`。
- 设备上可见 Zygisk LSPosed 进程；管理器包名/版本未在本次证据中确认，不能据此推断 libxposed 远端偏好能力。
- 当前 `/proc/net/unix` 存在 `@chrome_devtools_remote`。这说明本设备当前调试服务器已启动；未读取或修改控制它的偏好/策略。

## E1 脚本资源边界（先审计后运行）

`tests/android-cdp-lab.mjs` 的安全契约与实现一致：

1. 只 `GET /json/version`；不调用 `/json/list`、`/json/new`、`Target.getTargets`、浏览器级 `Target.setAutoAttach`，不读取日常标签 URL/内容。
2. 必须 `Target.createBrowserContext({disposeOnDetach:true})` 成功后才创建目标；失败即退出，不回退默认 Profile。只对新建的一次性 OTR context 内 target 执行 `Target.createTarget` / attach。
3. 夹具 HTTP 只监听 `127.0.0.1` 随机端口；`adb reverse --no-rebind tcp:0` 由 ADB 分配设备端口。`adb forward --no-rebind tcp:0 localabstract:chrome_devtools_remote` 同样由 ADB 分配本机端口。
4. 只删除本进程记录到的确切端口，不使用 `--remove-all`，不触碰其他转发/反向转发。
5. 只消费夹具 page session 的 `Runtime.*` 事件；其他 target/session 的事件不进入判定。
6. 不重启、不强停、不清数据、不改 Chrome 设置、不安装/重装模块；脚本不启动 Chrome。
7. 清理顺序：关闭 target → dispose context → 关闭 WebSocket → 撤销本次 forward/reverse → 关闭 HTTP server；任一清理失败退出码非零。

浏览器级端点在一段短时间内仍是**本机完整浏览器调试权限**，且 `/devtools/browser` 没有 per-connection token。该风险只通过随机 loopback 端口、短生命周期和精确撤销收敛，不构成生产授权方案。

## E1 运行记录

### 失败记录（保留）

1. **Chrome 缓存/冻结状态**：设备解锁后首次运行在 `GET /json/version` 超时。Chrome 主进程当时处于 cached/frozen，socket 存在但不响应；脚本清理成功，forward/reverse 列表为空。
2. **USB 掉线**：把已在运行的 Chrome 切到前台后，手动 `/json/version` 通过；但多 World 运行在 `Page.navigate` 超时，期间设备从 ADB 消失。清理因设备不可达报错；设备重新授权后确认 forward/reverse 列表为空。该次是传输/连接失败，不是断言失败，不能算通过。
3. 主机崩溃与 ADB 重新枚举后再次核对：设备在线，forward/reverse 为空；仅重启本机 ADB server 重新枚举（当时没有已列出的转发/反向转发），未执行 `--remove-all`，未移除他人映射。

### 通过记录

将已运行的 `ChromeTabbedActivity` 带到前台，Chrome 主进程继续运行。通过以下命令执行实验。

```sh
node tests/android-cdp-lab.mjs <SERIAL> --multi-world
```

退出码 `0`，清理后 forward/reverse 均为空。脱敏结果：

```json
{
  "device": {
    "android": "17",
    "sdk": "37",
    "chrome": "Chrome/158.0.8127.42"
  },
  "transport": {
    "officialAdbForward": true,
    "adbAssignedLocalPort": "<ADB 分配的临时端口，已省略>",
    "adbForwardBindsLoopback": true,
    "abstractSocket": "localabstract:chrome_devtools_remote",
    "browserWebSocketPath": "/devtools/browser",
    "browserGuidInPath": false,
    "jsonVersionOnly": true,
    "jsonVersionTransport": "node:http",
    "jsonVersionRedirects": "not-followed"
  },
  "isolation": {
    "freshDisposableBrowserContext": true,
    "contextUsedForFixtureTarget": true,
    "dailyTargetsEnumerated": false,
    "jsonListRequested": false,
    "targetGetTargetsCalled": false,
    "browserAutoAttachUsed": false,
    "fixtureSessionOnlyRuntimeEvents": true
  },
  "fixture": {
    "multiWorld": true,
    "worlds": ["cem-lab-a", "cem-lab-b"],
    "requests": {"a": 2, "b": 0},
    "scriptIdentifiers": [true, true],
    "firstScriptSawInjectedDomMarkers": true,
    "mainWorldSawIsolatedGlobals": false,
    "mainWorldSawBinding": false,
    "isolatedWorlds": {
      "cem-lab-a": {
        "cemOnlyA": "boolean",
        "cemOnlyB": "undefined",
        "domA": "ready",
        "domB": "ready",
        "binding": "function",
        "ownGlobalVisible": true,
        "ownDomMarkerReady": true,
        "peerGlobalsHidden": true
      },
      "cem-lab-b": {
        "cemOnlyA": "undefined",
        "cemOnlyB": "boolean",
        "domA": "ready",
        "domB": "ready",
        "binding": "function",
        "ownGlobalVisible": true,
        "ownDomMarkerReady": true,
        "peerGlobalsHidden": true
      }
    },
    "bindingAccepted": true,
    "bindingContextName": "cem-lab-a",
    "bindingContextIsIsolated": true,
    "mainReplayRejected": true,
    "injectedBeforeFirstScript": true,
    "reloadPassed": true,
    "documentIdsDiffer": true
  },
  "result": "pass"
}
```

### 结果边界

- 两个隔离 World 位于**同一顶层夹具文档**；`requests.b=0` 是因为两段注入脚本都作用于 `/a`，脚本未导航 `/b`，不是 B World 未执行。
- 证明的是：该构建的官方浏览器级 CDP 在一次性 OTR context 中支持 `Page.addScriptToEvaluateOnNewDocument({worldName})`、`Runtime.addBinding({executionContextName})`、刷新后新文档重注入；不是扩展安装、扩展 ID、权限或生产消息认证。
- MAIN 世界的 `mainReplayRejected=true` 只是本 lab 的拒绝负例：按 context 身份区分隔离 World 与 MAIN，不证明网页无法伪造其他宿主事件。
- 未覆盖：同源 iframe、OOPIF、`window.open` 直开、BFCache/prerender、renderer 崩溃/重建、Chrome 重启、与 DevTools 前端并发、性能和长时 soak。
- 同一构建对增强版脚本再次测试：初次两个隔离 World 均产生可接受的 binding 事件；用事件入站时的 `uniqueId` 做关联。刷新和从夹具 `/a` 导航到 `/b` 后，新的绑定来自新的上下文，旧 `uniqueContextId` 的测试调用由浏览器拒绝。`initialBindingsInEveryWorld=true`、`reloadInvalidates=true`、`navigationPassed=true`；两个入口 HTTP 请求计数分别为 2 和 1，退出码 0。第一次增强版尝试在 `Page.navigate` 再次因 USB 掉线；重连核对正反向列表为空，随后增强版通过且无残留转发。

## E2 同进程接口与 libxposed 服务

### 1. 同进程 Java RFH（已有 Phase 0.5 证据）

`RenderFrameHost.executeJavaScriptInIsolatedWorld(String, JavaScriptCallback)` 是 in-process Java 调用，站点隔离和 renderer 归属不被改变；但：

- 公开签名没有 world ID。目标 DEX 的实际实现使用固定 World `4`，且 `split_on_demand.apk` 中已有 Chrome 自身调用点，不能视为 CEM 独占。
- 没有按扩展、文档或用户的正式授权参数；`JavaScriptCallback` 也不携带可验证的文档身份。
- 不能选择多个 World，不能证明 `document_start`，不能把 Chrome 的固定 World 当作扩展隔离边界。

结论：**不满足**多 World、正式授权和文档绑定判据，不进入 E2 实现。

### 2. 同进程官方 DevTools socket（源码可推导，未实现/未真机验证）

固定 Blink revision `52bdd21723d5db0c9ab11716d38feac74828cf84`（设备 `/json/version` 报告）对应源码：

- [`ProcessInitializationHandler.java:686–691`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/chrome/android/java/src/org/chromium/chrome/browser/init/ProcessInitializationHandler.java#686) 在启动任务中构造 `DevToolsServer` 并调用 `setRemoteDebuggingEnabled(true, DevToolsServer.Security.ALLOW_DEBUG_PERMISSION)`。
- [`DevToolsServer.java:80–87`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/chrome/android/java/src/org/chromium/chrome/browser/DevToolsServer.java#80) 只在 `mRemoteDebuggingEnabled` 与策略偏好 `Pref.DEV_TOOLS_REMOTE_DEBUGGING_ALLOWED` 同时为真时启动原生服务器。策略可将其关闭；关闭后没有受支持的启动方式。
- [`devtools_server.cc:143–150`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/chrome/browser/android/devtools_server.cc#143) 的授权回调是“`ALLOW_DEBUG_PERMISSION` 的 Java 权限检查 **或** `CanUserConnectToDevTools`”。
- [`devtools_auth.cc:18–33`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/content/browser/android/devtools_auth.cc#18) 的原有认证为：

```cpp
if (credentials.group_id == credentials.user_id &&
    (creds->pw_name == "root" ||
     creds->pw_name == "shell" ||
     credentials.user_id == getuid()))
```

因此，运行在 Chrome 主进程内的代码与浏览器 `getuid()` 相同，理论上可通过 `LocalSocket` 连接 abstract `chrome_devtools_remote`，走原有 UID 认证，而不是绕过认证；站点隔离仍由 Chromium 自身保持，脚本可按 worldName 注入隔离 World。

但这仍不是可放行的正式授权：

- 连接获得的是**完整浏览器级调试权限**；可枚举/附着所有 target，只有调用方自律不读日常页面，且端点没有 per-connection token。
- 没有按扩展、按文档、按用户的授权；同 UID 只证明代码在 Chrome 应用中运行，不证明某个扩展或 CEM 用户已授权。
- 不能在服务器关闭时自行启动/重启它；那会开放调试或修改 Chrome 安全设置，本轮明确禁止。
- 依赖构建私有类、socket 名称和 Chrome 自身策略；不是跨版本稳定 API。

结论：**仅条件性实验候选**。若要验证，须满足：服务器已由用户/策略启用、只创建 CEM 自有 target 与 OTR context、不枚举日常 target、不修改认证/策略、失败即关闭；本轮没有实现或测试该路径。

### 3. libxposed API 102 与 service 102.0.1

公开 API `io.github.libxposed:api:102.0.0`（源码 tag `102.0.0`，提交 `45e7c5cfe54725b6d828d8b7be65e22ce60c67e4`）的 `XposedInterface` 提供 hook/invoker、日志、模块信息和：

- [`getRemotePreferences`](https://github.com/libxposed/api/blob/102.0.0/api/src/main/java/io/github/libxposed/api/XposedInterface.java#L536)：Javadoc 明确 **read-only in hooked apps**。
- `listRemoteFiles`、`openRemoteFile`：模块共享目录的只读列表/文件。
- `PROP_CAP_REMOTE`：框架是否支持远端偏好/文件；嵌入式框架会抛 `UnsupportedOperationException`。

`io.github.libxposed:service:102.0.1`（提交 `0cfe0a4cd099f030f47251a6d5b35e259ec219c8`）的 AIDL `IXposedService` 只有框架信息、scope 请求/移除、运行 target 查询、hot reload、远端偏好和远端文件操作（[`IXposedService.aidl:58–93`](https://github.com/libxposed/service/blob/0cfe0a4cd099f030f47251a6d5b35e259ec219c8/interface/src/main/aidl/io/github/libxposed/service/IXposedService.aidl#L86)）。没有通用 Binder RPC、流、代码执行或文档上下文接口。

安全边界的关键证据：

- [`AndroidManifest.xml:5–10`](https://github.com/libxposed/service/blob/0cfe0a4cd099f030f47251a6d5b35e259ec219c8/service/src/main/AndroidManifest.xml#L5) 将 `XposedProvider` 声明为 `exported="true"`，authority 为 `${applicationId}.XposedService`，**未声明 android:permission**。
- [`XposedProvider.java:60–66`](https://github.com/libxposed/service/blob/0cfe0a4cd099f030f47251a6d5b35e259ec219c8/service/src/main/java/io/github/libxposed/service/XposedProvider.java#L60) 对 `SendBinder` 直接取 Bundle 中的 binder 并交给 `XposedServiceHelper.onBinderReceived`。
- [`XposedServiceHelper.java:36`](https://github.com/libxposed/service/blob/0cfe0a4cd099f030f47251a6d5b35e259ec219c8/service/src/main/java/io/github/libxposed/service/XposedServiceHelper.java#L36) 接受该 binder；库代码没有校验调用方 UID、包名或签名。

因此：

- libxposed service 可作为**控制面**：模块 App 经框架写入远端偏好，Chrome 进程内只读读取用户授权/启用列表；但它不是内容脚本执行通道，也不是 JS↔Kotlin 的双向消息通道。
- `XposedProvider` 默认不能作为“正式授权”根：任意应用都可尝试调用 exported provider 注入伪框架 binder。若使用它，必须由模块 App 另行校验调用方 UID/包名/签名并只接受已知框架，或在 UI 层要求用户确认；该能力不由 libxposed 提供。
- 远端偏好在 hooked app 内只读，写入侧和更新事件语义由具体框架实现决定；`PROP_CAP_REMOTE` 缺失时必须失败关闭。它不改变 Chromium 站点隔离，但也不提供宿主文档身份、World 选择或注入时机。
- 结论：**不能单独作为 E2 执行/授权后端**。只能作为配置/授权状态的辅助通道，并且需要额外的调用方认证和用户确认。

### 4. 直接 JNI / 私有 ABI

`J.N.*`、`RenderFrameHostImpl` 私有方法或固定偏移调用不构成正式授权，且会绕过 Java 访问检查或依赖未验证 ABI。按本轮约束拒绝，不实现、不测试。

## E1/E2 放行判据

后续任何执行通道至少同时满足：

1. **正式授权**：显式用户启用 → 按扩展安装/授权 → 可撤销；不能只凭包名、UID、进程名或页面自报字段。每次请求仍校验扩展、Profile、文档。
2. **不开放/不扩宽调试**：不启动或重启 DevTools server；不修改 `CanUserConnectToDevTools`、`.permission.DEBUG`、策略或全局设置。依赖既有官方调试端点时必须失败关闭。
3. **站点隔离不变**：不关闭 site isolation / OOPIF；只操作 CEM 自有 target，拒绝跨 target/session 读取；不把 MAIN 世界绑定当作特权通道。
4. **宿主绑定身份**：`session` / `frame` / `document` / `Profile` 由宿主映射，导航、renderer 崩溃、BFCache/prerender、禁用/卸载后失效；URL、标题、数字 context id 不能单独作为身份。
5. **多 World 与时机**：每扩展/文档至少两个隔离 World，MAIN 不可见；`document_start` 以页面首脚本同步断言，不以日志或晚注入替代。
6. **消息**：有限方法、有界大小/深度/速率、独立扩展隔离、无页面身份字段、无可执行代码/文件/网络直通。
7. **证据**：真机上同时覆盖两 World、MAIN 负例、同源 iframe、OOPIF、直开弹窗、刷新/新文档、BFCache、prerender、renderer 重建、Chrome 重启、策略关闭调试端点的负例；单设备单构建不能外推。
8. **资源边界**：一次性 OTR/独立 Profile，不枚举日常 target，不读日常 URL/内容，精确清理端口，无 `--remove-all`。

## 本轮未做 / 阻塞

- 未安装或修改 APK；未新增模块代码或 JNI；未开放/启动调试服务；未尝试认证绕过。
- E2 同进程 DevTools socket 未实现、未真机验证；libxposed 远端偏好能力未在本设备验证（管理器版本/能力未知）。
- E1 只在单设备、单 Play Stable 构建、顶层文档上通过；iframe/OOPIF/直开/BFCache/prerender/renderer 恢复/Chrome 重启/并发 DevTools/性能均未测。
- CDP 实验完成后 `adb forward` / `reverse` 均为空；实验期间未重启 Chrome 或修改用户数据。管理应用与菜单验收另见产品记录。
