package com.vimalinx.zcremoteshell.webview

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.vimalinx.zcremoteshell.notify.AgentLiveState
import com.vimalinx.zcremoteshell.security.OfficialLinkParser
import org.json.JSONObject

/**
 * Standard-Web-API-only DOCUMENT_START runtime bridge.
 *
 * Hardening:
 * - Origin pinned to https://zcode.z.ai with redundant sourceOrigin check & 16 KiB message cap.
 * - Privacy-safe live status emission (never scrapes raw permission command text into lockscreen).
 * - Tracks activeRelayWs so stale replaced socket close events never overwrite healthy state.
 * - Streaming-aware 550ms cooldown + 14.1s auto-revert timer from 'done' -> 'idle'.
 */
object DocumentStartBridge {
    const val JS_OBJECT_NAME = "zcodeShell"
    private const val MAX_MESSAGE_CHARS = 16_384
    private val HEX_COLOR_REGEX = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")

    interface BridgeListener {
        fun onThemeChanged(surface: String, color: String)
        fun onPageTitleChanged(title: String)
        fun onWebNotification(title: String, body: String, tag: String?)
        fun onLiveStatusChanged(
            state: AgentLiveState,
            taskTitle: String,
            detailText: String,
            runningCount: Int,
            pendingCount: Int,
        )
        fun onDocumentReady()
    }

    fun install(
        webView: WebView,
        initialDebounceSec: Int,
        initialNotifyBridge: Boolean,
        listener: BridgeListener,
    ) {
        val allowedOrigins = setOf(OfficialLinkParser.OFFICIAL_ORIGIN)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            try {
                WebViewCompat.removeWebMessageListener(webView, JS_OBJECT_NAME)
            } catch (_: Throwable) {
                // Ignore if not previously registered
            }
            WebViewCompat.addWebMessageListener(webView, JS_OBJECT_NAME, allowedOrigins) { _, message, sourceOrigin, isMainFrame, _ ->
                if (!isMainFrame) return@addWebMessageListener
                if (sourceOrigin.toString() != OfficialLinkParser.OFFICIAL_ORIGIN) return@addWebMessageListener
                val payload = message.data ?: return@addWebMessageListener
                if (payload.length > MAX_MESSAGE_CHARS) return@addWebMessageListener
                dispatchMessage(payload, listener)
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                buildDocumentStartScript(initialDebounceSec, initialNotifyBridge),
                allowedOrigins,
            )
        }
    }

    fun pushRuntimeConfig(webView: WebView, debounceSec: Int, notifyBridge: Boolean) {
        val js = "window.__zcodeShellBridge && window.__zcodeShellBridge.setConfig(${debounceSec * 1000}, $notifyBridge);"
        webView.evaluateJavascript(js, null)
    }

    fun notifyAppForegroundChanged(webView: WebView, isBackground: Boolean) {
        val js = "window.__zcodeShellBridge && window.__zcodeShellBridge.onNativeBackground($isBackground);"
        webView.evaluateJavascript(js, null)
    }

    private fun dispatchMessage(raw: String, listener: BridgeListener) {
        try {
            val json = JSONObject(raw)
            when (json.optString("type")) {
                "theme" -> {
                    val surface = if (json.optString("surface") == "light") "light" else "dark"
                    val fallback = if (surface == "light") "#f8f8f8" else "#161616"
                    val candidate = json.optString("color", fallback).trim()
                    val safeColor = if (HEX_COLOR_REGEX.matches(candidate)) candidate else fallback
                    listener.onThemeChanged(surface, safeColor)
                }
                "title" -> {
                    val title = json.optString("title", "").trim().take(120)
                    if (title.isNotEmpty()) listener.onPageTitleChanged(title)
                }
                "notify" -> {
                    val title = json.optString("title", "ZCode").trim().take(80).ifEmpty { "ZCode" }
                    val body = json.optString("body", "").trim().take(240)
                    val tag = json.optString("tag", "").trim().take(64).ifBlank { null }
                    listener.onWebNotification(title, body, tag)
                }
                "liveStatus" -> {
                    val state = AgentLiveState.fromWire(json.optString("state"))
                    val taskTitle = json.optString("taskTitle", "").trim().take(80)
                    val detailText = json.optString("detailText", "").trim().take(160)
                    val runningCount = json.optInt("runningCount", 0).coerceIn(0, 99)
                    val pendingCount = json.optInt("pendingCount", 0).coerceIn(0, 99)
                    listener.onLiveStatusChanged(state, taskTitle, detailText, runningCount, pendingCount)
                }
                "ready" -> listener.onDocumentReady()
            }
        } catch (_: Throwable) {
            // Malformed payload ignored
        }
    }

    private fun buildDocumentStartScript(initialDebounceSec: Int, initialNotifyBridge: Boolean): String {
        val initialGraceMs = initialDebounceSec.coerceIn(0, 120) * 1000
        return """
            (() => {
              if (window.__zcodeShellBridgeInstalled) return;
              window.__zcodeShellBridgeInstalled = true;

              const post = (obj) => {
                try {
                  if (window.$JS_OBJECT_NAME && typeof window.$JS_OBJECT_NAME.postMessage === 'function') {
                    window.$JS_OBJECT_NAME.postMessage(JSON.stringify(obj));
                  }
                } catch (_) {}
              };

              let graceMs = $initialGraceMs;
              let notifyBridgeEnabled = $initialNotifyBridge;
              let shieldActive = false;
              let shieldTimer = null;
              let syntheticRelease = false;

              const origVisDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');
              const origHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');

              const readRealVisibilityState = () => {
                try {
                  return origVisDesc && origVisDesc.get ? origVisDesc.get.call(document) : 'visible';
                } catch (_) {
                  return 'visible';
                }
              };

              const readRealHidden = () => {
                try {
                  return origHiddenDesc && origHiddenDesc.get ? Boolean(origHiddenDesc.get.call(document)) : false;
                } catch (_) {
                  return false;
                }
              };

              try {
                Object.defineProperty(document, 'visibilityState', {
                  configurable: true,
                  get: () => (shieldActive ? 'visible' : readRealVisibilityState()),
                });
                Object.defineProperty(document, 'hidden', {
                  configurable: true,
                  get: () => (shieldActive ? false : readRealHidden()),
                });
              } catch (_) {}

              const cancelShield = () => {
                if (shieldTimer !== null) {
                  clearTimeout(shieldTimer);
                  shieldTimer = null;
                }
                shieldActive = false;
              };

              const releaseShieldAndSuspend = () => {
                shieldTimer = null;
                if (!shieldActive) return;
                shieldActive = false;
                if (readRealHidden()) {
                  syntheticRelease = true;
                  try {
                    document.dispatchEvent(new Event('visibilitychange'));
                  } finally {
                    syntheticRelease = false;
                  }
                }
              };

              document.addEventListener('visibilitychange', (evt) => {
                if (syntheticRelease || graceMs <= 0) return;
                const realHidden = readRealHidden();
                if (realHidden) {
                  if (!shieldActive) {
                    shieldActive = true;
                    shieldTimer = setTimeout(releaseShieldAndSuspend, graceMs);
                  }
                  evt.stopImmediatePropagation();
                } else if (shieldActive) {
                  cancelShield();
                  evt.stopImmediatePropagation();
                }
              }, true);

              const suppressBriefBackgroundEvent = (evt) => {
                if (graceMs <= 0) return;
                if (shieldActive || readRealHidden()) {
                  if (!shieldActive) {
                    shieldActive = true;
                    shieldTimer = setTimeout(releaseShieldAndSuspend, graceMs);
                  }
                  evt.stopImmediatePropagation();
                }
              };

              window.addEventListener('pagehide', suppressBriefBackgroundEvent, true);
              document.addEventListener('freeze', suppressBriefBackgroundEvent, true);

              // --- Layer 1: Passive WebSocket outer control-frame observer (zero-copy skip for rpc-frame) ---
              let activeRelayWs = null;
              let wsConnState = 'unknown';
              let wsErrorHint = '';
              let scheduleLiveEval = () => {};

              try {
                const OrigWS = window.WebSocket;
                if (typeof OrigWS === 'function') {
                  const WrappedWS = function(url, protocols) {
                    const ws = protocols !== undefined ? new OrigWS(url, protocols) : new OrigWS(url);
                    const urlStr = String(url || '');
                    const isRemoteRelay = urlStr.includes('/api/v1/remote/ws') || urlStr.includes('zcode.z.ai/ws');
                    if (isRemoteRelay) {
                      activeRelayWs = ws;
                      wsConnState = 'connecting';
                      wsErrorHint = '';
                      scheduleLiveEval();
                      ws.addEventListener('message', (evt) => {
                        if (ws !== activeRelayWs) return;
                        const raw = evt && evt.data;
                        if (typeof raw !== 'string' || raw.length > 4096) return;
                        if (raw.indexOf('"rpc-frame') !== -1) return;
                        try {
                          const msg = JSON.parse(raw);
                          if (!msg || typeof msg !== 'object') return;
                          if (msg.type === 'auth_ack' || msg.type === 'pair_status_ack') {
                            wsConnState = msg.pair_status === 'matched' ? 'matched' : 'waiting';
                            wsErrorHint = '';
                            scheduleLiveEval();
                          } else if (msg.type === 'error') {
                            wsConnState = 'error';
                            wsErrorHint = '连接鉴权或桌面端状态异常';
                            scheduleLiveEval();
                          } else if (msg.type === 'data' && msg.payload && typeof msg.payload === 'object') {
                            const zt = msg.payload.zcode_type;
                            if (zt === 'workspace-bridge-ready') {
                              wsConnState = 'matched';
                              wsErrorHint = '';
                              scheduleLiveEval();
                            } else if (zt === 'bridge-degraded' || zt === 'workspace-bridge-error') {
                              wsConnState = 'reconnecting';
                              wsErrorHint = '桥接降级，正在恢复…';
                              scheduleLiveEval();
                            }
                          }
                        } catch (_) {}
                      });
                      ws.addEventListener('close', (evt) => {
                        if (ws !== activeRelayWs) return;
                        const code = evt && evt.code;
                        if (code === 4009) {
                          wsConnState = 'offline';
                          wsErrorHint = '会话已被其他设备接管';
                        } else if (code === 4010 || code === 4012) {
                          wsConnState = 'offline';
                          wsErrorHint = '桌面端已离线或工作区已关闭';
                        } else if (code !== 1000) {
                          wsConnState = 'reconnecting';
                        }
                        scheduleLiveEval();
                      });
                    }
                    return ws;
                  };
                  WrappedWS.prototype = OrigWS.prototype;
                  WrappedWS.CONNECTING = OrigWS.CONNECTING;
                  WrappedWS.OPEN = OrigWS.OPEN;
                  WrappedWS.CLOSING = OrigWS.CLOSING;
                  WrappedWS.CLOSED = OrigWS.CLOSED;
                  window.WebSocket = WrappedWS;
                }
              } catch (_) {}

              // --- Layer 2: Standard Web Notification bridge ---
              try {
                const NativeNotification = function(title, options) {
                  this.title = String(title || 'ZCode');
                  this.body = options && options.body ? String(options.body) : '';
                  this.tag = options && options.tag ? String(options.tag) : '';
                  if (notifyBridgeEnabled) {
                    post({ type: 'notify', title: this.title, body: this.body, tag: this.tag });
                  }
                };
                Object.defineProperty(NativeNotification, 'permission', {
                  configurable: true,
                  get: () => (notifyBridgeEnabled ? 'granted' : 'denied'),
                });
                NativeNotification.requestPermission = (cb) => {
                  const result = notifyBridgeEnabled ? 'granted' : 'denied';
                  if (typeof cb === 'function') cb(result);
                  return Promise.resolve(result);
                };
                NativeNotification.prototype.close = function() {};
                window.Notification = NativeNotification;
              } catch (_) {}

              // --- Layer 3: Low-overhead coalesced DOM live status observer ---
              let liveTimer = null;
              let doneRevertTimer = null;
              let lastLiveFingerprint = '';
              let prevLogicalState = 'idle';
              let completedHoldUntil = 0;

              const cleanText = (el, maxLen) => {
                if (!el) return '';
                const s = String(el.textContent || '').replace(/\s+/g, ' ').trim();
                return s.length > maxLen ? s.slice(0, maxLen) : s;
              };

              const extractTitleFromRow = (row) => {
                if (!row) return '';
                const marquee = row.querySelector('.task-title-marquee-track > span, .task-title-marquee-track, p');
                return cleanText(marquee || row, 48);
              };

              const extractActiveTaskTitle = () => {
                const runningSpin = document.querySelector('[data-task-item-key] .animate-spin, [data-testid^="task-item-"] .animate-spin');
                if (runningSpin) {
                  const row = runningSpin.closest('[data-task-item-key], [data-testid^="task-item-"]');
                  const t = extractTitleFromRow(row);
                  if (t) return t;
                }
                const activeItem = document.querySelector('[data-mobile-active-task="true"]');
                if (activeItem) {
                  const t = extractTitleFromRow(activeItem);
                  if (t) return t;
                }
                const h = document.querySelector('[data-mobile-page="chat"] header h1, [data-mobile-page="chat"] header [role="heading"]');
                if (h) {
                  const t = cleanText(h, 48);
                  if (t && t !== '任务会话') return t;
                }
                return '';
              };

              const cancelDoneRevertTimer = () => {
                if (doneRevertTimer !== null) {
                  clearTimeout(doneRevertTimer);
                  doneRevertTimer = null;
                }
              };

              const evaluateLiveStatus = () => {
                liveTimer = null;
                try {
                  const docTitle = String(document.title || '');
                  const mobilePageEl = document.querySelector('[data-mobile-page]');
                  const mobilePage = mobilePageEl ? mobilePageEl.getAttribute('data-mobile-page') : null;
                  const reconnectNotice = document.querySelector('[data-web-remote-control-reconnect-notice="true"]');
                  const busyBoot = !mobilePage && document.querySelector('[role="status"][aria-busy="true"]');

                  let state = 'idle';
                  let taskTitle = extractActiveTaskTitle();
                  let detailText = '';
                  let runningCount = 0;
                  let pendingCount = 0;

                  if (docTitle.includes('Sign In')) {
                    state = 'sign_in';
                    detailText = '请完成 ZCode 账号授权登录';
                  } else if (reconnectNotice) {
                    state = 'reconnecting';
                    detailText = '网络波动，正在自动重连桌面端…';
                  } else if (busyBoot) {
                    state = 'connecting';
                    detailText = '正在建立桌面端加密桥接…';
                  } else if (!mobilePage && (wsConnState === 'offline' || wsConnState === 'error')) {
                    state = 'offline';
                    detailText = wsErrorHint || '请检查桌面端状态或重新配对';
                  } else if (mobilePage) {
                    const permEl = document.querySelector('[data-permission-option-kind]');
                    const elicitEl = document.querySelector('[data-elicitation-dialog-card="true"]');
                    const homeBadgeCount = mobilePage === 'home'
                      ? document.querySelectorAll('[data-task-interaction-badge]').length
                      : 0;
                    pendingCount = (permEl || elicitEl ? 1 : 0) + homeBadgeCount;

                    const chatLoading = document.querySelector('[data-testid="chat-loading"][role="status"], [data-zcode-chat-loading-animate="true"]');
                    const liveTail = document.querySelector('[data-v4-running-live-tail="true"]');
                    const stopBtn = document.querySelector('button[data-testid="v4-stop"]');
                    const isChatRunning = Boolean(chatLoading || liveTail || stopBtn);
                    const runningTaskSpins = document.querySelectorAll('[data-task-item-key] .animate-spin, [data-testid^="task-item-"] .animate-spin').length;
                    const explicitRunning = document.querySelectorAll('[data-work-status="running"], [data-testid="background-bash-running"]').length;
                    const bgRunningCount = (mobilePage === 'chat' && isChatRunning)
                      ? 1
                      : Math.max(runningTaskSpins, explicitRunning);
                    runningCount = Math.max(isChatRunning ? 1 : 0, bgRunningCount);

                    const runtimeExitBanner = document.querySelector('[data-testid="agent-runtime-exit-banner"]');
                    const activeErrorDot = document.querySelector('[data-mobile-active-task="true"] [data-error-indicator="true"]');

                    if (pendingCount > 0) {
                      state = 'waiting';
                      // Privacy-safe summary (never scrapes raw shell commands or sensitive prompt text)
                      detailText = elicitEl
                        ? '等待你的确认或回复 · 点击查看'
                        : '请求工具执行权限 · 点击处理';
                    } else if (runningCount > 0) {
                      state = 'running';
                      detailText = runningCount > 1
                        ? runningCount + ' 个任务正在执行 · 点击查看'
                        : 'Agent 正在执行任务 · 点击查看';
                    } else if (runtimeExitBanner || (prevLogicalState === 'running' && activeErrorDot)) {
                      state = 'failed';
                      detailText = 'Agent 运行出现异常 · 点击查看';
                    } else if (prevLogicalState === 'running' || prevLogicalState === 'waiting') {
                      state = 'done';
                      detailText = '任务执行已完成 · 点击查看';
                      completedHoldUntil = Date.now() + 14000;
                      cancelDoneRevertTimer();
                      doneRevertTimer = setTimeout(() => {
                        doneRevertTimer = null;
                        evaluateLiveStatus();
                      }, 14100);
                    } else if (prevLogicalState === 'done' && Date.now() < completedHoldUntil) {
                      state = 'done';
                      detailText = '任务执行已完成 · 点击查看';
                    } else {
                      state = 'idle';
                    }
                  } else if (wsConnState === 'connecting' || wsConnState === 'waiting') {
                    state = 'connecting';
                    detailText = wsConnState === 'waiting' ? '等待桌面端响应配对…' : '正在建立连接…';
                  }

                  if (state !== 'done') {
                    cancelDoneRevertTimer();
                  }

                  prevLogicalState = state;
                  const fp = [state, taskTitle, detailText, runningCount, pendingCount].join('|');
                  if (fp !== lastLiveFingerprint) {
                    lastLiveFingerprint = fp;
                    post({ type: 'liveStatus', state, taskTitle, detailText, runningCount, pendingCount });
                  }
                } catch (_) {}
              };

              scheduleLiveEval = () => {
                if (liveTimer !== null) return;
                // Lower evaluation cadence while streaming tokens to keep CPU & battery overhead tiny
                const delayMs = prevLogicalState === 'running' ? 550 : 250;
                liveTimer = setTimeout(evaluateLiveStatus, delayMs);
              };

              // --- Theme surface & title sync ---
              let lastThemeKey = '';
              let lastTitle = '';

              const reportTheme = () => {
                try {
                  const root = document.documentElement;
                  const attrSurface = root ? root.getAttribute('data-zcode-browser-theme-surface') : null;
                  const stored = window.localStorage ? window.localStorage.getItem('zcode-theme') : null;
                  let surface = 'dark';
                  if (attrSurface === 'light' || attrSurface === 'dark') {
                    surface = attrSurface;
                  } else if (stored && stored.toLowerCase().includes('light')) {
                    surface = 'light';
                  } else if (root && root.classList && !root.classList.contains('dark') && root.classList.contains('light')) {
                    surface = 'light';
                  }
                  const meta = document.querySelector('meta[name="theme-color"]');
                  const metaColor = meta ? meta.getAttribute('content') : null;
                  const color = metaColor || (surface === 'light' ? '#f8f8f8' : '#161616');
                  const key = surface + '|' + color;
                  if (key !== lastThemeKey) {
                    lastThemeKey = key;
                    post({ type: 'theme', surface, color });
                  }
                } catch (_) {}
              };

              const reportTitle = () => {
                try {
                  const t = (document.title || '').trim();
                  if (t && t !== lastTitle) {
                    lastTitle = t;
                    post({ type: 'title', title: t });
                    scheduleLiveEval();
                  }
                } catch (_) {}
              };

              const startObservers = () => {
                reportTheme();
                reportTitle();
                post({ type: 'ready' });
                scheduleLiveEval();
                try {
                  const headObserver = new MutationObserver(() => {
                    reportTheme();
                    reportTitle();
                  });
                  headObserver.observe(document.documentElement, {
                    attributes: true,
                    attributeFilter: ['class', 'data-zcode-browser-theme-surface'],
                  });
                  if (document.head) {
                    headObserver.observe(document.head, {
                      childList: true,
                      subtree: true,
                      attributes: true,
                      attributeFilter: ['content'],
                    });
                  }
                  const rootEl = document.getElementById('root') || document.body;
                  if (rootEl) {
                    const liveObserver = new MutationObserver(() => {
                      scheduleLiveEval();
                    });
                    liveObserver.observe(rootEl, {
                      childList: true,
                      subtree: true,
                      attributes: true,
                      attributeFilter: [
                        'data-mobile-page',
                        'data-mobile-active-task',
                        'data-zcode-chat-loading-animate',
                        'data-v4-running-live-tail',
                        'data-permission-option-kind',
                        'data-elicitation-dialog-card',
                        'data-task-interaction-badge',
                        'data-work-status',
                        'data-web-remote-control-reconnect-notice',
                        'aria-busy',
                      ],
                    });
                  }
                } catch (_) {}
              };

              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', startObservers, { once: true });
              } else {
                startObservers();
              }

              window.__zcodeShellBridge = {
                setConfig: (newGraceMs, newNotify) => {
                  graceMs = Math.max(0, Number(newGraceMs) || 0);
                  notifyBridgeEnabled = Boolean(newNotify);
                  if (graceMs <= 0 && shieldActive) {
                    releaseShieldAndSuspend();
                  }
                },
                onNativeBackground: (isBg) => {
                  if (!isBg && shieldActive) {
                    cancelShield();
                  }
                },
                getStatus: () => ({
                  graceMs,
                  shieldActive,
                  visibilityState: document.visibilityState,
                  realVisibilityState: readRealVisibilityState(),
                  wsConnState,
                  liveState: prevLogicalState,
                  historyLength: window.history.length,
                  pathname: window.location.pathname,
                }),
              };
            })();
        """.trimIndent()
    }
}
