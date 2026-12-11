package com.potg.eval;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Plain JUnit, no Spring context needed. */
class EvalControllerTest {

    @Test
    void servesTheFileAsJavaScript() throws Exception {
        byte[] js = "window.axe={};".getBytes(StandardCharsets.UTF_8);
        ResponseEntity<byte[]> res = new EvalController(new ByteArrayResource(js)).axe();
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertArrayEquals(js, res.getBody());
        assertTrue(res.getHeaders().getContentType().toString().startsWith("text/javascript"));
        assertEquals("nosniff", res.getHeaders().getFirst("X-Content-Type-Options"));
    }

    @Test
    void answers404WithAHelpfulTextWhenAxeIsMissing() throws Exception {
        ResponseEntity<byte[]> res = new EvalController(new ClassPathResource("eval/does-not-exist.js")).axe();
        assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
        assertTrue(new String(res.getBody(), StandardCharsets.UTF_8).contains("vendor-axe"));
    }
}
