package com.potg.remote;

import com.potg.proxy.ProxyException;
import com.potg.proxy.SimScripts;
import com.potg.proxy.UrlGuard;
import com.potg.remote.CdpClient.CdpEvent;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One user's isolated headless browser session: owns a Chromium BrowserContext,
 * manages main and popup tabs (for OAuth/SSO logins), enforces UrlGuard SSRF rules,
 * injects inspection scripts, forwards input events, and streams JPEG viewport frames.
 */
public class RemoteSession implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RemoteSession.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int HOST_CACHE_LIMIT = 1000;
    private static final String AUDIO_WORLD = "__potg_iso";
    private static final byte[] AUDIO_MAGIC = new byte[] { 'P', 'O', 'T', 'A' };
    private static final String FULLSCREEN_GUARD_SCRIPT = """
            (function () {
              if (window.__potgFsGuard) return;
              window.__potgFsGuard = true;
              var fallbackActive = false;
              var fsEl = null;
              var prevStyle = '';
              var styleTag = null;
              var origReq = Element.prototype.requestFullscreen;
              var origWebkitReq = Element.prototype.webkitRequestFullscreen;
              var origExit = Document.prototype.exitFullscreen;
              var origWebkitExit = Document.prototype.webkitExitFullscreen;
              var nativeFsDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'fullscreenElement');
              var nativeWebkitDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitFullscreenElement');

              function dispatchFsEvents(target) {
                try {
                  (target || document).dispatchEvent(new Event('fullscreenchange', { bubbles: true }));
                  (target || document).dispatchEvent(new Event('webkitfullscreenchange', { bubbles: true }));
                  window.dispatchEvent(new Event('resize'));
                } catch (e) {}
              }

              function ensureStyle() {
                if (styleTag && styleTag.isConnected) return;
                styleTag = document.createElement('style');
                styleTag.id = 'potg-viewport-fs-style';
                styleTag.textContent =
                  '[data-potg-fs="1"] { position: fixed !important; inset: 0 !important; ' +
                  'width: 100vw !important; height: 100vh !important; max-width: none !important; ' +
                  'max-height: none !important; margin: 0 !important; z-index: 2147483647 !important; ' +
                  'background: #000 !important; }';
                (document.head || document.documentElement).appendChild(styleTag);
              }

              function enterFallback(el, silent) {
                if (!el) return Promise.resolve();
                if (fsEl && fsEl !== el) exitFallback(true);
                ensureStyle();
                fsEl = el;
                prevStyle = el.getAttribute('style') || '';
                el.setAttribute('data-potg-fs', '1');
                fallbackActive = true;
                if (!silent) dispatchFsEvents(el);
                return Promise.resolve();
              }

              function exitFallback(silent) {
                if (!fallbackActive) return Promise.resolve();
                var prev = fsEl;
                fallbackActive = false;
                fsEl = null;
                if (prev) {
                  prev.removeAttribute('data-potg-fs');
                  if (prevStyle) prev.setAttribute('style', prevStyle);
                }
                if (styleTag) {
                  styleTag.remove();
                  styleTag = null;
                }
                if (!silent) dispatchFsEvents(prev || document);
                return Promise.resolve();
              }

              Object.defineProperty(Document.prototype, 'fullscreenElement', {
                configurable: true,
                get: function () {
                  if (fallbackActive && fsEl && fsEl.isConnected) return fsEl;
                  return nativeFsDesc && nativeFsDesc.get ? nativeFsDesc.get.call(this) : null;
                }
              });
              if (nativeWebkitDesc) {
                Object.defineProperty(Document.prototype, 'webkitFullscreenElement', {
                  configurable: true,
                  get: function () {
                    if (fallbackActive && fsEl && fsEl.isConnected) return fsEl;
                    return nativeWebkitDesc.get ? nativeWebkitDesc.get.call(this) : null;
                  }
                });
              }

              if (origReq) {
                Element.prototype.requestFullscreen = function (opts) {
                  if (window.__potgViewportFsOnly) {
                    return enterFallback(this, false);
                  }
                  return origReq.call(this, opts);
                };
              }
              if (origWebkitReq) {
                Element.prototype.webkitRequestFullscreen = function (opts) {
                  if (window.__potgViewportFsOnly) {
                    return enterFallback(this, false);
                  }
                  return origWebkitReq.call(this, opts);
                };
              }
              if (origExit) {
                Document.prototype.exitFullscreen = function () {
                  if (fallbackActive) return exitFallback(false);
                  return origExit.call(this);
                };
              }
              if (origWebkitExit) {
                Document.prototype.webkitExitFullscreen = function () {
                  if (fallbackActive) return exitFallback(false);
                  return origWebkitExit.call(this);
                };
              }
              document.addEventListener('keydown', function (e) {
                if (fallbackActive && e.key === 'Escape') {
                  exitFallback(false);
                }
              }, true);

              window.__potgRecoverMismatchedFullscreen = function () {
                window.__potgViewportFsOnly = true;
                var cur = nativeFsDesc && nativeFsDesc.get ? nativeFsDesc.get.call(document) : null;
                if (!cur) return false;
                enterFallback(cur, true);
                if (origExit) {
                  origExit.call(document).catch(function () {}).finally(function () {
                    dispatchFsEvents(cur);
                  });
                }
                return true;
              };
            })();
            """;
    private static final String AUDIO_CAPTURE_SCRIPT = """
            (async function () {
              if (window !== window.top || window.__potgAudioInit) return;
              if (typeof window.__potgAudio !== 'function' || !navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) return;
              const sendChunk = window.__potgAudio;
              try {
                const stream = await navigator.mediaDevices.getDisplayMedia({
                  video: true,
                  audio: {
                    suppressLocalAudioPlayback: true,
                    echoCancellation: false,
                    noiseSuppression: false,
                    autoGainControl: false
                  },
                  preferCurrentTab: true
                });
                stream.getVideoTracks().forEach(function (t) { t.stop(); });
                const audioTracks = stream.getAudioTracks();
                if (!audioTracks.length) return;
                window.__potgAudioInit = true;
                const ctx = new (window.AudioContext || window.webkitAudioContext)();
                if (ctx.state === 'suspended') {
                  await ctx.resume().catch(function () {});
                }
                const src = ctx.createMediaStreamSource(new MediaStream(audioTracks));
                const workletCode =
                  'class PotgAudioProc extends AudioWorkletProcessor {' +
                  '  constructor(){ super(); this.buf = new Int16Array(2048); this.idx = 0; this.peak = 0; }' +
                  '  process(inputs){' +
                  '    var ins = inputs[0];' +
                  '    if (!ins || !ins.length || !ins[0]) return true;' +
                  '    var ch0 = ins[0]; var ch1 = ins.length > 1 ? ins[1] : null;' +
                  '    for (var i = 0; i < ch0.length; i++) {' +
                  '      var s = ch1 ? 0.5 * (ch0[i] + ch1[i]) : ch0[i];' +
                  '      var a = s < 0 ? -s : s;' +
                  '      if (a > this.peak) this.peak = a;' +
                  '      var v = s * 32767;' +
                  '      if (v > 32767) v = 32767; else if (v < -32768) v = -32768;' +
                  '      this.buf[this.idx++] = v | 0;' +
                  '      if (this.idx >= 2048) {' +
                  '        if (this.peak >= 0.0005) {' +
                  '          var copy = this.buf.slice(0);' +
                  '          this.port.postMessage(copy.buffer, [copy.buffer]);' +
                  '        }' +
                  '        this.idx = 0; this.peak = 0;' +
                  '      }' +
                  '    }' +
                  '    return true;' +
                  '  }' +
                  '}' +
                  'registerProcessor("potg-audio-proc", PotgAudioProc);';
                const url = URL.createObjectURL(new Blob([workletCode], { type: 'application/javascript' }));
                await ctx.audioWorklet.addModule(url);
                URL.revokeObjectURL(url);
                const node = new AudioWorkletNode(ctx, 'potg-audio-proc', { numberOfInputs: 1, numberOfOutputs: 0 });
                const toBase64 = function (buf) {
                  var bytes = new Uint8Array(buf);
                  var bin = '';
                  for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
                  return btoa(bin);
                };
                node.port.onmessage = function (e) {
                  sendChunk(ctx.sampleRate + ':' + toBase64(e.data));
                };
                src.connect(node);
              } catch (e) {
                // Audio capture unavailable on this page; video and input still continue.
              }
            })();
            """;

    public interface ClientSink {
        void sendText(String json);

        void sendBinary(byte[] jpeg);

        default void sendAudio(byte[] packet) {
            sendBinary(packet);
        }

        void close();
    }

    public record RemoteTabView(String id, String url, String title, boolean active, boolean isPopup) {
    }

    static final class TabState {
        final String targetId;
        volatile String cdpSessionId;
        final String openerTargetId;
        volatile String mainFrameId = "";
        volatile String url = "about:blank";
        volatile String title = "";
        volatile Integer status;
        volatile boolean loading;
        volatile boolean canGoBack;
        volatile boolean canGoForward;
        volatile byte[] lastFrame;
        volatile boolean screencasting;
        final AtomicLong frameSeq = new AtomicLong(0);

        TabState(String targetId, String cdpSessionId, String openerTargetId) {
            this.targetId = targetId;
            this.cdpSessionId = cdpSessionId;
            this.openerTargetId = openerTargetId;
        }
    }

    private final String id;
    private final CdpClient cdp;
    private final String browserContextId;
    private final BrowserProfile browserProfile;
    private final UrlGuard guard;
    private final RemoteProperties props;
    private final SimScripts scripts;

    private final Object stateLock = new Object();
    private final Map<String, TabState> tabs = new LinkedHashMap<>();
    private final Map<String, CompletableFuture<TabState>> tabAttachments = new ConcurrentHashMap<>();
    private final Set<ClientSink> clients = new CopyOnWriteArraySet<>();
    private final Map<String, Boolean> allowedHostCache = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final ExecutorService cdpOps = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "remote-session-ops");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService fetchOps = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "remote-session-timer");
        t.setDaemon(true);
        return t;
    });

    private AutoCloseable eventSubscription;
    private volatile String activeTabId;
    private volatile String seedUrl;
    private volatile int width = 1280;
    private volatile int height = 720;
    private volatile Map<String, Object> config = new LinkedHashMap<>();
    private volatile String lastSrItemsJson;
    private volatile String lastTabInfoJson;
    private volatile boolean audioEnabled = true;
    private volatile long lastUsedMs = System.currentTimeMillis();
    private volatile long lastResizeMs = 0L;
    private volatile long lastFsRecoverMs = 0L;
    private volatile boolean mismatchedFullscreenDetected = false;
    private volatile ScheduledFuture<?> fallbackShotTask;

    public RemoteSession(
            String id,
            CdpClient cdp,
            String browserContextId,
            String userAgent,
            UrlGuard guard,
            RemoteProperties props,
            SimScripts scripts) {
        this(id, cdp, browserContextId, BrowserProfile.fromUserAgentOnly(userAgent), guard, props, scripts);
    }

    public RemoteSession(
            String id,
            CdpClient cdp,
            String browserContextId,
            BrowserProfile browserProfile,
            UrlGuard guard,
            RemoteProperties props,
            SimScripts scripts) {
        this.id = id;
        this.cdp = cdp;
        this.browserContextId = browserContextId;
        this.browserProfile = browserProfile == null ? BrowserProfile.empty() : browserProfile;
        this.guard = guard;
        this.props = props;
        this.scripts = scripts;
        this.eventSubscription = cdp.onEvent(this::onCdpEvent);
    }

    public String id() {
        return id;
    }

    public long lastUsedMs() {
        return lastUsedMs;
    }

    public boolean hasClients() {
        return !clients.isEmpty();
    }

    public boolean isClosed() {
        return closed.get() || !cdp.isOpen();
    }

    public void init(int initialWidth, int initialHeight, Map<String, Object> initialConfig, String initialUrl) {
        touch();
        this.width = clampWidth(initialWidth);
        this.height = clampHeight(initialHeight);
        if (initialConfig != null) {
            this.config = new LinkedHashMap<>(initialConfig);
        }
        String targetId = createAndAttachFirstTab();
        synchronized (stateLock) {
            this.activeTabId = targetId;
        }
        if (initialUrl != null && !initialUrl.isBlank()) {
            this.seedUrl = initialUrl;
            navigate(initialUrl);
        }
        broadcastState();
    }

    public void addClient(ClientSink client) {
        if (closed.get()) {
            client.close();
            return;
        }
        touch();
        clients.add(client);
        client.sendText(buildStateJson());
        String sr = lastSrItemsJson;
        if (sr != null) {
            client.sendText(sr);
        }
        String tab = lastTabInfoJson;
        if (tab != null) {
            client.sendText(tab);
        }
        TabState active = activeTab();
        if (active != null) {
            byte[] frame = active.lastFrame;
            if (frame != null) {
                client.sendBinary(frame);
            }
            cdpOps.execute(() -> ensureScreencastStarted(active));
        }
    }

    public void removeClient(ClientSink client) {
        clients.remove(client);
        touch();
        if (clients.isEmpty()) {
            TabState active = activeTab();
            if (active != null) {
                cdpOps.execute(() -> stopScreencast(active));
            }
        }
    }

    public void handleClientMessage(String raw) {
        if (closed.get()) {
            return;
        }
        touch();
        JsonNode msg;
        try {
            msg = JSON.readTree(raw);
        } catch (JacksonException e) {
            return;
        }
        String type = msg.path("type").asString("");
        switch (type) {
            case "open" -> {
                int w = msg.path("width").asInt(this.width);
                int h = msg.path("height").asInt(this.height);
                if (msg.has("config") && msg.get("config").isObject()) {
                    applyConfigNode(msg.get("config"));
                }
                resize(w, h);
                String requested = msg.path("url").asString("");
                boolean force = msg.path("force").asBoolean(false);
                if (!requested.isBlank() && (force || !requested.equals(seedUrl))) {
                    seedUrl = requested;
                    navigate(requested);
                } else {
                    broadcastState();
                    TabState active = activeTab();
                    if (active != null) {
                        cdpOps.execute(() -> {
                            pushConfig(active);
                            ensureScreencastStarted(active);
                            scheduleFallbackScreenshot(active);
                        });
                    }
                }
            }
            case "navigate" -> {
                String url = msg.path("url").asString("");
                if (!url.isBlank()) {
                    seedUrl = url;
                    navigate(url);
                }
            }
            case "back" -> cdpOps.execute(this::goBack);
            case "forward" -> cdpOps.execute(this::goForward);
            case "reload" -> cdpOps.execute(this::reload);
            case "switchTab" -> {
                String targetId = msg.path("targetId").asString("");
                if (!targetId.isEmpty()) {
                    cdpOps.execute(() -> switchTab(targetId));
                }
            }
            case "closeTab" -> {
                String targetId = msg.path("targetId").asString("");
                if (!targetId.isEmpty()) {
                    cdpOps.execute(() -> closeTab(targetId));
                }
            }
            case "resize" -> resize(msg.path("width").asInt(this.width), msg.path("height").asInt(this.height));
            case "config" -> {
                JsonNode payload = msg.path("payload");
                if (payload.isObject()) {
                    applyConfigNode(payload);
                    TabState active = activeTab();
                    if (active != null) {
                        cdpOps.execute(() -> pushConfig(active));
                    }
                }
            }
            case "evaluate" -> {
                TabState active = activeTab();
                if (active == null) {
                    broadcastText(wrapMessage("eval-result", Map.of("error", "There is no page to evaluate yet.")));
                } else {
                    cdpOps.execute(() -> evaluate(active));
                }
            }
            case "sr-focus" -> {
                int itemId = msg.path("id").asInt(-1);
                TabState active = activeTab();
                if (itemId > 0 && active != null) {
                    cdpOps.execute(() -> dispatchToPage(active, "sr-focus", Map.of("id", itemId)));
                }
            }
            case "mouse" -> {
                TabState active = activeTab();
                if (active == null) {
                    return;
                }
                String eventType = msg.path("eventType").asString("mouseMoved");
                double x = clampCoord(msg.path("x").asDouble(0), width);
                double y = clampCoord(msg.path("y").asDouble(0), height);
                String button = sanitizeButton(msg.path("button").asString("left"));
                int clickCount = Math.max(0, Math.min(3, msg.path("clickCount").asInt(1)));
                int modifiers = msg.path("modifiers").asInt(0);
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("type", eventType);
                params.put("x", x);
                params.put("y", y);
                params.put("modifiers", modifiers);
                if (!"mouseMoved".equals(eventType)) {
                    params.put("button", button);
                    params.put("clickCount", clickCount);
                } else if (msg.has("buttons") && msg.get("buttons").asInt(0) > 0) {
                    params.put("button", button);
                    params.put("buttons", msg.get("buttons").asInt(0));
                }
                cdp.send(active.cdpSessionId, "Input.dispatchMouseEvent", params);
            }
            case "wheel" -> {
                TabState active = activeTab();
                if (active == null) {
                    return;
                }
                double x = clampCoord(msg.path("x").asDouble(width / 2.0), width);
                double y = clampCoord(msg.path("y").asDouble(height / 2.0), height);
                double dx = clampDelta(msg.path("deltaX").asDouble(0));
                double dy = clampDelta(msg.path("deltaY").asDouble(0));
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("type", "mouseWheel");
                params.put("x", x);
                params.put("y", y);
                params.put("deltaX", dx);
                params.put("deltaY", dy);
                cdp.send(active.cdpSessionId, "Input.dispatchMouseEvent", params);
            }
            case "key" -> {
                TabState active = activeTab();
                if (active == null) {
                    return;
                }
                String eventType = msg.path("eventType").asString("keydown");
                String key = msg.path("key").asString("");
                String code = msg.path("code").asString("");
                int modifiers = msg.path("modifiers").asInt(0);
                Map<String, Object> params = CdpKeyMapper.toCdpParams(eventType, key, code, modifiers);
                cdp.send(active.cdpSessionId, "Input.dispatchKeyEvent", params);
            }
            case "insertText" -> {
                TabState active = activeTab();
                String text = msg.path("text").asString("");
                if (active != null && !text.isEmpty()) {
                    cdp.send(active.cdpSessionId, "Input.insertText", Map.of("text", text));
                }
            }
            case "audio" -> {
                boolean enabled = msg.path("enabled").asBoolean(true);
                this.audioEnabled = enabled;
                if (enabled) {
                    TabState active = activeTab();
                    if (active != null) {
                        cdpOps.execute(() -> ensureAudioCapture(active));
                    }
                }
            }
            default -> {
                // ignore unknown commands
            }
        }
    }

    public void navigate(String rawUrl) {
        touch();
        URI checked;
        try {
            checked = guard.check(rawUrl);
        } catch (ProxyException e) {
            sendError(e.getCode().name(), e.getCode().message);
            return;
        }
        String url = checked.toString();
        cdpOps.execute(() -> {
            TabState active = activeTab();
            if (active == null) {
                return;
            }
            active.loading = true;
            active.status = null;
            active.url = url;
            clearInspectionCache();
            broadcastState();
            cdp.send(active.cdpSessionId, "Page.navigate", Map.of("url", url)).whenComplete((res, err) -> {
                if (err != null) {
                    active.loading = false;
                    sendError("UPSTREAM_ERROR", ProxyException.ErrorCode.UPSTREAM_ERROR.message);
                    broadcastState();
                    return;
                }
                String errorText = res.path("errorText").asString("");
                if (!errorText.isEmpty() && !"net::ERR_ABORTED".equals(errorText)) {
                    active.loading = false;
                    sendError("UPSTREAM_ERROR", "Could not load this page (" + errorText + ").");
                    broadcastState();
                }
            });
        });
    }

    public void resize(int requestedWidth, int requestedHeight) {
        int nextW = clampWidth(requestedWidth);
        int nextH = clampHeight(requestedHeight);
        if (nextW == this.width && nextH == this.height) {
            return;
        }
        this.width = nextW;
        this.height = nextH;
        this.lastResizeMs = System.currentTimeMillis();
        TabState active = activeTab();
        if (active == null) {
            return;
        }
        cdpOps.execute(() -> {
            applyViewport(active);
            updateFullscreenModeFlag(active);
            if (!clients.isEmpty()) {
                stopScreencast(active);
                ensureScreencastStarted(active);
                scheduleFallbackScreenshot(active);
            }
            broadcastState();
        });
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (fallbackShotTask != null) {
            fallbackShotTask.cancel(false);
        }
        try {
            if (eventSubscription != null) {
                eventSubscription.close();
            }
        } catch (Exception ignored) {
        }
        for (ClientSink client : clients) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
            }
        }
        clients.clear();
        try {
            if (cdp.isOpen()) {
                cdp.send("Target.disposeBrowserContext", Map.of("browserContextId", browserContextId));
            }
        } catch (RuntimeException ignored) {
        }
        cdpOps.shutdownNow();
        fetchOps.shutdownNow();
        scheduler.shutdownNow();
    }

    private String createAndAttachFirstTab() {
        JsonNode created = cdp.send("Target.createTarget", Map.of(
                "url", "about:blank",
                "browserContextId", browserContextId)).join();
        String targetId = created.path("targetId").asString("");
        attachOnce(targetId, null, "about:blank", "").join();
        return targetId;
    }

    private CompletableFuture<TabState> attachOnce(String targetId, String openerId, String url, String title) {
        AtomicBoolean owner = new AtomicBoolean(false);
        CompletableFuture<TabState> future = tabAttachments.computeIfAbsent(targetId, ignored -> {
            owner.set(true);
            return new CompletableFuture<>();
        });
        if (!owner.get()) {
            return future;
        }
        try {
            TabState tab = attachAndInitTab(targetId, openerId, url, title);
            future.complete(tab);
        } catch (Throwable t) {
            tabAttachments.remove(targetId, future);
            future.completeExceptionally(t);
        }
        return future;
    }

    private TabState attachAndInitTab(String targetId, String openerId, String url, String title) {
        JsonNode attached = cdp.send("Target.attachToTarget", Map.of(
                "targetId", targetId,
                "flatten", true)).join();
        String cdpSessionId = attached.path("sessionId").asString("");
        TabState tab = new TabState(targetId, cdpSessionId, openerId);
        if (url != null && !url.isBlank()) {
            tab.url = url;
        }
        if (title != null) {
            tab.title = title;
        }
        synchronized (stateLock) {
            tabs.put(targetId, tab);
        }

        // Enable core domains and bypass CSP so accessibility overlays can always style elements.
        cdp.send(cdpSessionId, "Page.enable", Map.of()).join();
        cdp.send(cdpSessionId, "Runtime.enable", Map.of()).join();
        cdp.send(cdpSessionId, "Network.enable", Map.of()).join();
        cdp.send(cdpSessionId, "Page.setBypassCSP", Map.of("enabled", true)).join();
        cdp.send(cdpSessionId, "Emulation.setDefaultBackgroundColorOverride",
                Map.of("color", Map.of("r", 255, "g", 255, "b", 255, "a", 1))).join();
        if (!browserProfile.userAgent().isEmpty()) {
            cdp.send(cdpSessionId, "Emulation.setUserAgentOverride", browserProfile.toOverrideParams()).join();
        }
        if (!guard.allowsPrivate()) {
            cdp.send(cdpSessionId, "Fetch.enable", Map.of(
                    "patterns", List.of(
                            Map.of("urlPattern", "http://*", "requestStage", "Request"),
                            Map.of("urlPattern", "https://*", "requestStage", "Request")))).join();
        }
        cdp.send(cdpSessionId, "Runtime.addBinding", Map.of("name", "__potgReport")).join();
        cdp.send(cdpSessionId, "Page.addScriptToEvaluateOnNewDocument", Map.of("source", FULLSCREEN_GUARD_SCRIPT)).join();
        cdp.send(cdpSessionId, "Page.addScriptToEvaluateOnNewDocument", Map.of("source", scripts.forRemote())).join();
        cdp.send(cdpSessionId, "Runtime.addBinding", Map.of(
                "name", "__potgAudio",
                "executionContextName", AUDIO_WORLD)).join();
        cdp.send(cdpSessionId, "Page.addScriptToEvaluateOnNewDocument", Map.of(
                "source", AUDIO_CAPTURE_SCRIPT,
                "worldName", AUDIO_WORLD)).join();
        // If a fast popup started loading before addScriptToEvaluateOnNewDocument ran, ensure scripts exist now.
        if (openerId != null) {
            cdp.send(cdpSessionId, "Runtime.evaluate", Map.of(
                    "expression", "if (!window.__potg) {\n" + scripts.forRemote() + "\n}"));
        }
        applyViewport(tab);
        return tab;
    }

    private void ensureAudioCapture(TabState tab) {
        if (closed.get() || tab == null) {
            return;
        }
        cdp.send(tab.cdpSessionId, "Page.getFrameTree", Map.of()).thenAccept(tree -> {
            String frameId = tree.path("frameTree").path("frame").path("id").asString("");
            if (frameId.isEmpty()) {
                return;
            }
            cdp.send(tab.cdpSessionId, "Page.createIsolatedWorld", Map.of(
                    "frameId", frameId,
                    "worldName", AUDIO_WORLD,
                    "grantUniveralAccess", true)).thenAccept(world -> {
                int ctxId = world.path("executionContextId").asInt(0);
                if (ctxId > 0) {
                    cdp.send(tab.cdpSessionId, "Runtime.evaluate", Map.of(
                            "expression", AUDIO_CAPTURE_SCRIPT,
                            "contextId", ctxId));
                }
            });
        });
    }

    private void applyViewport(TabState tab) {
        boolean mobile = width <= 480;
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("width", width);
        metrics.put("height", height);
        metrics.put("deviceScaleFactor", 1);
        metrics.put("mobile", mobile);
        metrics.put("screenWidth", width);
        metrics.put("screenHeight", height);
        cdp.send(tab.cdpSessionId, "Emulation.setDeviceMetricsOverride", metrics);
        updateFullscreenModeFlag(tab);
    }

    private void updateFullscreenModeFlag(TabState tab) {
        if (closed.get() || tab == null) {
            return;
        }
        boolean viewportFsOnly = mismatchedFullscreenDetected || (width != 1280 || height != 800);
        cdp.send(tab.cdpSessionId, "Runtime.evaluate", Map.of(
                "expression", "window.__potgViewportFsOnly = " + viewportFsOnly + ";"));
    }

    private void ensureScreencastStarted(TabState tab) {
        if (tab.screencasting || clients.isEmpty() || closed.get()) {
            return;
        }
        tab.screencasting = true;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("format", "jpeg");
        params.put("quality", props.screencastQuality());
        params.put("maxWidth", width);
        params.put("maxHeight", height);
        params.put("everyNthFrame", 1);
        cdp.send(tab.cdpSessionId, "Page.startScreencast", params);
        scheduleFallbackScreenshot(tab);
    }

    private void stopScreencast(TabState tab) {
        if (!tab.screencasting) {
            return;
        }
        tab.screencasting = false;
        cdp.send(tab.cdpSessionId, "Page.stopScreencast", Map.of());
    }

    private void scheduleFallbackScreenshot(TabState tab) {
        if (closed.get() || clients.isEmpty()) {
            return;
        }
        long seqBefore = tab.frameSeq.get();
        if (fallbackShotTask != null) {
            fallbackShotTask.cancel(false);
        }
        fallbackShotTask = scheduler.schedule(() -> {
            if (closed.get() || clients.isEmpty()) {
                return;
            }
            TabState active = activeTab();
            if (active != tab || tab.frameSeq.get() != seqBefore) {
                return;
            }
            cdp.send(tab.cdpSessionId, "Page.captureScreenshot", Map.of(
                    "format", "jpeg",
                    "quality", props.screencastQuality()))
                    .thenAccept(res -> {
                        String b64 = res.path("data").asString("");
                        if (!b64.isEmpty() && activeTab() == tab && tab.frameSeq.get() == seqBefore) {
                            byte[] jpeg = Base64.getDecoder().decode(b64);
                            tab.lastFrame = jpeg;
                            broadcastBinary(jpeg);
                        }
                    });
        }, 160, TimeUnit.MILLISECONDS);
    }

    private void goBack() {
        TabState active = activeTab();
        if (active == null) {
            return;
        }
        cdp.send(active.cdpSessionId, "Page.getNavigationHistory", Map.of()).thenAccept(hist -> {
            int idx = hist.path("currentIndex").asInt(0);
            JsonNode entries = hist.path("entries");
            if (idx > 0 && entries.isArray() && idx - 1 < entries.size()) {
                int entryId = entries.get(idx - 1).path("id").asInt(-1);
                if (entryId >= 0) {
                    cdp.send(active.cdpSessionId, "Page.navigateToHistoryEntry", Map.of("entryId", entryId));
                }
            }
        });
    }

    private void goForward() {
        TabState active = activeTab();
        if (active == null) {
            return;
        }
        cdp.send(active.cdpSessionId, "Page.getNavigationHistory", Map.of()).thenAccept(hist -> {
            int idx = hist.path("currentIndex").asInt(0);
            JsonNode entries = hist.path("entries");
            if (entries.isArray() && idx + 1 < entries.size()) {
                int entryId = entries.get(idx + 1).path("id").asInt(-1);
                if (entryId >= 0) {
                    cdp.send(active.cdpSessionId, "Page.navigateToHistoryEntry", Map.of("entryId", entryId));
                }
            }
        });
    }

    private void reload() {
        TabState active = activeTab();
        if (active == null) {
            return;
        }
        active.loading = true;
        broadcastState();
        cdp.send(active.cdpSessionId, "Page.reload", Map.of("ignoreCache", false));
    }

    private void switchTab(String targetId) {
        TabState previous;
        TabState next;
        synchronized (stateLock) {
            next = tabs.get(targetId);
            if (next == null || targetId.equals(activeTabId)) {
                return;
            }
            previous = tabs.get(activeTabId);
            activeTabId = targetId;
        }
        if (previous != null) {
            stopScreencast(previous);
        }
        clearInspectionCache();
        applyViewport(next);
        ensureScreencastStarted(next);
        if (next.lastFrame != null) {
            broadcastBinary(next.lastFrame);
        } else {
            scheduleFallbackScreenshot(next);
        }
        pushConfig(next);
        broadcastState();
    }

    private void closeTab(String targetId) {
        boolean canClose;
        synchronized (stateLock) {
            canClose = tabs.size() > 1 && tabs.containsKey(targetId);
        }
        if (canClose) {
            cdp.send("Target.closeTarget", Map.of("targetId", targetId));
        }
    }

    private void onCdpEvent(CdpEvent ev) {
        if (closed.get()) {
            return;
        }
        if (ev.sessionId() == null) {
            handleBrowserEvent(ev);
            return;
        }
        TabState tab = findTabByCdpSession(ev.sessionId());
        if (tab == null) {
            return;
        }
        handleTabEvent(tab, ev);
    }

    private void handleBrowserEvent(CdpEvent ev) {
        String method = ev.method();
        JsonNode params = ev.params();
        switch (method) {
            case "Target.targetCreated" -> {
                JsonNode info = params.path("targetInfo");
                if (!"page".equals(info.path("type").asString(""))) {
                    return;
                }
                String targetId = info.path("targetId").asString("");
                String ctxId = info.path("browserContextId").asString("");
                String openerId = info.path("openerId").asString(null);
                boolean belongsHere = browserContextId.equals(ctxId)
                        || (openerId != null && hasTab(openerId));
                if (!belongsHere || targetId.isEmpty() || tabAttachments.containsKey(targetId) || hasTab(targetId)) {
                    return;
                }
                String url = info.path("url").asString("about:blank");
                String title = info.path("title").asString("");
                cdpOps.execute(() -> {
                    if (tabAttachments.containsKey(targetId) || hasTab(targetId) || closed.get()) {
                        return;
                    }
                    TabState prev = activeTab();
                    TabState popup = attachOnce(targetId, openerId, url, title).join();
                    synchronized (stateLock) {
                        activeTabId = targetId;
                    }
                    if (prev != null && prev != popup) {
                        stopScreencast(prev);
                    }
                    clearInspectionCache();
                    ensureScreencastStarted(popup);
                    pushConfig(popup);
                    broadcastState();
                });
            }
            case "Target.targetInfoChanged" -> {
                JsonNode info = params.path("targetInfo");
                String targetId = info.path("targetId").asString("");
                TabState tab;
                synchronized (stateLock) {
                    tab = tabs.get(targetId);
                }
                if (tab == null) {
                    return;
                }
                String title = info.path("title").asString("");
                String url = info.path("url").asString("");
                boolean changed = false;
                if (!title.isEmpty() && !title.equals(tab.title)) {
                    tab.title = title;
                    changed = true;
                }
                if (!url.isEmpty() && !url.startsWith("chrome-error://") && !url.equals(tab.url)) {
                    tab.url = url;
                    changed = true;
                }
                if (changed) {
                    broadcastState();
                }
            }
            case "Target.targetDestroyed" -> {
                String targetId = params.path("targetId").asString("");
                tabAttachments.remove(targetId);
                TabState removed;
                TabState fallback = null;
                boolean wasActive;
                boolean empty;
                synchronized (stateLock) {
                    removed = tabs.remove(targetId);
                    if (removed == null) {
                        return;
                    }
                    wasActive = targetId.equals(activeTabId);
                    empty = tabs.isEmpty();
                    if (wasActive && !empty) {
                        if (removed.openerTargetId != null && tabs.containsKey(removed.openerTargetId)) {
                            fallback = tabs.get(removed.openerTargetId);
                        } else {
                            for (TabState t : tabs.values()) {
                                fallback = t;
                            }
                        }
                        if (fallback != null) {
                            activeTabId = fallback.targetId;
                        }
                    }
                }
                if (empty) {
                    cdpOps.execute(() -> {
                        if (closed.get()) {
                            return;
                        }
                        String replacement = createAndAttachFirstTab();
                        synchronized (stateLock) {
                            activeTabId = replacement;
                        }
                        TabState t = activeTab();
                        if (t != null) {
                            ensureScreencastStarted(t);
                            pushConfig(t);
                        }
                        broadcastState();
                    });
                } else if (wasActive && fallback != null) {
                    TabState next = fallback;
                    cdpOps.execute(() -> {
                        clearInspectionCache();
                        applyViewport(next);
                        ensureScreencastStarted(next);
                        if (next.lastFrame != null) {
                            broadcastBinary(next.lastFrame);
                        } else {
                            scheduleFallbackScreenshot(next);
                        }
                        pushConfig(next);
                        broadcastState();
                    });
                } else {
                    broadcastState();
                }
            }
            default -> {
                // ignore other target events
            }
        }
    }

    private void handleTabEvent(TabState tab, CdpEvent ev) {
        String method = ev.method();
        JsonNode params = ev.params();
        switch (method) {
            case "Page.screencastFrame" -> {
                int frameSid = params.path("sessionId").asInt(-1);
                String b64 = params.path("data").asString("");
                JsonNode meta = params.path("metadata");
                int dw = meta.path("deviceWidth").asInt(0);
                int dh = meta.path("deviceHeight").asInt(0);
                if (frameSid >= 0) {
                    cdp.send(tab.cdpSessionId, "Page.screencastFrameAck", Map.of("sessionId", frameSid));
                }
                if (dw > 0 && dh > 0 && (dw != width || dh != height) && tab.targetId.equals(activeTabId)) {
                    long now = System.currentTimeMillis();
                    if (now - lastResizeMs > 400 && now - lastFsRecoverMs > 600) {
                        lastFsRecoverMs = now;
                        mismatchedFullscreenDetected = true;
                        cdpOps.execute(() -> {
                            cdp.send(tab.cdpSessionId, "Runtime.evaluate", Map.of(
                                    "expression",
                                    "window.__potgRecoverMismatchedFullscreen && window.__potgRecoverMismatchedFullscreen()"));
                            applyViewport(tab);
                        });
                    }
                }
                if (!b64.isEmpty() && tab.targetId.equals(activeTabId)) {
                    byte[] jpeg = Base64.getDecoder().decode(b64);
                    tab.frameSeq.incrementAndGet();
                    tab.lastFrame = jpeg;
                    broadcastBinary(jpeg);
                }
            }
            case "Page.frameNavigated" -> {
                JsonNode frame = params.path("frame");
                String parentId = frame.path("parentId").asString("");
                if (parentId.isEmpty()) {
                    tab.mainFrameId = frame.path("id").asString("");
                    String url = frame.path("url").asString("");
                    if (!url.isEmpty() && !url.startsWith("chrome-error://")) {
                        tab.url = url;
                    }
                    tab.loading = true;
                    if (tab.targetId.equals(activeTabId)) {
                        clearInspectionCache();
                    }
                    broadcastState();
                }
            }
            case "Page.navigatedWithinDocument" -> {
                String frameId = params.path("frameId").asString("");
                if (frameId.isEmpty() || frameId.equals(tab.mainFrameId)) {
                    String url = params.path("url").asString("");
                    if (!url.isEmpty()) {
                        tab.url = url;
                    }
                    cdpOps.execute(() -> refreshNavigationState(tab));
                }
            }
            case "Page.domContentEventFired" -> {
                tab.loading = false;
                cdpOps.execute(() -> {
                    refreshNavigationState(tab);
                    pushConfig(tab);
                    if (tab.targetId.equals(activeTabId)) {
                        scheduleFallbackScreenshot(tab);
                    }
                });
            }
            case "Page.loadEventFired" -> {
                tab.loading = false;
                cdpOps.execute(() -> {
                    refreshNavigationState(tab);
                    pushConfig(tab);
                    if (tab.targetId.equals(activeTabId)) {
                        scheduleFallbackScreenshot(tab);
                    }
                });
            }
            case "Network.responseReceived" -> {
                if ("Document".equals(params.path("type").asString(""))) {
                    String frameId = params.path("frameId").asString("");
                    if (frameId.isEmpty() || frameId.equals(tab.mainFrameId)) {
                        int status = params.path("response").path("status").asInt(0);
                        if (status > 0) {
                            tab.status = status;
                            broadcastState();
                        }
                    }
                }
            }
            case "Network.loadingFailed" -> {
                if ("Document".equals(params.path("type").asString(""))
                        && !params.path("canceled").asBoolean(false)) {
                    String frameId = params.path("frameId").asString("");
                    if (frameId.isEmpty() || frameId.equals(tab.mainFrameId)) {
                        tab.loading = false;
                        String errorText = params.path("errorText").asString("");
                        if (!errorText.isEmpty()
                                && !"net::ERR_ABORTED".equals(errorText)
                                && !"net::ERR_BLOCKED_BY_CLIENT".equals(errorText)
                                && tab.targetId.equals(activeTabId)) {
                            sendError("UPSTREAM_ERROR", "Could not load this page (" + errorText + ").");
                        }
                        broadcastState();
                    }
                }
            }
            case "Fetch.requestPaused" -> {
                String requestId = params.path("requestId").asString("");
                String url = params.path("request").path("url").asString("");
                String resourceType = params.path("resourceType").asString("");
                String frameId = params.path("frameId").asString("");
                fetchOps.execute(() -> {
                    ProxyException blocked = checkUrlAllowed(url);
                    if (blocked == null) {
                        cdp.send(tab.cdpSessionId, "Fetch.continueRequest", Map.of("requestId", requestId));
                    } else {
                        cdp.send(tab.cdpSessionId, "Fetch.failRequest", Map.of(
                                "requestId", requestId,
                                "errorReason", "BlockedByClient"));
                        if ("Document".equals(resourceType)
                                && (frameId.isEmpty() || frameId.equals(tab.mainFrameId))
                                && tab.targetId.equals(activeTabId)) {
                            tab.loading = false;
                            sendError(blocked.getCode().name(), blocked.getCode().message);
                            broadcastState();
                        }
                    }
                });
            }
            case "Runtime.bindingCalled" -> {
                String bindingName = params.path("name").asString("");
                if ("__potgReport".equals(bindingName) && tab.targetId.equals(activeTabId)) {
                    handleScriptReport(tab, params.path("payload").asString(""));
                } else if ("__potgAudio".equals(bindingName) && tab.targetId.equals(activeTabId) && audioEnabled) {
                    handleAudioReport(params.path("payload").asString(""));
                }
            }
            case "Inspector.targetCrashed" -> {
                tab.loading = false;
                if (tab.targetId.equals(activeTabId)) {
                    sendError("INTERNAL", "The remote browser tab crashed. Click Reload to try again.");
                    broadcastState();
                }
            }
            default -> {
                // ignore other CDP events
            }
        }
    }

    private void handleScriptReport(TabState tab, String rawPayload) {
        JsonNode report;
        try {
            report = JSON.readTree(rawPayload);
        } catch (JacksonException e) {
            return;
        }
        String type = report.path("type").asString("");
        JsonNode payload = report.path("payload");
        switch (type) {
            case "ready" -> {
                String url = payload.path("url").asString("");
                if (!url.isEmpty() && !url.startsWith("chrome-error://")) {
                    tab.url = url;
                }
                cdpOps.execute(() -> pushConfig(tab));
                broadcastState();
            }
            case "sr-items" -> {
                String out = wrapMessage("sr-items", payload);
                lastSrItemsJson = out;
                broadcastText(out);
            }
            case "taborder" -> {
                String out = wrapMessage("taborder", payload);
                lastTabInfoJson = out;
                broadcastText(out);
            }
            case "eval-result" -> broadcastText(wrapMessage("eval-result", payload));
            default -> {
                // ignore unknown script reports
            }
        }
    }

    private void handleAudioReport(String rawPayload) {
        if (clients.isEmpty() || !audioEnabled || rawPayload == null) {
            return;
        }
        int colon = rawPayload.indexOf(':');
        if (colon <= 0 || colon >= rawPayload.length() - 1) {
            return;
        }
        int sampleRate;
        byte[] pcm;
        try {
            sampleRate = Integer.parseInt(rawPayload.substring(0, colon));
            if (sampleRate < 8000 || sampleRate > 192000) {
                return;
            }
            pcm = Base64.getDecoder().decode(rawPayload.substring(colon + 1));
        } catch (IllegalArgumentException e) {
            return;
        }
        if (pcm.length == 0) {
            return;
        }
        ByteBuffer packet = ByteBuffer.allocate(9 + pcm.length);
        packet.put(AUDIO_MAGIC);
        packet.putInt(sampleRate);
        packet.put((byte) 1);
        packet.put(pcm);
        broadcastAudio(packet.array());
    }

    private void broadcastAudio(byte[] packet) {
        for (ClientSink client : clients) {
            try {
                client.sendAudio(packet);
            } catch (RuntimeException e) {
                LOG.debug("Failed to send audio packet to remote WS client: {}", e.getMessage());
            }
        }
    }

    private void refreshNavigationState(TabState tab) {
        cdp.send(tab.cdpSessionId, "Page.getNavigationHistory", Map.of()).thenAccept(hist -> {
            int idx = hist.path("currentIndex").asInt(0);
            JsonNode entries = hist.path("entries");
            if (entries.isArray() && idx >= 0 && idx < entries.size()) {
                JsonNode cur = entries.get(idx);
                String url = cur.path("url").asString("");
                String title = cur.path("title").asString("");
                if (!url.isEmpty() && !url.startsWith("chrome-error://")) {
                    tab.url = url;
                }
                if (!title.isEmpty()) {
                    tab.title = title;
                }
                tab.canGoBack = idx > 0;
                tab.canGoForward = idx + 1 < entries.size();
            }
            broadcastState();
        });
    }

    private ProxyException checkUrlAllowed(String url) {
        if (guard.allowsPrivate()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return new ProxyException(ProxyException.ErrorCode.BAD_URL);
        }
        String host = uri.getHost();
        if (host != null && Boolean.TRUE.equals(allowedHostCache.get(host))) {
            return null;
        }
        try {
            guard.check(url);
            if (host != null) {
                if (allowedHostCache.size() >= HOST_CACHE_LIMIT) {
                    allowedHostCache.clear();
                }
                allowedHostCache.put(host, Boolean.TRUE);
            }
            return null;
        } catch (ProxyException e) {
            return e;
        }
    }

    private void applyConfigNode(JsonNode node) {
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("noKeyboard", node.path("noKeyboard").asBoolean(false));
        Map<String, Object> tremor = new LinkedHashMap<>();
        JsonNode tNode = node.path("tremor");
        tremor.put("on", tNode.path("on").asBoolean(false));
        tremor.put("amp", tNode.path("amp").asInt(8));
        next.put("tremor", tremor);
        next.put("screenReader", node.path("screenReader").asBoolean(false));
        next.put("tabOrder", node.path("tabOrder").asBoolean(false));
        this.config = next;
    }

    private void pushConfig(TabState tab) {
        dispatchToPage(tab, "config", this.config);
    }

    /**
     * Evaluation: the page cannot load axe-core from its own site, so it is put into the page here
     * and sim/50-evaluate.js (already in the page) runs it and reports "eval-result" back.
     */
    private void evaluate(TabState tab) {
        String axe = scripts.axeSource();
        if (axe == null) {
            broadcastText(wrapMessage("eval-result", Map.of("error",
                    "axe-core is not installed on the tester server. Run backend/scripts/vendor-axe.cjs.")));
            return;
        }
        try {
            cdp.send(tab.cdpSessionId, "Runtime.evaluate", Map.of("expression", "if (!window.axe) {\n" + axe + "\n}")).join();
        } catch (RuntimeException e) {
            broadcastText(wrapMessage("eval-result", Map.of("error", "axe-core could not be put into the page.")));
            return;
        }
        dispatchToPage(tab, "evaluate", null);
    }

    private void dispatchToPage(TabState tab, String type, Object payload) {
        if (tab == null || closed.get()) {
            return;
        }
        try {
            String msgJson = JSON.writeValueAsString(Map.of(
                    "source", "potg",
                    "type", type,
                    "payload", payload == null ? Map.of() : payload));
            String expr = "window.__potg && window.__potg.receive && window.__potg.receive(" + msgJson + ");";
            cdp.send(tab.cdpSessionId, "Runtime.evaluate", Map.of("expression", expr));
        } catch (JacksonException ignored) {
        }
    }

    private void clearInspectionCache() {
        lastSrItemsJson = null;
        lastTabInfoJson = null;
        broadcastText("{\"type\":\"sr-items\",\"payload\":[]}");
        broadcastText("{\"type\":\"taborder\",\"payload\":null}");
    }

    private void broadcastState() {
        broadcastText(buildStateJson());
    }

    private String buildStateJson() {
        List<RemoteTabView> tabViews = new ArrayList<>();
        TabState active = null;
        synchronized (stateLock) {
            for (TabState t : tabs.values()) {
                boolean isActive = t.targetId.equals(activeTabId);
                if (isActive) {
                    active = t;
                }
                tabViews.add(new RemoteTabView(
                        t.targetId,
                        t.url,
                        t.title,
                        isActive,
                        t.openerTargetId != null));
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", id);
        payload.put("url", active == null ? "" : active.url);
        payload.put("title", active == null ? "" : active.title);
        payload.put("status", active == null ? null : active.status);
        payload.put("loading", active != null && active.loading);
        payload.put("canGoBack", active != null && active.canGoBack);
        payload.put("canGoForward", active != null && active.canGoForward);
        payload.put("width", width);
        payload.put("height", height);
        payload.put("tabs", Collections.unmodifiableList(tabViews));
        payload.put("activeTabId", activeTabId);
        return wrapMessage("state", payload);
    }

    private void sendError(String code, String message) {
        broadcastText(wrapMessage("error", Map.of("code", code, "message", message)));
    }

    private String wrapMessage(String type, Object payload) {
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("type", type);
            envelope.put("payload", payload);
            return JSON.writeValueAsString(envelope);
        } catch (JacksonException e) {
            return "{\"type\":\"error\",\"payload\":{\"code\":\"INTERNAL\",\"message\":\"Serialization error\"}}";
        }
    }

    private void broadcastText(String json) {
        for (ClientSink client : clients) {
            try {
                client.sendText(json);
            } catch (RuntimeException e) {
                LOG.debug("Failed to send text to remote WS client: {}", e.getMessage());
            }
        }
    }

    private void broadcastBinary(byte[] jpeg) {
        for (ClientSink client : clients) {
            try {
                client.sendBinary(jpeg);
            } catch (RuntimeException e) {
                LOG.debug("Failed to send binary frame to remote WS client: {}", e.getMessage());
            }
        }
    }

    private TabState activeTab() {
        synchronized (stateLock) {
            return activeTabId == null ? null : tabs.get(activeTabId);
        }
    }

    private boolean hasTab(String targetId) {
        synchronized (stateLock) {
            return tabs.containsKey(targetId);
        }
    }

    private TabState findTabByCdpSession(String cdpSessionId) {
        synchronized (stateLock) {
            for (TabState t : tabs.values()) {
                if (cdpSessionId.equals(t.cdpSessionId)) {
                    return t;
                }
            }
            return null;
        }
    }

    private int clampWidth(int w) {
        int max = Math.max(320, props.maxWidth());
        return Math.max(320, Math.min(max, w));
    }

    private int clampHeight(int h) {
        int max = Math.max(360, props.maxHeight());
        return Math.max(360, Math.min(max, h));
    }

    private static double clampCoord(double v, int max) {
        if (!Double.isFinite(v)) {
            return 0;
        }
        return Math.max(0, Math.min(Math.max(0, max - 1), v));
    }

    private static double clampDelta(double d) {
        if (!Double.isFinite(d)) {
            return 0;
        }
        return Math.max(-2000, Math.min(2000, d));
    }

    private static String sanitizeButton(String button) {
        return switch (button) {
            case "right", "middle", "none" -> button;
            default -> "left";
        };
    }

    private void touch() {
        lastUsedMs = System.currentTimeMillis();
    }
}
