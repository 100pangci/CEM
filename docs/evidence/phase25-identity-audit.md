# Phase 2.5：Java World 与 CDP 身份关联审计

日期：2026-11-30。目标为用户设备上的 Play Chrome `158.0.8127.42` / `812704204`、ARM64。本记录仅做 APK DEX 与 Chromium 158 源码接口对照，不运行浏览器行为实验，也不开放生产宿主能力。

## APK 中的 Java 调用 ABI

从设备上安装的 `split_chrome.apk` 静态读取 `classes.dex`，目标 APK 定义了：

```text
RenderFrameHost.executeJavaScriptInIsolatedWorld(String, JavaScriptCallback): void
RenderFrameHostImpl.executeJavaScriptInIsolatedWorld(String, JavaScriptCallback): void
```

`RenderFrameHostImpl` 的 DEX 实现将 `0x4` 放入 world ID 参数，再调用 Chrome 的 JNI/native 桥接。因而本构建确实有一个固定执行于 world 4 的二参数包装方法；`Chrome158Bindings` 当前的精确反射签名符合这个特定 APK。上游 Chromium 158 Java 源 API 则显式接收 `script, worldId, callback` 三个参数。这个 APK 与源码的差异只能作为该版本、该签名的二进制事实，不能推广到其他 Chrome 构建或后续版本。

静态结果没有证明 world 4 的私有性。Chromium 将 embedder isolated world ID 限定在 `1..11`，没有给 4 定义专用所有者；同一整数在同一 frame/renderer 中可复用。隔离世界分离 JavaScript 全局，但仍共享 DOM、布局和用户事件。

## 为什么这还不能建立生产文档身份

- `WebContents` / RFH 观察与这个包装方法只能定位当前宿主对象，不能单独证明异步回调仍属于同一个已提交 Document。导航、BFCache、prerender、renderer 变更等仍需明确的文档代际和失效规则。
- Chromium 158 的 `Runtime.executionContextCreated` 不含整数 world ID 或 loader ID。world 4 没有由该 Java API 设置的名字；CDP 不能仅凭该事件将一个 context 唯一识别为这个 Java world。
- 现有 `ChromeCdpBindingIngress` 按随机名称匹配 `Page.createIsolatedWorld` 创建的 Debug 实验 context；它不是 world 4 的关联器，也不能作为生产授权入口。
- 一次性挑战至多是瞬时的 Host/CDP 关联票据，不是文档 ID，也不是扩展授权凭据。浏览器级 CDP 仍是完整调试能力；不得将原始 CDP 或任意 Target、表达式、命令转交扩展。

## 决策与范围

`Chrome158Bindings` 继续只对精确版本、签名和 ABI 使用这个二参数包装方法。代码注释明确 world 4 不是保留或私有命名空间。`HostCapabilities.production` 继续为空；当前 Java fixture 与 CDP disposable-target lab 均不授权普通标签页或真实扩展。

生产接线仍须先有可信、可撤销的 `WebContents → Target/Session → Frame → Document → ExecutionContext` 关联，而且不能以 URL、标题、world 数字、对象地址或网页自报信息替代。若可用宿主边界无法提供文档代际与完整失效信号，就保持生产执行关闭，不把浏览器级 CDP 挑战提升为安全信任根。

## 验证边界

本轮只从设备复制 Chrome 主代码 split 并解析 DEX 方法与字节码；未更改 Chrome、未启动/重启 Chrome、未执行双 World 或 echo RPC，也未执行 BFCache、prerender、OOPIF 或多 DevTools session 行为测试。