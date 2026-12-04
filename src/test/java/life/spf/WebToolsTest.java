package life.spf;

import java.net.URI;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WebToolsTest {
    @Test void parsesBingResultBlocks() {
        String html = """
            <ol id="b_results">
            <li class="b_algo"><h2><a href="https://example.com/a">标题 A</a></h2><p class="b_lineclamp">摘要 A 内容</p></li>
            <li class="b_algo"><h2><a href="https://example.org/b">Title &amp; B</a></h2><p>Snippet B</p></li>
            <li class="b_ad">广告，不应计入</li>
            </ol>
            """;
        var hits = WebTools.parseBing(html, 10);
        assertEquals(2, hits.size());
        assertEquals("标题 A", hits.get(0).title());
        assertEquals("https://example.com/a", hits.get(0).url());
        assertEquals("摘要 A 内容", hits.get(0).snippet());
        assertEquals("Title & B", hits.get(1).title());
    }

    @Test void limitIsRespected() {
        String html = "<li class=\"b_algo\"><h2><a href=\"https://x.com/1\">一</a></h2><p>p</p></li>"
                    + "<li class=\"b_algo\"><h2><a href=\"https://x.com/2\">二</a></h2><p>p</p></li>";
        assertEquals(1, WebTools.parseBing(html, 1).size());
    }

    @Test void ssrfGuardBlocksLoopbackAndPrivate() {
        // Local services (NapCat 3000, workbench) must be unreachable via fetch.
        assertThrows(IllegalArgumentException.class, () -> WebTools.guard(URI.create("http://127.0.0.1:3000/get_login_info")));
        assertThrows(IllegalArgumentException.class, () -> WebTools.guard(URI.create("http://localhost:5701/")));
        assertThrows(IllegalArgumentException.class, () -> WebTools.guard(URI.create("http://192.168.1.10/")));
        assertThrows(IllegalArgumentException.class, () -> WebTools.guard(URI.create("ftp://example.com/")));
        assertThrows(IllegalArgumentException.class, () -> WebTools.guard(URI.create("http://169.254.1.1/")));
    }

    @Test void ssrfGuardAllowsPublicHttps() throws Exception {
        WebTools.guard(URI.create("https://cn.bing.com/search?q=x")); // must not throw
    }
}
