package com.potg.remote;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Derives a consistent desktop User-Agent and CDP userAgentMetadata (Client Hints) from
 * Chromium's Browser.getVersion output so login pages do not see HeadlessChrome mismatches
 * or empty navigator.userAgentData.brands.
 */
public record BrowserProfile(String userAgent, Map<String, Object> userAgentMetadata) {

    private static final Pattern CHROME_VER = Pattern.compile("(?:HeadlessChrome|Chrome)/(\\d+(?:\\.\\d+)*)");
    private static final Pattern EDGE_VER = Pattern.compile("(?:HeadlessEdg|Edg)/(\\d+(?:\\.\\d+)*)");

    public static BrowserProfile empty() {
        return new BrowserProfile("", Map.of());
    }

    public static BrowserProfile fromUserAgentOnly(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return empty();
        }
        return fromVersion(userAgent, "", System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    public static BrowserProfile fromVersion(String rawUserAgent, String product) {
        return fromVersion(rawUserAgent, product, System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    static BrowserProfile fromVersion(String rawUserAgent, String product, String osName, String osArch) {
        if (rawUserAgent == null || rawUserAgent.isBlank()) {
            return empty();
        }
        String cleanUa = rawUserAgent
                .replace("HeadlessChrome/", "Chrome/")
                .replace("HeadlessEdg/", "Edg/");

        String chromeFull = firstMatch(CHROME_VER, cleanUa);
        String prod = product == null ? "" : product;
        if (chromeFull.isEmpty()) {
            chromeFull = firstMatch(CHROME_VER, prod);
        }
        if (chromeFull.isEmpty()) {
            chromeFull = "131.0.0.0";
        }
        String chromeMajor = majorOf(chromeFull);

        String edgeFull = firstMatch(EDGE_VER, prod);
        if (edgeFull.isEmpty()) {
            edgeFull = firstMatch(EDGE_VER, cleanUa);
        }
        boolean isEdge = !edgeFull.isEmpty();
        boolean isChromium = !isEdge && prod.contains("Chromium");

        List<Map<String, Object>> brands = new ArrayList<>();
        brands.add(Map.of("brand", "Chromium", "version", chromeMajor));
        brands.add(Map.of("brand", "Not.A/Brand", "version", "24"));

        List<Map<String, Object>> fullList = new ArrayList<>();
        fullList.add(Map.of("brand", "Chromium", "version", isEdge ? edgeFull : chromeFull));
        fullList.add(Map.of("brand", "Not.A/Brand", "version", "24.0.0.0"));

        if (isEdge) {
            String edgeMajor = majorOf(edgeFull);
            brands.add(Map.of("brand", "Microsoft Edge", "version", edgeMajor));
            fullList.add(Map.of("brand", "Microsoft Edge", "version", edgeFull));
        } else if (!isChromium) {
            brands.add(Map.of("brand", "Google Chrome", "version", chromeMajor));
            fullList.add(Map.of("brand", "Google Chrome", "version", chromeFull));
        }

        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String platform;
        String platformVersion;
        if (os.contains("win")) {
            platform = "Windows";
            platformVersion = "15.0.0";
        } else if (os.contains("mac")) {
            platform = "macOS";
            platformVersion = "14.0.0";
        } else {
            platform = "Linux";
            platformVersion = "6.5.0";
        }

        String archLower = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        String architecture = (archLower.contains("aarch64") || archLower.contains("arm")) ? "arm" : "x86";

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("brands", List.copyOf(brands));
        meta.put("fullVersionList", List.copyOf(fullList));
        meta.put("platform", platform);
        meta.put("platformVersion", platformVersion);
        meta.put("architecture", architecture);
        meta.put("model", "");
        meta.put("mobile", false);
        meta.put("bitness", "64");
        meta.put("wow64", false);

        return new BrowserProfile(cleanUa, Map.copyOf(meta));
    }

    public Map<String, Object> toOverrideParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("userAgent", userAgent);
        if (!userAgentMetadata.isEmpty()) {
            params.put("userAgentMetadata", userAgentMetadata);
        }
        return params;
    }

    private static String firstMatch(Pattern p, String input) {
        Matcher m = p.matcher(input);
        return m.find() ? m.group(1) : "";
    }

    private static String majorOf(String version) {
        int dot = version.indexOf('.');
        return dot > 0 ? version.substring(0, dot) : version;
    }
}
