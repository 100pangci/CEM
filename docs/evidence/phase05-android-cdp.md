# Phase 0.5 / D1-D2：Android 官方 CDP 传输与隔离夹具（真机）

日期：2026-11-29。范围仅限本机已授权的 Android 17 / Chrome `158.0.8127.42` ARM64 测试设备。未重装、未强停 Chrome、未修改 Chrome 数据或全局设置、未 root、未 Hook/篡改 DevTools auth 或安全检查。两次单 World 通过后 `adb forward` / `adb reverse` 均已清理；双 World 复跑断开 USB 后，PC 转发列表为空，设备侧待复核。

## D1：官方 ADB 传输可达，但浏览器端点提供完整调试权限

实际步骤：

1. `adb forward --no-rebind tcp:0 localabstract:chrome_devtools_remote`（官方 ADB；由 ADB 返回分配端口，`netstat` 确认监听在 `127.0.0.1`，非 LAN）。
2. 只请求 `GET /json/version`，不请求 `/json/list`、`/json/new`。
3. 用返回的浏览器 WebSocket 建立 CDP 连接。

观测结果：

| 项 | 值 |
|---|---|
| Android / Chrome | 17 / `Chrome/158.0.8127.42` |
| 抽象 socket | `localabstract:chrome_devtools_remote`（只读 `cat /proc/net/unix` 可见 `@chrome_devtools_remote`） |
| `webSocketDebuggerUrl` 路径 | `/devtools/browser` |
| 是否含 per-browser GUID | **否** |
| `/json/version` 附加字段 | `Android-Package`、`User-Agent`、`V8-Version 15.8.62.31`、`WebKit-Version 537.36 (@52bdd21723d5db0c9ab11716d38feac74828cf84)` |
| 本地端口 | `tcp:0` 由 ADB 分配；实测绑定 `127.0.0.1` |

固定版本源码核对（Blink revision `52bdd21723d5db0c9ab11716d38feac74828cf84`，即设备 `/json/version` 报告的 revision）：

- [`content/browser/devtools/devtools_http_handler.cc`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/content/browser/devtools/devtools_http_handler.cc) 的 `/json/version` 由请求 Host 与“configured browser path”拼出 `webSocketDebuggerUrl`。
- 浏览器路径在 delegate 将 browser target 标为 discoverable 时为裸 `/devtools/browser`；否则才追加随机 UUIDv4。观测到裸路径，说明本构建走前者。
- `RequestIsSafeToServe` 接受空 Host、IP 或 localhost；带 Origin 的 WS 请求必须匹配服务端 HTTP origin 或 allowlist，**无 Origin 头的请求通过**（Node 内置 WebSocket 即如此）。
- approval-only 模式会令 `/json/version` 返回 404 并要求 delegate 批准 WS；本次未出现，属于 discoverable 路径。

安全含义：设备侧的 abstract socket 有真实 peer UID 校验（下节），`adb forward` 经 adbd（shell UID）因此被允许；但在 forward 打开期间，本机能连到该 loopback 端口的任意本地进程都可无令牌接入，浏览器 WebSocket 路径本身不含秘密。因此必须：随机端口、仅 loopback、生命周期尽量短、`finally` 撤销。本次实现遵守这四点。

## 官方 socket 的 peer UID gating（固定源码）

以下均核对设备 `/json/version` 报告的 Blink revision `52bdd21723d5db0c9ab11716d38feac74828cf84`：

- [`content/browser/android/devtools_auth.cc`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/content/browser/android/devtools_auth.cc) 的 `CanUserConnectToDevTools` 用 `getpwuid` 解析连接 peer 的 UID；解析失败即拒绝。只有 peer 的 GID 等于 UID，且满足任一条件才接受：用户名为 `root`（rooted 设备）、用户名为 `shell`（non-rooted 设备）、或 UID 等于浏览器进程 `getuid()`（同 Linux UID，不等于仅有相同签名）。其余连接记录用户名并拒绝。
- [`chrome/browser/android/devtools_server.cc`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/chrome/browser/android/devtools_server.cc) 的 `DevToolsServer::Start` 建 `UnixDomainServerSocketFactory`，在 abstract namespace 绑定 `%s_devtools_remote`（支持 `kRemoteDebuggingSocketName` 覆盖；首次绑定失败时追加 `_<server pid>` 重试，backlog 4096）。`Security.DEFAULT` 直接用 `content::CanUserConnectToDevTools`；`ALLOW_DEBUG_PERMISSION` 先把 **peer PID、UID**（`credentials.process_id, credentials.user_id`）交给 Java `DevToolsServer.checkDebugPermission`，失败再回落到 `CanUserConnectToDevTools`。
- [`DevToolsServer.java`](https://chromium.googlesource.com/chromium/src/+/52bdd21723d5db0c9ab11716d38feac74828cf84/chrome/android/java/src/org/chromium/chrome/browser/DevToolsServer.java) 的 `Security.DEFAULT` 注释明确改用 `content::CanUserConnectToDevTools`；`ALLOW_DEBUG_PERMISSION` 额外允许持有浏览器包专属 `.permission.DEBUG` 的 app。是否真正启用还受 `Pref.DEV_TOOLS_REMOTE_DEBUGGING_ALLOWED` 与调用方请求共同控制。

**结论：** 设备端不是“任意 app 可连”，而是按真实 peer UID/PID 拒绝非 root/shell/同 UID（或显式 DEBUG 权限）连接。ADB 的 adbd 以 shell 身份连接，所以官方 `adb forward` 无需 Hook、root 或篡改 auth 即可工作；不需要也不应启用更宽的调试权限。需要控制的是本机 loopback forward 的暴露窗口。

## D2：一次性 OTR context 内的 `document_start` 隔离注入（修订前脚本通过）

`tests/android-cdp-lab.mjs` 的行为：

1. 本地 HTTP 服务只监听 `127.0.0.1:0`，只提供已注册的 `/a`（多 world 时加 `/b`）；用 `adb reverse --no-rebind tcp:0` 由 ADB 分配设备端口并返回，暴露给夹具 target。
2. `Target.createBrowserContext({disposeOnDetach:true})` 建一次性 off-the-record context；**失败即退出，不回退默认 Profile**。随后只在该 context 内 `Target.createTarget` 并 `Target.attachToTarget`。
3. 注册 `Runtime.addBinding({executionContextName})` 与 `Page.addScriptToEvaluateOnNewDocument({worldName})`，再 `Page.navigate` 到夹具。
4. 隔离世界在 `document_start` 设全局并调用 binding；因此时 `documentElement` 可能为空，DOM 标记改由页面首脚本同步派发 `cem:first-script` 时写入（与 `tests/fixtures/extension-a|b` 同语义）。
5. `Page.reload` 后要求新的 `documentId` 且每个 world 都再次观测到 binding 调用。
6. 只有目标夹具的 flattened session id 匹配时才消费 `Runtime.*` 事件；浏览器级或无 session 的事件一律忽略。
7. `--multi-world` 额外验证两个隔离 world 的 A/B 全局互不可见，并在 MAIN world 注入同名 binding 后重放相同 payload，要求按 context 身份归类为 rejected（仅本 lab 的负例，不授予任何能力）。该分支尚未在真机运行。

**修订前脚本的实测结果**（`node tests/android-cdp-lab.mjs <serial>`，退出 0；核心语义有效，但字段与清理逻辑在 review 后已改写）：

```json
{
  "transport": {
    "officialAdbForward": true,
    "localBind": "127.0.0.1:63388",
    "abstractSocket": "localabstract:chrome_devtools_remote",
    "browserWebSocketPath": "/devtools/browser",
    "browserGuidInPath": false
  },
  "isolation": {
    "freshDisposableBrowserContext": true,
    "dailyTargetsEnumerated": false,
    "jsonListRequested": false,
    "targetGetTargetsCalled": false
  },
  "fixture": {
    "requests": {"a": 2},
    "firstScriptSawInjectedDomMarker": true,
    "mainWorldSawIsolatedGlobal": false,
    "mainWorldSawBinding": false,
    "isolatedWorld": {"cemOnlyA": "boolean", "cemOnlyB": "undefined", "binding": "function"},
    "bindingContextName": "cem-lab-world",
    "bindingContextIsIsolated": true,
    "bindingObserved": true,
    "injectedBeforeFirstScript": true,
    "reloadPassed": true,
    "reloadBindingObserved": true,
    "documentIdsDiffer": true
  },
  "result": "pass"
}
```

结论：在该构建上，官方 ADB forward 可以驱动浏览器级 CDP；在新建的一次性 OTR context 中，`Page.addScriptToEvaluateOnNewDocument(worldName)` 的脚本先于页面首个内联脚本执行，隔离全局与 binding 对主世界不可见，刷新会创建新文档并重复注入。未接触日常 Profile 的页面。

## Review 修订与复跑状态

修订后的单 World 脚本已在同设备复跑，退出 0；见 [脱敏 JSON](phase05-android-cdp-arm64-single.json)。修订点：

- 端口：改用 `adb forward/reverse --no-rebind tcp:0`，解析 ADB 实际分配的端口后才记录；只 `--remove tcp:<本次分配端口>`，不使用 `--remove-all`，不触碰他人转发。
- HTTP：只用 `node:http` 直连固定 `127.0.0.1:<本次端口>/json/version`（不跟随 redirect、不经环境代理、响应上限 64 KiB、超时销毁）；WebSocket 必须是 `ws:`、`127.0.0.1`、同端口、路径 `^/devtools/browser(/<guid>)?$`，拒绝 query/hash/userinfo。
- 事件：只处理 `message.sessionId === <本夹具 page session>` 的 `Runtime.*`；context 表按该 session 维护。
- 清理：`await Target.closeTarget` → `await Target.disposeBrowserContext` → 等待 WebSocket close → 撤销本次 forward/reverse → `await server.close()`；任一清理步骤失败都令退出码非零。`disposeOnDetach:true` 仅作兜底。
- 多 World：`--multi-world` 分支已实现 A/B 隔离与 MAIN replay 负例。首次复跑期间 USB 断开，`Page.navigate` 超时，无法通过 ADB 确认设备侧清理，退出 1；未完成行为断言。PC 的 `adb forward --list` 随后为空，需设备恢复连接后确认 reverse 状态并复测。

## ChromeXt 对照（固定提交）

ChromeXt [`80d244c`](https://github.com/JingMatrix/ChromeXt/tree/80d244c86c06a9a45b23937fd5f9ebab825453b6)，GPL-3.0。`devtools/WebSocketClient.kt`：

- 直接连 Android `LocalSocket`（`chrome_devtools_remote` / WebView/MIUI 变体），失败时重试 `<address>_<pid>`；
- 升级请求固定 `GET /devtools/page/<tabId>`，由调用方传入 tabId；
- 无浏览器级 `Target` 树发现、无 session attach；CDP 辅助方法只有 `Page.enable`、`Page.setBypassCSP`、`Runtime.evaluate`，没有 `addScriptToEvaluateOnNewDocument` 或隔离 world 脚手架。

因此它不覆盖本文的 browser-level 一次性 context 隔离，也不能作为可靠 `document_start` 传输层；本项目只参考其生命周期意识，不复用实现。

## 安全约束执行记录

- 未调用 `/json/list`、`/json/new`、`Target.getTargets`、浏览器级 `Target.setAutoAttach`；没有读取/打印/保存既有标签 URL、Cookie 或内容。
- 未使用普通网页 WebSocket 充当 Transport；只在官方 ADB forward 上连官方 DevTools。
- 未 force-stop、未重启 Chrome、未清数据、未切换全局设置、未安装/重装模块，未开启其他 app 可访问模式。
- 端口由 `tcp:0` 分配，只删除本次分配到的确切端口；不使用 `--remove-all`。
- 夹具 target 与 OTR context 在 `finally` 关闭，forward/reverse 撤销；清理失败会令脚本非零退出。
- 设备锁屏检查沿用 `inputRestricted`。

## 剩余缺口

- **仅单 World 真机通过**；`--multi-world` 因 USB 中断没有结果，不能由桌面两 World 证据代替。
- 仅顶层文档 + 刷新；未测同源 iframe、跨站 OOPIF、`window.open` 直接弹窗、预渲染、回退缓存恢复、renderer 崩溃重建、Chrome 重启。
- 未测与浏览器 DevTools 前端并发、长时 soak、性能/内存。
- binding 只证明受限实验通道，不提供扩展身份、权限或跨进程授权；MAIN replay 仅是本 lab 的拒绝负例，不能据此宣称扩展 API 可用。
- 裸 `/devtools/browser` 无 per-connection token：若未来要把该传输用于模块运行时，必须另做授权与归属设计，不能依赖“端口只开一会儿”作为唯一控制。
- 单设备、单 Play Stable 构建；升级需重跑。官方 Chromium 源码核对固定在设备报告的 revision，Play 实际构建参数仍不可由源码默认值完全证明。

## 复现

```sh
node tests/android-cdp-lab.mjs <SERIAL>
node tests/android-cdp-lab.mjs <SERIAL> --multi-world   # 尚未真机验证
```

要求设备已解锁、Chrome 已启动；脚本不启动或重启 Chrome。退出 0 表示 `result=pass` 且清理无错误；任何清理失败都会使退出码非零。
