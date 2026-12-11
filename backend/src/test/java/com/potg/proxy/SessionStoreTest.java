package com.potg.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class SessionStoreTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final SessionStore store = new SessionStore(now::get);

    @Test
    void newIdForAnUnknownBrowser() {
        SessionStore.Lookup first = store.lookup(null);
        assertTrue(first.fresh());
        assertEquals(36, first.id().length());
        assertNotEquals(first.id(), store.lookup(null).id());
    }

    @Test
    void sameSessionWhileActive() {
        SessionStore.Lookup first = store.lookup(null);
        now.addAndGet(SessionStore.TTL.toMillis() - 1);
        SessionStore.Lookup again = store.lookup(first.id());
        assertFalse(again.fresh());
        assertSame(first.session(), again.session());
    }

    @Test
    void idleSessionExpiresAndItsCookiesAreGone() {
        SessionStore.Lookup first = store.lookup(null);
        now.addAndGet(SessionStore.TTL.toMillis());
        assertNull(store.find(first.id()));
        SessionStore.Lookup again = store.lookup(first.id());
        assertTrue(again.fresh());
        assertNotEquals(first.id(), again.id());
    }

    @Test
    void sessionCountIsCapped() {
        for (int i = 0; i < SessionStore.MAX_SESSIONS + 50; i++) {
            store.lookup(null);
            now.incrementAndGet();
        }
        assertTrue(store.size() <= SessionStore.MAX_SESSIONS);
    }
}
