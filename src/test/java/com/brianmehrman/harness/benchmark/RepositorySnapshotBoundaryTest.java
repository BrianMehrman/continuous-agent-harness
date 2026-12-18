package com.brianmehrman.harness.benchmark;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.brianmehrman.harness.workspace.RepositoryWorkspacePolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class RepositorySnapshotBoundaryTest {
    @Test void importedJavaDoesNotDependOnPrivateBenchmarkTypes() throws IOException {
        var references = new ArrayList<String>();
        for (String root : new String[] {"src/main/java", "src/test/java"}) {
            try (var paths = Files.walk(Path.of(root))) {
                for (Path path : paths.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).toList()) {
                    String name = path.toString().replace('\\', '/');
                    if (RepositoryWorkspacePolicy.allowed(name) &&
                            Files.readString(path).contains("com.brianmehrman.harness.benchmark.")) {
                        references.add(name);
                    }
                }
            }
        }
        assertTrue(references.isEmpty(), () -> "Imported Java references private benchmark types: " + references);
    }
}
