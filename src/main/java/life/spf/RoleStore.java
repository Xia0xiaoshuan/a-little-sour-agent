package life.spf;

import tools.jackson.databind.ObjectMapper;

import java.sql.SQLException;
import java.util.*;

/**
 * Roles live in the same versioned store as everything else the twin knows, so editing a role is an
 * auditable revision with a source rather than a silent mutation. Built-ins are defaults, not fixtures:
 * saving a role with a built-in id overrides it, and {@link #reset} brings the original back.
 */
final class RoleStore {
    static final String SCOPE = "@roles";
    private static final String PREFIX = "role/";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Memory memory;

    RoleStore(Memory memory) { this.memory = memory; }

    /** Built-ins, with any saved override taking precedence, in a stable order. */
    List<Role> all() throws SQLException {
        var roles = new LinkedHashMap<String, Role>();
        for (var role : Role.builtins()) roles.put(role.id(), role);
        for (var fact : memory.current(SCOPE)) {
            if (!fact.kind().equals("role-profile")) continue;
            Role saved = decode(fact.body());
            if (saved != null) roles.put(saved.id(), saved); else roles.remove(fact.subject().substring(PREFIX.length()));
        }
        return List.copyOf(roles.values());
    }

    Optional<Role> get(String id) throws SQLException {
        return all().stream().filter(role -> role.id().equals(id)).findFirst();
    }

    /**
     * Save a role. {@code expectedVersion} 0 means "create"; use the current version to update, so two
     * editors cannot silently overwrite each other.
     */
    Role save(Role role, int expectedVersion) throws SQLException {
        Objects.requireNonNull(role, "需要角色");
        memory.append(SCOPE, PREFIX + role.id(), expectedVersion, JSON.writeValueAsString(role),
            "local user", "role-profile");
        return role;
    }

    /** Remove a saved override; the built-in (if any) becomes active again. */
    void reset(String id) throws SQLException {
        memory.forget(SCOPE, PREFIX + id);
    }

    int versionOf(String id) throws SQLException {
        return memory.latest(SCOPE, PREFIX + id).map(Memory.Fact::version).orElse(0);
    }

    private static Role decode(String body) {
        try {
            return JSON.readValue(body, Role.class);
        } catch (Exception invalid) {
            return null;
        }
    }
}
