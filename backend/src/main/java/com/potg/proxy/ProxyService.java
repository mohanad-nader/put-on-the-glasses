package com.potg.proxy;

import com.potg.proxy.ProxyException.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.springframework.stereotype.Service;

/**
 * The only class that talks to the outside world. It follows redirects itself so the
 * guard sees every hop, and it enforces the size and time limits.
 *
 * Milestone 3: it now looks like a normal browser (User-Agent, cookies per tester session,
 * Origin and Referer), follows redirects with the browser's method rules (303 becomes GET,
 * 307 and 308 keep the method and body), recognises HTML that arrives without a content type,
 * and can return the answer to a POST or an API call that is not HTML.
 */
@Service
public class ProxyService {

    /**
     * status is the upstream HTTP status, html tells whether the body is a page to rewrite.
     * body == null means "not HTML, just redirect the browser to finalUrl" (page loads only).
     */
    public record ProxyResult(String finalUrl, int status, String contentType, String charset, byte[] body,
            boolean html) {
    }

    /** What the browser asked for. headers are extra request headers already filtered by the controller. */
    public record Upstream(String method, byte[] body, String contentType, Map<String, String> headers) {

        public static Upstream get() {
            return new Upstream("GET", null, null, Map.of());
        }
    }

    // A current desktop Chrome. Many sites answer "PutOnTheGlasses/1.0" with a bot check or a 403.
    static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    // API answers may be bigger than a page, video segments for example
    static final long RAW_MAX_BYTES = 20L * 1024 * 1024;

    private static final Pattern CHARSET = Pattern.compile("charset=\"?([\\w.:-]+)", Pattern.CASE_INSENSITIVE);
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

    // Closes a response stream that is still open when the time limit runs out
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "proxy-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    private enum Mode { PAGE, RAW }

    private final UrlGuard guard;
    private final ProxyProperties props;
    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER) // we follow, so the guard sees every hop
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public ProxyService(UrlGuard guard, ProxyProperties props) {
        this.guard = guard;
        this.props = props;
    }

    /** A page load without a session (kept for the existing callers and tests). */
    public ProxyResult fetch(String url) {
        return page(url, Upstream.get(), null);
    }

    /** Forwards an application/x-www-form-urlencoded body without a session. */
    public ProxyResult post(String url, byte[] formBody) {
        return page(url, new Upstream("POST", formBody, "application/x-www-form-urlencoded", Map.of()), null);
    }

    /**
     * A page load in the frame. HTML comes back with its body. Anything else after a GET has
     * no body (the browser is sent to the real address); after a POST the answer itself is returned.
     */
    public ProxyResult page(String url, Upstream request, SessionStore.Session session) {
        return execute(url, request, session, Mode.PAGE);
    }

    /** An API call or sub-resource: always returns the body, whatever its type. */
    public ProxyResult raw(String url, Upstream request, SessionStore.Session session) {
        return execute(url, request, session, Mode.RAW);
    }

    /** The method for the next hop, as browsers do it. */
    static String methodAfterRedirect(int status, String method) {
        if (status == 307 || status == 308) {
            return method;
        }
        if (status == 303) {
            return method.equals("HEAD") ? "HEAD" : "GET";
        }
        // 301 and 302: browsers turn a POST into a GET, any other method is kept
        return method.equals("POST") ? "GET" : method;
    }

    private ProxyResult execute(String start, Upstream request, SessionStore.Session session, Mode mode) {
        // one deadline for the whole call, redirects and body included
        long deadline = System.nanoTime() + Duration.ofSeconds(props.timeoutSeconds()).toNanos();

        URI uri = guard.check(start);
        String method = request.method().toUpperCase(Locale.ROOT);
        byte[] body = request.body();
        String bodyType = request.contentType();

        for (int hop = 0; hop <= props.maxRedirects(); hop++) {
            HttpResponse<InputStream> response = send(uri, method, body, bodyType, request.headers(), session, mode,
                    deadline);
            int status = response.statusCode();
            storeCookies(session, uri, response.headers());
            Optional<String> location = response.headers().firstValue("Location");

            if (REDIRECTS.contains(status) && location.isPresent()) {
                close(response.body());
                uri = nextHop(uri, location.get());
                String next = methodAfterRedirect(status, method);
                if (!next.equals(method)) {
                    body = null; // a method change drops the body and its type
                    bodyType = null;
                }
                method = next;
                continue;
            }

            String contentType = response.headers().firstValue("Content-Type").orElse("").trim();
            String encoding = response.headers().firstValue("Content-Encoding").orElse("");
            long cap = mode == Mode.RAW ? RAW_MAX_BYTES : props.maxBytes();

            if (isHtml(contentType)) {
                byte[] bytes = readBody(response.body(), encoding, deadline, cap);
                return new ProxyResult(uri.toString(), status, contentType, charsetOf(contentType), bytes, true);
            }
            if (contentType.isEmpty()) {
                // No content type: look at the first bytes, as a browser would.
                byte[] bytes = readBody(response.body(), encoding, deadline, cap);
                boolean html = looksLikeHtml(bytes);
                if (html || mode == Mode.RAW || !method.equals("GET")) {
                    return new ProxyResult(uri.toString(), status, html ? "text/html" : "", null, bytes, html);
                }
                return new ProxyResult(uri.toString(), status, contentType, null, null, false);
            }
            if (mode == Mode.RAW || !method.equals("GET")) {
                // an API answer, or JSON after a login POST: hand it back instead of redirecting with a GET
                byte[] bytes = readBody(response.body(), encoding, deadline, Math.max(cap, props.maxBytes()));
                return new ProxyResult(uri.toString(), status, contentType, charsetOf(contentType), bytes, false);
            }
            close(response.body());
            return new ProxyResult(uri.toString(), status, contentType, null, null, false);
        }
        throw new ProxyException(ErrorCode.TOO_MANY_REDIRECTS);
    }

    private URI nextHop(URI current, String location) {
        try {
            // relative Location headers are resolved against the current address, then re-checked
            return guard.check(current.resolve(location.trim()).toString());
        } catch (IllegalArgumentException e) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
    }

    private HttpResponse<InputStream> send(URI uri, String method, byte[] body, String bodyType,
            Map<String, String> extra, SessionStore.Session session, Mode mode, long deadline) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(remaining(deadline))
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9");

        boolean hasAccept = extra.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("Accept"));
        if (!hasAccept) {
            request.header("Accept", mode == Mode.PAGE
                    ? "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                    : "*/*");
        }
        extra.forEach((k, v) -> {
            // the JDK client refuses some headers (Host, Connection...), skip those instead of failing
            try {
                request.header(k, v);
            } catch (IllegalArgumentException ignored) {
                // restricted header
            }
        });

        String page = session == null ? null : session.lastPageUrl();
        if (page != null) {
            String pageOrigin = RawPath.originOf(page);
            String targetOrigin = RawPath.originOf(uri.toString());
            boolean sameOrigin = pageOrigin != null && pageOrigin.equals(targetOrigin);
            // strict-origin-when-cross-origin, the browser default
            if (pageOrigin != null) {
                request.header("Referer", sameOrigin ? page : pageOrigin + "/");
            }
            // logins and APIs often refuse a POST without an Origin that matches the site
            boolean unsafe = !method.equals("GET") && !method.equals("HEAD");
            if (pageOrigin != null && (unsafe || (mode == Mode.RAW && !sameOrigin))) {
                request.header("Origin", pageOrigin);
            }
        }

        String cookies = cookiesFor(session, uri);
        if (!cookies.isEmpty()) {
            request.header("Cookie", cookies);
        }

        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            if (bodyType != null && !bodyType.isBlank()) {
                request.header("Content-Type", bodyType);
            }
            request.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        }

        try {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            throw new ProxyException(ErrorCode.TIMEOUT);
        } catch (IllegalArgumentException e) {
            // an unusual method or header the JDK refuses
            throw new ProxyException(ErrorCode.UNSUPPORTED_REQUEST);
        } catch (IOException e) {
            throw new ProxyException(ErrorCode.UPSTREAM_ERROR);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProxyException(ErrorCode.UPSTREAM_ERROR);
        }
    }

    private static String cookiesFor(SessionStore.Session session, URI uri) {
        if (session == null) {
            return "";
        }
        try {
            Map<String, List<String>> found = session.cookies().get(uri, Map.of());
            List<String> values = found.getOrDefault("Cookie", List.of());
            return String.join("; ", values);
        } catch (IOException e) {
            return "";
        }
    }

    private static void storeCookies(SessionStore.Session session, URI uri, HttpHeaders headers) {
        if (session == null) {
            return;
        }
        try {
            session.cookies().put(uri, headers.map());
        } catch (IOException | IllegalArgumentException ignored) {
            // a malformed Set-Cookie is skipped, like a browser does
        }
    }

    private byte[] readBody(InputStream raw, String encoding, long deadline, long cap) {
        // The request timeout only covers the wait for the headers. Without this watchdog a
        // server that sends one byte per minute could hold the thread forever.
        AtomicBoolean timedOut = new AtomicBoolean(false);
        long remainingMillis = remaining(deadline).toMillis();
        ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
            timedOut.set(true);
            close(raw);
        }, remainingMillis, TimeUnit.MILLISECONDS);

        try (InputStream in = encoding.equalsIgnoreCase("gzip") ? new GZIPInputStream(raw) : raw) {
            // read one byte past the cap so "exactly at the cap" and "over it" can be told apart
            byte[] data = in.readNBytes((int) cap + 1);
            if (data.length > cap) {
                throw new ProxyException(ErrorCode.TOO_LARGE);
            }
            return data;
        } catch (IOException e) {
            throw new ProxyException(timedOut.get() ? ErrorCode.TIMEOUT : ErrorCode.UPSTREAM_ERROR);
        } finally {
            watchdog.cancel(false);
        }
    }

    private static Duration remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw new ProxyException(ErrorCode.TIMEOUT);
        }
        return Duration.ofNanos(nanos);
    }

    static boolean isHtml(String contentType) {
        String type = contentType.toLowerCase(Locale.ROOT);
        return type.contains("text/html") || type.contains("application/xhtml");
    }

    /** Content sniffing for a response without a Content-Type: does it start like an HTML page? */
    static boolean looksLikeHtml(byte[] body) {
        int length = Math.min(body.length, 1024);
        String start = new String(body, 0, length, StandardCharsets.ISO_8859_1)
                .replace("\u00ef\u00bb\u00bf", "") // UTF-8 byte order mark
                .stripLeading()
                .toLowerCase(Locale.ROOT);
        if (start.startsWith("<!--")) {
            return start.contains("<html") || start.contains("<!doctype html");
        }
        return start.startsWith("<!doctype html") || start.startsWith("<html")
                || start.startsWith("<head") || start.startsWith("<body");
    }

    // Returns null for a missing or unknown charset, Jsoup then detects it from the bytes
    private static String charsetOf(String contentType) {
        Matcher matcher = CHARSET.matcher(contentType);
        if (!matcher.find()) {
            return null;
        }
        String name = matcher.group(1);
        try {
            return Charset.isSupported(name) ? name : null;
        } catch (IllegalCharsetNameException e) {
            return null;
        }
    }

    private static void close(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // nothing useful to do if closing fails
        }
    }
}
