# Phase 3.0：官方扩展安装基线

采集日期：2026-12-01。包通过 Google Chrome 扩展官方分发端点获取，查询的 Chrome 版本为设备实测 `158.0.8127.42`。下载文件只在各自独立的临时目录中按 CRX/ZIP 元数据读取，没有执行扩展代码。

## AdGuard AdBlocker

- 扩展 ID：`bgnkhhnnamicmpeenaelnjfhikgbkllg`
- Manifest 版本：`5.6.2.9`，MV3
- CRX 文件大小：31,982,744 bytes；SHA-256：`8b6e550e4f7c101bac92ae79812e23c95e04440e95dac9ddba7e12be8c09e6a4`
- ZIP 条目：386（261 个文件、125 个目录）；压缩后载荷 31,922,635 bytes；条目声明的总展开大小 153,764,035 bytes
- Manifest 声明 55 个静态 DNR Ruleset，总展开大小 120,060,588 bytes；其中 1 个初始启用。
- `_locales/` 有 103 个条目、3,065,254 bytes。
- 最大条目：`filters/declarative/ruleset_3/ruleset_3.json` 24,974,893 bytes、`ruleset_2/ruleset_2.json` 21,297,729 bytes、`ruleset_255/ruleset_255.json` 17,558,233 bytes、`ruleset_208/ruleset_208.json` 12,704,481 bytes，以及 `pages/background.js` 9,038,281 bytes。
- ZIP 中央目录与各条目 CRC 检查通过。该项只表示 ZIP 结构完整；CEM CRX3 发布证明验证结果需由安装器验证后另行记录。

## Tampermonkey

- 扩展 ID：`dhdgffkkebhmkfjojejmpbldmpobfkfo`
- Manifest 版本：`5.5.1`，MV3
- CRX 文件大小：1,718,930 bytes；SHA-256：`b5167937817e636adeba462ed9bf9b32ff01c2888f78a9afc6aa4f8e655fe872`
- ZIP 条目：124（86 个文件、38 个目录）；压缩后载荷 1,701,956 bytes；条目声明的总展开大小 5,216,905 bytes
- 声明 `background.service_worker`、`options_page`、`options_ui`、`commands`、`incognito` 和 `<all_urls>` host permission。
- API 权限包含 `userScripts`、`scripting`、`offscreen`、`webRequestBlocking`、`webNavigation`、`tabs`、`cookies`、`alarms`、`contextMenus`、`notifications`、`storage` 等；`downloads` 为可选权限。
- ZIP 中央目录与各条目 CRC 检查通过。此包可用于核对 Manifest 拒绝原因；完整安装和签名结论仍以 CEM CRX3 验证器结果为准。

## 隔离安装矩阵（2026-12-01）

用 `OfficialCrxInstallTest` 对六款原样商店包执行 CEM CRX3 校验（要求 Google 商店发布证明）、流式快照、清单安装兼容解析、预览、持久提交、重开注册表与默认禁用检查。每个样本使用独立临时目录，结束后删除；不执行扩展代码，不写入用户真实安装库。

| 扩展 | 包 SHA-256 | 入口/展开字节 | 结果 |
|---|---|---|---|
| AdGuard `5.6.2.9` | `8b6e550e…c09e6a4` | 261 文件，153,764,035 bytes | 验签、提交、重读通过；新安装保持禁用 |
| Tampermonkey `5.5.1` | `b5167937…65fe872` | 86 文件，5,216,905 bytes | 同上 |
| Stylus `2.4.18` | `a41690b6…09ce8dea` | 181 文件，4,185,903 bytes | 同上 |
| Dark Reader `4.9.135` | `0b7857ae…d40a9d` | 89 文件，3,230,171 bytes | 同上 |
| 沉浸式翻译 `1.35.4` | `318ccb6a…51be70` | 164 文件，53,725,600 bytes | 同上 |
| uBlock Origin Lite `2026.1124.1811` | `5a6592fe…ae01508` | 933 文件，33,323,882 bytes | 同上；清单含以 `/` 开头的扩展根资源路径 |

所有样本的发布证明字段一致，重读后包身份、版本和资源总数不变。**这只证明 CEM 安装器可以接受这些包并保存在私有快照中。** 它不等于 Android 真机安装、Chrome 实际加载扩展、MV3 Worker 执行、DNR 请求拦截、`userScripts` 运行或任何网站上的功能通过。Manifest 兼容视图仍会列出大量未支持声明；例如 AdGuard 的 55 个 DNR 规则集与 Tampermonkey 的 `userScripts`、`offscreen` 都不会进入可执行子集。

## 受支持 Chrome 构建的真机安装（2026-12-02）

在 Android 17 / API 37 / ARM64、Google Play Chrome `158.0.8127.42`（`812704204`）上，从 Chrome 三点菜单打开 CEM 的 **扩展程序 → 安装**，对 AdGuard `5.6.2.9`、Tampermonkey `5.5.1` 完成官方商店签名预览与确认。两款原样包均进入 CEM 私有库、默认禁用；开关经管理进程确认后可往返，`state.json` schema 2 记录的包哈希与 JVM 基线一致。AdGuard 的落盘快照为 153,785,611 bytes。Android 私有目录的 `Files.getFileStore` 可能抛 `SecurityException`，改用 `File.usableSpace` 回退后安装烟测通过。该过程未加载或执行第三方扩展代码。

初次实测发现预览和列表显示 `__MSG_name__`、`__MSG_extName__`。修复只在管理界面读取各扩展快照内的 `_locales/<locale>/messages.json`，用于显示名称和预览简介；按 CEM 界面语言、语言级目录、清单默认语言逐条回退。找不到可用译文时保留原文，不改签名、状态文件、清单原文或执行权限，也不实现 `chrome.i18n`。

## Play Chrome 更新后的复测（2026-12-02）

| 环节 | 实测结果 |
|---|---|
| Chrome `158.0.8127.107`（`812710704`） | 冷启动后打开并滚动三点菜单，无 CEM 扩展项。CEM 已收到宿主诊断，显示 `Adapter: UNSUPPORTED`、`Menu: UNSUPPORTED`、`UNKNOWN_CHROME_BUILD`。未修改白名单，没有替换、降级、重签或清除 Chrome。此构建无法重测 Chrome 面板本地化或“管理”跳转。 |
| CEM 覆盖安装与既有数据 | 覆盖安装同签名 CEM 后启动独立管理页，两个旧安装仍为当时保留的启用状态。名称显示为“AdGuard 广告拦截器”和“篡改猴”。本轮覆盖安装前后及取消商店预览、移除自签夹具后，两份原有 `state.json` 和 `snapshot-*.snap` 的 SHA-256 完全一致。 |
| CEM 官方包预览 | AdGuard 手动更新从 `5.6.2.9` 获得 `5.6.2.11` 预览，显示中文名称和简介；Tampermonkey 通过官方详情链接预览 `5.5.1`，同样显示本地化字段。两次均取消，未提交。 |
| CEM 自签夹具 | 用系统文件选择器导入 `1.0`，显式授予 `storage`，新装停用；用同一签名更新到 `2.0`，保留已勾选授权；撤销后确认安装仍存在、授权为空，最后通过 UI 仅卸载该夹具。 |
| 隔离 `deviceSmoke` | 通过 JNI、签名包提交／重读／损坏包拒绝、封存包名称解析；AdGuard `5.6.2.11` 和 Tampermonkey `5.5.1` 均 `READY`。公开小样本 `1.11` 通过实机下载、发布证明及提交，同版本查询返回 `STORE_NO_UPDATE`。独立启动器与真实 Shell UID 拒绝也通过。 |

## 安装器限制定位

AdGuard 官方包没有超过旧 CRX 的 32 MiB 上限。按 ZIP 中央目录的文件顺序累加，在 `filters/declarative/ruleset_18/ruleset_18.json` 达到 17,740,986 bytes，最先超出旧 16 MiB 总展开上限；包内后续条目也超过旧 8 MiB 单条目上限。最大条目压缩比约 15.43:1。下一步依据安装器实际边界调整为受限流式处理和文件化不可变快照，保留每文件大小、总字节数、条目数、路径冲突、压缩比、磁盘空间及事务回滚检查。Tampermonkey 包仅 5,216,905 bytes，适合独立定位 Manifest 字段/权限分类问题，与 AdGuard 资源上限无关。
