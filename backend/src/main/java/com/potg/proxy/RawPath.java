package com.potg.proxy;

import com.potg.proxy.ProxyException.ErrorCode;
import java.net.URI;
import java.util.Set;

/**
 * Sub-resources and API calls go through /api/r/{scheme}/{host[:port]}/{path}?{query}.
 * Because the real host is part of the path, relative imports inside a module still resolve
 * to the same site ("./chunk.js" next to /api/r/https/a.com/js/main.js).
 */
final class RawPath {

    static final String PREFIX = "/api/r";

    // second-level names that sit under a country code, like co.uk or edu.eg
    private static final Set<String> SHORT_SECOND_LEVEL = Set.of("co", "com", "org", "net", "gov", "edu", "ac");

    private RawPath() {
    }

    /** The /api/r path for a real address (the fragment is dropped). */
    static String of(String url) {
        URI uri = URI.create(url);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        return PREFIX + "/" + uri.getScheme() + "/" + uri.getRawAuthority() + path + query;
    }

    /** Back from a request path and query string to the real address. */
    static String toUrl(String requestPath, String query) {
        if (requestPath == null || !requestPath.startsWith(PREFIX + "/")) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        String rest = requestPath.substring(PREFIX.length() + 1);
        int slash = rest.indexOf('/');
        if (slash < 0) {
            // "/api/r/https" has no host, "/api/r/http/a.com" has no path
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        String scheme = rest.substring(0, slash);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        String hostAndPath = rest.substring(slash + 1);
        if (hostAndPath.isEmpty()) {
            throw new ProxyException(ErrorCode.BAD_URL);
        }
        if (hostAndPath.indexOf('/') < 0) {
            hostAndPath += "/";
        }
        return scheme + "://" + hostAndPath + (query == null || query.isEmpty() ? "" : "?" + query);
    }

    /** "https://host:port" of an address, or null if it is not an address. */
    static String originOf(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            return uri.getScheme() + "://" + uri.getRawAuthority();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** True when both hosts belong to the same registrable domain (www.a.com and api.a.com). */
    static boolean sameSite(String hostA, String hostB) {
        if (hostA == null || hostB == null) {
            return false;
        }
        return registrable(hostA).equals(registrable(hostB));
    }

    private static String registrable(String host) {
        String[] parts = host.toLowerCase().split("\\.");
        if (parts.length <= 2) {
            return host.toLowerCase();
        }
        int keep = 2;
        String tld = parts[parts.length - 1];
        if (tld.length() == 2 && SHORT_SECOND_LEVEL.contains(parts[parts.length - 2])) {
            keep = 3;
        }
        return String.join(".", java.util.Arrays.copyOfRange(parts, parts.length - keep, parts.length));
    }
}
