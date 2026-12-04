package life.spf;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

/**
 * Lets the agent reach the open web so it can look things up and improve itself on demand: a search
 * tool and a page-fetch tool. Search scrapes cn.bing.com (the reachable engine on this machine) and
 * is pluggable to a proper API later; fetch returns a page's visible text.
 *
 * <p>Security: both are read-only GETs, but fetch enforces an SSRF guard — it refuses loopback and
 * private/link-local addresses so the agent can never turn its web access on the local NapCat API,
 * the workbench, or the LAN. Output is capped. These are AUTO-tier (low consequence, read-only).
 *
 * <p><b>重定向必须自己跟。</b>客户端原来是 {@code Redirect.NORMAL}：guard 只对初始 URI 跑一次，
 * 服务器一个 {@code 302 Location: http://127.0.0.1:3000/send_private_msg} 就把「拒绝访问内网」
 * 整条绕过去了，而 {@code web_fetch} 是 AUTO 级——模型可以不问人就打本地 NapCat。
 * 现在用 {@code Redirect.NEVER} + 手工跟跳，每一跳都重新过 {@link #guard}，跳数有上限。
 */
public final class WebTools {
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) LifeTwin/0.1";
    /** 最多跟几次重定向。正常网页 3 跳足够，超过就是循环或恶意。 */
    private static final int MAX_REDIRECTS = 5;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(12)).followRedirects(HttpClient.Redirect.NEVER).build();
    /**
     * URL 守卫的注入点：生产路径恒为 {@link #guard}，测试用它放开一台本机假服务器，
     * 好让「首跳合法、跳转到 127.0.0.1 必须被拒」这个场景能被断言。
     */
    @FunctionalInterface
    interface UrlGuard { void check(URI uri) throws UnknownHostException; }

    private final UrlGuard guard;

    public WebTools() { this(WebTools::guard); }

    WebTools(UrlGuard guard) { this.guard = guard; }

    public record Hit(String title, String url, String snippet) {}

    /** Search the web; returns ranked hits. Backed by cn.bing.com scraping (reachable here). */
    public List<Hit> search(String query, int limit) throws Exception {
        if (query == null || query.isBlank()) throw new IllegalArgumentException("Empty query");
        String url = "https://cn.bing.com/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&setlang=zh-CN";
        var resp = send(URI.create(url), builder -> builder.header("Accept-Language", "zh-CN,zh;q=0.9"));
        if (resp.statusCode() != 200) throw new IllegalStateException("搜索后端 HTTP " + resp.statusCode());
        return parseBing(resp.body(), limit);
    }

    static List<Hit> parseBing(String html, int limit) {
        var hits = new ArrayList<Hit>();
        Matcher blocks = Pattern.compile("<li class=\"b_algo\".*?</li>", Pattern.DOTALL).matcher(html);
        while (blocks.find() && hits.size() < limit) {
            String blk = blocks.group();
            Matcher a = Pattern.compile("<h2>.*?<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL).matcher(blk);
            if (!a.find()) continue;
            String link = unescape(a.group(1));
            String title = clean(a.group(2));
            Matcher p = Pattern.compile("<p[^>]*>(.*?)</p>", Pattern.DOTALL).matcher(blk);
            String snippet = p.find() ? clean(p.group(1)) : "";
            if (!title.isBlank() && link.startsWith("http")) hits.add(new Hit(title, link, snippet));
        }
        return hits;
    }

    /**
     * Fetch a page's visible text. Enforces the SSRF guard on <b>every</b> hop, not just the first.
     *
     * <p>守卫必须在每一跳重新跑：否则一次 302 就把「不许碰本机」这条规则作废。
     */
    public String fetch(String url, int maxChars) throws Exception {
        var resp = send(URI.create(url.trim()), builder -> builder);
        if (resp.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + resp.statusCode());
        String text = clean(resp.body().replaceAll("(?is)<(script|style|noscript)[^>]*>.*?</\\1>", " "));
        return text.length() > maxChars ? text.substring(0, maxChars) + "\n…(已截断)" : text;
    }

    /**
     * 发一次 GET，手工跟重定向：每一跳都重新过守卫，跳数超限就报错。
     *
     * <p>客户端是 {@code Redirect.NEVER}，所以「跳到哪」由这里决定——这正是守卫能生效的原因。
     */
    private HttpResponse<String> send(URI start,
            java.util.function.UnaryOperator<HttpRequest.Builder> customize) throws Exception {
        URI uri = start;
        for (int hop = 0; ; hop++) {
            checkUri(uri);
            var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("User-Agent", UA);
            customize.apply(builder);
            var resp = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String next = redirectTarget(uri, resp.statusCode(), resp.headers().firstValue("location").orElse(null));
            if (next == null) return resp;
            if (hop >= MAX_REDIRECTS) throw new IllegalStateException("重定向次数过多");
            uri = URI.create(next);
        }
    }

    /**
     * 跳转目标；不是重定向就返回 null。
     *
     * <p>相对 Location 按当前 URI 解析，所以 {@code /login} 会补全成同一个主机——它同样要过守卫。
     * 公开是因为 {@code NetTools.download} 也要用同一套判定：两处各写一遍，
     * 迟早有一处漏掉 308 或相对地址。
     */
    public static String redirectTarget(URI uri, int status, String location) {
        boolean redirect = status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
        if (!redirect) return null;
        if (location == null || location.isBlank()) throw new IllegalStateException("HTTP " + status);
        return uri.resolve(location.strip()).toString();
    }

    /** 跑一遍注入的 URL 守卫。重定向后、下载首跳都要调用它。 */
    public void checkUri(URI uri) throws UnknownHostException { guard.check(uri); }

    /** Reject non-http(s), and any host that resolves to a loopback / private / link-local address. */
    public static void guard(URI uri) throws UnknownHostException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) throw new IllegalArgumentException("只允许 http/https");
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("缺少主机名");
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            if (addr.isLoopbackAddress() || addr.isAnyLocalAddress() || addr.isSiteLocalAddress()
                || addr.isLinkLocalAddress() || addr.isLoopbackAddress())
                throw new IllegalArgumentException("拒绝访问内网/本机地址: " + host);
        }
    }

    // ActionLoop tool adapters.
    String searchTool(String query) throws Exception {
        var hits = search(query, 6);
        if (hits.isEmpty()) return "(没有搜到结果)";
        return hits.stream().map(h -> "• " + h.title() + "\n  " + h.url() + "\n  " + h.snippet())
            .collect(Collectors.joining("\n"));
    }
    String fetchTool(String url) throws Exception { return fetch(url, 12_000); }

    private static String clean(String html) {
        return unescape(html.replaceAll("<[^>]+>", " ")).replaceAll("\\s+", " ").trim();
    }
    private static String unescape(String s) {
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ");
    }
}
