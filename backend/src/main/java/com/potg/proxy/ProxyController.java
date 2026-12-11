package com.potg.proxy;

import com.potg.proxy.ProxyException.ErrorCode;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.HttpCookie;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProxyController {

    private static final int MAX_BODY_BYTES = 5 * 1024 * 1024;
    private static final int MAX_COOKIE_BYTES = 8 * 1024;

    // Request headers a page's own scripts may send to their API. Cookies, Host and hop-by-hop
    // headers are never copied; the site's cookies come from the server-side jar instead.
    private static final Set<String> FORWARDED = Set.of(
            "accept", "accept-language", "content-language", "authorization",
            "cache-control", "pragma", "if-none-match", "if-modified-since");

    private final ProxyService service;
    private final HtmlRewriter rewriter;
    private final SessionStore sessions;

    public ProxyController(ProxyService service, HtmlRewriter rewriter, SessionStore sessions) {
        this.service = service;
        this.rewriter = rewriter;
        this.sessions = sessions;
    }

    @GetMapping("/api/proxy")
    public ResponseEntity<?> get(@RequestParam MultiValueMap<String, String> params,
            HttpServletRequest req, HttpServletResponse res) {
        String url = targetOf(params);

        // _form marks a GET form submit: the other parameters ARE the new query string
        if (params.containsKey("_form")) {
            url = FormQuery.withQuery(url, FormQuery.encode(params));
        }
        SessionStore.Session session = session(req, res);
        return respond(service.page(url, ProxyService.Upstream.get(), session), session);
    }

    /**
     * Any form or scripted POST. The body is forwarded byte for byte with its own Content-Type,
     * so urlencoded, multipart/form-data and JSON all work (Spring's multipart parsing is turned
     * off in application.properties so it cannot use the body up first). The target address is
     * read from the query string only, for the same reason.
     */
    @PostMapping("/api/proxy")
    public ResponseEntity<?> post(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String target = FormQuery.queryParam(req.getQueryString(), "_u");
        if (target == null || target.isBlank()) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        byte[] body = readBody(req);
        SessionStore.Session session = session(req, res);
        ProxyService.Upstream upstream = new ProxyService.Upstream("POST", body, req.getContentType(), Map.of());
        return respond(service.page(target, upstream, session), session);
    }

    /**
     * Sub-resources and API calls of the page: /api/r/{scheme}/{host}/{path}. The page reaches
     * this on its own origin, so the browser's CORS rules never get in the way. The answer is
     * passed through as it is (never rewritten).
     */
    @RequestMapping("/api/r/**")
    public ResponseEntity<byte[]> raw(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String url = RawPath.toUrl(req.getRequestURI(), req.getQueryString());
        String method = req.getMethod().toUpperCase(Locale.ROOT);
        if (method.equals("OPTIONS")) {
            return ResponseEntity.noContent().build(); // same origin, so no real preflight arrives here
        }
        byte[] body = method.equals("GET") || method.equals("HEAD") ? null : readBody(req);
        SessionStore.Session session = session(req, res);
        ProxyService.Upstream upstream =
                new ProxyService.Upstream(method, body, req.getContentType(), forwardedHeaders(req));
        return passThrough(service.raw(url, upstream, session));
    }

    /**
     * document.cookie writes from the page (sim/05-net.js). Bot checks and consent banners
     * often set a cookie in script and then reload; without this the reload would arrive
     * without it and the check would start again. The cookie goes into this session's jar only.
     */
    @PostMapping("/api/proxy/cookie")
    public ResponseEntity<Void> cookie(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String target = FormQuery.queryParam(req.getQueryString(), "_u");
        byte[] raw = req.getInputStream().readNBytes(MAX_COOKIE_BYTES + 1);
        if (target == null || raw.length > MAX_COOKIE_BYTES) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        URI uri;
        try {
            uri = URI.create(target);
        } catch (IllegalArgumentException e) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        SessionStore.Session session = session(req, res);
        String line = new String(raw, StandardCharsets.UTF_8).trim();
        if (!line.isEmpty()) {
            try {
                session.cookies().put(uri, Map.of("Set-Cookie", List.of(line)));
            } catch (IllegalArgumentException ignored) {
                // a malformed cookie is ignored, as a browser would
            }
        }
        return ResponseEntity.noContent().build();
    }

    // A missing _u becomes our own error (friendly page) instead of Spring's default 400
    private static String targetOf(Map<String, List<String>> params) {
        List<String> values = params.get("_u");
        if (values == null || values.isEmpty()) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        return values.get(0);
    }

    private ResponseEntity<?> respond(ProxyService.ProxyResult result, SessionStore.Session session) {
        if (result.html()) {
            session.lastPageUrl(result.finalUrl());
            String html = rewriter.rewrite(result.body(), result.charset(), result.finalUrl(), result.status(),
                    scriptCookies(session, result.finalUrl()));

            // Upstream headers are never copied, so X-Frame-Options and CSP disappear by construction.
            // The upstream status travels inside the page (window.__POTG_STATUS) so a 403 bot check
            // still renders and Angular can explain it.
            return ResponseEntity.ok()
                    .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                    .header("Cache-Control", "no-store")
                    .body(html);
        }
        // not HTML after a GET (PDF, image, download): let the browser load it directly
        if (result.body() == null) {
            return ResponseEntity.status(302).location(URI.create(result.finalUrl())).build();
        }
        // not HTML after a POST (JSON from a login form, a file): show it instead of re-requesting it
        return passThrough(result);
    }

    private static ResponseEntity<byte[]> passThrough(ProxyService.ProxyResult result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status())
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff");
        if (!result.contentType().isEmpty()) {
            try {
                builder.contentType(MediaType.parseMediaType(result.contentType()));
            } catch (InvalidMediaTypeException ignored) {
                // a broken Content-Type from the site: let Spring use its default
            }
        }
        return builder.body(result.body());
    }

    /** Site cookies that the page's own scripts may read (everything except HttpOnly). */
    private static String scriptCookies(SessionStore.Session session, String pageUrl) {
        try {
            List<HttpCookie> cookies = session.cookies().getCookieStore().get(URI.create(pageUrl));
            return cookies.stream()
                    .filter(c -> !c.isHttpOnly())
                    .map(c -> c.getName() + "=" + c.getValue())
                    .collect(Collectors.joining("; "));
        } catch (RuntimeException e) {
            return "";
        }
    }

    private SessionStore.Session session(HttpServletRequest req, HttpServletResponse res) {
        SessionStore.Lookup found = sessions.lookup(sessionId(req));
        if (found.fresh()) {
            // A browser-session cookie: the server forgets the jar after 30 idle minutes anyway.
            // Lax is enough because the tester (port 4200) and the proxy (8080) are the same site.
            res.addHeader("Set-Cookie", SessionStore.COOKIE + "=" + found.id() + "; Path=/; HttpOnly; SameSite=Lax");
        }
        return found.session();
    }

    static String sessionId(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (SessionStore.COOKIE.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private static byte[] readBody(HttpServletRequest req) throws IOException {
        byte[] body = req.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new ProxyException(ErrorCode.TOO_LARGE);
        }
        return body;
    }

    private static Map<String, String> forwardedHeaders(HttpServletRequest req) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : Collections.list(req.getHeaderNames())) {
            String lower = name.toLowerCase(Locale.ROOT);
            boolean custom = lower.startsWith("x-") && !lower.startsWith("x-forwarded") && !lower.equals("x-real-ip");
            if (FORWARDED.contains(lower) || custom) {
                out.put(name, req.getHeader(name));
            }
        }
        return out;
    }
}
