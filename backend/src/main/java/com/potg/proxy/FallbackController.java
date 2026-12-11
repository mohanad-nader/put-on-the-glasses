package com.potg.proxy;

import com.potg.proxy.ProxyException.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * sim/05-net.js moves the proxied page to its real path (http://localhost:8080/questions) so
 * single-page-app routers find their route. Anything that later asks the proxy for such a path,
 * a reload of the frame or a module importing "/assets/x.js", lands here and is sent back into
 * the proxy. The real origin comes from the Referer (/api/r/https/host/...) or, failing that,
 * from the last page this tester session loaded.
 */
@RestController
public class FallbackController {

    private final SessionStore sessions;

    public FallbackController(SessionStore sessions) {
        this.sessions = sessions;
    }

    @RequestMapping("/**")
    public ResponseEntity<Void> fallback(HttpServletRequest req) {
        String path = req.getRequestURI();
        if (path.startsWith("/api/")) {
            throw new ProxyException(ErrorCode.UNKNOWN_SITE);
        }
        String origin = originFromReferer(req.getHeader("Referer"));
        if (origin == null) {
            SessionStore.Session session = sessions.find(ProxyController.sessionId(req));
            origin = session == null || session.lastPageUrl() == null ? null : RawPath.originOf(session.lastPageUrl());
        }
        if (origin == null) {
            throw new ProxyException(ErrorCode.UNKNOWN_SITE);
        }

        String query = req.getQueryString();
        String target = origin + path + (query == null ? "" : "?" + query);
        if (isPageLoad(req)) {
            String to = "/api/proxy?_u=" + URLEncoder.encode(target, StandardCharsets.UTF_8);
            return ResponseEntity.status(302).location(URI.create(to)).build();
        }
        // 307 keeps the method and body of a sub-resource request
        return ResponseEntity.status(307).location(URI.create(RawPath.of(target))).build();
    }

    static String originFromReferer(String referer) {
        if (referer == null) {
            return null;
        }
        try {
            String path = URI.create(referer).getRawPath();
            if (path == null || !path.startsWith(RawPath.PREFIX + "/")) {
                return null;
            }
            return RawPath.originOf(RawPath.toUrl(path, null));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isPageLoad(HttpServletRequest req) {
        String dest = req.getHeader("Sec-Fetch-Dest");
        if (dest != null) {
            return dest.equals("document") || dest.equals("iframe") || dest.equals("frame");
        }
        String accept = req.getHeader("Accept");
        return accept != null && accept.contains("text/html");
    }
}
