# Phase 3.1 Chrome 适配器离线证据

日期：2026-12-02。范围是已授权的 Android 17 / ARM64 测试设备上的 Google Play Chrome Stable。分析只读取 APK/DEX，不安装、不加载、不执行、不写设备；APK 与 DEX 不进入仓库。

## 输入与来源

| 构建 | 输入 | 身份来源 | 证据等级 |
|---|---|---|---|
| `158.0.8127.107` / `812710704` | 设备拉取的 6 份 Split APK | 本次 aapt/apksigner 读取；签名验证通过，证书 SHA-256 为目录值 | `AUDITED` |
| `158.0.8127.42` / `812704204` | 早前审计留存的 4 个 DEX；APK 当前不在本机 | 从 `artifacts/play-stable-158.0.8127.42-arm64-static.json` 导入包名、版本、签名与 ARM64 事实；本次未重新验签 | `VERIFIED` |

`.42` 的 DEX 结构与菜单锚点由本次工具重新解析；身份字段在证据中标记为 `identitySource=imported-static-audit`，不把导入事实说成本次验签结果。

## 解析结果

- `.107` 菜单锚点：`menuActionParam=rgh`、`listItem=cyf`、`modelList=dyf`、`buildBaseReturn=bvl`；其余菜单锚点与 `.42` 相同。
- `.42` 菜单锚点：`ogh`、`zxf`、`ayf`、`yul`。
- 两构建的宿主帧 ID 类分别为 `tsb`（`.42`）与 `wsb`（`.107`）。
- **修正**：旧 `.42` DEX 的 `TabImpl` 直接继承 `java.lang.Object`，只有 `destroyInternal(boolean): int`。此前目录中的 `destroyInternal(int, boolean): boolean` 不适用于该构建，已改为 `BOOL_TO_INT`。
- 菜单结构与宿主结构独立解析；原生执行在两侧都只报告 `GATED`，没有因为锚点匹配而开放。

完整锚点、逐项检查和输入文件 SHA-256 见同目录的两个 JSON 文件。JSON 已去除绝对路径、设备标识和临时目录；只保留文件名、哈希与有界枚举。

## 工具与复现

```bash
# 当前已拉取的 6 份 Split APK
python3 -I tools/chrome_adapter.py --apk <base.apk> <split_chrome.apk> <split_config.*.apk> <split_on_demand.apk> \
  --out docs/evidence/phase31-chrome-adapter-107.json

# 旧 .42 DEX；身份从既有静态审计 JSON 导入
python3 -I tools/chrome_adapter.py --dex <base-classes.dex> <split_chrome-classes.dex> <split_on_demand-classes.dex> \
  --identity-json artifacts/play-stable-158.0.8127.42-arm64-static.json --no-external-tools \
  --out docs/evidence/phase31-chrome-adapter-42.json

# 无 APK 的回归与证据漂移检查
python3 -I tools/test_chrome_adapter.py -v
python3 -I tools/chrome_adapter.py --check-evidence docs/evidence/phase31-chrome-adapter-107.json
```

工具对 DEX 表、字符串/类型/类数量、类成员总数、ZIP 条目与解压字节均设上限；遇到越界或异常结构只报告失败，不崩溃、不执行输入。`apksigner`/`aapt` 仅作为外部元数据工具，缺失时标记为不可用而非推断。

## 限制

- 这是静态结构证据，不证明菜单已注入、宿主回调已运行或扩展已执行；`.107` 的真机菜单/宿主验收仍未完成。
- `.42` 的 `VERIFIED` 沿用既有构建/菜单审计；本轮只修正了宿主 `destroyInternal` 结构，未重新做该构建的宿主回调真机验收。
- `.42` 本次没有 APK，签名与 ABI 事实来自早前审计，未重新验证；DEX 文件仅用于结构复核。
- 锚点是 R8 产物，只对精确签名构建有效；不能外推到相邻版本、其他 ABI 或其他渠道。
- 证书匹配不等于 Google Play 发布证明或签名谱系验证。
