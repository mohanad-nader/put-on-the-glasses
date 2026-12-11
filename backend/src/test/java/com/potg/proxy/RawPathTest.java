package com.potg.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import org.junit.jupiter.api.Test;

class RawPathTest {

    @Test
    void roundTrip() {
        String raw = RawPath.of("https://www.example.com:8443/a/b.js?x=1&y=%20#frag");
        assertEquals("/api/r/https/www.example.com:8443/a/b.js?x=1&y=%20", raw);
        assertEquals("https://www.example.com:8443/a/b.js?x=1&y=%20",
                RawPath.toUrl("/api/r/https/www.example.com:8443/a/b.js", "x=1&y=%20"));
    }

    @Test
    void relativeImportStaysInsideTheProxy() {
        // the browser resolves "./chunk.js" against the raw path of the module
        URI module = URI.create("http://localhost:8080" + RawPath.of("https://a.com/js/main.js"));
        assertEquals("https://a.com/js/chunk.js", RawPath.toUrl(module.resolve("./chunk.js").getRawPath(), null));
    }

    @Test
    void rootPathAndMissingPath() {
        assertEquals("/api/r/http/a.com/", RawPath.of("http://a.com"));
        assertEquals("http://a.com/", RawPath.toUrl("/api/r/http/a.com", null));
    }

    @Test
    void refusesOtherSchemesAndGarbage() {
        assertThrows(ProxyException.class, () -> RawPath.toUrl("/api/r/file/etc/passwd", null));
        assertThrows(ProxyException.class, () -> RawPath.toUrl("/api/r/https", null));
        assertThrows(ProxyException.class, () -> RawPath.toUrl("/other", null));
    }

    @Test
    void sameSite() {
        assertTrue(RawPath.sameSite("www.example.com", "api.example.com"));
        assertTrue(RawPath.sameSite("example.com", "static.example.com"));
        assertTrue(RawPath.sameSite("www.bbc.co.uk", "static.bbc.co.uk"));
        assertTrue(RawPath.sameSite("alexu.edu.eg", "www.alexu.edu.eg"));
        assertFalse(RawPath.sameSite("www.bbc.co.uk", "www.itv.co.uk"));
        assertFalse(RawPath.sameSite("example.com", "cdn.jsdelivr.net"));
        assertFalse(RawPath.sameSite(null, "a.com"));
    }

    @Test
    void originOf() {
        assertEquals("https://a.com:444", RawPath.originOf("https://a.com:444/x?y"));
        assertNull(RawPath.originOf("not a url"));
    }
}
