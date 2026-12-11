package com.potg.remote;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;

/**
 * Minimal Chrome DevTools Protocol transport abstraction so RemoteSession can be tested
 * cleanly without launching a real browser.
 */
public interface CdpClient extends AutoCloseable {

    record CdpEvent(String sessionId, String method, JsonNode params) {
    }

    CompletableFuture<JsonNode> send(String sessionId, String method, Map<String, Object> params);

    default CompletableFuture<JsonNode> send(String method, Map<String, Object> params) {
        return send(null, method, params);
    }

    AutoCloseable onEvent(Consumer<CdpEvent> listener);

    AutoCloseable onDisconnect(Runnable listener);

    boolean isOpen();

    @Override
    void close();
}
