package life.spf;

import tools.jackson.databind.ObjectMapper;

import java.sql.SQLException;
import java.util.*;

/** 智能体档案的持久化，与角色同一套版本化存储。 */
final class AgentStore {
    static final String SCOPE = "@agents";
    private static final String PREFIX = "agent/";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Memory memory;

    AgentStore(Memory memory) { this.memory = memory; }

    List<AgentProfile> all() throws SQLException {
        var agents = new LinkedHashMap<String, AgentProfile>();
        for (var profile : AgentProfile.builtins()) agents.put(profile.id(), profile);
        for (var fact : memory.current(SCOPE)) {
            if (!fact.kind().equals("agent-profile")) continue;
            AgentProfile saved = decode(fact.body());
            if (saved != null) agents.put(saved.id(), saved);
        }
        return List.copyOf(agents.values());
    }

    /**
     * 已经生效的智能体：派活、组队都只看这一份清单。
     *
     * <p>草稿被刻意排除在外。它的作用是让"建一个试试"和"正式启用"分成两步，
     * 临时档案不会因为一次调试就混进真实任务里。
     */
    List<AgentProfile> published() throws SQLException {
        return all().stream().filter(profile -> !profile.draft()).toList();
    }

    Optional<AgentProfile> get(String id) throws SQLException {
        return all().stream().filter(profile -> profile.id().equals(id)).findFirst();
    }

    /** 只在已发布的智能体里找。组队时用它，草稿因此永远派不到活。 */
    Optional<AgentProfile> getPublished(String id) throws SQLException {
        return published().stream().filter(profile -> profile.id().equals(id)).findFirst();
    }

    AgentProfile save(AgentProfile profile, int expectedVersion) throws SQLException {
        Objects.requireNonNull(profile, "需要智能体档案");
        memory.append(SCOPE, PREFIX + profile.id(), expectedVersion, JSON.writeValueAsString(profile),
            "local user", "agent-profile");
        return profile;
    }

    int versionOf(String id) throws SQLException {
        return memory.latest(SCOPE, PREFIX + id).map(Memory.Fact::version).orElse(0);
    }

    /** Save on top of whatever is stored now — the edit path for a live agent profile. */
    AgentProfile upsert(AgentProfile profile) throws SQLException {
        return save(profile, versionOf(profile.id()));
    }

    void reset(String id) throws SQLException {
        memory.forget(SCOPE, PREFIX + id);
    }

    private static AgentProfile decode(String body) {
        try {
            return JSON.readValue(body, AgentProfile.class);
        } catch (Exception invalid) {
            return null;
        }
    }
}
