package com.potg.proxy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * Builds the one inline script that HtmlRewriter puts into every proxied page, and the
 * inspection-only bundle injected into top-level pages in remote browser mode.
 */
@Component
public class SimScripts {

    private static final Set<String> REMOTE_MODULES = Set.of(
            "00-core.js",
            "30-screenreader.js",
            "40-taborder.js",
            "50-evaluate.js");

    private final String bundle;
    private final String remoteBundle;
    private volatile String axe; // read on first use, see axeSource()

    public SimScripts() {
        try {
            Resource[] files = new PathMatchingResourcePatternResolver().getResources("classpath:sim/*.js");
            Arrays.sort(files, Comparator.comparing((Resource f) -> Objects.requireNonNullElse(f.getFilename(), ""))); // 00-core must come first
            StringBuilder full = new StringBuilder();
            StringBuilder remote = new StringBuilder();
            remote.append("(function(){if(window!==window.top)return;")
                    .append("window.__POTG_REMOTE=true;window.__POTG_PAGE_URL=location.href;\n");
            for (Resource file : files) {
                String text = new String(file.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                full.append(text).append('\n');
                String name = Objects.requireNonNullElse(file.getFilename(), "");
                if (REMOTE_MODULES.contains(name)) {
                    remote.append(text).append('\n');
                }
            }
            remote.append("})();");
            this.bundle = full.toString();
            this.remoteBundle = remote.toString();
        } catch (IOException e) {
            // unchecked on purpose: a checked exception here would force every caller
            // (and every test that does new SimScripts()) to declare it
            throw new UncheckedIOException("Could not read the injected scripts from classpath:sim/", e);
        }
    }

    /** The script text for one page: a line that defines the page address, then every module. */
    public String forPage(String pageUrl) {
        return forPage(pageUrl, 200, "");
    }

    /**
     * Also passes the upstream HTTP status (shown by Angular when it is an error) and the site
     * cookies that the page's own scripts are allowed to read through document.cookie.
     */
    public String forPage(String pageUrl, int status, String cookies) {
        return "window.__POTG_PAGE_URL=" + js(pageUrl)
                + ";window.__POTG_STATUS=" + status
                + ";window.__POTG_COOKIES=" + js(cookies == null ? "" : cookies) + ";\n" + bundle;
    }

    /**
     * Inspection-only script for remote browser mode (top frame only): skips 05-net, 10-keyboard,
     * and 20-tremor because navigation is real and input controls sit at the remote input bridge.
     */
    public String forRemote() {
        return remoteBundle;
    }

    /**
     * axe-core for evaluation in remote mode, where the page's own origin is the real site and
     * cannot serve it. Null when it was not vendored (backend/scripts/vendor-axe.cjs).
     */
    public String axeSource() {
        String cached = axe;
        if (cached != null) {
            return cached;
        }
        Resource file = new ClassPathResource("eval/axe.min.js");
        if (!file.exists()) {
            return null;
        }
        try {
            cached = new String(file.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
        axe = cached;
        return cached;
    }

    // '<' becomes \u003c so a URL can never close the script tag
    private static String js(String s) {
        return "\"" + s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("<", "\\u003c")
                .replace("\n", "")
                .replace("\r", "") + "\"";
    }
}
