package life.spf.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The single boundary between the agent and the disk. Everything that touches a file goes through here,
 * so the fence and the read-before-write rule cannot be forgotten by an individual tool.
 *
 * <p>Two guarantees:
 * <ul>
 *   <li><b>Path fence.</b> A relative path resolves inside the workspace root; an absolute path is
 *       allowed only if it is already inside. Writes additionally prove that the nearest existing
 *       ancestor's real path is still inside, which closes the symlink-escape hole.</li>
 *   <li><b>Stale-read detection.</b> A read records the SHA-256 of the whole file. A write or edit
 *       requires a recorded hash that still matches the file on disk, so a model editing from a memory
 *       of an older version is refused instead of silently flattening someone else's change.</li>
 * </ul>
 */
public final class Workspace {
    private static final long MAX_READ_BYTES = 2_000_000L;

    private final Path root;
    private final Path trash;
    private final Map<Path, String> readHashes = new ConcurrentHashMap<>();
    private final Set<Path> fullyRead = ConcurrentHashMap.newKeySet();

    public Workspace(Path root, Path trash) throws IOException {
        this.root = root.toRealPath();
        if (!Files.isDirectory(this.root)) throw new IllegalArgumentException("工作区不是文件夹: " + root);
        this.trash = trash == null ? null : trash.toAbsolutePath().normalize();
    }

    public Path root() { return root; }

    public Path trash() { return trash; }

    /** Resolve an agent-supplied path and prove it stays inside the workspace. */
    public Path resolve(String raw, boolean forWrite) throws IOException {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("需要工作区内的路径");
        Path candidate = Path.of(raw.strip());
        Path target = (candidate.isAbsolute() ? candidate : root.resolve(candidate)).normalize();
        if (!target.startsWith(root)) throw new IllegalArgumentException("路径越出工作区: " + raw);

        if (forWrite) {
            Path ancestor = target.getParent();
            while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.getParent();
            if (ancestor != null && !ancestor.toRealPath().startsWith(root))
                throw new IllegalArgumentException("写入目标的上级目录通过链接越出工作区: " + raw);
        } else if (Files.exists(target) && !target.toRealPath().startsWith(root)) {
            throw new IllegalArgumentException("路径通过链接越出工作区: " + raw);
        }
        return target;
    }

    /** Workspace-relative rendering for messages; never leaks the absolute home path. */
    public String display(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        return normalized.startsWith(root) ? root.relativize(normalized).toString().replace('\\', '/')
            : file.getFileName().toString();
    }

    /** Read a text file and record it as read (with the hash of the whole file). */
    public Read read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("不是文件: " + display(file));
        long size = Files.size(file);
        if (size > MAX_READ_BYTES) throw new IllegalArgumentException("文件太大(>2MB): " + display(file));
        String content = Files.readString(file, StandardCharsets.UTF_8);
        String hash = sha256(content);
        readHashes.put(file.toAbsolutePath().normalize(), hash);
        return new Read(content, hash, content.lines().count());
    }

    /** Note that the model has seen the entire file; only then may it replace it wholesale. */
    public void markFullyRead(Path file) {
        fullyRead.add(file.toAbsolutePath().normalize());
    }

    public boolean wasFullyRead(Path file) {
        return fullyRead.contains(file.toAbsolutePath().normalize());
    }

    /** True when the file was read and has not changed since that read. */
    public boolean hasFreshRead(Path file) throws IOException {
        String recorded = readHashes.get(file.toAbsolutePath().normalize());
        if (recorded == null || !Files.isRegularFile(file)) return false;
        String current = sha256(Files.readString(file, StandardCharsets.UTF_8));
        return recorded.equals(current);
    }

    public boolean wasRead(Path file) {
        return readHashes.containsKey(file.toAbsolutePath().normalize());
    }

    /** Move a file into the trash rather than unlinking it, so a wrong delete is recoverable. */
    public Path quarantine(Path file) throws IOException {
        if (trash == null) throw new IllegalStateException("没有配置回收目录，拒绝删除");
        Files.createDirectories(trash);
        Path name = Path.of(display(file));
        Path target = trash.resolve(name.toString().replace('\\', '/').replace('/', '_'));
        if (Files.exists(target)) target = trash.resolve(System.currentTimeMillis() + "-" + target.getFileName());
        Files.move(file, target);
        readHashes.remove(file.toAbsolutePath().normalize());
        fullyRead.remove(file.toAbsolutePath().normalize());
        return target;
    }

    public static String sha256(String text) {
        try {
            var digest = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("缺少 SHA-256", impossible);
        }
    }

    public record Read(String content, String sha256, long lines) {
        public List<String> lineList() { return content.isEmpty() ? List.of() : content.lines().toList(); }
    }
}
