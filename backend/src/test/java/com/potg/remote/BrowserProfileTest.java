package com.potg.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BrowserProfileTest {

    @Test
    @SuppressWarnings("unchecked")
    void stripsHeadlessAndBuildsMatchingEdgeClientHints() {
        BrowserProfile profile = BrowserProfile.fromVersion(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) HeadlessChrome/158.0.0.0 Safari/537.36 Edg/158.0.0.0",
                "Edg/158.0.4370.61",
                "Windows 11",
                "amd64");

        assertFalse(profile.userAgent().contains("Headless"));
        assertTrue(profile.userAgent().contains("Chrome/158.0.0.0"));
        assertEquals("Windows", profile.userAgentMetadata().get("platform"));
        List<Map<String, Object>> brands = (List<Map<String, Object>>) profile.userAgentMetadata().get("brands");
        assertEquals(3, brands.size());
        assertEquals("Microsoft Edge", brands.get(2).get("brand"));
        assertEquals("158", brands.get(2).get("version"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsChromeMetadataOnLinux() {
        BrowserProfile profile = BrowserProfile.fromVersion(
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) HeadlessChrome/131.0.6778.85 Safari/537.36",
                "Chrome/131.0.6778.85",
                "Linux",
                "amd64");

        assertFalse(profile.userAgent().contains("Headless"));
        assertEquals("Linux", profile.userAgentMetadata().get("platform"));
        List<Map<String, Object>> brands = (List<Map<String, Object>>) profile.userAgentMetadata().get("brands");
        assertEquals("Google Chrome", brands.get(2).get("brand"));
    }
}
