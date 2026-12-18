package com.potg.remote;

import com.potg.proxy.SimScripts;
import com.potg.proxy.UrlGuard;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Manages the shared headless Chromium/Edge browser process and per-tester RemoteSession instances.
 * The browser process is launched lazily on first remote session request so normal proxy/unit-test
 * runs do not spawn Chromium unnecessarily.
 */
@Service
public class RemoteBrowserManager {

    private static final Logger LOG = LoggerFactory.getLogger(RemoteBrowserManager.class);
    private static final Pattern DEVTOOLS_WS = Pattern.compile("DevTools listening on (ws://\\S+)");

    public record BrowserStatus(boolean available, String browserPath, String message) {
    }

    private final RemoteProperties props;
    private final UrlGuard guard;
    private final SimScripts scripts;
    private final BrowserBinaryFinder binaryFinder = new BrowserBinaryFinder();
    private final Map<String, RemoteSession> sessions = new ConcurrentHashMap<>();
    private final Object browserLock = new Object();

    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "remote-browser-reaper");
        t.setDaemon(true);
        return t;
    });

    private volatile Process browserProcess;
    private volatile Path userDataDir;
    private volatile CdpClient cdp;
    private volatile BrowserProfile browserProfile = BrowserProfile.empty();

    public RemoteBrowserManager(RemoteProperties props, UrlGuard guard, SimScripts scripts) {
        this.props = props;
        this.guard = guard;
        this.scripts = scripts;
        this.reaper.scheduleAtFixedRate(this::evictIdleSessions, 1, 1, TimeUnit.MINUTES);
    }

    public BrowserStatus status() {
        if (!props.enabled()) {
            return new BrowserStatus(false, "", "Remote browser mode is disabled on the server.");
        }
        Optional<Path> bin = binaryFinder.find(props.browserPath());
        if (bin.isEmpty()) {
            return new BrowserStatus(
                    false,
                    "",
                    "No Chrome, Microsoft Edge, or Chromium browser was found on the server. "
                            + "Install Chromium/Edge or set potg.remote.browser-path.");
        }
        return new BrowserStatus(true, bin.get().toString(), "Remote browser ready.");
    }

    public RemoteSession getOrCreateSession(String requestedId, int width, int height) {
        if (!props.enabled()) {
            throw new IllegalStateException("Remote browser mode is disabled on the server.");
        }
        if (requestedId != null && !requestedId.isBlank()) {
            RemoteSession existing = sessions.get(requestedId);
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            if (existing != null) {
                sessions.remove(requestedId, existing);
                existing.close();
            }
        }

        evictIdleSessions();
        evictOldestIfAtCap();

        CdpClient client = ensureBrowserConnected();
        JsonNode ctx = client.send("Target.createBrowserContext", Map.of()).join();
        String browserContextId = ctx.path("browserContextId").asString("");
        if (browserContextId.isEmpty()) {
            throw new IllegalStateException("Chromium did not return a browserContextId.");
        }

        String id = requestedId != null && isValidSessionId(requestedId)
                ? requestedId
                : UUID.randomUUID().toString();
        RemoteSession session = new RemoteSession(id, client, browserContextId, browserProfile, guard, props, scripts);
        session.init(width, height, null, null);
        sessions.put(id, session);
        return session;
    }

    @PreDestroy
    public void shutdown() {
        reaper.shutdownNow();
        sessions.values().forEach(s -> {
            try {
                s.close();
            } catch (RuntimeException ignored) {
            }
        });
        sessions.clear();
        synchronized (browserLock) {
            stopBrowserLocked();
        }
    }

    private CdpClient ensureBrowserConnected() {
        synchronized (browserLock) {
            if (cdp != null && cdp.isOpen() && browserProcess != null && browserProcess.isAlive()) {
                return cdp;
            }
            stopBrowserLocked();

            Path binary = binaryFinder.find(props.browserPath())
                    .orElseThrow(() -> new IllegalStateException(
                            "No Chrome, Edge, or Chromium executable found. Set potg.remote.browser-path."));

            try {
                Path profileDir = Files.createTempDirectory("potg-remote-browser-");
                List<String> cmd = new ArrayList<>();
                cmd.add(binary.toString());
                cmd.add("--headless=new");
                cmd.add("--remote-debugging-port=0");
                cmd.add("--user-data-dir=" + profileDir.toAbsolutePath());
                cmd.add("--no-first-run");
                cmd.add("--no-default-browser-check");
                cmd.add("--disable-crash-reporter");
                cmd.add("--disable-background-networking");
                cmd.add("--disable-features=Translate,OptimizationHints,MediaRouter");
                cmd.add("--disable-dev-shm-usage");
                cmd.add("--enable-audio-service");
                cmd.add("--enable-usermedia-screen-capturing");
                cmd.add("--allow-http-screen-capture");
                cmd.add("--auto-accept-this-tab-capture");
                cmd.add("--disable-blink-features=AutomationControlled,GetDisplayMediaRequiresUserActivation");
                cmd.add("--autoplay-policy=no-user-gesture-required");
                cmd.add("--window-size=1280,900");
                // Match the headless virtual display to the 1280x800 remote canvas so native
                // requestFullscreen() does not shrink to Chromium's default 800x600 virtual screen.
                cmd.add("--screen-info={1280x800}");
                if (props.noSandbox() || Files.exists(Path.of("/.dockerenv"))) {
                    cmd.add("--no-sandbox");
                    cmd.add("--disable-setuid-sandbox");
                }
                cmd.add("about:blank");

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                String wsUrl = awaitDevToolsUrl(proc, Duration.ofSeconds(15));

                CdpConnection conn = CdpConnection.connect(URI.create(wsUrl), Duration.ofSeconds(10));
                conn.onDisconnect(() -> {
                    LOG.warn("Headless browser CDP disconnected; clearing stale remote sessions.");
                    sessions.values().forEach(s -> {
                        try {
                            s.close();
                        } catch (RuntimeException ignored) {
                        }
                    });
                    sessions.clear();
                });

                JsonNode version = conn.send("Browser.getVersion", Map.of()).join();
                this.browserProfile = BrowserProfile.fromVersion(
                        version.path("userAgent").asString(""),
                        version.path("product").asString(""));

                conn.send("Target.setDiscoverTargets", Map.of("discover", true)).join();

                this.userDataDir = profileDir;
                this.browserProcess = proc;
                this.cdp = conn;
                LOG.info("Started headless remote browser: {}", binary.getFileName());
                return conn;
            } catch (Exception e) {
                stopBrowserLocked();
                throw new IllegalStateException("Failed to start headless browser: " + e.getMessage(), e);
            }
        }
    }

    private static String awaitDevToolsUrl(Process proc, Duration timeout) throws Exception {
        CompletableFuture<String> wsFuture = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    Matcher m = DEVTOOLS_WS.matcher(line);
                    if (m.find() && !wsFuture.isDone()) {
                        wsFuture.complete(m.group(1));
                    }
                }
                if (!wsFuture.isDone()) {
                    wsFuture.completeExceptionally(
                            new IOException("Headless browser exited before exposing DevTools endpoint."));
                }
            } catch (IOException e) {
                if (!wsFuture.isDone()) {
                    wsFuture.completeExceptionally(e);
                }
            }
        }, "remote-browser-stderr");
        reader.setDaemon(true);
        reader.start();
        return wsFuture.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void stopBrowserLocked() {
        if (cdp != null) {
            try {
                cdp.close();
            } catch (RuntimeException ignored) {
            }
            cdp = null;
        }
        if (browserProcess != null) {
            browserProcess.destroy();
            try {
                if (!browserProcess.waitFor(2, TimeUnit.SECONDS)) {
                    browserProcess.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                browserProcess.destroyForcibly();
            }
            browserProcess = null;
        }
        if (userDataDir != null) {
            deleteQuietly(userDataDir);
            userDataDir = null;
        }
    }

    private void evictIdleSessions() {
        long maxIdleMs = TimeUnit.MINUTES.toMillis(props.idleMinutes());
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(entry -> {
            RemoteSession s = entry.getValue();
            boolean stale = s.isClosed() || (!s.hasClients() && now - s.lastUsedMs() >= maxIdleMs);
            if (stale) {
                s.close();
            }
            return stale;
        });
    }

    private void evictOldestIfAtCap() {
        while (sessions.size() >= props.maxSessions()) {
            Optional<Map.Entry<String, RemoteSession>> oldest = sessions.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().lastUsedMs()));
            if (oldest.isEmpty()) {
                break;
            }
            RemoteSession s = sessions.remove(oldest.get().getKey());
            if (s != null) {
                s.close();
            }
        }
    }

    private static boolean isValidSessionId(String id) {
        return id.length() >= 8 && id.length() <= 64 && id.matches("[a-zA-Z0-9_-]+");
    }

    private static void deleteQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
