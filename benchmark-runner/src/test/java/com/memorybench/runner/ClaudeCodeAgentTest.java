package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClaudeCodeAgentTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static RunnerProperties.ClaudeCode props(List<String> hidePaths) {
        return new RunnerProperties.ClaudeCode("claude", "/repo", "/tmp/runs", "sonnet", "medium", 1.0,
                Duration.ofMinutes(10), hidePaths, List.of("Bash(java -version)", "Bash(docker ps)"),
                List.of("Read(~/.m2/settings.xml)"));
    }

    private ClaudeCodeAgent agent(boolean withMemory) {
        return new ClaudeCodeAgent(props(List.of()), withMemory, mapper);
    }

    // --- command line ---

    @Test
    void memArmPointsAutoMemoryAtTheRunFolder() {
        List<String> cmd = agent(true).command("hi", null, Path.of("/tmp/runs/x/memory"));
        assertThat(cmd).startsWith("claude", "-p", "hi");
        assertThat(cmd).containsSequence("--output-format", "json");
        assertThat(cmd).containsSequence("--model", "sonnet");
        assertThat(cmd).containsSequence("--effort", "medium");
        assertThat(cmd).containsSequence("--permission-mode", "acceptEdits");
        assertThat(cmd).containsSequence("--permission-prompts", "none");
        assertThat(cmd).containsSequence("--max-budget-usd", "1.0");
        assertThat(cmd).containsSequence("--settings", "{\"autoMemoryDirectory\":\"/tmp/runs/x/memory\"}");
        assertThat(cmd).doesNotContain("--resume");
    }

    @Test
    void nomemArmHasNoMemorySettingAndBothResume() {
        List<String> nomem = agent(false).command("hi", "sess-1", Path.of("/tmp/m"));
        assertThat(nomem).doesNotContain("--settings");
        assertThat(nomem).containsSequence("--resume", "sess-1");
        assertThat(agent(true).command("hi", "sess-1", Path.of("/tmp/m"))).containsSequence("--resume", "sess-1");
    }

    @Test
    void bothArmsGetTheSameToolRules() {
        for (boolean withMemory : new boolean[]{true, false}) {
            List<String> cmd = agent(withMemory).command("hi", null, Path.of("/tmp/m"));
            assertThat(cmd).containsSequence("--allowedTools", "Bash(java -version)", "Bash(docker ps)");
            assertThat(cmd).containsSequence("--disallowedTools", "Read(~/.m2/settings.xml)");
        }
    }

    @Test
    void noToolRulesMeansNoFlags() {
        var bare = new RunnerProperties.ClaudeCode("claude", "/repo", "/tmp", "sonnet", "medium", 1.0,
                Duration.ofMinutes(1), List.of(), List.of(), null);
        List<String> cmd = new ClaudeCodeAgent(bare, false, mapper).command("hi", null, Path.of("/tmp/m"));
        assertThat(cmd).doesNotContain("--allowedTools", "--disallowedTools");
    }

    // --- environment ---

    @Test
    void apiKeyIsRemovedSoTheSubscriptionIsUsed() {
        Map<String, String> inherited = Map.of("ANTHROPIC_API_KEY", "sk-ant-x", "PATH", "/usr/bin", "HOME", "/h");
        for (boolean withMemory : new boolean[]{true, false}) {
            Map<String, String> env = agent(withMemory).environment(inherited);
            assertThat(env).doesNotContainKey("ANTHROPIC_API_KEY");
            assertThat(env).containsEntry("PATH", "/usr/bin").containsEntry("HOME", "/h");
        }
    }

    @Test
    void onlyTheNomemArmDisablesMemory() {
        assertThat(agent(false).environment(Map.of()))
                .containsEntry(ClaudeCodeAgent.DISABLE_AUTO_MEMORY, "1")
                .containsEntry(ClaudeCodeAgent.DISABLE_CLAUDE_MDS, "1");
        assertThat(agent(true).environment(Map.of()))
                .doesNotContainKeys(ClaudeCodeAgent.DISABLE_AUTO_MEMORY, ClaudeCodeAgent.DISABLE_CLAUDE_MDS);
    }

    // --- parsing a real `claude -p --output-format json` result (captured in step 0) ---

    @Test
    void parsesTheRealCliResult() throws Exception {
        String json;
        try (InputStream in = getClass().getResourceAsStream("/claude-code/print-result.json")) {
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var r = ClaudeCodeAgent.CliResult.parse(mapper, json, "fallback");

        assertThat(r.answer()).contains("purple otter").contains("ultramarine-heron");
        assertThat(r.sessionId()).isNotBlank();
        assertThat(r.model()).isEqualTo("claude-sonnet-5-5");
        assertThat(r.numTurns()).isEqualTo(1);
        assertThat(r.durationMs()).isPositive();
        assertThat(r.costUsd()).isPositive();
        assertThat(r.inputTokens()).isEqualTo(2);
        assertThat(r.cacheWriteTokens()).isPositive();
        assertThat(r.cacheReadTokens()).isPositive();
        assertThat(r.outputTokens()).isPositive();
        assertThat(r.totalInputTokens()).isEqualTo(r.inputTokens() + r.cacheWriteTokens() + r.cacheReadTokens());
        assertThat(r.error()).isFalse();
        assertThat(r.subtype()).isEqualTo("success");
        assertThat(r.permissionDenials()).isZero();
    }

    @Test
    void missingFieldsFallBack() throws Exception {
        var r = ClaudeCodeAgent.CliResult.parse(mapper, "{\"result\": \"x\"}", "sonnet");
        assertThat(r.model()).isEqualTo("sonnet");
        assertThat(r.sessionId()).isNull();
        assertThat(r.totalInputTokens()).isZero();
    }

    // --- memory fixture and answer-key hiding ---

    @Test
    void seedsTheBenchFixture(@TempDir Path tmp) throws Exception {
        Path worktree = Files.createDirectories(tmp.resolve("wt"));
        Path memory = Files.createDirectories(tmp.resolve("memory"));

        ClaudeCodeAgent.seedMemory("bench", worktree, memory);

        assertThat(worktree.resolve("CLAUDE.md")).exists();
        assertThat(memory.resolve("MEMORY.md")).exists();
        assertThat(ClaudeCodeAgent.topicFiles(memory)).isEqualTo(3);
        assertThat(worktree.resolve("memory")).doesNotExist();
    }

    @Test
    void unknownFixtureFails(@TempDir Path tmp) {
        assertThatThrownBy(() -> ClaudeCodeAgent.seedMemory("no-such-fixture", tmp, tmp))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hidesTheAnswerKeyFromTheWorktree(@TempDir Path tmp) throws Exception {
        Path fixtures = Files.createDirectories(tmp.resolve("res/cc-fixtures/bench"));
        Files.writeString(fixtures.resolve("CLAUDE.md"), "secret");
        Files.writeString(tmp.resolve("res/scenarios-cc.json"), "answers");
        Files.writeString(tmp.resolve("README.md"), "keep");

        new ClaudeCodeAgent(props(List.of("res/cc-fixtures", "res/scenarios-cc.json", "res/not-there")), false, mapper)
                .hideAnswerKey(tmp);

        assertThat(tmp.resolve("res/cc-fixtures")).doesNotExist();
        assertThat(tmp.resolve("res/scenarios-cc.json")).doesNotExist();
        assertThat(tmp.resolve("README.md")).exists();
    }

    // --- variant URL -> client ---

    @Test
    void runnerPicksTheClientByUrl() {
        var runnerProps = new RunnerProperties("t", Map.of(), "", 1, null, Map.of(), props(List.of()));
        var runner = new BenchmarkRunner(runnerProps, null, null, mapper, RestClient.builder());

        assertThat(runner.agentFor("http://agent-none:8080")).isInstanceOf(HttpAgent.class);
        assertThat(runner.agentFor("claude-code:mem")).isInstanceOf(ClaudeCodeAgent.class)
                .extracting(a -> ((ClaudeCodeAgent) a).mode()).isEqualTo("cc-mem");
        assertThat(runner.agentFor("claude-code:nomem"))
                .extracting(a -> ((ClaudeCodeAgent) a).mode()).isEqualTo("cc-nomem");
        assertThatThrownBy(() -> runner.agentFor("claude-code:maybe")).isInstanceOf(IllegalArgumentException.class);
    }
}
