package life.spf;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;

final class ProjectFiles {
    private static final Set<String> SKIP = Set.of(".git",".idea",".lifetwin",".local-inventory",
        "node_modules","target","build","dist","out","vendor",".venv","venv","__pycache__");
    interface Visitor { FileVisitResult visit(Path path) throws IOException; }
    static void walk(Path root, Set<String> extensions, Visitor visitor) throws IOException {
        Files.walkFileTree(root, Set.of(), 32, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(root) && (SKIP.contains(dir.getFileName().toString()) || Files.exists(dir.resolve(".git"))
                    || !dir.toRealPath().equals(dir))) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                String name = path.getFileName().toString();
                String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
                if (!attrs.isRegularFile() || attrs.size() > 2_000_000 || name.startsWith(".") || !extensions.contains(extension))
                    return FileVisitResult.CONTINUE;
                return visitor.visit(path);
            }
        });
    }
}
