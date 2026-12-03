# ZCode Remote Shell (Android)

轻量、常驻、免重复载入的 **ZCode Remote** 原生 Android 网页壳（包名 `com.vimalinx.zcremoteshell`，当前版本 **v0.2.0**，详见 [CHANGELOG.md](CHANGELOG.md)）。

## 核心特性

- **极致轻量**：纯原生 Kotlin + AndroidX WebKit，复用系统 Chromium WebView 内核（无 Electron、无第三方浏览器依赖），R8 压缩后 Release APK 约 **2.8 MB**。
- **100% 应用内 WebView 闭环**：
  - 同页外链与 OAuth 授权（`zchat.z.ai` / `chat.z.ai` 等）直接在主 WebView 内完成并共享 Cookie/缓存，顶部自动浮现精简导航栏（支持一键「返回 ZCode」）。
  - `target="_blank"` / `window.open()` 弹窗以应用内二级 WebView 浮层打开，共享同一套 Cookie/缓存，底层 ZCode WebSocket 与页面状态保持活跃零重载。
- **零重载常驻架构**：进程级单常驻 `WebViewHolder` + 完整 `configChanges` + 返回键分级导航 + 首页根态退后台保活（`moveTaskToBack`），切应用/回桌面热恢复无需重新加载。
- **GZIP 压缩静态资源加速引擎**：
  - `shouldInterceptRequest` 将 `/remote/vN/.../assets/*` 不可变哈希模块以 **透明 GZIP 压缩 + 流式解压** 落盘（32 MiB 紧致 LRU 上限 + 14 天过期旧版本自动回收，磁盘占用缩减约 70%+）。
  - 入口 HTML 按 `app_version` 分桶的 **SWR 瞬开缓存** 与后台新版本预热提醒，兼顾秒开与上游自动跟进。
- **实时任务状态、HyperOS 焦点通知 & 超级岛**：
  - 零侵入 `DOCUMENT_START` 被动控制帧观测 + 节流语义 DOM 观测 + `window.Notification` 桥接。
  - 双协议支持 **Xiaomi HyperOS 1（v1 `templateBaseScene`）**、**HyperOS 2/3/4（`param_v2` / 超级岛）** 及 **Android 16+ 免白名单实时活动（`POST_PROMOTED_NOTIFICATIONS` / `ProgressStyle` / `setShortCriticalText`）**，并带锁屏隐私脱敏与原生实时进度/计时降级展示。
- **控制面板入口**：点击或内滑屏幕右侧中上方的半透明竖条浮标、点击通知栏「控制面板」按钮，或长按桌面应用图标即可呼出。
- **后台防断连与安全配对**：三档保活模式（省电 / 智能 15 分钟自动休眠 / 长时挂机）+ 可配置可见性防抖（0s / 20s / 45s）；支持 ZCode Desktop v4.1.2+ Relay V2 链接、ZCode 账号直连及离线 CameraX + ZXing 扫码；凭据经 `AndroidKeyStore` AES-256-GCM 加密存储。

## 本地构建

```bash
cd remote-shell
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

输出路径：
- Debug：`remote-shell/app/build/outputs/apk/debug/app-debug.apk`
- Release（未签名）：`remote-shell/app/build/outputs/apk/release/app-release-unsigned.apk`
