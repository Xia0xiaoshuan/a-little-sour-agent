package life.spf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P-04 回归：写端点的请求体必须有上限，而且必须在读之前就判。
 *
 * <p>原来 {@code handleWrite} 走的是 {@code readAllBytes()}，24 MB 的限制是<b>整包读进内存之后</b>
 * 才检查：一个本地误发的几 GB 请求就能把这个进程读爆（本地应用没有 supervisor 会替你重启）。
 * 修法是两条，各自都能单独断言：
 * <ol>
 *   <li>报头声明的长度越界就直接拒，正文一个字节都不读（{@link Workbench#declaredTooLarge}）；</li>
 *   <li>无论如何最多只读「上限 + 1」字节（{@link Workbench#readCapped}）。</li>
 * </ol>
 *
 * <p>为什么不写成「发一个超大请求，期望客户端收到 400」：{@code com.sun.net.httpserver} 在
 * {@code exchange.close()} 时还要排空请求正文，正文没发完时响应被压在连接上（实测客户端一个字节都收不到，
 * 强行继续写正文还会被 RST）。也就是说 socket 层的表现无法区分「先判」和「读完再判」，
 * 所以这里断言的是判定与读取这两步本身，再用一条正常写入证明上限没有误伤普通请求。
 */
class WorkbenchBodyLimitTest {
    @TempDir Path root;

    @Test void aDeclaredBodyBeyondTheLimitIsRejectedWithoutReadingAnything() {
        // 2 GB 的声明：真的去读就是 OOM。
        assertTrue(Workbench.declaredTooLarge("2000000000"));
        assertTrue(Workbench.declaredTooLarge(String.valueOf(Workbench.MAX_BODY + 1L)));
        // 正好等于上限仍然放行；没有报头（分块请求）与畸形报头不在这里判。
        assertFalse(Workbench.declaredTooLarge(String.valueOf(Workbench.MAX_BODY)));
        assertFalse(Workbench.declaredTooLarge(null));
        assertFalse(Workbench.declaredTooLarge("not-a-number"));
    }

    @Test void readingABodyStopsAtTheLimitPlusOneByte() throws Exception {
        long produced = Workbench.MAX_BODY * 3L;
        var consumed = new AtomicLong();
        InputStream endless = new InputStream() {
            @Override public int read() {
                if (consumed.incrementAndGet() > produced) return -1;
                return 'x';
            }
            @Override public int read(byte[] buffer, int offset, int length) {
                long left = produced - consumed.get();
                if (left <= 0) return -1;
                int count = (int) Math.min(length, left);
                consumed.addAndGet(count);
                java.util.Arrays.fill(buffer, offset, offset + count, (byte) 'x');
                return count;
            }
        };

        byte[] read = Workbench.readCapped(endless);

        // 旧实现是 readAllBytes()：这里会读到 72 MB 并全部留在内存里。
        assertEquals(Workbench.MAX_BODY + 1, read.length, "最多只该读上限 + 1 字节");
        assertEquals(Workbench.MAX_BODY + 1L, consumed.get(), "多读的字节同样不该碰");
    }

    @Test void anOrdinaryWriteStillGoesThrough() throws Exception {
        try (var web = new Workbench(root.resolve("db"), root, root, 0)) {
            String base = "http://127.0.0.1:" + web.port();
            var save = HttpRequest.newBuilder(URI.create(base + "/api/persona/save"))
                .header("Origin", base)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"owner\":\"spf\",\"template\":{\"version\":1,\"name\":\"简洁\",\"style\":\"先说结论\"}}"))
                .build();
            var response = HttpClient.newHttpClient().send(save, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("简洁"), response.body());
        }
    }
}
