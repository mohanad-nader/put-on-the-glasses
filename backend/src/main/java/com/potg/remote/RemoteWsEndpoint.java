package com.potg.remote;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Jakarta WebSocket endpoint at /api/remote/ws bridging the Angular viewport canvas
 * to an isolated headless Chromium RemoteSession.
 */
public class RemoteWsEndpoint extends Endpoint {

    private static final Logger LOG = LoggerFactory.getLogger(RemoteWsEndpoint.class);

    private final RemoteBrowserManager manager;

    public RemoteWsEndpoint(RemoteBrowserManager manager) {
        this.manager = manager;
    }

    @Override
    public void onOpen(Session wsSession, EndpointConfig config) {
        Map<String, List<String>> params = wsSession.getRequestParameterMap();
        String sid = firstParam(params, "sid");
        int width = parseInt(firstParam(params, "w"), 1280);
        int height = parseInt(firstParam(params, "h"), 720);

        WsClientSink sink = new WsClientSink(wsSession);
        wsSession.getUserProperties().put("sink", sink);

        RemoteSession remoteSession;
        try {
            remoteSession = manager.getOrCreateSession(sid, width, height);
        } catch (RuntimeException e) {
            LOG.warn("Unable to open remote browser session: {}", e.getMessage());
            sink.sendText("{\"type\":\"error\",\"payload\":{\"code\":\"REMOTE_UNAVAILABLE\",\"message\":"
                    + quoteJson(e.getMessage()) + "}}");
            try {
                wsSession.close(new CloseReason(CloseReason.CloseCodes.UNEXPECTED_CONDITION, "Browser unavailable"));
            } catch (IOException ignored) {
            }
            return;
        }

        wsSession.getUserProperties().put("remoteSession", remoteSession);
        wsSession.addMessageHandler(String.class, remoteSession::handleClientMessage);
        remoteSession.addClient(sink);
    }

    @Override
    public void onClose(Session wsSession, CloseReason closeReason) {
        cleanup(wsSession);
    }

    @Override
    public void onError(Session wsSession, Throwable thr) {
        cleanup(wsSession);
    }

    private static void cleanup(Session wsSession) {
        RemoteSession remote = (RemoteSession) wsSession.getUserProperties().remove("remoteSession");
        WsClientSink sink = (WsClientSink) wsSession.getUserProperties().remove("sink");
        if (remote != null && sink != null) {
            remote.removeClient(sink);
        }
        if (sink != null) {
            sink.shutdown();
        }
    }

    private static String firstParam(Map<String, List<String>> params, String key) {
        if (params == null) {
            return null;
        }
        List<String> values = params.get(key);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String quoteJson(String text) {
        String safe = text == null ? "Remote browser unavailable." : text;
        return "\"" + safe.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", " ")
                .replace("\r", "") + "\"";
    }

    /**
     * Serializes WebSocket sends on one thread per client and coalesces queued JPEG frames
     * so slow clients stay synchronized with the latest viewport rather than building lag.
     */
    private static final class WsClientSink implements RemoteSession.ClientSink {
        private static final int MAX_AUDIO_QUEUE = 12;

        private final Session wsSession;
        private final ConcurrentLinkedQueue<String> textQueue = new ConcurrentLinkedQueue<>();
        private final ConcurrentLinkedQueue<byte[]> audioQueue = new ConcurrentLinkedQueue<>();
        private final AtomicReference<byte[]> pendingFrame = new AtomicReference<>();
        private final AtomicBoolean scheduled = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "remote-ws-out");
            t.setDaemon(true);
            return t;
        });

        WsClientSink(Session wsSession) {
            this.wsSession = wsSession;
        }

        @Override
        public void sendText(String json) {
            if (closed.get() || !wsSession.isOpen()) {
                return;
            }
            textQueue.add(json);
            scheduleDrain();
        }

        @Override
        public void sendBinary(byte[] jpeg) {
            if (closed.get() || !wsSession.isOpen()) {
                return;
            }
            pendingFrame.set(jpeg);
            scheduleDrain();
        }

        @Override
        public void sendAudio(byte[] packet) {
            if (closed.get() || !wsSession.isOpen()) {
                return;
            }
            while (audioQueue.size() >= MAX_AUDIO_QUEUE) {
                audioQueue.poll();
            }
            audioQueue.add(packet);
            scheduleDrain();
        }

        @Override
        public void close() {
            shutdown();
            if (wsSession.isOpen()) {
                try {
                    wsSession.close();
                } catch (IOException ignored) {
                }
            }
        }

        void shutdown() {
            if (closed.compareAndSet(false, true)) {
                textQueue.clear();
                audioQueue.clear();
                pendingFrame.set(null);
                sender.shutdownNow();
            }
        }

        private void scheduleDrain() {
            if (scheduled.compareAndSet(false, true) && !closed.get()) {
                sender.execute(this::drain);
            }
        }

        private void drain() {
            try {
                while (!closed.get() && wsSession.isOpen()) {
                    String msg = textQueue.poll();
                    if (msg != null) {
                        wsSession.getBasicRemote().sendText(msg);
                        continue;
                    }
                    byte[] audio = audioQueue.poll();
                    if (audio != null) {
                        wsSession.getBasicRemote().sendBinary(ByteBuffer.wrap(audio));
                        continue;
                    }
                    byte[] frame = pendingFrame.getAndSet(null);
                    if (frame != null) {
                        wsSession.getBasicRemote().sendBinary(ByteBuffer.wrap(frame));
                        continue;
                    }
                    break;
                }
            } catch (IOException | RuntimeException ignored) {
                // client closed mid-send
            } finally {
                scheduled.set(false);
                if (!closed.get() && wsSession.isOpen()
                        && (!textQueue.isEmpty() || !audioQueue.isEmpty() || pendingFrame.get() != null)) {
                    scheduleDrain();
                }
            }
        }
    }
}
