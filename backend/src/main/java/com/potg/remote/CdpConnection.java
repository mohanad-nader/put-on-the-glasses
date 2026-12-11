package com.potg.remote;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Chrome DevTools Protocol WebSocket client built on JDK HttpClient.
 * Incoming frames are reassembled across fragments and dispatched onto a separate executor
 * so WebSocket callbacks never block waiting on nested CDP calls. Outgoing commands are
 * serialized so JDK WebSocket.sendText never throws Pending text message.
 */
public final class CdpConnection implements CdpClient {

    private static final Logger LOG = LoggerFactory.getLogger(CdpConnection.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AtomicLong nextId = new AtomicLong(1);
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final List<Consumer<CdpEvent>> eventListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> disconnectListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final ExecutorService eventExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cdp-events");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cdp-sender");
        t.setDaemon(true);
        return t;
    });

    private volatile WebSocket socket;

    private CdpConnection() {
    }

    public static CdpConnection connect(URI wsUri, Duration timeout) {
        CdpConnection conn = new CdpConnection();
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
        WebSocket ws = client.newWebSocketBuilder()
                .connectTimeout(timeout)
                .buildAsync(wsUri, conn.new Listener())
                .join();
        conn.socket = ws;
        return conn;
    }

    @Override
    public CompletableFuture<JsonNode> send(String sessionId, String method, Map<String, Object> params) {
        if (closed.get() || socket == null) {
            return CompletableFuture.failedFuture(new IOException("CDP connection is closed"));
        }
        long id = nextId.getAndIncrement();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id);
        payload.put("method", method);
        if (sessionId != null && !sessionId.isEmpty()) {
            payload.put("sessionId", sessionId);
        }
        if (params != null && !params.isEmpty()) {
            payload.put("params", params);
        }

        String text;
        try {
            text = JSON.writeValueAsString(payload);
        } catch (JacksonException e) {
            return CompletableFuture.failedFuture(e);
        }

        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);

        sendExecutor.execute(() -> {
            WebSocket ws = socket;
            if (closed.get() || ws == null) {
                CompletableFuture<JsonNode> removed = pending.remove(id);
                if (removed != null) {
                    removed.completeExceptionally(new IOException("CDP connection is closed"));
                }
                return;
            }
            try {
                ws.sendText(text, true).join();
            } catch (RuntimeException e) {
                CompletableFuture<JsonNode> removed = pending.remove(id);
                if (removed != null) {
                    removed.completeExceptionally(e);
                }
            }
        });
        return future;
    }

    @Override
    public AutoCloseable onEvent(Consumer<CdpEvent> listener) {
        eventListeners.add(listener);
        return () -> eventListeners.remove(listener);
    }

    @Override
    public AutoCloseable onDisconnect(Runnable listener) {
        disconnectListeners.add(listener);
        return () -> disconnectListeners.remove(listener);
    }

    @Override
    public boolean isOpen() {
        return !closed.get() && socket != null;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        WebSocket ws = socket;
        socket = null;
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "closing");
            } catch (RuntimeException ignored) {
                ws.abort();
            }
        }
        failPending(new IOException("CDP connection closed"));
        eventExecutor.shutdownNow();
        sendExecutor.shutdownNow();
    }

    private void handleMessage(String raw) {
        JsonNode msg;
        try {
            msg = JSON.readTree(raw);
        } catch (JacksonException e) {
            LOG.warn("Ignoring malformed CDP message: {}", e.getMessage());
            return;
        }

        if (msg.has("id")) {
            long id = msg.path("id").asLong(-1);
            CompletableFuture<JsonNode> future = pending.remove(id);
            if (future != null) {
                if (msg.has("error")) {
                    String err = msg.path("error").path("message").asString("CDP error");
                    future.completeExceptionally(new CdpException(err));
                } else {
                    future.complete(msg.path("result"));
                }
            }
            return;
        }

        if (msg.has("method")) {
            String method = msg.path("method").asString("");
            String sessionId = msg.has("sessionId") ? msg.path("sessionId").asString(null) : null;
            JsonNode params = msg.path("params");
            CdpEvent event = new CdpEvent(sessionId, method, params);
            eventExecutor.execute(() -> {
                for (Consumer<CdpEvent> listener : eventListeners) {
                    try {
                        listener.accept(event);
                    } catch (RuntimeException e) {
                        LOG.warn("CDP event listener error on {}: {}", method, e.getMessage());
                    }
                }
            });
        }
    }

    private void onDisconnected(Throwable cause) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        socket = null;
        failPending(cause == null ? new IOException("CDP disconnected") : cause);
        for (Runnable listener : disconnectListeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
            }
        }
        eventExecutor.shutdownNow();
        sendExecutor.shutdownNow();
    }

    private void failPending(Throwable cause) {
        pending.forEach((id, future) -> {
            if (pending.remove(id, future)) {
                future.completeExceptionally(cause);
            }
        });
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String full = buffer.toString();
                buffer.setLength(0);
                handleMessage(full);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            onDisconnected(new IOException("CDP closed (" + statusCode + "): " + reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            onDisconnected(error);
        }
    }

    public static final class CdpException extends RuntimeException {
        public CdpException(String message) {
            super(message);
        }
    }
}
