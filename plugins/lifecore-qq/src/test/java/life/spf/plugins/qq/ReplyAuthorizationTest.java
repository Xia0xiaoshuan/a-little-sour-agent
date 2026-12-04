package life.spf.plugins.qq;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ReplyAuthorizationTest {
    @TempDir Path root;

    @Test void grantsAreScopedRevocableImmediatelyAndSurviveRestart() throws Exception {
        Path data = root.resolve("db");
        // 项目作用域由本体给出，这里用固定值代替原来的项目路径。
        String scope = "scope-test";
        String otherScope = "scope-other";

        try (var auth = new ReplyAuthorization(data, scope)) {
            // Nothing authorized by default.
            assertFalse(auth.isAuthorized("12345", "notify"));

            auth.authorize("12345", "notify");
            assertTrue(auth.isAuthorized("12345", "notify"));

            // A different scenario / contact / project is still denied (isolation).
            assertFalse(auth.isAuthorized("12345", "invite"));
            assertFalse(auth.isAuthorized("99999", "notify"));
            try (var otherProject = new ReplyAuthorization(data, otherScope)) {
                assertFalse(otherProject.isAuthorized("12345", "notify"));
            }

            // Revoke takes effect immediately.
            auth.revoke("12345", "notify");
            assertFalse(auth.isAuthorized("12345", "notify"));

            // Re-authorizing flips it back on.
            auth.authorize("12345", "notify");
            assertTrue(auth.isAuthorized("12345", "notify"));

            var grants = auth.list();
            assertEquals(1, grants.size());
            assertTrue(grants.get(0).enabled());

            assertThrows(IllegalArgumentException.class, () -> auth.authorize("", "notify"));
        }

        // Restart: grants persist.
        try (var auth = new ReplyAuthorization(data, scope)) {
            assertTrue(auth.isAuthorized("12345", "notify"));
        }
    }
}
