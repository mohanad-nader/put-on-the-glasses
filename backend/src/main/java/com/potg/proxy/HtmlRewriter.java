package com.potg.proxy;

import com.potg.proxy.ProxyException.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.DataNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

/**
 * Turns a stranger's page into one that stays inside the proxy and runs our scripts.
 * Links and forms are rewritten so navigation stays inside the proxy. Images, CSS and classic
 * scripts keep loading from the real site through a base tag. Module scripts of the site itself
 * need CORS, so they go through /api/r (see RawPath), and an import map sends their imports there too.
 * Everything else that happens at run time (fetch, XHR, history, scripted forms) is handled by sim/05-net.js.
 */
@Component
public class HtmlRewriter {

    // "5; url=/next" or "0;URL='https://...'"
    private static final Pattern REFRESH = Pattern.compile(
            "^\\s*(\\d+(?:\\.\\d*)?)\\s*[;,]?\\s*(?:url\\s*=\\s*)?['\"]?([^'\"]*)['\"]?\\s*$",
            Pattern.CASE_INSENSITIVE);

    private final ProxyProperties props;
    private final SimScripts scripts;

    public HtmlRewriter(ProxyProperties props, SimScripts scripts) {
        this.props = props;
        this.scripts = scripts;
    }

    public String rewrite(byte[] body, String charset, String pageUrl) {
        return rewrite(body, charset, pageUrl, 200, "");
    }

    /** status is the upstream HTTP status, cookies the site cookies a script may read (not HttpOnly). */
    public String rewrite(byte[] body, String charset, String pageUrl, int status, String cookies) {
        Document doc;
        try {
            doc = Jsoup.parse(new ByteArrayInputStream(body), charset, pageUrl);
        } catch (IOException e) {
            throw new ProxyException(ErrorCode.UPSTREAM_ERROR);
        }

        String proxy = props.publicBaseUrl() + "/api/proxy";
        // Jsoup already follows an existing <base href>. Resolve everything before touching it.
        String base = doc.baseUri();

        rewriteLinks(doc, proxy);
        rewriteForms(doc, proxy, pageUrl);
        followRefresh(doc, proxy, base);
        stripBlockingPolicies(doc);
        boolean hasImportMap = !doc.select("script[type=importmap]").isEmpty();
        routeModuleScripts(doc, pageUrl);
        setReferrerPolicy(doc);

        // Prepending puts each element in front of the previous one, so the final order in <head> is:
        // base, our script, import map. The import map has to come before any module script.
        if (!hasImportMap) {
            doc.head().prependElement("script").attr("type", "importmap")
                    .appendChild(new DataNode(importMap(pageUrl)));
        }
        doc.head().prependElement("script").appendChild(new DataNode(scripts.forPage(pageUrl, status, cookies)));
        doc.head().prependElement("base").attr("href", base);

        doc.outputSettings().prettyPrint(false).charset(StandardCharsets.UTF_8);
        return doc.outerHtml();
    }

    private void rewriteLinks(Document doc, String proxy) {
        for (Element link : doc.select("a[href], area[href]")) {
            // _top and _parent would try to leave our frame
            link.removeAttr("target");

            String raw = link.attr("href").trim();
            // fragment links are scrolled by hand in 00-core.js
            if (raw.isEmpty() || raw.startsWith("#")) {
                continue;
            }

            // empty or non-http for mailto:, tel: and javascript:, those stay as they are
            String absolute = link.absUrl("href");
            if (absolute.startsWith("http://") || absolute.startsWith("https://")) {
                link.attr("href", proxy + "?_u=" + encode(absolute));
            }
        }
    }

    private void rewriteForms(Document doc, String proxy, String pageUrl) {
        for (Element form : doc.select("form")) {
            form.removeAttr("target");

            // an empty action means "this page"
            String action = form.absUrl("action");
            if (action.isEmpty()) {
                action = pageUrl;
            }

            if (form.attr("method").equalsIgnoreCase("post")) {
                form.attr("action", proxy + "?_u=" + encode(action));
                continue;
            }

            // A GET form replaces the query string of its action with the fields, so the
            // target address cannot live in the action. It travels as a hidden field.
            form.attr("action", proxy);
            form.prependElement("input").attr("type", "hidden").attr("name", "_form").attr("value", "1");
            form.prependElement("input").attr("type", "hidden").attr("name", "_u").attr("value", action);
        }
    }

    /**
     * A meta refresh that moves to another address is kept, but its address now goes through
     * the proxy. Deleting it (Milestone 2) left pages that only redirect this way blank.
     * A refresh without an address just reloads the page, which already works.
     */
    private void followRefresh(Document doc, String proxy, String base) {
        for (Element meta : doc.select("meta[http-equiv]")) {
            if (!meta.attr("http-equiv").equalsIgnoreCase("refresh")) {
                continue;
            }
            Matcher m = REFRESH.matcher(meta.attr("content"));
            if (!m.matches()) {
                meta.remove();
                continue;
            }
            String target = m.group(2).trim();
            if (target.isEmpty()) {
                continue;
            }
            try {
                String absolute = URI.create(base).resolve(target).toString();
                if (!absolute.startsWith("http://") && !absolute.startsWith("https://")) {
                    meta.remove();
                    continue;
                }
                meta.attr("content", m.group(1) + ";url=" + proxy + "?_u=" + encode(absolute));
            } catch (IllegalArgumentException e) {
                meta.remove();
            }
        }
    }

    private void stripBlockingPolicies(Document doc) {
        for (Element meta : doc.select("meta[http-equiv]")) {
            String kind = meta.attr("http-equiv").toLowerCase(Locale.ROOT);
            if (kind.equals("content-security-policy") || kind.equals("x-frame-options")) {
                meta.remove();
            }
        }
        doc.select("base").remove();
    }

    /**
     * Module scripts are always loaded with CORS. Coming from the proxy's origin, the site's own
     * modules would be refused, which leaves many single-page apps blank. Those of the same site
     * load through /api/r instead. Classic scripts and stylesheets of the same site that ask for
     * CORS (crossorigin, usually with integrity) lose both attributes and load as normal.
     * Third-party CDNs usually allow any origin, so they are left alone.
     */
    private void routeModuleScripts(Document doc, String pageUrl) {
        String pageHost = hostOf(pageUrl);
        for (Element script : doc.select("script[src]")) {
            String src = script.absUrl("src");
            if (!sameSite(pageHost, src)) {
                continue;
            }
            if (script.attr("type").equalsIgnoreCase("module")) {
                script.attr("src", props.publicBaseUrl() + RawPath.of(src));
                script.removeAttr("integrity");
            } else if (script.hasAttr("crossorigin")) {
                script.removeAttr("crossorigin").removeAttr("integrity");
            }
        }
        for (Element link : doc.select("link[href]")) {
            String rel = link.attr("rel").toLowerCase(Locale.ROOT);
            String href = link.absUrl("href");
            if (!sameSite(pageHost, href)) {
                continue;
            }
            if (rel.contains("modulepreload")) {
                link.attr("href", props.publicBaseUrl() + RawPath.of(href));
                link.removeAttr("integrity");
            } else if (rel.contains("stylesheet") && link.hasAttr("crossorigin")) {
                link.removeAttr("crossorigin").removeAttr("integrity");
            }
        }
    }

    /** Imports written as absolute addresses of the page's own origin are mapped onto /api/r too. */
    private String importMap(String pageUrl) {
        String origin = RawPath.originOf(pageUrl);
        if (origin == null) {
            return "{\"imports\":{}}";
        }
        String to = props.publicBaseUrl() + RawPath.of(origin + "/");
        return "{\"imports\":{" + json(origin + "/") + ":" + json(to) + "}}";
    }

    /**
     * Video hosts (YouTube error 153) refuse embeds that arrive without a Referer, and a site's
     * own "no-referrer" policy would also hide it from its login and API servers. The browser
     * default, strict-origin-when-cross-origin, sends only the origin to other sites.
     */
    private void setReferrerPolicy(Document doc) {
        doc.select("meta[name=referrer]").remove();
        doc.head().prependElement("meta").attr("name", "referrer").attr("content", "strict-origin-when-cross-origin");
    }

    private static boolean sameSite(String pageHost, String url) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return false;
        }
        return RawPath.sameSite(pageHost, hostOf(url));
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // quotes and backslashes are escaped, and "<" is escaped so the text can never close the script tag
    private static String json(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c") + "\"";
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
