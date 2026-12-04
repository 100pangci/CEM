# Play Stable ARM64 取证与真机验收

## 本地开发签名

本地 Debug 与 `deviceSmoke` 构建读取用户目录下的 `.config/cem/signing.properties`，签名配置和凭据不进入仓库。当前配置复用 Android SDK 的用户级 Debug Keystore；构建产物证书 SHA-256 为 `9bd54b86999f0c0bd7839a14465b69680701b63b9f2c4da686ced7d95661e691`。该密钥独立于工作目录，换分支或 Agent 会话时不要重新生成或删除。CI 未提供这份本地配置时使用 CI 自己的 Debug 签名，不用于更新设备安装。

## Phase 2：签名安装及同进程实验

- 常规 APK：保持设备解锁；装包后运行 `tests/android-manager-smoke.py`。重新打开 CEM，从系统选择器导入用 `python -I tests/make-signed-crx-fixture.py <新的输出文件>` 生成的 CRX3；预览应显示本地签名来源，取消不写入，确认后新装默认禁用。诊断导出 `runtime.nativeCrxIdSelfTest` 是固定输入的真实 JNI 核对。
- **不要对需要保留数据的正式 `dev.cem.probe` 运行 Gradle `connectedDebugAndroidTest`。** 2026-12-03 的一次运行后，正式包和 `/data/user/0/dev.cem.probe` 均不在设备上；Gradle XML 显示 0 tests。该应用 `allowBackup=false`，安装库位于 `noBackupFilesDir`，重装无法自动恢复；此前两款已启用扩展的私有记录和授权已丢失。正式包目标的 AndroidTest 只应在可丢弃设备/数据上使用。
- Phase 4.0 使用独立烟测包：运行 `./gradlew --no-daemon -PcemIsolatedSmoke=true -PcemQuickJsWorker=true assembleDeviceSmoke assembleDeviceSmokeAndroidTest`，手动安装 `app/build/outputs/apk/deviceSmoke/app-deviceSmoke.apk` 和 `app/build/outputs/apk/androidTest/deviceSmoke/app-deviceSmoke-androidTest.apk`，再直接执行 `adb shell am instrument -w -r dev.cem.probe.smoke.test/dev.cem.tests.InstallationSmoke`。目标为 `dev.cem.probe.smoke`，没有 Xposed 模块元数据、管理 Provider 或启动入口，不访问正式扩展库，也不启动 Chrome。加 `-e fetchPublic true -e auditStoreTargets true` 可测试公开小样本 Runtime 提交和两款原版扩展安装预览；`REJECTED` 只表示验签后被安装条件拒绝，`READY` 只表示可生成预览。页面 UI smoke 需设备解锁后加 `-e verifyPages true`；锁屏时跳过，不用 ADB 解锁。仅卸载本轮新装的两个 `.smoke` 测试包。
- 常规 `debug` AndroidTest APK 仅作构建验证；可能清理数据的 instrumentation 一律改用 `dev.cem.probe.smoke`。正式 CEM 只允许同签名覆盖升级，不运行 `connectedDebugAndroidTest`。
- Chrome 内商店安装：在普通标签页打开官方扩展详情，通过三点菜单进入 **扩展程序 → 安装**。核对扩展 ID 已预填，点击 **获取并预览** 后仍停留在 Chrome。核对官方来源、版本、站点范围及权限。取消不得写入；再次获取并确认后，Chrome 面板应出现同一扩展，初始开关关闭。在非商店页面打开同一界面应为空，可手动粘贴官方链接或 ID。商店无包或网络错误应显示错误。验证结束后只卸载本轮新增的夹具。
- 排查商店下载：扩展详情页由 Chrome 打开，但安装包由 CEM 下载。页面能打开不代表 CEM 能访问官方分发域名。`STORE_DNS` 为解析失败，`STORE_TIMEOUT` 为连接或读取超时，`STORE_TLS` 为安全连接失败，`STORE_NETWORK` 为其他网络 I/O。上面的测试命令可加 `-e compareNetwork true`，以 CEM UID 对比默认 HTTPS、活动网络、系统配置的本地 HTTP 代理；仅输出状态及公共样本版本，不记录地址或个人数据，不修改系统网络或 Chrome 设置。
- 独立 CEM 商店更新：从扩展页发起检查，预览中核对既有授权与新增权限。检查同版本、撤架、未提供 Android 包和来源替换失败时保留现有版本。
- CDP：仅专用授权设备构建 `./gradlew --no-daemon assembleDebug -PcemCdpLab=true`。启用既有 CEM Chrome 作用域，在已运行且自身 DevTools 原本可用的目标 Chrome 三点菜单打开扩展面板，自愿点按 **运行隔离执行实验**。不添加 `adb forward`，不修改 Chrome 设置；若旧模块还在进程中，让用户在保存网页输入后重启 Chrome。`PASSED` 要求固定临时顶层夹具的首脚本、刷新及加载后的隔离世界 `fixture.echo` 往返均通过；主世界不得获得绑定或回复函数，权限门须拒绝主世界及撤权后的重放，前后须确认同一 frame 和 loader。这不是 Runtime、第三方扩展、任意标签或弹窗通过。结束后恢复常规 APK。

## Phase 4.1：安装库备份与迁移

在 CEM 的 **诊断 → 扩展安装库备份** 中，通过系统文件选择器导出 `.cembak`。文件未加密，包含原样扩展资源；只选自己信任的保存位置。恢复只接受空安装库，不指导用户清空现有库。测试移到新安装的独立环境，再选择备份文件，核对条目和清单内容，且全部为禁用、没有既有授权、没有已验签商店来源。需要保留官方更新信任时，用官方商店重新安装并授权；恢复的本地包不能冒充原已验签安装。此功能不搬迁 Chrome 浏览数据，也不备份 `storage.local`、用户脚本或 DNR 运行状态。

## Phase 4.0：Chrome DNR 服务端验收（当前生产仍阻塞）

先确认待验收浏览器构建提供**已验证并授权**的 Chrome 请求入口，且真实扩展已接入该入口。`python -I tests/dnr-http-acceptance.py --port 0` 只在回环地址启动独立验收源站，输出 `baseline`、`enabled`、`disabled` 三个一次性 URL。只在专用测试会话中按顺序打开，分别使用无测试规则、启用仅拦截 `/cem-dnr/candidate/` 的测试规则、禁用测试扩展三种状态。每轮等待页面标记完成，再进入下一轮；保留观察窗口记录迟到请求，最后结束源站并保存聚合 JSON。

`expected-arrivals` 必须同时满足：三轮页面与未命中的对照请求都抵达，命中候选仅在启用轮未抵达，禁用轮重新抵达。还须另有证据证明请求来自同一目标 Chrome 会话且扩展状态确实切换；源站报告本身不认证浏览器或规则。不要使用 CEM 自身 HTTP 客户端、VPN 或 DOM 隐藏替代。没有受验证 Chrome 请求入口时只运行 `python -I tests/test_dnr_http_acceptance.py -v` 验证源站逻辑，生产验收标为阻塞。

## Phase 1.5：管理 App、Chrome 菜单和 IPC

1. 用 JDK 21 和 SDK 36 构建 `./gradlew assembleDebug testDebugUnitTest lintDebug`。默认不要设置 `cemHostLabToken`。在已授权的专用测试机安装 `adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk`。测试前保存未提交输入；不清除 Chrome 数据。
2. 从启动器打开 **CEM**。先核对尚无宿主会话时显示未连接。把 `tests/fixtures/extension-storage` 的两个文件放在 ZIP 根目录；用它验证 ZIP，再选择复制到共享存储普通子目录的 `tests/fixtures/extension-a` 验证 SAF 文件夹（Android 11+ 不允许直接授权 Downloads 或存储根）。确认前不应写入扩展列表；新装默认禁用。检查查看详情、启停、显式更新、权限撤销、卸载和应用进程重建后的持久化。
3. 在 LSPosed 中启用 CEM 并只选择 Chrome Stable；重启 Chrome。用已审计的 `158.0.8127.42` / `812704204`、ARM64、Android 17 测普通浏览菜单：只出现一个拼图入口；点按打开 Chrome 原生面板，验证实际列表、从面板启停、从独立 App 更新、再打开面板确认同步。对照普通菜单项、开关重复次数、浅深色、旋转/重建。
4. 从面板打开 **管理**，检查独立 CEM；诊断应显示实际 Chrome 状态，并继续显示 Runtime 不可用。离开 Chrome 进程后会话应断开，重新打开应注册。未知版本不要降级；独立 App 可继续管理。
5. 执行 `python -I tests/android-manager-smoke.py "$SERIAL"`，要求 CEM 启动并渲染界面，且 Shell UID 被拒绝。手动负例为 `adb -s "$SERIAL" shell content call --uri content://dev.cem.probe.host --method list`（不要传真实令牌或数据，`content` 可能即使报 Java 异常也返回 0）。诊断导出经系统选择器写入本地，确认无 URL、账号、Cookie、扩展内容或原始异常。

功能缺口：尚无生产执行通道；页面 DOM 与运行时存储的实际 Chrome 验收不得标为通过。官方 ADB 多 World 仅是执行实验，和上面管理面分开记录。

## Phase 1：本地 Runtime 复现（无需设备）

需要 JDK 21、Android SDK 36、Build Tools 36、Node.js 24。运行 `./gradlew testDebugUnitTest --tests dev.cem.runtime.RuntimeFixtureTest`。JVM 将仓库自带的三个扩展夹具打成临时 ZIP，使用同一个 Runtime 调度接口执行，并以新的 Runtime 实例复验安装记录和配置。不会启动 Chrome、修改转发或改变 Chrome 数据。不能把此结果写入真机支持矩阵。

Phase 1 当时未连接设备；后续官方 USB 多 World 复跑见 [Phase 1.5 取证](evidence/phase15-execution.md)。BFCache、OOPIF 和性能仍未验收。

## Phase 0.5：Java RFH 和官方 ADB CDP 分开验收

以下仅适用于独占、解锁且亮屏的 Android 17 ARM64 测试机和 `158.0.8127.42`。Java 夹具会冷启动 Chrome，先保存尚未提交的页面输入；不清除浏览数据。Debug 模块仍用 `dev.cem.probe`，需先启用 LSPosed 对 Chrome Stable 主进程的作用域。

```sh
SERIAL='<SERIAL>'
mkdir -p artifacts
token=$(python -I -c 'import secrets; print(secrets.token_hex(16))' | tr -d '\r')
printf '%s' "$token" > artifacts/phase05-local-token
./gradlew assembleDebug -PcemHostLabToken="$token"
adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
python -I tests/android-host-lab.py "$SERIAL" --token-file artifacts/phase05-local-token
```

夹具用单个 `adb reverse`，结束时撤销，可手动关闭夹具标签。检查 JSON 的 7 个页侧检查和 14 项回调结果；`different_renderer=false` 是跨站 frame 同进程，不算 OOPIF。不要分享 token、opt-in APK、设备序号或原始日志。结束后不带 token 重建、安装常规模块并冷启动，或在管理器停用模块。

独立的官方 CDP 测试要求 Chrome 已启动、Node.js 24+，不使用上述 APK 的执行开关。只确认浏览器端点和协议版本时，先运行 `node tests/android-cdp-lab.mjs "$SERIAL" --browser-entry`；该模式不枚举、附加或创建任何页面，也不开 reverse。`/json/version` 不可达就停止，不尝试启动调试服务或更改设置。页面夹具模式另外要求设备解锁：

```sh
node tests/android-cdp-lab.mjs "$SERIAL"
node tests/android-cdp-lab.mjs "$SERIAL" --multi-world
node tests/android-cdp-lab.mjs "$SERIAL" --request-fixture
node tests/android-cdp-lab.mjs "$SERIAL" --extension-webui
```

`--request-fixture` 只在自己新建的 OTR Target 上测试 CDP Fetch：浏览器须报告 Target 属于同一临时 context，只能拦截本轮随机路径的精确回环候选请求。源站必须分别收到候选 1 / 0 / 1 次，对照三轮都到达，且浏览器报告拦截轮候选发生网络错误。它不调用 CEM DNR，也不提供普通标签的生产网络接入。

`--extension-webui` 先验证 `chrome://chrome-urls/` 可提交，再检查 `chrome://extensions/`。全程使用一次性 OTR context，不启动服务器或 reverse，不读取扩展清单，不尝试安装。退出码 0 表示探测完成，**须看 JSON 的 `extensions.status`**；`control.extensionRegistration` 仅表示已辨认的浏览器目录中是否列出、是否可点该项，目录未就绪或结构不同则为 `unobserved`。OTR 导航失败不能单独证明普通 Profile 中不存在扩展功能。

要验证与桌面原生安装相同的 CDP 命令是否注册，运行 `node tests/android-cdp-lab.mjs "$SERIAL" --extension-entry`。仅连接现有浏览器 socket，先检查 `Browser.getVersion` 和不存在的命令，再发送**不带必填安装路径**的 `Extensions.loadUnpacked`。`method-not-found` 表示本次连接未暴露该命令；`parameter-validation-reached` 表示命令进入参数校验，但不代表具备安装权限或安装成功；其他协议错误为 `inconclusive`，断连或对照错误不算阴性。该模式不操作任何标签、不列举扩展、不安装、不改 Chrome 设置。

仅在可信独占开发机运行；即使绑定 loopback，临时浏览器级端点在转发期间也不是按应用授权。页面夹具必须创建一次性 OTR context，浏览器入口探针不创建任何 context。结束后核查 `adb forward --list` 与 `adb reverse --list`。若导航时 USB 断开，脚本已请求 context 在连接断开时自动销毁，但设备端清理仍需重连后复核；仅清除错误日志对应的本轮残留端口，不执行 `--remove-all`。不要把创建后接管再导航，等同于网页直接打开的第一次导航。证据见 [Java](evidence/phase05-android-java-arm64.json)、[Android CDP 单 World](evidence/phase05-android-cdp.md) 与 [Phase 1.5 多 World](evidence/phase15-execution.md)。

## Phase 0：原始前置条件

- 独立 ARM64 Android 测试机，USB ADB 已获授权；Google Play 安装或更新正式 `com.android.chrome`。不修改、不重签、不清除 Chrome 数据。测试不需要主账号。
- 模块需要提供 **现代 Xposed API ≥102** 的已安装框架；仅能使用传统接口或早期 API 的 LSPosed 不兼容。先在管理器确认框架及模块支持的实际 API，不按项目名称、Magisk 版本或 APK 能安装推断。
- 按 [README](../README.md) 构建 v0.3 探针 `app/build/outputs/apk/debug/app-debug.apk`。它不是 Chrome APK；不要从不明镜像站下载或安装 Chrome。历史 v0.2 产物不随仓库分发。

## 记录环境及采集完整 APK 集合

在 Git Bash / POSIX Shell 中把 `<SERIAL>` 换成 `adb devices -l` 的指定设备序号。提取目录必须新建且为空；产物仅留本地。SDK 的 `apksigner` 和 `aapt` 用于只读分析。

```sh
adb devices -l
SERIAL='<SERIAL>'
adb -s "$SERIAL" shell getprop ro.product.cpu.abilist
adb -s "$SERIAL" shell getprop ro.build.version.sdk
adb -s "$SERIAL" shell pm list packages -i com.android.chrome
adb -s "$SERIAL" shell pm path com.android.chrome
adb -s "$SERIAL" shell pm list packages trichrome
adb -s "$SERIAL" shell dumpsys package com.android.chrome
```

`pm list packages -i` 中 `com.android.vending` 是来源线索，不是加密证明；`dumpsys` 供本地核对 `versionName`、`longVersionCode`、`primaryCpuAbi`、`splitNames` 和静态共享库依赖。根据 `dumpsys` 的 `usesStaticLibraries` 与 `usesLibraryFiles` 确认库包；不要仅凭包名称前缀、ABI 或 versionName 猜测配对。APK 应包含 base 和设备安装的全部 split，不可混合不同设备或不同次更新。

```sh
out=$(mktemp -d)
(
  set -o pipefail
  for package in com.android.chrome com.google.android.trichromelibrary; do
    mkdir "$out/$package" || exit 1
    if command -v cygpath >/dev/null 2>&1; then
      local_dir=$(cygpath -am "$out/$package") || exit 1
    else
      local_dir="$out/$package"
    fi
    adb -s "$SERIAL" shell pm path "$package" | tr -d '\r' |
      while IFS= read -r entry; do
        case "$entry" in
          package:/*/*.apk)
            remote=${entry#package:}
            MSYS2_ARG_CONV_EXCL='*' adb -s "$SERIAL" pull "$remote" "$local_dir/${remote##*/}" || exit 1
            ;;
        esac
      done || exit 1
  done
) && printf '%s\n' "$out"
```

`pm path` 可能不列出静态库 APK，即使 Chrome 确实依赖它。若库目录为空或 Chrome 声明了其他库名，按 `dumpsys package com.android.chrome` 的 `usesLibraryFiles` 中列出的实际 APK 路径，逐个 `adb -s "$SERIAL" pull` 到独立的库目录；在 Git Bash 保留 `MSYS2_ARG_CONV_EXCL='*'` 并用 `cygpath -am` 转换本机路径。核对库 Manifest 的名称、版本及实际证书能满足 Chrome 的 `uses-static-library`。采集前后再次比较 `pm path` 和版本；若发生更新则重新采集，不使用混合证据。

用 Python 3.11+ 执行离线审计。设置 `ANDROID_HOME` 指向自己的 SDK；在 Windows Git Bash 中可使用带盘符和正斜杠的路径。使用新的报告文件路径：

```sh
sdk_tools="${ANDROID_HOME:?请先设置 ANDROID_HOME}/build-tools/36.0.0"
python -I tools/apk_audit.py --build-tools "$sdk_tools" \
  --out artifacts/play-arm64-static.json \
  '<采集目录>/com.android.chrome/*.apk' \
  '<采集目录>/com.google.android.trichromelibrary/*.apk'
```

第二个模式仅在已采集对应库时加入，替换成实际目录。工具按每份 APK 分开校验签名、汇报 DEX 类/方法定义与仅字符串线索、枚举 native 条目并解析 ARM64 ELF（GNU Build ID、未压缩内容 SHA-256、动态导出统计）；`--trusted-fingerprint` 只接受独立可信的已知指纹，未提供时不会自动认证 Play 来源。审计 JSON 可能含本机路径，分享前清洗。对照证据时以指定包、版本、ABI、`uses-static-library`、实际库证书和设备期望 split 集为准。动态导出证据不是生产能力授权；参见 [Phase 4.1 Native 证据](evidence/phase41-native-host.md)。

在已验签、版本一致的 APK 集合上，可从 `assets/` 单独读取 `.pak` 或带构建后缀的 `.pak+…+` 文件，将每个成员保存为新目录中的独立文件，再运行 `node tools/chrome-webui-pak.mjs <已提取的资源包>`。此 Node 24 工具只解析 GRIT v5；资源超限或包格式异常时应记录无法判断，不能报告无扩展页。先用 `chrome-urls-app` 核对目录对照，再看两项扩展页标记；若有条件，以同主版本桌面 Chrome 的 `resources.pak` 作独立正向对照。离线标记不授权 Chrome 运行能力。

## 探针安装与回归

1. **基线**：先打开未经修改的 Chrome，浏览测试网页，确认正常加载、刷新、切换、关闭/重开标签以及正常设置；若需确认同步，用隔离测试账号并在启用前后一致操作。记录应用版本和可复现步骤。
2. **安装**：`adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk`。Android 应返回 `Success`；它没有启动图标。按包名 `dev.cem.probe`（APK 标签 `CEM Phase 0 Probe`）找到并启用模块，确认管理器显示的静态作用域只包含 `com.android.chrome`，按管理器要求冷启动 Chrome。测试前记录设备时间，不需要清空系统日志。
3. **取日志**：`adb -s "$SERIAL" logcat -d -v threadtime -s CEMProbe:I LSPosedFramework:I`，筛选 `phase=0;event=`。本轮框架用 `LSPosedFramework` 作 Android tag，把 `CEMProbe` 写在消息正文；只看 `CEMProbe:I` 会漏报。若两者均未输出，再用框架管理器的模块日志搜索。导出时只保留本模块的事件和必需版本行，删除设备、进程及会话标识。
4. **验收**：在同一个 Chrome 主进程确认 `module_loaded;probe=lifecycle_v3`（历史 v0.2 为 `split_v2`）、`package_ready`、四条 `loader=package_ready`、`startup_hook;result=armed`、`split_probe;split=chrome;result=available`、四条 `loader=chrome_split` 和 `startup_hook;result=removed`。在 `158.0.8127.42` 实测回调加载器四项为 `not_visible`、Split 四项为 `linkable`；`not_visible` 仅表示在当前加载器不可见。`probe_stopped`、缺失、重启循环或 Chrome 功能回归均记录为未通过。无任何 `runtime` / `storage` 或 JS 注入成功的预期输出。
5. **停用与比对**：停用模块，再次冷启动 Chrome，确认没有新增 `CEMProbe` 事件，Chrome 原有行为仍正常。无需清除 Chrome 数据；需要时仅卸载 `dev.cem.probe`。

## v0.3 真机页面生命周期夹具

安装并启用 v0.3 探针后，用已审计的 Chrome `158.0.8127.42` ARM64 **解锁手机并保持屏幕亮着**。以下命令会冷启动 Chrome，使用两个本地测试标签页；先保存正在编辑的网页内容。测试结束后可以手动关闭夹具页。

```sh
python -I tests/android-lifecycle-lab.py "$SERIAL" --restart --switch
```

- 脚本通过一个临时 ADB reverse 提供本地 A/B 页面。A 自动刷新一次，然后打开 B；`--switch` 额外尝试标准上一标签页键盘快捷键。退出时撤销自己的转发。
- 同一主进程须有 `probe=lifecycle_v3`（取代 `split_v2`）及 `event=lifecycle_probe;result=armed`。通过不能只看 `armed`：还要在 JSON 中验证 A/A 刷新共用 Tab 和 WebContents、B 的 Tab 不同、主框架导航结束事件匹配，以及 `switched_back_to_a` 的独立结果。
- 锁屏会使页面测试无法可靠执行。不要把 HTTP 超时、没收到 `fixture_document` 或快捷键未切换当作通过；也不由 `navigation_finished` 推断成功提交或 `document_start`。
- [解锁后通过的 ARM64 真机复测 JSON](evidence/device-arm64-phase0-lifecycle.json)：A 收到两次请求、B 收到一次；A 刷新和回切时复用对象对，B 使用另一组对象；A 关联到一条主框架导航结束回调。首次锁屏时等待 A 请求超时，未通过。

## Phase 1 的后续用例（当前 APK 不运行）

用 `tests/fixtures/extension-{a,b}` 原始 Manifest 和各自脚本执行加载测试；首脚本断言参照 `tests/fixtures/first.html`，不能以日志替代。运行顶层、同源 iframe、OOPIF、直接窗口创建、刷新、前后台切换、renderer 崩溃恢复、Chrome 重启、权限撤销和无痕测试。首脚本须同时见到 A/B 就绪但看不到隔离变量或特权绑定；攻击负例还应测试跨扩展、跨上下文和旧文档身份重放。
