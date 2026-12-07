package com.dia.ismdtoolbackend.architecture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs the pull request's migration gate on this checkout, and the gate's own rules on a scratch repository. */
class MigrationCompatGateTest {

    private static final String SCRIPT = ".github/scripts/check-migration-compat.sh";
    private static final String CHANGELOGS = "src/main/resources/db/changelog/";
    private static final String DROP_COLUMN = """
                    - dropColumn:
                        tableName: ontologies
                        columnName: slug
            """;

    @TempDir
    private Path repo;

    private record Result(int exit, String output) {
    }

    @Test
    void thisCheckoutPassesTheGate() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        assumeTrue(available(root, "bash", "-c", "exit 0"), "needs bash");
        assumeTrue(available(root, "git", "merge-base", "origin/dev", "HEAD"),
                "needs git history shared with origin/dev; the PR workflow runs the gate itself");

        Result gate = run(root, "bash", SCRIPT);

        assertThat(gate.exit()).as(gate.output()).isZero();
    }

    @BeforeEach
    void scratchRepository() throws Exception {
        assumeTrue(available(repo, "bash", "-c", "exit 0") && available(repo, "git", "--version"),
                "needs bash and git");
        write(SCRIPT, Files.readString(Path.of(SCRIPT)));
        write(CHANGELOGS + "db.changelog-master.yaml", "# 001.yaml 002.yaml\n");
        write(CHANGELOGS + "v1/001.yaml", changeSet("""
                    - createTable:
                        tableName: ontologies
            """));
        git("init", "-q");
        git("add", ".");
        git("commit", "-q", "-m", "base");
        git("branch", "base");
    }

    @Test
    void refusesADestructiveChange_committedOrNot() throws Exception {
        write(CHANGELOGS + "v1/002.yaml", changeSet(DROP_COLUMN));
        assertThat(gate(repo).exit()).as("untracked").isEqualTo(1);

        git("add", ".");
        assertThat(gate(repo).exit()).as("staged").isEqualTo(1);

        git("commit", "-q", "-m", "change");
        assertThat(gate(repo).exit()).as("committed").isEqualTo(1);
    }

    @Test
    void findsTheChangelogsFromAnyDirectory() throws Exception {
        write(CHANGELOGS + "v1/002.yaml", changeSet(DROP_COLUMN));

        assertThat(gate(repo.resolve(".github/scripts")).exit()).isEqualTo(1);
    }

    @Test
    void ignoresARollbackBlockButNotWhatFollowsIt() throws Exception {
        String reversible = changeSet("""
                    - addColumn:
                        tableName: ontologies
            """) + "      rollback:\n" + DROP_COLUMN.replace("        - ", "      - ");
        write(CHANGELOGS + "v1/002.yaml", reversible);
        assertThat(gate(repo)).extracting(Result::exit).isEqualTo(0);

        write(CHANGELOGS + "v1/002.yaml", reversible + changeSet(DROP_COLUMN).replace("databaseChangeLog:\n", ""));
        assertThat(gate(repo)).extracting(Result::exit).isEqualTo(1);
    }

    @Test
    void judgesOnlyTheLinesAddedToAnExistingChangelog() throws Exception {
        write(CHANGELOGS + "v1/002.yaml", changeSet(DROP_COLUMN));
        git("add", ".");
        git("commit", "-q", "-m", "history");
        git("branch", "-f", "base");

        write(CHANGELOGS + "v1/002.yaml", changeSet(DROP_COLUMN) + "  # a later note\n");
        assertThat(gate(repo).exit()).isZero();

        write(CHANGELOGS + "v1/002.yaml", changeSet(DROP_COLUMN) + DROP_COLUMN);
        assertThat(gate(repo).exit()).isEqualTo(1);
    }

    @Test
    void acceptsAWaivedChangelog() throws Exception {
        write(CHANGELOGS + "v1/002.yaml", "# ROLLBACK-UNSAFE: accepted\n" + changeSet(DROP_COLUMN));

        Result gate = gate(repo);

        assertThat(gate.exit()).isZero();
        assertThat(gate.output()).contains("ROLLBACK FLOOR");
    }

    @Test
    void failsWhenItCannotCompare() throws Exception {
        assertThat(run(repo, "bash", SCRIPT, "no-such-branch").exit()).isEqualTo(2);
    }

    private static String changeSet(String changes) {
        return """
                databaseChangeLog:
                  - changeSet:
                      id: x
                      changes:
                """ + changes;
    }

    private Result gate(Path directory) throws Exception {
        return run(directory, "bash", repo.resolve(SCRIPT).toString(), "base");
    }

    private void write(String path, String content) throws IOException {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void git(String... args) throws Exception {
        String[] command = {"git", "-c", "user.name=test", "-c", "user.email=test@example.org",
                "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null"};
        List<String> all = new ArrayList<>(List.of(command));
        all.addAll(Arrays.asList(args));
        Result result = run(repo, all.toArray(String[]::new));
        assertThat(result.exit()).as(result.output()).isZero();
    }

    private static boolean available(Path directory, String... command) throws Exception {
        try {
            return run(directory, command).exit() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static Result run(Path directory, String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
        // A git hook exports these; they would point the scratch repository at the real one.
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }
}
