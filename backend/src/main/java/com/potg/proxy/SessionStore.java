package com.potg.proxy;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * One cookie jar per tester browser. The proxy fetches pages for the tester, so without a jar
 * a login would be forgotten on the next request. A session is forgotten after 30 idle minutes.
 */
@Component
public class SessionStore {

    /** Name of the cookie that holds the session id in the tester's browser. */
    public static final String COOKIE = "potg_sid";
    static final Duration TTL = Duration.ofMinutes(30);
    static final int MAX_SESSIONS = 1000;

    /** fresh is true when a new session was created, so the caller must send the cookie. */
    public record Lookup(String id, Session session, boolean fresh) {
    }

    public static class Session {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private volatile String lastPageUrl;
        private volatile long lastUsed;

        Session(long now) {
            this.lastUsed = now;
        }

        public CookieManager cookies() {
            return cookies;
        }

        /** The last page this tester loaded. It becomes the Referer and Origin of the next request. */
        public String lastPageUrl() {
            return lastPageUrl;
        }

        public void lastPageUrl(String url) {
            this.lastPageUrl = url;
        }
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    @Autowired
    public SessionStore() {
        this(System::currentTimeMillis);
    }

    SessionStore(LongSupplier clock) {
        this.clock = clock;
    }

    /** Returns the live session for this id, or starts a new one. */
    public Lookup lookup(String id) {
        long now = clock.getAsLong();
        Session existing = id == null ? null : sessions.get(id);
        if (existing != null && now - existing.lastUsed < TTL.toMillis()) {
            existing.lastUsed = now;
            return new Lookup(id, existing, false);
        }
        if (id != null) {
            sessions.remove(id);
        }
        evict(now);
        String fresh = UUID.randomUUID().toString();
        Session session = new Session(now);
        sessions.put(fresh, session);
        return new Lookup(fresh, session, true);
    }

    /** The live session for id without creating one, or null. */
    public Session find(String id) {
        if (id == null) {
            return null;
        }
        Session existing = sessions.get(id);
        return existing != null && clock.getAsLong() - existing.lastUsed < TTL.toMillis() ? existing : null;
    }

    // drop idle sessions, and the oldest ones if the table is still too big
    private void evict(long now) {
        sessions.values().removeIf(s -> now - s.lastUsed >= TTL.toMillis());
        while (sessions.size() >= MAX_SESSIONS) {
            sessions.entrySet().stream()
                    .min((a, b) -> Long.compare(a.getValue().lastUsed, b.getValue().lastUsed))
                    .ifPresent(e -> sessions.remove(e.getKey()));
        }
    }

    int size() {
        return sessions.size();
    }
}
