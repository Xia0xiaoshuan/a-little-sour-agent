package life.spf;

import com.alibaba.cloud.ai.graph.StateGraph;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import java.security.MessageDigest;
import java.util.*;

final class ConversationService {
    static String recall(Memory memory, String project) throws Exception {
        var graph = new StateGraph()
            .addNode("retrieve", node_async(state -> Map.of("context", memory.context(project, 6000))))
            .addEdge(StateGraph.START, "retrieve")
            .addEdge("retrieve", StateGraph.END).compile();
        return graph.invoke(Map.of()).orElseThrow().value("context", "").toString();
    }

    static String ask(Memory memory, String project, String session, String question, LifeTwinRuntime.Model model) throws Exception {
        var prompt = prepare(memory,project,session,question,null);
        String answer = model.answer(prompt.context(), question);
        memory.saveTurn(project, session, prompt.fingerprint(), question, answer);
        return answer;
    }

    record Prompt(String fingerprint, String context) {}

    static Prompt prepare(Memory memory, String project, String session, String question, String taskContext) throws Exception {
        if (session.isBlank() || session.length() > 120 || question.isBlank() || question.length() > 4000)
            throw new IllegalArgumentException("Invalid session or question length");
        Memory.checkText(question);
        String learned = new LearningLoop(memory).recall(project, 8);
        String evidence = CorePersona.TEXT + Persona.voice(memory,project) + "\n" + memory.context("@identity", 1000)
            + "\n用户资料\n" + memory.context("@profile", 1200)
            + (learned.isBlank() ? "" : "\n" + learned)
            + "\n项目证据与工作记录\n" + (taskContext == null ? recall(memory, project) : memory.context(project, 6000, false));
        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(evidence.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String past = memory.previousTurns(project, session, fingerprint);
        return new Prompt(fingerprint, evidence + (taskContext == null ? "" : "\n当前项目任务\n" + taskContext)
            + "\n" + past);
    }

}
