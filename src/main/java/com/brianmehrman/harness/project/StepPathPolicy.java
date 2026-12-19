package com.brianmehrman.harness.project;

import com.brianmehrman.harness.execution.ModelPathPolicy;
import com.brianmehrman.harness.workspace.RepositoryWorkspacePolicy;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/** Narrows the repository write policy to exact files and directory prefixes. */
public final class StepPathPolicy {
    private static final List<String> WRITABLE_ROOTS = List.of(
            "src/main/java/", "src/test/java/", "src/main/resources/",
            "web/src/", "scripts/", "docs/");
    private final List<String> entries;

    public StepPathPolicy(List<String> entries) {
        if (entries == null || entries.isEmpty() || entries.size() > 128)
            throw new IllegalArgumentException("An allowlist is required");
        var unique = new HashSet<String>();
        for (String entry : entries) {
            String normalized = normalize(entry);
            if (!validEntry(normalized) || !unique.add(normalized))
                throw new IllegalArgumentException("Invalid or duplicate allowed path");
        }
        this.entries = List.copyOf(new TreeSet<>(unique));
    }

    public List<String> entries() { return entries; }

    public boolean allows(String path) {
        String normalized = normalize(path);
        if (!validPath(normalized) || ModelPathPolicy.denied(normalized)) return false;
        try {
            if (!RepositoryWorkspacePolicy.allowed(normalized)) return false;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        return entries.stream().anyMatch(entry -> entry.endsWith("/")
                ? normalized.startsWith(entry) : normalized.equals(entry));
    }

    public void validateWrite(String path) {
        if (!allows(path)) throw new IllegalArgumentException("Path is outside the step allowlist");
    }

    /** Check additions, modifications and removals against the original step seed. */
    public void validateDiff(Map<String, String> before, Map<String, String> after) {
        Objects.requireNonNull(before);
        Objects.requireNonNull(after);
        var paths = new TreeSet<>(before.keySet());
        paths.addAll(after.keySet());
        for (String path : paths) {
            if (!Objects.equals(before.get(path), after.get(path)) ||
                    before.containsKey(path) != after.containsKey(path)) validateWrite(path);
        }
    }

    private static boolean validEntry(String entry) {
        if (entry == null || entry.isEmpty()) return false;
        boolean directory = entry.endsWith("/");
        String path = directory ? entry.substring(0, entry.length() - 1) : entry;
        if (!validPath(path)) return false;
        for (String segment : path.split("/")) {
            if (ModelPathPolicy.denied(segment)) return false;
        }
        if (path.contains("/benchmark/fixtures") ||
                path.contains("com/brianmehrman/harness/benchmark")) return false;
        if (directory) return WRITABLE_ROOTS.stream().anyMatch(root ->
                root.startsWith(entry) || entry.startsWith(root));
        try {
            return RepositoryWorkspacePolicy.allowed(path);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean validPath(String path) {
        if (path == null || path.isEmpty() || path.length() > 1024 ||
                path.startsWith("/") || path.contains("\\") || path.contains(":") ||
                path.contains("*") || path.contains("?") || path.contains("[") ||
                path.codePoints().anyMatch(Character::isISOControl)) return false;
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals("..")) return false;
        }
        try { SnapshotHasher.content(path); }
        catch (IllegalArgumentException invalid) { return false; }
        return true;
    }

    private static String normalize(String path) {
        if (path == null || path.contains("\\")) return path;
        String[] parts = path.split("/", -1);
        var result = new java.util.ArrayList<String>();
        for (String part : parts) {
            if (part.equals(".")) continue;
            result.add(part);
        }
        return String.join("/", result);
    }
}
