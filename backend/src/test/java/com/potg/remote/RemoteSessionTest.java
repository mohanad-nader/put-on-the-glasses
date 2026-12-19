package com.potg.remote;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.potg.proxy.ProxyProperties;
import com.potg.proxy.SimScripts;
import com.potg.proxy.UrlGuard;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class RemoteSessionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private RemoteSession session;

    @AfterEach
    void tearDown() {
        if (session != null) {
            session.close();
        }
    }

    private RemoteSession startSession(FakeCdp cdp, boolean allowPrivate) {
        ProxyProperties proxyProps = new ProxyProperties(allowPrivate, 5_000_000, 10, 5, 60, "http://localhost:8080");
        RemoteSession s = new RemoteSession(
                "test-session",
                cdp,
                "ctx-1",
                "Mozilla/5.0 Chrome/131.0.0.0",
                new UrlGuard(proxyProps),
                RemoteProperties.defaults(),
                new SimScripts());
        s.init(1280, 720, Map.of("screenReader", true), null);
        this.session = s;
        return s;
    }

    @Test
    void blocksPrivateAddressesBeforeNavigating() throws Exception {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, false);
        RecordingSink sink = new RecordingSink();
        s.addClient(sink);

        s.handleClientMessage("{\"type\":\"open\",\"url\":\"http://127.0.0.1:8080/secret\",\"width\":1280,\"height\":720}");

        Thread.sleep(50);
        assertTrue(sink.texts.stream().anyMatch(t -> t.contains("BLOCKED_URL")));
        assertFalse(cdp.calls.stream().anyMatch(c -> "Page.navigate".equals(c.method)));
    }

    @Test
    void forwardsMouseWheelAndKeyboardInput() {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);

        s.handleClientMessage("{\"type\":\"mouse\",\"eventType\":\"mousePressed\",\"x\":100.5,\"y\":200.25,\"button\":\"left\",\"clickCount\":1,\"modifiers\":0}");
        s.handleClientMessage("{\"type\":\"wheel\",\"x\":300,\"y\":400,\"deltaX\":0,\"deltaY\":180}");
        s.handleClientMessage("{\"type\":\"key\",\"eventType\":\"keydown\",\"key\":\"a\",\"code\":\"KeyA\",\"modifiers\":0}");
        s.handleClientMessage("{\"type\":\"insertText\",\"text\":\"hello\"}");

        assertTrue(cdp.calls.stream().anyMatch(c -> "Input.dispatchMouseEvent".equals(c.method)
                && "mousePressed".equals(c.params.get("type"))
                && Double.valueOf(100.5).equals(c.params.get("x"))));
        assertTrue(cdp.calls.stream().anyMatch(c -> "Input.dispatchMouseEvent".equals(c.method)
                && "mouseWheel".equals(c.params.get("type"))
                && Double.valueOf(180.0).equals(c.params.get("deltaY"))));
        assertTrue(cdp.calls.stream().anyMatch(c -> "Input.dispatchKeyEvent".equals(c.method)
                && "a".equals(c.params.get("text"))));
        assertTrue(cdp.calls.stream().anyMatch(c -> "Input.insertText".equals(c.method)
                && "hello".equals(c.params.get("text"))));
    }

    @Test
    void acknowledgesScreencastFramesAndReplaysLatestToNewClient() {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);
        RecordingSink first = new RecordingSink();
        s.addClient(first);

        byte[] jpeg = "fake-jpeg-bytes".getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.getEncoder().encodeToString(jpeg);
        cdp.emit("cdp-tab-1", "Page.screencastFrame", JSON.valueToTree(Map.of(
                "data", b64,
                "sessionId", 42)));

        assertEquals(1, first.binaries.size());
        assertArrayEquals(jpeg, first.binaries.get(0));
        assertTrue(cdp.calls.stream().anyMatch(c -> "Page.screencastFrameAck".equals(c.method)
                && Integer.valueOf(42).equals(c.params.get("sessionId"))));

        // A second client (e.g. side-by-side mode) receives the latest frame immediately
        RecordingSink second = new RecordingSink();
        s.addClient(second);
        assertEquals(1, second.binaries.size());
        assertArrayEquals(jpeg, second.binaries.get(0));
    }

    @Test
    void popupTabBecomesActiveAndReturnsToOpenerWhenClosed() throws Exception {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);
        RecordingSink sink = new RecordingSink();
        s.addClient(sink);

        // Simulate OAuth sign-in popup opened by tab-1
        cdp.emit(null, "Target.targetCreated", JSON.valueToTree(Map.of(
                "targetInfo", Map.of(
                        "type", "page",
                        "targetId", "tab-2",
                        "browserContextId", "ctx-1",
                        "openerId", "tab-1",
                        "url", "https://accounts.example.com/oauth",
                        "title", "Sign in"))));

        Thread.sleep(100);
        assertTrue(sink.texts.stream().anyMatch(t -> t.contains("\"activeTabId\":\"tab-2\"") && t.contains("\"isPopup\":true")));

        // Popup closes after login
        cdp.emit(null, "Target.targetDestroyed", JSON.valueToTree(Map.of("targetId", "tab-2")));
        Thread.sleep(100);
        assertTrue(sink.texts.get(sink.texts.size() - 1).contains("\"activeTabId\":\"tab-1\""));
    }

    @Test
    void resizeUpdatesDeviceMetricsAndTriggersScreencastRestart() throws Exception {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);
        RecordingSink sink = new RecordingSink();
        s.addClient(sink);
        cdp.calls.clear();

        s.handleClientMessage("{\"type\":\"resize\",\"width\":320,\"height\":640}");
        Thread.sleep(80);

        assertTrue(cdp.calls.stream().anyMatch(c -> "Emulation.setDeviceMetricsOverride".equals(c.method)
                && Integer.valueOf(320).equals(c.params.get("width"))
                && Boolean.TRUE.equals(c.params.get("mobile"))));
        assertTrue(cdp.calls.stream().anyMatch(c -> "Page.startScreencast".equals(c.method)
                && Integer.valueOf(320).equals(c.params.get("maxWidth"))));
    }

    @Test
    void doesNotDoubleAttachWhenTargetCreatedArrivesForInitialTab() throws Exception {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);

        long attachesBefore = cdp.calls.stream().filter(c -> "Target.attachToTarget".equals(c.method)).count();
        assertEquals(1, attachesBefore);

        cdp.emit(null, "Target.targetCreated", JSON.valueToTree(Map.of(
                "targetInfo", Map.of(
                        "type", "page",
                        "targetId", "tab-1",
                        "browserContextId", "ctx-1",
                        "url", "about:blank",
                        "title", ""))));
        Thread.sleep(60);

        long attachesAfter = cdp.calls.stream().filter(c -> "Target.attachToTarget".equals(c.method)).count();
        assertEquals(1, attachesAfter);
    }

    @Test
    void bindingReportForwardsScreenReaderItemsToClients() {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);
        RecordingSink sink = new RecordingSink();
        s.addClient(sink);

        cdp.emit("cdp-tab-1", "Runtime.bindingCalled", JSON.valueToTree(Map.of(
                "name", "__potgReport",
                "payload", "{\"type\":\"sr-items\",\"payload\":[{\"id\":1,\"role\":\"heading\",\"name\":\"Login\",\"states\":[],\"flags\":[],\"tag\":\"h1\"}]}")));

        assertTrue(sink.texts.stream().anyMatch(t -> t.contains("\"type\":\"sr-items\"") && t.contains("\"Login\"")));
    }

    @Test
    void bindingAudioForwardsPotaPcmPacketAndRespectsMute() {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);
        RecordingSink sink = new RecordingSink();
        s.addClient(sink);

        byte[] pcm = new byte[] { 1, 2, 3, 4 };
        String payload = "48000:" + Base64.getEncoder().encodeToString(pcm);
        cdp.emit("cdp-tab-1", "Runtime.bindingCalled", JSON.valueToTree(Map.of(
                "name", "__potgAudio",
                "payload", payload)));

        assertEquals(1, sink.audioPackets.size());
        byte[] pkt = sink.audioPackets.get(0);
        assertEquals('P', pkt[0]);
        assertEquals('O', pkt[1]);
        assertEquals('T', pkt[2]);
        assertEquals('A', pkt[3]);
        assertEquals(13, pkt.length);

        s.handleClientMessage("{\"type\":\"audio\",\"enabled\":false}");
        cdp.emit("cdp-tab-1", "Runtime.bindingCalled", JSON.valueToTree(Map.of(
                "name", "__potgAudio",
                "payload", payload)));
        assertEquals(1, sink.audioPackets.size());
    }

    @Test
    void recoversWhenScreencastMetadataDivergesFromViewportDuringFullscreen() throws Exception {
        FakeCdp cdp = new FakeCdp();
        RemoteSession s = startSession(cdp, true);
        RecordingSink sink = new RecordingSink();
        s.addClient(sink);
        cdp.calls.clear();

        byte[] jpeg = "fake-jpeg-bytes".getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.getEncoder().encodeToString(jpeg);
        cdp.emit("cdp-tab-1", "Page.screencastFrame", JSON.valueToTree(Map.of(
                "data", b64,
                "sessionId", 77,
                "metadata", Map.of("deviceWidth", 800, "deviceHeight", 600))));

        Thread.sleep(100);
        assertTrue(cdp.calls.stream().anyMatch(c -> "Runtime.evaluate".equals(c.method)
                && String.valueOf(c.params.get("expression")).contains("__potgRecoverMismatchedFullscreen")));
        assertTrue(cdp.calls.stream().anyMatch(c -> "Runtime.evaluate".equals(c.method)
                && String.valueOf(c.params.get("expression")).contains("window.__potgViewportFsOnly = true")));
    }

    private record RecordedCall(String sessionId, String method, Map<String, Object> params) {
    }

    private static final class FakeCdp implements CdpClient {
        final List<RecordedCall> calls = new CopyOnWriteArrayList<>();
        final List<Consumer<CdpEvent>> listeners = new CopyOnWriteArrayList<>();
        int tabSeq = 1;
        int cdpSeq = 1;

        @Override
        public CompletableFuture<JsonNode> send(String sessionId, String method, Map<String, Object> params) {
            calls.add(new RecordedCall(sessionId, method, params == null ? Map.of() : params));
            return switch (method) {
                case "Target.createTarget" -> CompletableFuture.completedFuture(
                        JSON.valueToTree(Map.of("targetId", "tab-" + tabSeq++)));
                case "Target.attachToTarget" -> CompletableFuture.completedFuture(
                        JSON.valueToTree(Map.of("sessionId", "cdp-tab-" + cdpSeq++)));
                case "Page.getNavigationHistory" -> CompletableFuture.completedFuture(
                        JSON.valueToTree(Map.of("currentIndex", 0, "entries", List.of(Map.of("id", 1, "url", "https://example.com/", "title", "Example")))));
                default -> CompletableFuture.completedFuture(JSON.createObjectNode());
            };
        }

        void emit(String sessionId, String method, JsonNode params) {
            CdpEvent ev = new CdpEvent(sessionId, method, params);
            for (Consumer<CdpEvent> l : listeners) {
                l.accept(ev);
            }
        }

        @Override
        public AutoCloseable onEvent(Consumer<CdpEvent> listener) {
            listeners.add(listener);
            return () -> listeners.remove(listener);
        }

        @Override
        public AutoCloseable onDisconnect(Runnable listener) {
            return () -> {};
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
        }
    }

    private static final class RecordingSink implements RemoteSession.ClientSink {
        final List<String> texts = new ArrayList<>();
        final List<byte[]> binaries = new ArrayList<>();
        final List<byte[]> audioPackets = new ArrayList<>();

        @Override
        public synchronized void sendText(String json) {
            texts.add(json);
        }

        @Override
        public synchronized void sendBinary(byte[] jpeg) {
            binaries.add(jpeg);
        }

        @Override
        public synchronized void sendAudio(byte[] packet) {
            audioPackets.add(packet);
        }

        @Override
        public void close() {
        }
    }
}
