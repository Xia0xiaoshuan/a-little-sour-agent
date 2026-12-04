package life.spf;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowTest {

    @Test void courseworkMapsDoableToDraftAndBlockedToEscalate() {
        var doable = Workflow.fromAssignment(new AssignmentClassifier.Verdict(AssignmentClassifier.Tier.DOABLE,"可作答"),"c/1");
        assertEquals(Workflow.Disposition.DRAFT, doable.disposition());  // never AUTO — submit stays manual
        assertEquals("coursework", doable.domain());
        assertEquals(Workflow.Disposition.ESCALATE,
            Workflow.fromAssignment(new AssignmentClassifier.Verdict(AssignmentClassifier.Tier.BLOCKED,"缺材料"),"c/2").disposition());
    }
}

