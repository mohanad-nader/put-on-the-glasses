package com.potg.remote;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration under "potg.remote" for the headless remote browser layer.
 */
@ConfigurationProperties(prefix = "potg.remote")
public record RemoteProperties(
        boolean enabled,
        String browserPath,
        boolean noSandbox,
        int maxSessions,
        int idleMinutes,
        int screencastQuality,
        int maxWidth,
        int maxHeight) {

    public RemoteProperties {
        if (browserPath == null) {
            browserPath = "";
        }
        if (maxSessions <= 0) {
            maxSessions = 10;
        }
        if (idleMinutes <= 0) {
            idleMinutes = 15;
        }
        if (screencastQuality <= 0 || screencastQuality > 100) {
            screencastQuality = 82;
        }
        if (maxWidth <= 0) {
            maxWidth = 1280;
        }
        if (maxHeight <= 0) {
            maxHeight = 1400;
        }
    }

    public static RemoteProperties defaults() {
        return new RemoteProperties(true, "", false, 10, 15, 82, 1280, 1400);
    }
}
