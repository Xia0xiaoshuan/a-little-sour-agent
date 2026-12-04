package life.spf;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import life.spf.agent.ToolRegistry;
import life.spf.tools.NetTools;
import life.spf.tools.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P-07 回归：SSRF 守卫必须在<b>每一跳</b>重定向上都跑。
 *
 * <p>{@code HttpClient} 原来配的是 {@code Redirect.NORMAL}，而 {@code guard()} 只对初始 URI 调用一次。
 * 于是服务器一个 {@code 302 Location: http://127.0.0.1:3000/send_private_msg} 就能把
 * 「拒绝访问内网/本机地址」整条绕过——而 {@code web_fetch} 是 AUTO 级，
 * 模型可以不问人就把本地 NapCat 敲一遍。
 *
 * <p>测试用 {@code com.sun.net.httpserver} 起本机假服务器；首跳主机是「被允许的」，
 * 所以用 {@link WebTools} 的守卫注入点把这一台放开，这样「跳转到 127.0.0.1:<另一个端口> 必须被拒」
 * 才是一个可断言的场景（生产路径没有注入点，用的永远是 {@link WebTools#guard}）。
 */
class WebRedirectGuardTest {
    @TempDir Path root;

    private HttpServer serve(HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private static String base(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 只放开一台「重定向服务」，其余一律走真的守卫。 */
    private static WebTools.UrlGuard allowing(int permittedPort) {
        return uri -> {
            if (uri.getPort() != permittedPort) WebTools.guard(uri);
        };
    }

    @Test void fetchRefusesARedirectIntoTheLocalBridge() throws Exception {
        var reached = new AtomicInteger();
        var bridge = serve(exchange -> {          // 假装本机的 NapCat / 工作台写端点
            reached.incrementAndGet();
            respond(exchange, 200, "<html><body>内网通路被访问到了</body></html>");
        });
        var redirector = serve(exchange -> redirect(exchange, base(bridge) + "/send_private_msg"));
        try {
            int port = redirector.getAddress().getPort();
            var web = new WebTools(allowing(port));

            var failure = assertThrows(IllegalArgumentException.class,
                () -> web.fetch(base(redirector) + "/start", 1_000));
            assertTrue(failure.getMessage().contains("拒绝访问内网/本机地址"), failure.getMessage());
            assertEquals(0, reached.get(), "重定向目标一字节都不该被请求到");
        } finally {
            redirector.stop(0);
            bridge.stop(0);
        }
    }

    @Test void fetchStillFollowsRedirectsToAPermittedHost() throws Exception {
        var target = serve(exchange -> respond(exchange, 200, "<html><body>正文在这里</body></html>"));
        var redirector = serve(exchange -> redirect(exchange, base(target) + "/landing"));
        try {
            // 两台都是「被允许的」主机：改成 Redirect.NEVER 之后，普通重定向必须照样跟。
            var web = new WebTools(uri -> { });
            assertEquals("正文在这里", web.fetch(base(redirector) + "/start", 1_000));
        } finally {
            redirector.stop(0);
            target.stop(0);
        }
    }

    @Test void aRedirectLoopStopsAtTheHopLimit() throws Exception {
        var looping = serve(exchange -> redirect(exchange, "http://127.0.0.1:"
            + exchange.getLocalAddress().getPort() + "/again"));
        try {
            var web = new WebTools(uri -> { });
            var failure = assertThrows(IllegalStateException.class,
                () -> web.fetch(base(looping) + "/start", 1_000));
            assertTrue(failure.getMessage().contains("重定向次数过多"), failure.getMessage());
        } finally {
            looping.stop(0);
        }
    }

    @Test void downloadRefusesARedirectIntoTheLocalBridge() throws Exception {
        var reached = new AtomicInteger();
        var bridge = serve(exchange -> {
            reached.incrementAndGet();
            respond(exchange, 200, "私密内容");
        });
        var redirector = serve(exchange -> redirect(exchange, base(bridge) + "/send_private_msg"));
        try {
            int port = redirector.getAddress().getPort();
            Path workspaceRoot = Files.createDirectory(root.resolve("ws"));
            var tools = new NetTools(new Workspace(workspaceRoot, null), new WebTools(allowing(port)));
            var registry = new ToolRegistry();
            tools.registerInto(registry);
            var download = registry.find("download").orElseThrow();

            String arguments = "{\"url\":\"" + base(redirector) + "/file.bin\",\"path\":\"downloads/file.bin\"}";
            var failure = assertThrows(IllegalArgumentException.class, () -> download.execute(arguments));
            assertTrue(failure.getMessage().contains("拒绝访问内网/本机地址"), failure.getMessage());
            assertEquals(0, reached.get(), "重定向目标一字节都不该被请求到");
            assertFalse(Files.exists(workspaceRoot.resolve("downloads/file.bin")));
        } finally {
            redirector.stop(0);
            bridge.stop(0);
        }
    }

    @Test void downloadStillFollowsRedirectsToAPermittedHost() throws Exception {
        var target = serve(exchange -> respond(exchange, 200, "文件内容"));
        var redirector = serve(exchange -> redirect(exchange, base(target) + "/real.bin"));
        try {
            Path workspaceRoot = Files.createDirectory(root.resolve("ws2"));
            var tools = new NetTools(new Workspace(workspaceRoot, null), new WebTools(uri -> { }));
            var registry = new ToolRegistry();
            tools.registerInto(registry);
            var download = registry.find("download").orElseThrow();

            String arguments = "{\"url\":\"" + base(redirector) + "/file.bin\",\"path\":\"downloads/file.bin\"}";
            assertTrue(download.execute(arguments).contains("已下载"), arguments);
            assertEquals("文件内容", Files.readString(workspaceRoot.resolve("downloads/file.bin"),
                StandardCharsets.UTF_8));
        } finally {
            redirector.stop(0);
            target.stop(0);
        }
    }

    /** 相对 Location 也要补全后重新过守卫，别漏成「只查绝对地址」。 */
    @Test void aRelativeLocationIsResolvedAndStillGuarded() {
        assertEquals("http://127.0.0.1:3000/login",
            WebTools.redirectTarget(URI.create("http://127.0.0.1:3000/start"), 302, "/login"));
        assertNull(WebTools.redirectTarget(URI.create("http://127.0.0.1:3000/"), 200, "/ignored"));
    }
}
