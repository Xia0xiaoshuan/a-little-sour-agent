package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ActionLoopLedgerTest {
    @TempDir Path root;

    @Test void everyDecisionIsRecordedToTheLedger() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        Path ledgerDir = root.resolve("ledger");
        var ledger = new Ledger(ledgerDir, false); // markdown only, no git needed for this assertion
        Map<String,ActionLoop.Tool> tools = Map.of("reply", args -> "replied");
        ActionLoop.RiskPolicy policy = tool -> tool.equals("reply") ? ActionLoop.Risk.CONFIRM : ActionLoop.Risk.FORBIDDEN;

        try (var loop = new ActionLoop(data, tools, policy, 1).withLedger(ledger)) {
            var p = loop.propose(project, "reply to report", List.of(
                new ActionLoop.StepRequest("reply", "weekly", "usual reply", "reply-report")));
            loop.confirm(p.id(), 0);
            loop.run(p.id());
        }

        String md = Files.readString(ledger.file());
        assertTrue(md.contains("confirm"), md);
        assertTrue(md.contains("execute"), md);
        assertTrue(md.contains("promote"), md);           // threshold 1 → promoted on first success
        assertTrue(md.contains("reply-report"));
        assertTrue(md.contains("决定方: human"));
    }
}
