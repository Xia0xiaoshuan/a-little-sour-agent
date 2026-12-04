package life.spf.tools;

import life.spf.agent.ToolRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Only the offline contracts are asserted here — reachability of api.github.com is not something a unit
 * test should depend on. The live path is exercised by the agent acceptance run.
 */
class GitHubToolsTest {
    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        new GitHubTools(null).registerInto(registry);
        return registry;
    }

    @Test void allGitHubToolsAreReadOnly() {
        var registry = registry();
        for (String name : new String[]{"github_search", "github_repo", "github_file", "github_issues"})
            assertEquals(life.spf.agent.ToolSpec.Risk.AUTO,
                registry.find(name).orElseThrow().risk(), name + " 必须是只读低风险");
    }

    @Test void repoArgumentMustBeOwnerSlashName() {
        var repo = registry().find("github_repo").orElseThrow();
        for (String bad : new String[]{"{}", "{\"repo\":\"no-slash\"}", "{\"repo\":\"a/b/c\"}",
                "{\"repo\":\"owner/name; rm -rf /\"}"}) {
            var failure = assertThrows(Exception.class, () -> repo.execute(bad), bad);
            assertTrue(failure.getMessage().contains("owner/name"), failure.getMessage());
        }
    }

    @Test void codeSearchExplainsTheTokenRequirementInsteadOfFailing() throws Exception {
        String result = registry().find("github_search").orElseThrow()
            .execute("{\"query\":\"mcp server\",\"kind\":\"code\"}");
        assertTrue(result.contains("GITHUB_TOKEN"), result);
    }

    @Test void unauthenticatedInstanceReportsItselfAsSuch() {
        assertFalse(new GitHubTools(null).authenticated());
        assertFalse(new GitHubTools("   ").authenticated());
        assertTrue(new GitHubTools("ghp_example").authenticated());
    }

    @Test void missingQueryIsRejected() {
        var failure = assertThrows(Exception.class,
            () -> registry().find("github_search").orElseThrow().execute("{\"query\":\"\"}"));
        assertTrue(failure.getMessage().contains("搜索词"), failure.getMessage());
    }
}
