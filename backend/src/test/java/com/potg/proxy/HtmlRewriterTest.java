package com.potg.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;

/** Builds the rewriter by hand, no Spring context needed. */
class HtmlRewriterTest {

    private static final String PAGE = "https://example.com/dir/page.html";
    private static final String PROXY = "http://localhost:8080/api/proxy";

    private final HtmlRewriter rw = new HtmlRewriter(
            new ProxyProperties(false, 5_000_000, 10, 5, 60, "http://localhost:8080"),
            new SimScripts());

    private String run(String html) {
        return rw.rewrite(html.getBytes(StandardCharsets.UTF_8), "UTF-8", PAGE);
    }

    // 1
    @Test
    void rewritesAnAbsolutePathLink() {
        String out = run("<html><body><a href=\"/x\">x</a></body></html>");
        assertTrue(out.contains(PROXY + "?_u=https%3A%2F%2Fexample.com%2Fx"));
    }

    // 2
    @Test
    void getFormGetsTwoHiddenInputs() {
        Document d = Jsoup.parse(run("<form action=\"/s\"><input name=\"q\"></form>"));
        assertEquals("https://example.com/s", d.selectFirst("form input[name=_u]").attr("value"));
        assertEquals("1", d.selectFirst("form input[name=_form]").attr("value"));
        assertEquals(PROXY, d.selectFirst("form").attr("action"));
    }

    // 3
    @Test
    void fragmentLinkIsLeftUnchanged() {
        Document d = Jsoup.parse(run("<body><a href=\"#top\">top</a></body>"));
        assertEquals("#top", d.selectFirst("a").attr("href"));
    }

    // 4
    @Test
    void mailtoAndJavascriptLinksAreLeftUnchanged() {
        Document d = Jsoup.parse(run(
                "<body><a id=\"m\" href=\"mailto:a@b.com\">m</a>"
                        + "<a id=\"j\" href=\"javascript:void(0)\">j</a></body>"));
        assertEquals("mailto:a@b.com", d.getElementById("m").attr("href"));
        assertEquals("javascript:void(0)", d.getElementById("j").attr("href"));
    }

    // 5
    @Test
    void postFormKeepsMethodAndPointsAtTheProxy() {
        Document d = Jsoup.parse(run("<form method=\"post\" action=\"/login\"><input name=\"u\"></form>"));
        assertEquals("post", d.selectFirst("form").attr("method").toLowerCase());
        assertEquals(PROXY + "?_u=https%3A%2F%2Fexample.com%2Flogin", d.selectFirst("form").attr("action"));
        // a POST form carries its target in the action, so it needs no hidden inputs
        assertNull(d.selectFirst("form input[name=_u]"));
    }

    // 6
    @Test
    void cspIsRemovedAndRefreshGoesThroughTheProxy() {
        Document d = Jsoup.parse(run(
                "<html><head>"
                        + "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'\">"
                        + "<meta http-equiv=\"refresh\" content=\"0;url=/elsewhere\">"
                        + "<meta http-equiv=\"Content-Type\" content=\"text/html\">"
                        + "</head><body>x</body></html>"));
        assertNull(d.selectFirst("meta[http-equiv~=(?i)content-security-policy]"));
        // Milestone 3: the refresh is followed through the proxy instead of being deleted
        assertEquals("0;url=" + PROXY + "?_u=https%3A%2F%2Fexample.com%2Felsewhere",
                d.selectFirst("meta[http-equiv~=(?i)refresh]").attr("content"));
        // harmless meta tags stay
        assertNotNull(d.selectFirst("meta[http-equiv~=(?i)content-type]"));
    }

    // 7
    @Test
    void existingBaseIsReplacedByExactlyOneBase() {
        Document d = Jsoup.parse(run(
                "<html><head><base href=\"https://cdn.example.org/assets/\"></head>"
                        + "<body><a href=\"p.html\">p</a></body></html>"));
        assertEquals(1, d.select("base").size());
        // Jsoup follows the page's own <base>, so the new one keeps pointing where the page wanted
        assertEquals("https://cdn.example.org/assets/", d.selectFirst("base").attr("href"));
        // and relative links were resolved against that base before it was replaced
        assertTrue(d.selectFirst("a").attr("href").contains("cdn.example.org%2Fassets%2Fp.html"));
    }

    // 8
    @Test
    void outputContainsOurScriptWithThePageUrl() {
        String out = run("<html><body>x</body></html>");
        assertTrue(out.contains("window.__POTG_PAGE_URL=\"" + PAGE + "\""));
        assertTrue(out.contains("window.__potg"));
    }

    // 9
    @Test
    void baseComesBeforeOurScript() {
        String out = run("<html><head><title>t</title></head><body>x</body></html>");
        int base = out.indexOf("<base");
        int script = out.indexOf("<script");
        assertTrue(base >= 0 && script >= 0);
        assertTrue(base < script, "<base> must be first so every relative URL resolves against it");
    }

    // 10
    @Test
    void refreshWithoutAnAddressIsKeptAsAReload() {
        Document d = Jsoup.parse(run("<html><head><meta http-equiv=\"refresh\" content=\"30\"></head></html>"));
        assertEquals("30", d.selectFirst("meta[http-equiv=refresh]").attr("content"));
    }

    // 11
    @Test
    void refreshToAnotherSchemeIsDropped() {
        Document d = Jsoup.parse(run(
                "<html><head><meta http-equiv=\"refresh\" content=\"0; URL='javascript:alert(1)'\"></head></html>"));
        assertNull(d.selectFirst("meta[http-equiv=refresh]"));
    }

    // 12
    @Test
    void referrerPolicyAllowsEmbeddedPlayersToSeeAReferer() {
        Document d = Jsoup.parse(run("<html><head><meta name=\"referrer\" content=\"no-referrer\"></head></html>"));
        assertEquals(1, d.select("meta[name=referrer]").size());
        assertEquals("strict-origin-when-cross-origin", d.selectFirst("meta[name=referrer]").attr("content"));
    }

    // 13
    @Test
    void sameSiteModuleScriptsGoThroughRawPaths() {
        Document d = Jsoup.parse(run("<html><head>"
                + "<script type=\"module\" src=\"/assets/main.js\" integrity=\"sha384-x\"></script>"
                + "<link rel=\"modulepreload\" href=\"https://static.example.com/chunk.js\">"
                + "<script type=\"module\" src=\"https://cdn.other.org/lib.js\"></script>"
                + "</head></html>"));
        assertEquals("http://localhost:8080/api/r/https/example.com/assets/main.js",
                d.selectFirst("script[type=module][src*=main]").attr("src"));
        // the integrity hash was for the original response, so it is dropped with the move
        assertTrue(!d.selectFirst("script[type=module][src*=main]").hasAttr("integrity"));
        assertEquals("http://localhost:8080/api/r/https/static.example.com/chunk.js",
                d.selectFirst("link[rel=modulepreload]").attr("href"));
        // third-party CDNs usually allow every origin, so they are left alone
        assertEquals("https://cdn.other.org/lib.js", d.selectFirst("script[src*=other]").attr("src"));
    }

    // 14
    @Test
    void crossoriginOnOwnClassicScriptsIsDropped() {
        Document d = Jsoup.parse(run("<html><head>"
                + "<script src=\"/app.js\" crossorigin=\"anonymous\" integrity=\"sha384-y\"></script>"
                + "<link rel=\"stylesheet\" href=\"/s.css\" crossorigin>"
                + "</head></html>"));
        assertTrue(!d.selectFirst("script[src]").hasAttr("crossorigin") && !d.selectFirst("script[src]").hasAttr("integrity"));
        assertTrue(!d.selectFirst("link[rel=stylesheet]").hasAttr("crossorigin"));
    }

    // 15
    @Test
    void importMapSendsOwnAbsoluteImportsToTheProxy() {
        Document d = Jsoup.parse(run("<html><head></head><body>x</body></html>"));
        String map = d.selectFirst("script[type=importmap]").data();
        assertEquals("{\"imports\":{\"https://example.com/\":\"http://localhost:8080/api/r/https/example.com/\"}}", map);
        // and a page with its own import map keeps it as the only one
        Document own = Jsoup.parse(run("<html><head><script type=\"importmap\">{\"imports\":{}}</script></head></html>"));
        assertEquals(1, own.select("script[type=importmap]").size());
    }

    // 16
    @Test
    void statusAndScriptCookiesReachThePage() {
        String out = rw.rewrite("<html></html>".getBytes(StandardCharsets.UTF_8), "UTF-8", PAGE, 403, "a=1; b=2");
        assertTrue(out.contains("window.__POTG_STATUS=403"));
        assertTrue(out.contains("window.__POTG_COOKIES=\"a=1; b=2\""));
    }
}
