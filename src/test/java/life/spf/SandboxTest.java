package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SandboxTest {
    @TempDir Path scratch;

    private boolean pythonAvailable() {
        try { return new ProcessBuilder(Sandbox.python(), "--version").start().waitFor() == 0; }
        catch (Exception e) { return false; }
    }

    @Test void runsCodeAndCapturesOutput() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python not on this machine");
        var r = new Sandbox(scratch).runPython("print('hello' + str(6*7))");
        assertEquals(0, r.exitCode());
        assertTrue(r.output().contains("hello42"), r.output());
        assertFalse(r.timedOut());
    }

    @Test void enforcesTimeout() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python not on this machine");
        var r = new Sandbox(scratch, 2, 5000).runPython("import time\nwhile True: time.sleep(1)");
        assertTrue(r.timedOut(), "should have timed out");
        assertEquals(-1, r.exitCode());
    }

    @Test void stripsSecretsFromChildEnvironment() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python not on this machine");
        // A secret in this JVM's environment must not be visible to sandboxed code.
        // (We can't set env here, so assert the code path reports no such var for a likely key name.)
        var r = new Sandbox(scratch).runPython(
            "import os\nprint('KEYSEEN' if any('KEY' in k or 'TOKEN' in k for k in os.environ) else 'CLEAN')");
        assertEquals(0, r.exitCode());
        assertTrue(r.output().contains("CLEAN"), "secrets leaked into sandbox: " + r.output());
    }

    /**
     * 输出超上限必须继续排空管道（P-10），否则子进程会阻塞在写满的管道上，一直挂到超时。
     *
     * <p>这段代码写 400 KB 就退出；上限设成 500 字符，于是「只留前 500、其余丢弃」和
     * 「管道要被读到 EOF」这两件事必须同时成立。修好之前它会整整挂满 20 秒并被判超时。
     */
    @Test void drainsAFloodOfOutputInsteadOfHangingUntilTheTimeout() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python not on this machine");
        var sandbox = new Sandbox(scratch, 20, 500);

        long started = System.nanoTime();
        var r = sandbox.runPython("for i in range(5000):\n    print('x' * 80)");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertFalse(r.timedOut(), "输出超上限不该把子进程挂到超时");
        assertEquals(0, r.exitCode());
        assertTrue(r.output().contains("输出已截断"), "超上限要留明确标记：" + r.output());
        assertTrue(elapsedMs < 10_000, "排空管道后应当秒级返回：实耗 " + elapsedMs + "ms");
    }
}
