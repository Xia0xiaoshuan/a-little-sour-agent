package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Read-only GitHub access: find reference projects, read a repository's shape, open a source file,
 * and scan issues without leaving the conversation.
 *
 * <p>Everything here is a GET, so the whole set is AUTO-tier. The token is optional — unauthenticated
 * GitHub allows 60 requests an hour, and when that runs out the error is reported as a rate limit rather
 * than as a mysterious failure, because "slow down" and "not found" demand different reactions.
 */
public final class GitHubTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API = "https://api.github.com";
    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}");
    private static final int MAX_BODY = 400_000;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(12))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private final String token;

    public GitHubTools() { this(System.getenv("GITHUB_TOKEN")); }

    public GitHubTools(String token) { this.token = token == null || token.isBlank() ? null : token.strip(); }

    public boolean authenticated() { return token != null; }

    public void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("github_search")
                .description("在 GitHub 上搜索仓库、代码或 issue。用来找参考项目、同类实现、某个 API 的用法。"
                    + "代码搜索需要配置 GITHUB_TOKEN。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("query", "string", "搜索词，支持 GitHub 搜索语法，如 \"mcp server language:java\""),
                    ToolSpec.Param.optional("kind", "string", "repositories（默认）、code 或 issues"),
                    ToolSpec.Param.optional("limit", "integer", "返回条数，默认 8，最多 20"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::search)
                .build())
            .add(ToolSpec.of("github_repo")
                .description("读取一个 GitHub 仓库的概况：描述、语言、星数、最后提交、默认分支、目录顶层。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("repo", "string", "owner/name，例如 alibaba/spring-ai-alibaba"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::repo)
                .build())
            .add(ToolSpec.of("github_file")
                .description("读取 GitHub 仓库里的一个文件内容（源码或文档）。可以直接对照别人的实现。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("repo", "string", "owner/name"),
                    ToolSpec.Param.required("path", "string", "仓库内路径，例如 src/main/java/Foo.java"),
                    ToolSpec.Param.optional("ref", "string", "分支、标签或提交号，默认仓库默认分支"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(30_000)
                .handler(this::file)
                .build())
            .add(ToolSpec.of("github_issues")
                .description("列出仓库的 issue 或 PR。用来看某问题是否已知、别人怎么解决的。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("repo", "string", "owner/name"),
                    ToolSpec.Param.optional("state", "string", "open（默认）、closed 或 all"),
                    ToolSpec.Param.optional("limit", "integer", "返回条数，默认 10，最多 30"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::issues)
                .build());
    }

    // ---- Tools -----------------------------------------------------------------------------------

    private String search(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String query = text(args, "query", "").strip();
        if (query.isEmpty()) throw new IllegalArgumentException("缺少搜索词");
        String kind = text(args, "kind", "repositories").strip().toLowerCase(Locale.ROOT);
        int limit = clamp(integer(args, "limit", 8), 1, 20);

        String endpoint = switch (kind) {
            case "code" -> "/search/code";
            case "issues" -> "/search/issues";
            default -> "/search/repositories";
        };
        if (kind.equals("code") && !authenticated())
            return "GitHub 代码搜索需要认证。请配置环境变量 GITHUB_TOKEN（只读权限即可），"
                + "或改用 kind=repositories 搜索仓库。";

        var node = get(endpoint + "?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
            + "&per_page=" + limit);
        var items = node.path("items");
        if (!items.isArray() || items.isEmpty()) return "GitHub 上没有搜到「" + query + "」。";

        var out = new StringBuilder("GitHub 搜索「" + query + "」（" + kind + "，共 "
            + node.path("total_count").asInt(0) + " 条）：\n");
        for (var item : items) {
            out.append("\n• ").append(item.path("full_name").asText(
                item.path("name").asText(item.path("title").asText("?"))));
            String description = item.path("description").asText("");
            if (!description.isBlank()) out.append("\n  ").append(truncate(description, 200));
            if (item.hasNonNull("stargazers_count"))
                out.append("\n  ★ ").append(item.path("stargazers_count").asInt())
                   .append(" · ").append(item.path("language").asText("?"))
                   .append(" · 更新 ").append(item.path("updated_at").asText("").split("T")[0]);
            if (item.hasNonNull("html_url")) out.append("\n  ").append(item.path("html_url").asText());
            else if (item.hasNonNull("repository"))
                out.append("\n  ").append(item.at("/repository/html_url").asText());
            if (item.hasNonNull("path")) out.append("\n  路径：").append(item.path("path").asText());
            if (item.hasNonNull("state"))
                out.append("\n  状态：").append(item.path("state").asText())
                   .append(" · ").append(item.path("comments").asInt()).append(" 条评论");
        }
        return out.toString();
    }

    private String repo(String argumentsJson) throws Exception {
        String repo = requireRepo(argumentsJson);
        var node = get("/repos/" + repo);
        var out = new StringBuilder();
        out.append(node.path("full_name").asText(repo)).append('\n');
        String description = node.path("description").asText("");
        if (!description.isBlank()) out.append("描述：").append(description).append('\n');
        out.append("语言：").append(node.path("language").asText("?")).append('\n')
           .append("星数：").append(node.path("stargazers_count").asInt())
           .append(" · Fork：").append(node.path("forks_count").asInt())
           .append(" · 未关闭 issue：").append(node.path("open_issues_count").asInt()).append('\n')
           .append("默认分支：").append(node.path("default_branch").asText("main")).append('\n')
           .append("许可：").append(node.at("/license/spdx_id").asText("未标注")).append('\n')
           .append("最后推送：").append(node.path("pushed_at").asText("")).append('\n')
           .append("地址：").append(node.path("html_url").asText(""));

        String branch = node.path("default_branch").asText("main");
        try {
            var contents = get("/repos/" + repo + "/contents/?ref="
                + URLEncoder.encode(branch, StandardCharsets.UTF_8));
            if (contents.isArray() && !contents.isEmpty()) {
                var names = new ArrayList<String>();
                for (var entry : contents) {
                    names.add(entry.path("type").asText("file").equals("dir")
                        ? entry.path("name").asText() + "/" : entry.path("name").asText());
                }
                out.append("\n顶层目录：").append(String.join("  ", names));
            }
        } catch (Exception unavailable) {
            out.append("\n（顶层目录读取失败，可单独用 github_file 访问）");
        }
        return out.toString();
    }

    private String file(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String repo = requireRepo(argumentsJson);
        String path = text(args, "path", "").strip().replaceAll("^/+", "");
        if (path.isEmpty()) throw new IllegalArgumentException("缺少 path");
        String ref = text(args, "ref", "").strip();

        String url = "/repos/" + repo + "/contents/" + encodePath(path) + (ref.isEmpty() ? "" : "?ref="
            + URLEncoder.encode(ref, StandardCharsets.UTF_8));
        String body = getRaw(url, "application/vnd.github.raw+json");
        if (body.length() > MAX_BODY)
            return "文件过大（" + body.length() + " 字符），只返回开头：\n\n" + body.substring(0, MAX_BODY);
        return "// " + repo + " " + path + (ref.isEmpty() ? "" : " @" + ref) + "\n" + body;
    }

    private String issues(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String repo = requireRepo(argumentsJson);
        String state = text(args, "state", "open").strip().toLowerCase(Locale.ROOT);
        if (!List.of("open", "closed", "all").contains(state)) state = "open";
        int limit = clamp(integer(args, "limit", 10), 1, 30);

        var node = get("/repos/" + repo + "/issues?state=" + state + "&per_page=" + limit);
        if (!node.isArray() || node.isEmpty()) return repo + " 没有 " + state + " 的 issue。";
        var out = new StringBuilder(repo + " 的 " + state + " issue：\n");
        for (var item : node) {
            String kind = item.hasNonNull("pull_request") ? "PR" : "issue";
            out.append("\n• #").append(item.path("number").asInt()).append(" [").append(kind).append("] ")
               .append(truncate(item.path("title").asText(""), 140))
               .append("\n  状态：").append(item.path("state").asText())
               .append(" · 评论 ").append(item.path("comments").asInt())
               .append(" · ").append(item.path("created_at").asText("").split("T")[0]);
            String body = item.path("body").asText("");
            if (!body.isBlank()) out.append("\n  ").append(truncate(body.replaceAll("\\s+", " "), 220));
        }
        return out.toString();
    }

    // ---- Transport -------------------------------------------------------------------------------

    private JsonNode get(String pathAndQuery) throws Exception {
        return JSON.readTree(getRaw(pathAndQuery, "application/vnd.github+json"));
    }

    private String getRaw(String pathAndQuery, String accept) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(API + pathAndQuery))
            .timeout(Duration.ofSeconds(30))
            .header("Accept", accept)
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "LifeTwin/0.2");
        if (token != null) builder.header("Authorization", "Bearer " + token);
        var response = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = response.statusCode();
        if (status == 200) return response.body();
        if (status == 404) throw new IllegalArgumentException("GitHub 上不存在这个仓库或文件");
        if (status == 403 || status == 429) {
            boolean exhausted = response.body().contains("rate limit")
                || response.headers().firstValue("x-ratelimit-remaining").map("0"::equals).orElse(false);
            throw new IllegalStateException(exhausted
                ? "GitHub 速率限制已用完（未认证每小时 60 次）。配置 GITHUB_TOKEN 可提到每小时 5000 次。"
                : "GitHub 拒绝了这次请求（HTTP " + status + "）");
        }
        if (status == 401) throw new IllegalStateException("GITHUB_TOKEN 无效或已过期。");
        throw new IllegalStateException("GitHub 返回 HTTP " + status);
    }

    private String requireRepo(String argumentsJson) throws Exception {
        String repo = text(JSON.readTree(argumentsJson), "repo", "").strip();
        if (!REPO.matcher(repo).matches())
            throw new IllegalArgumentException("repo 必须是 owner/name 形式，例如 octocat/Hello-World");
        return repo;
    }

    /** Encodes each path segment but keeps the slashes GitHub expects. */
    private static String encodePath(String path) {
        var encoded = new ArrayList<String>();
        for (String segment : path.split("/")) {
            if (segment.isEmpty()) continue;
            encoded.add(URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return String.join("/", encoded);
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }

    private static String truncate(String text, int limit) {
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }

    private static int integer(JsonNode args, String name, int fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.isNumber() ? node.asInt() : fallback;
    }
}
