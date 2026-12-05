package com.memorybench.runner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs against a real throwaway git repo: base commit, then a "solution" commit that adds a test file. */
class ReplayWorkspaceTest {

    @TempDir
    Path tmp;

    private Path source;
    private String base;
    private String solution;
    private final Map<String, String> env = new HashMap<>(System.getenv());

    private static String git(Path repo, String... args) throws Exception {
        return ReplayWorkspace.git(repo, args).strip();
    }

    @BeforeEach
    void repo() throws Exception {
        source = tmp.resolve("source");
        Files.createDirectories(source);
        git(tmp, "init", "-q", source.toString());
        git(source, "config", "user.email", "bench@example.invalid");
        git(source, "config", "user.name", "bench");
        Files.writeString(source.resolve("App.txt"), "v1\n");
        Files.createDirectories(source.resolve("answers"));
        Files.writeString(source.resolve("answers/key.txt"), "secret\n");
        git(source, "add", ".");
        git(source, "commit", "-q", "-m", "base");
        base = git(source, "rev-parse", "HEAD");
        Files.writeString(source.resolve("App.txt"), "v2\n");
        Files.writeString(source.resolve("AppTest.txt"), "expects v2\n");
        git(source, "add", ".");
        git(source, "commit", "-q", "-m", "solution");
        solution = git(source, "rev-parse", "HEAD");
    }

    private ReplayWorkspace workspace() throws Exception {
        ReplayWorkspace ws = new ReplayWorkspace(tmp.resolve("ws"), source.toString(), List.of("answers"));
        ws.init();
        ws.checkout(base);
        return ws;
    }

    private static Scenario.Verify verify(String... commands) {
        List<Scenario.Check> checks = new java.util.ArrayList<>();
        for (int i = 0; i < commands.length; i++) {
            checks.add(new Scenario.Check("check-" + (i + 1), commands[i]));
        }
        return new Scenario.Verify(null, List.of(), checks, 30);
    }

    @Test
    void workingCopyHoldsOnlyTheBaseHistory() throws Exception {
        ReplayWorkspace ws = workspace();
        assertThat(Files.readString(ws.dir().resolve("App.txt"))).isEqualTo("v1\n");
        assertThat(ws.dir().resolve("AppTest.txt")).doesNotExist();
        // the solution commit must not be reachable, not even with git log --all
        assertThat(git(ws.dir(), "log", "--all", "--format=%H")).doesNotContain(solution);
        assertThatThrownBy(() -> git(ws.dir(), "cat-file", "-e", solution)).isInstanceOf(Exception.class);
    }

    @Test
    void hidePathsAreRemovedAfterEveryCheckout() throws Exception {
        ReplayWorkspace ws = workspace();
        assertThat(ws.dir().resolve("answers")).doesNotExist();
        ws.checkout(solution);
        assertThat(ws.dir().resolve("answers")).doesNotExist();
    }

    @Test
    void checkoutDiscardsTheAgentsEditsAndNewFiles() throws Exception {
        ReplayWorkspace ws = workspace();
        Files.writeString(ws.dir().resolve("App.txt"), "agent edit\n");
        Files.writeString(ws.dir().resolve("Scratch.txt"), "agent file\n");
        ws.checkout(base);
        assertThat(Files.readString(ws.dir().resolve("App.txt"))).isEqualTo("v1\n");
        assertThat(ws.dir().resolve("Scratch.txt")).doesNotExist();
    }

    @Test
    void verifyRestoresHiddenTestsThenRemovesThem() throws Exception {
        ReplayWorkspace ws = workspace();
        Files.writeString(ws.dir().resolve("App.txt"), "v2\n");   // the agent's fix
        var v = new Scenario.Verify(solution, List.of("AppTest.txt"),
                List.of(new Scenario.Check("hidden-tests", "test -f AppTest.txt && grep -q v2 App.txt")), 30);

        var r = ws.verify(v, env, Duration.ofSeconds(30));

        assertThat(r.passed()).isTrue();
        assertThat(r.output()).contains("$ hidden-tests (exit 0)");
        assertThat(ws.dir().resolve("AppTest.txt")).doesNotExist();
        assertThat(git(ws.dir(), "status", "--porcelain")).doesNotContain("AppTest.txt");
        // still no solution commit in the log the agent can see
        assertThat(git(ws.dir(), "log", "--format=%H")).doesNotContain(solution);
    }

    @Test
    void verifyPutsTheAgentsOwnVersionBack() throws Exception {
        ReplayWorkspace ws = workspace();
        Files.writeString(ws.dir().resolve("AppTest.txt"), "agent's own test\n");
        var v = new Scenario.Verify(solution, List.of("AppTest.txt"),
                List.of(new Scenario.Check("hidden-tests", "grep -q 'expects v2' AppTest.txt")), 30);

        assertThat(ws.verify(v, env, Duration.ofSeconds(30)).passed()).isTrue();
        assertThat(Files.readString(ws.dir().resolve("AppTest.txt"))).isEqualTo("agent's own test\n");
    }

    @Test
    void failingChecksAreNamedAndAllChecksRun() throws Exception {
        ReplayWorkspace ws = workspace();
        var r = ws.verify(verify("exit 3", "true", "echo boom; exit 1"), env, Duration.ofSeconds(30));
        assertThat(r.passed()).isFalse();
        assertThat(r.failedChecks()).containsExactly("check-1", "check-3");
        assertThat(r.output()).contains("(exit 3)", "boom");
    }

    @Test
    void slowCheckIsKilled() throws Exception {
        ReplayWorkspace ws = workspace();
        var v = new Scenario.Verify(null, List.of(), List.of(new Scenario.Check("slow", "sleep 5")), 1);
        var r = ws.verify(v, env, Duration.ofSeconds(30));
        assertThat(r.failedChecks()).containsExactly("slow");
        assertThat(r.output()).contains("killed after");
    }

    @Test
    void pathsOutsideTheWorkspaceAreRefused() throws Exception {
        ReplayWorkspace ws = workspace();
        assertThatThrownBy(() -> ws.inside("../source/App.txt")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ws.inside(".")).isInstanceOf(IllegalArgumentException.class);
    }
}
