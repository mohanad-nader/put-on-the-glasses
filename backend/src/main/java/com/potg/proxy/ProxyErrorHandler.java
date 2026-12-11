package com.potg.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ProxyErrorHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyErrorHandler.class);

    @ExceptionHandler(ProxyException.class)
    public ResponseEntity<String> handle(ProxyException e) {
        return ResponseEntity.status(e.getCode().status)
                .contentType(MediaType.TEXT_HTML)
                .body(page(e.getCode()));
    }

    /**
     * Every other failure also gets the friendly page and the proxy-error message, so the frame
     * never shows Spring's raw error. Only the exception type is logged, never the address,
     * the form body or a cookie, which may hold a password.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> unexpected(Exception e) {
        LOG.warn("Unexpected proxy failure: {}", e.getClass().getName());
        return handle(new ProxyException(ProxyException.ErrorCode.INTERNAL));
    }

    // The message comes from the enum, never from user input, so no XSS here.
    public static String page(ProxyException.ErrorCode c) {
        return """
            <!doctype html><html><head><meta charset="utf-8"><title>Proxy error</title></head>
            <body style="font-family:system-ui;padding:2rem;max-width:40rem">
            <h2>Could not load this page</h2><p>%s</p><p><code>%s</code></p>
            <script>if(parent!==window)parent.postMessage({source:'potg',type:'proxy-error',payload:{code:'%s',message:'%s'}},'*');</script>
            </body></html>""".formatted(c.message, c.name(), c.name(), c.message);
    }
}