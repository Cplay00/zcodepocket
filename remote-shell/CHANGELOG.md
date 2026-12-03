# Changelog — ZCode Remote Shell

All notable changes to **ZCode Remote Shell** (`com.vimalinx.zcremoteshell`) are documented in this file.

## [0.2.0] - 2026-12-03

### Added
- **100% 应用内 WebView 内核承载**：
  - 彻底移除外部默认浏览器与 `CustomTabs` 跳转（并剔除 `androidx.browser` 依赖），全站链接与授权跳转均在 App 内同一 WebView 内核与 `CookieManager` 下运行，彻底避免跨浏览器 Cookie 与登录态割裂。
  - 新增应用内二级浮层 WebView（承载 `target="_blank"` / `window.open()` 弹窗与外链），底层 ZCode Remote 主连接与 WebSocket 保持常驻零重载；若授权弹窗回跳至 `https://zcode.z.ai/remote/v*`，自动接管回主页面并关闭浮层。
  - 主 WebView 访问非 `zcode.z.ai` 页面时自动显示精简顶部导航栏（后退 / 标题与域名 / `返回 ZCode` 一键按钮 / 刷新），回到 ZCode 后自动隐藏恢复全屏。
- **磁盘缓存体积优化（GZIP 透明压缩与自动回收）**：
  - `AssetCacheEngine` 对可压缩静态资源（JS / CSS / JSON / SVG / WASM / TTF）启用透明磁盘 GZIP 压缩 + 流式解压（16 KiB 缓冲，无内存峰值），将典型 ZCode v4.1.2 静态缓存占用从 ~18 MB 压缩至 ~4–5 MB（减少约 70%+）。
  - 启动时自动后台原地迁移压缩旧版未压缩 `.bin` 模块，免重新下载。
  - 缓存上限从 `128 MiB` 收紧为 `32 MiB`（清理目标 `20 MiB`），新增 14 天过期旧版本模块与废弃入口 HTML 自动回收；响应头返回 `Cache-Control: private, max-age=0, no-store` 防止 Chromium HTTP 缓存重复存储。
  - 控制面板「清理静态缓存」同步清理 WebView 磁盘缓存（不清除登录 Cookie 与 LocalStorage），并实时展示静态缓存与应用总缓存大小。
- **实时通知 UI 重构与多系统适配**：
  - 彻底移除通知卡片右侧 `Z` 图标（取消 `setLargeIcon`、`param_v2.picInfo` 与 HyperOS 1 `pic_large`）。
  - 借鉴滴滴出行等实时活动视觉规范，重构 HyperOS 2/3/4 `param_v2` 为上下两段式卡片（`baseInfo` 主副标题 + 分割线 + `hintInfo` 状态提示与胶囊操作按钮 `miui.focus.actions`），并在 Android 16+ / HyperOS 4 上采用紧凑两行主副信息 + 状态配色 `ProgressStyle` + 双胶囊操作栏，消除 `subText` 重复行与三按钮拥挤。
  - 新增 `OemLiveAdapter` 多定制系统适配层：Android 16+ 原生 `POST_PROMOTED_NOTIFICATIONS` / `ProgressStyle` 通用驱动 **HyperOS 3.1/4 超级岛、ColorOS 16 流体云、OriginOS 6 原子岛、One UI 8 实时通知与 Pixel**；定向适配 **HyperOS 1/2/3/4** 与 **Flyme 10/11/12 实况胶囊**。
- **全应用文案减噪、可拖动悬浮控制按钮与首次气泡向导**：
  - 清除通知栏（如「切回即续 · 15分钟闲置休眠」「实时焦点已就绪」）、控制面板、配对页及扫码页中的多余描述与冗余小字，核心状态以单行直观呈现。
  - 控制面板入口升级为半透明磨砂悬浮按钮，支持全屏 2D 自由拖动、松手平滑吸附左/右侧边并持久化位置（动态更新侧边返回手势豁免区）。
  - 新增首次进入会话时的气泡向导（「点按打开面板，拖动可换位」+「知道了」），操作或关闭后持久隐藏不打扰。

### Fixed
- **真实任务运行态精准识别**：修正 `DocumentStartBridge` 对 ZCode Remote v4.1.2 任务行选择器（`[data-task-item-key] .animate-spin` / `[data-testid^="task-item-"] .animate-spin`），并从 `.task-title-marquee-track > span` 精准提取真实任务标题。
- **中国区 / 全球区 OAuth 闭环与状态栏配色**：支持 `zchat.z.ai` 与 `chat.z.ai` 在主 WebView 内完成授权并动态匹配浅/深色状态栏图标。
- **右侧浮标避让 HyperOS 返回手势**：默认位置上移至屏幕右侧中上区（`0.24f`，高于 HyperOS `GestureStubRight` 热区），扩大触控区至 `36dp × 68dp`，保留 AOSP `systemGestureExclusionRects` 兼容其他机型，仅纵向拖动时持久化位置。
- **控制面板与扫码页打磨**：控制面板延后至 `post` 展开消除 `requestLayout() during layout` 警告、精简 HyperOS 4 能力说明并适配底部导航栏安全区；扫码页固定亮色状态栏图标并在 `finish()`/`onStop()` 提前置空 `Preview.surfaceProvider` 并释放 CameraX，消除 `BufferQueue has been abandoned` 日志及 `QrScannerActivity` 泄漏（`Activities` 严格回落至 `1`）。
- **浮层 WebView 内存卫生与防重定向抢占**：修正关闭浮层前必须先完成 `WebView` 卸载与 `destroy()` 再重置 `MutableContextWrapper.baseContext` 的销毁顺序，避免 Chromium `AwContents` 无法从 `MainActivity.mCallbacksController` 注销导致 Android 17 / HyperOS 4 浮层滞留（实测关闭后 `WebViews` 严格回落至 `1`）；「返回 ZCode」按钮增加短时非手势重定向屏蔽，防止外站自动定时跳转抢占返回。

---

## [0.1.0-shell] - 2026-12-03

### Added
- 初始构建纯原生 Kotlin + AndroidX WebKit 轻量外壳（`com.vimalinx.zcremoteshell`，Release APK ~2.8 MB）。
- 进程级单常驻 `WebView`、完整 `configChanges`、防误退后台保活（`moveTaskToBack`）与短切防重连缓冲（Visibility Debounce Shield）。
- 入口 HTML SWR 瞬开缓存与不可变静态模块磁盘缓存引擎。
- 离线 CameraX + ZXing 扫码配对、ZCode v4.1.2 Relay V2 / 账号直连解析与 `AndroidKeyStore` AES-256-GCM 加密配置库。
- `UrlSafetyGuard` 离线 SSRF/内网地址拦截、安全应用内 OkHttp 下载器与前台保活服务。
