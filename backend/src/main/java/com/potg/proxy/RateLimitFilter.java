package com.potg.proxy;


import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    /**
     * Page loads keep the strict budget. API calls and sub-resources of an open page (/api/r,
     * the cookie bridge) get ten times more, because one single-page app can make dozens a minute.
     */
    static final int RAW_FACTOR = 10;

    private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> rawHits = new ConcurrentHashMap<>();
    private final ProxyProperties props;

    public RateLimitFilter(ProxyProperties props) {
        this.props = props;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        String uri = req.getRequestURI();
        return !(uri.startsWith("/api/proxy") || uri.startsWith("/api/r/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String uri = req.getRequestURI();
        boolean pageLoad = uri.startsWith("/api/proxy") && !uri.startsWith("/api/proxy/cookie");
        Map<String, Deque<Long>> table = pageLoad ? hits : rawHits;
        int limit = pageLoad ? props.maxPerMinute() : props.maxPerMinute() * RAW_FACTOR;

        long now = System.currentTimeMillis();
        Deque<Long> q = table.computeIfAbsent(req.getRemoteAddr(), k -> new ConcurrentLinkedDeque<>());
        while (!q.isEmpty() && now - q.peekFirst() > 60_000) {
            q.pollFirst();
        }
        if (q.size() >= limit) {
            res.setStatus(429);
            res.setContentType("text/html;charset=UTF-8");
            res.getWriter().write(ProxyErrorHandler.page(ProxyException.ErrorCode.RATE_LIMITED));
            return;
        }
        q.addLast(now);
        chain.doFilter(req, res);
    }
}