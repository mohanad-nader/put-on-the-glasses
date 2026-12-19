package com.potg.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * End-to-end verification of Tomcat /api/remote/ws + RemoteBrowserManager + live headless Chromium/Edge.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "potg.proxy.allow-private=true",
        "potg.cors.allowed-origins=*"
})
class RemoteWsIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    private int serverPort;

    @Autowired
    private RemoteBrowserManager manager;

    private HttpServer site;
    private String siteBase;

    @BeforeEach
    void startSite() throws IOException {
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        siteBase = "http://127.0.0.1:" + site.getAddress().getPort();

        site.createContext("/tall", ex -> {
            String html = """
                <!doctype html>
                <html><head><title>Tall Test Site</title></head>
                <body style="margin:0;padding-top:90px;font-family:sans-serif">
                  <button id="loginBtn" style="position:fixed;left:20px;top:20px;width:140px;height:44px"
                          onclick="window.open('/oauth','oauth','width=400,height=400')">Sign in</button>
                  <h1>Remote Browser Demo</h1>
                  <div style="height:3500px;background:linear-gradient(#fff,#3b7)"></div>
                  <p id="bottom">Bottom marker</p>
                </body></html>
                """;
            byte[] body = html.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });

        site.createContext("/oauth", ex -> {
            String html = """
                <!doctype html>
                <html><head><title>OAuth Sign In</title></head>
                <body style="margin:0;padding-top:90px;font-family:sans-serif">
                  <button id="approve" style="position:fixed;left:20px;top:20px;width:140px;height:44px"
                          onclick="window.close()">Approve</button>
                  <h1>Authorize App</h1>
                </body></html>
                """;
            byte[] body = html.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });

        site.createContext("/sound", ex -> {
            String html = """
                <!doctype html>
                <html><head><title>Sound Page</title></head>
                <body>
                  <h1>Audio Test</h1>
                  <script>
                    const ctx = new AudioContext();
                    const osc = ctx.createOscillator();
                    osc.frequency.value = 440;
                    osc.connect(ctx.destination);
                    osc.start();
                  </script>
                </body></html>
                """;
            byte[] body = html.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });

        site.createContext("/fullscreen", ex -> {
            String html = """
                <!doctype html>
                <html><head><title>Fullscreen Video Test</title>
                <style>
                  html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #fff; }
                  #player { width: 640px; height: 360px; background: #101010; position: relative; }
                  #player:fullscreen, #player[data-potg-fs="1"] { width: 100vw; height: 100vh; }
                  #fs-btn { position: absolute; left: 20px; top: 20px; width: 120px; height: 40px; }
                  #controls-bar {
                    position: absolute; left: 0; right: 0; bottom: 0; height: 60px;
                    background: rgb(0, 128, 255); color: #fff;
                  }
                </style></head>
                <body>
                  <div id="player">
                    <button id="fs-btn" onclick="document.getElementById('player').requestFullscreen()">Fullscreen</button>
                    <div id="controls-bar">Controls</div>
                  </div>
                </body></html>
                """;
            byte[] body = html.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        site.start();
    }

    @AfterEach
    void stopSite() {
        if (site != null) {
            site.stop(0);
        }
    }

    @Test
    void streamsJpegFramesScrollsHandlesPopupsAndReportsScreenReaderItems() throws Exception {
        Assumptions.assumeTrue(manager.status().available(), "No local browser binary available");

        List<String> texts = new CopyOnWriteArrayList<>();
        List<byte[]> frames = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> gotLoaded = new CompletableFuture<>();
        CompletableFuture<Void> gotFrame = new CompletableFuture<>();
        CompletableFuture<Void> gotSr = new CompletableFuture<>();
        CompletableFuture<Void> gotPopup = new CompletableFuture<>();
        CompletableFuture<Void> returnedMain = new CompletableFuture<>();
        AtomicInteger tabCountSeen = new AtomicInteger(0);

        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + serverPort + "/api/remote/ws?w=1280&h=720"),
                        new WebSocket.Listener() {
                            private final StringBuilder textBuf = new StringBuilder();
                            private final ByteArrayOutputStream binBuf = new ByteArrayOutputStream();

                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                textBuf.append(data);
                                if (last) {
                                    String raw = textBuf.toString();
                                    textBuf.setLength(0);
                                    texts.add(raw);
                                    try {
                                        JsonNode n = JSON.readTree(raw);
                                        String type = n.path("type").asString("");
                                        if ("state".equals(type)) {
                                            JsonNode p = n.path("payload");
                                            String url = p.path("url").asString("");
                                            int tabs = p.path("tabs").size();
                                            tabCountSeen.set(Math.max(tabCountSeen.get(), tabs));
                                            if (url.endsWith("/tall") && !p.path("loading").asBoolean(true)) {
                                                gotLoaded.complete(null);
                                            }
                                            if (tabs >= 2 && url.endsWith("/oauth")) {
                                                gotPopup.complete(null);
                                            }
                                            if (gotPopup.isDone() && tabs == 1 && url.endsWith("/tall")) {
                                                returnedMain.complete(null);
                                            }
                                        } else if ("sr-items".equals(type) && n.path("payload").size() > 0) {
                                            gotSr.complete(null);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                }
                                webSocket.request(1);
                                return null;
                            }

                            @Override
                            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                                byte[] chunk = new byte[data.remaining()];
                                data.get(chunk);
                                binBuf.writeBytes(chunk);
                                if (last) {
                                    byte[] bytes = binBuf.toByteArray();
                                    binBuf.reset();
                                    if (bytes.length > 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
                                        frames.add(bytes);
                                        gotFrame.complete(null);
                                    }
                                }
                                webSocket.request(1);
                                return null;
                            }
                        })
                .get(10, TimeUnit.SECONDS);

        try {
            ws.sendText("""
                {"type":"open","url":"%s/tall","width":1280,"height":720,"config":{"screenReader":true,"tabOrder":true,"noKeyboard":false,"tremor":{"on":false,"amp":8}}}
                """.formatted(siteBase), true).join();

            gotLoaded.get(20, TimeUnit.SECONDS);
            gotFrame.get(20, TimeUnit.SECONDS);
            gotSr.get(20, TimeUnit.SECONDS);

            assertTrue(frames.size() >= 1, "Expected at least one JPEG frame");
            assertTrue(texts.stream().anyMatch(t -> t.contains("Remote Browser Demo")), "Expected screen-reader item");

            int framesBeforeScroll = frames.size();
            ws.sendText("{\"type\":\"wheel\",\"x\":400,\"y\":300,\"deltaX\":0,\"deltaY\":900}", true).join();
            Thread.sleep(600);
            assertTrue(frames.size() > framesBeforeScroll, "Expected new screencast frame after scrolling");

            // Click the fixed Sign in button (left:20..160, top:20..64) to trigger an OAuth popup
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mousePressed\",\"x\":70,\"y\":40,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}", true).join();
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mouseReleased\",\"x\":70,\"y\":40,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}", true).join();
            gotPopup.get(15, TimeUnit.SECONDS);
            assertEquals(2, tabCountSeen.get());

            // Click Approve inside the popup (which calls window.close()) and verify return to main tab
            Thread.sleep(400);
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mousePressed\",\"x\":70,\"y\":40,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}", true).join();
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mouseReleased\",\"x\":70,\"y\":40,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}", true).join();
            returnedMain.get(15, TimeUnit.SECONDS);
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void streamsLiveTabAudioPacketsOverWebSocket() throws Exception {
        Assumptions.assumeTrue(manager.status().available(), "No local browser binary available");

        CompletableFuture<byte[]> gotAudio = new CompletableFuture<>();
        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + serverPort + "/api/remote/ws?w=1280&h=720"),
                        new WebSocket.Listener() {
                            private final ByteArrayOutputStream binBuf = new ByteArrayOutputStream();

                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                webSocket.request(1);
                                return null;
                            }

                            @Override
                            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                                byte[] chunk = new byte[data.remaining()];
                                data.get(chunk);
                                binBuf.writeBytes(chunk);
                                if (last) {
                                    byte[] bytes = binBuf.toByteArray();
                                    binBuf.reset();
                                    if (bytes.length > 9 && bytes[0] == 'P' && bytes[1] == 'O'
                                            && bytes[2] == 'T' && bytes[3] == 'A') {
                                        gotAudio.complete(bytes);
                                    }
                                }
                                webSocket.request(1);
                                return null;
                            }
                        })
                .get(10, TimeUnit.SECONDS);

        try {
            ws.sendText("""
                {"type":"open","url":"%s/sound","width":1280,"height":720,"config":{"screenReader":false,"tabOrder":false,"noKeyboard":false,"tremor":{"on":false,"amp":8}}}
                """.formatted(siteBase), true).join();

            byte[] packet = gotAudio.get(20, TimeUnit.SECONDS);
            int sampleRate = ByteBuffer.wrap(packet, 4, 4).getInt();
            assertTrue(sampleRate >= 8000 && sampleRate <= 192000, "Valid sample rate expected");
            assertEquals(1, packet[8]);
            assertTrue(packet.length > 9);
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void fullscreenPreservesFull1280x800ViewportIncludingBottomRightControls() throws Exception {
        Assumptions.assumeTrue(manager.status().available(), "No local browser binary available");

        List<byte[]> frames = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> gotLoaded = new CompletableFuture<>();
        CompletableFuture<Void> gotInitialFrame = new CompletableFuture<>();

        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + serverPort + "/api/remote/ws?w=1280&h=800"),
                        new WebSocket.Listener() {
                            private final StringBuilder textBuf = new StringBuilder();
                            private final ByteArrayOutputStream binBuf = new ByteArrayOutputStream();

                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                textBuf.append(data);
                                if (last) {
                                    String raw = textBuf.toString();
                                    textBuf.setLength(0);
                                    try {
                                        JsonNode n = JSON.readTree(raw);
                                        if ("state".equals(n.path("type").asString(""))) {
                                            JsonNode p = n.path("payload");
                                            if (p.path("url").asString("").endsWith("/fullscreen")
                                                    && !p.path("loading").asBoolean(true)) {
                                                gotLoaded.complete(null);
                                            }
                                        }
                                    } catch (Exception ignored) {
                                    }
                                }
                                webSocket.request(1);
                                return null;
                            }

                            @Override
                            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                                byte[] chunk = new byte[data.remaining()];
                                data.get(chunk);
                                binBuf.writeBytes(chunk);
                                if (last) {
                                    byte[] bytes = binBuf.toByteArray();
                                    binBuf.reset();
                                    if (bytes.length > 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
                                        frames.add(bytes);
                                        gotInitialFrame.complete(null);
                                    }
                                }
                                webSocket.request(1);
                                return null;
                            }
                        })
                .get(10, TimeUnit.SECONDS);

        try {
            ws.sendText("""
                {"type":"open","url":"%s/fullscreen","width":1280,"height":800,"config":{"screenReader":false,"tabOrder":false,"noKeyboard":false,"tremor":{"on":false,"amp":8}}}
                """.formatted(siteBase), true).join();

            gotLoaded.get(20, TimeUnit.SECONDS);
            gotInitialFrame.get(20, TimeUnit.SECONDS);
            Thread.sleep(300);

            // Click the Fullscreen button at (60, 40)
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mouseMoved\",\"x\":60,\"y\":40,\"button\":\"none\",\"clickCount\":0,\"modifiers\":0}", true).join();
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mousePressed\",\"x\":60,\"y\":40,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}", true).join();
            ws.sendText("{\"type\":\"mouse\",\"eventType\":\"mouseReleased\",\"x\":60,\"y\":40,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}", true).join();

            // Wait for fullscreen frame to render at full 1280x800 with bottom-right blue control bar visible
            boolean matchedFullFrame = false;
            long deadline = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < deadline && !matchedFullFrame) {
                Thread.sleep(250);
                if (!frames.isEmpty()) {
                    byte[] latest = frames.get(frames.size() - 1);
                    java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(latest));
                    if (img != null && img.getWidth() == 1280 && img.getHeight() == 800) {
                        int brPixel = img.getRGB(1220, 770);
                        int r = (brPixel >> 16) & 0xFF;
                        int g = (brPixel >> 8) & 0xFF;
                        int b = brPixel & 0xFF;
                        // Expect blue controls bar rgb(0, 128, 255) at bottom-right (1220, 770)
                        if (b > 200 && g > 80 && r < 50) {
                            matchedFullFrame = true;
                        }
                    }
                }
            }
            assertTrue(matchedFullFrame, "Fullscreen frame should be full 1280x800 with bottom-right controls unclipped");
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }
}
