package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * Network reach: search, page text, and downloading a file to disk.
 *
 * <p>Search and fetch are read-only and low consequence. {@code download} writes real bytes into the
 * workspace, so it is CONFIRM-tier and bounded: scheme and host are checked against the SSRF guard
 * before a socket opens, the body is counted as it streams so a lying {@code Content-Length} cannot fill
 * the disk, and the file is published by an atomic move only after it is complete.
 */
public final class NetTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_MAX_BYTES = 32L * 1024 * 1024;
    private static final long HARD_MAX_BYTES = 256L * 1024 * 1024;
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) LifeTwin/0.2";
    /** 最多跟几次重定向（与 {@link life.spf.WebTools} 一致）。 */
    private static final int MAX_REDIRECTS = 5;

    private final Workspace workspace;
    private final life.spf.WebTools web;
    // 重定向自己跟：Redirect.NORMAL 会在客户端内部跳转，跳过每一次都要跑的 SSRF 守卫。
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    public NetTools(Workspace workspace) {
        this(workspace, new life.spf.WebTools());
    }

    public NetTools(Workspace workspace, life.spf.WebTools web) {
        this.workspace = workspace;
        this.web = web;
    }

    public void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("web_search")
                .description("联网搜索关键词，返回标题、链接和摘要。需要最新信息或外部事实时使用。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("query", "string", "搜索关键词"),
                    ToolSpec.Param.optional("limit", "integer", "返回条数，默认 6，最多 10"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::search)
                .build())
            .add(ToolSpec.of("web_fetch")
                .description("抓取一个网页的正文纯文本。只接受 http/https，内网与本机地址会被拒绝。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("url", "string", "网页地址"),
                    ToolSpec.Param.optional("max_chars", "integer", "最多返回多少字符，默认 12000"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::fetch)
                .build())
            .add(ToolSpec.of("download")
                .description("把网络上的一个文件下载到工作区。返回保存路径、字节数和 SHA-256。"
                    + "安装软件或依赖请改用 run_command。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("url", "string", "文件地址，http 或 https"),
                    ToolSpec.Param.required("path", "string", "工作区内的保存路径，例如 downloads/a.zip"),
                    ToolSpec.Param.optional("max_bytes", "integer", "大小上限，默认 32MB"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .handler(this::download)
                .build());
    }

    private String search(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String query = text(args, "query", "").strip();
        if (query.isEmpty()) throw new IllegalArgumentException("缺少搜索关键词");
        int limit = Math.max(1, Math.min(10, integer(args, "limit", 6)));
        var hits = web.search(query, limit);
        if (hits.isEmpty()) return "没有搜到「" + query + "」的结果。";
        var out = new StringBuilder();
        for (var hit : hits)
            out.append("• ").append(hit.title()).append("\n  ").append(hit.url())
               .append("\n  ").append(hit.snippet()).append("\n\n");
        return out.toString().stripTrailing();
    }

    private String fetch(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String url = text(args, "url", "").strip();
        if (url.isEmpty()) throw new IllegalArgumentException("缺少网页地址");
        life.spf.WebTools.guard(URI.create(url));
        int maxChars = Math.max(500, Math.min(40_000, integer(args, "max_chars", 12_000)));
        return web.fetch(url, maxChars);
    }

    private String download(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String url = text(args, "url", "").strip();
        String relative = text(args, "path", "").strip();
        if (url.isEmpty() || relative.isEmpty()) throw new IllegalArgumentException("需要 url 和 path");
        long maxBytes = Math.min(HARD_MAX_BYTES, Math.max(1_024L, integer(args, "max_bytes",
            (int) Math.min(Integer.MAX_VALUE, DEFAULT_MAX_BYTES))));

        URI uri = URI.create(url);
        Path target = workspace.resolve(relative, true);
        if (Files.exists(target))
            throw new IllegalStateException("目标已存在，拒绝覆盖：" + workspace.display(target));

        var response = open(uri);
        if (response.statusCode() / 100 != 2)
            throw new IllegalStateException("下载失败 HTTP " + response.statusCode());

        String contentType = response.headers().firstValue("content-type").orElse("application/octet-stream");
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Path pending = Files.createTempFile(target.getParent() == null ? workspace.root() : target.getParent(),
            ".download-", ".part");
        long written = 0;
        try (InputStream stream = response.body()) {
            try (var out = Files.newOutputStream(pending)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = stream.read(buffer)) != -1) {
                    written += read;
                    if (written > maxBytes)
                        throw new IllegalStateException("文件超过上限 " + maxBytes + " 字节，已中止下载");
                    out.write(buffer, 0, read);
                }
            }
            if (written == 0) throw new IllegalStateException("下载内容为空");
            String digest = sha256(pending);
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
            return "已下载 " + workspace.display(target) + "\n字节数：" + written
                + "\n类型：" + contentType + "\nSHA-256：" + digest;
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    /**
     * 打开下载流；跟重定向时每一跳都重新过 SSRF 守卫。
     *
     * <p>客户端是 {@code Redirect.NEVER}：跳转由这里决定，守卫才有机会对每一跳生效。
     */
    private HttpResponse<InputStream> open(URI start) throws Exception {
        URI uri = start;
        for (int hop = 0; ; hop++) {
            web.checkUri(uri);
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(120))
                .header("User-Agent", USER_AGENT).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            String next = life.spf.WebTools.redirectTarget(uri, response.statusCode(),
                response.headers().firstValue("location").orElse(null));
            if (next == null) return response;
            // 这一跳的正文直接关掉，我们只要 Location。
            try (var discard = response.body()) { /* 关闭即可 */ }
            if (hop >= MAX_REDIRECTS) throw new IllegalStateException("重定向次数过多");
            uri = URI.create(next);
        }
    }

    private static String sha256(Path file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = stream.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }

    private static int integer(JsonNode args, String name, int fallback) {
        var node = args == null ? null : args.get(name);
        if (node == null || node.isNull()) return fallback;
        return node.isNumber() ? node.asInt() : fallback;
    }
}
