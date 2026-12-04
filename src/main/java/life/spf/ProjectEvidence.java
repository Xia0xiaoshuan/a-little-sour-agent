package life.spf;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;

final class ProjectEvidence {
    private static byte[] readReadme(Path root) throws java.io.IOException {
        Path repo = root.toRealPath();
        Path file = repo.resolve("README.md").toRealPath();
        if (!file.getParent().equals(repo)) throw new IllegalArgumentException("README resolves outside project");
        return Files.readAllBytes(file);
    }

    private static String digest(byte[] bytes) throws java.security.NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    static String verify(Memory memory, Path root, String subject) throws Exception {
        String project = memory.projectScope(root.toRealPath().toString());
        var fact = memory.latest(project, subject).orElseThrow(() -> new IllegalArgumentException("Unknown subject: " + subject));
        if (!fact.kind().equals("document")) return "NO_DOCUMENT_SOURCE " + fact.display();
        try {
            boolean sameFile = fact.origin().endsWith(" sha256=" + digest(readReadme(root)));
            return (sameFile ? "UNCHANGED " : "FILE_CHANGED ") + fact.display();
        } catch (NoSuchFileException missing) {
            return "FILE_MISSING " + fact.display();
        }
    }

    static void capture(Memory memory, Path root, String subject, int lineNumber) throws Exception {
        if (lineNumber < 1) throw new IllegalArgumentException("Line number must be positive");
        byte[] bytes = readReadme(root);
        String line = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).lines()
            .skip(lineNumber - 1L).findFirst().orElseThrow();
        String hash = digest(bytes);
        String origin = "README.md:L" + lineNumber + " sha256=" + hash;
        String project = memory.projectScope(root.toRealPath().toString());
        var prior = memory.latest(project, subject);
        if (!prior.isEmpty() && !prior.get().kind().equals("document"))
            throw new IllegalStateException("User correction exists; review before replacing");
        memory.append(project, subject, prior.isEmpty() ? 0 : prior.get().version(), line, origin, "document");
    }
}
