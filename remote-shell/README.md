# ZCode Remote Shell (Android)

轻量、常驻、免重复载入的 **ZCode Remote** 原生 Android 网页壳（包名 `com.vimalinx.zcremoteshell`）。

## 核心特性

- **极致轻量**：纯原生 Kotlin + AndroidX WebKit，复用系统 Chromium WebView 内核，R8 压缩后 Release APK 仅约 **2.8 MB**。
- **零重载常驻架构**：进程级单常驻 `WebViewHolder` + 完整 `configChanges` + 返回键映射 `popstate` + 首页根态退后台保活（`moveTaskToBack`），切应用/回桌面再次打开 0ms 热恢复。
- **静态资源加速引擎**：`shouldInterceptRequest` 将 `/remote/vN/.../assets/*` 不可变哈希模块永驻本地磁盘缓存（128 MiB LRU），配合入口 HTML 按 `app_version` 分桶的 **SWR 瞬开缓存** 与后台新版本预热提醒，兼顾秒开与上游自动跟进。
- **实时任务状态与 HyperOS 焦点通知**：
  - 零侵入标准 Web API 桥接（`DOCUMENT_START` 被动控制帧观测 + 节流语义 DOM 观测 + `window.Notification` 桥接）。
  - 自动支持 **Xiaomi HyperOS 焦点通知（`miui.focus.param` / `miui.focus.pics`）**、**Android 16+ 实时活动（`ProgressStyle` / `POST_PROMOTED_NOTIFICATIONS`）** 与通用原生实时进度/计时通知，并带锁屏隐私脱敏。
- **后台防断连与短切缓冲**：三档保活模式（省电 / 智能 15 分钟自动休眠 / 长时挂机）+ 可配置可见性防抖（0s / 20s / 45s）。
- **多方式安全配对**：支持 ZCode Desktop v4.1.2+ Relay V2 链接、ZCode 账号直连（OAuth）、旧版二维码链接及离线 CameraX + ZXing 扫码；凭据经 `AndroidKeyStore` AES-256-GCM 加密存储。

## 本地构建

```bash
cd remote-shell
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

输出路径：
- Debug：`remote-shell/app/build/outputs/apk/debug/app-debug.apk`
- Release（未签名）：`remote-shell/app/build/outputs/apk/release/app-release-unsigned.apk`
