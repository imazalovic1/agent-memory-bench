package com.memorybench.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Drives the Claude Code CLI headlessly ({@code claude -p --output-format json}) as a benchmark variant.
 * The two arms differ only in memory:
 * <ul>
 *   <li>{@code claude-code:mem}: CLAUDE.md and auto-memory on, auto-memory pointed at a per-run folder
 *       (seeded from the scenario's fixture, or empty) so the user's real memory is never touched</li>
 *   <li>{@code claude-code:nomem}: CLAUDE_CODE_DISABLE_AUTO_MEMORY and CLAUDE_CODE_DISABLE_CLAUDE_MDS set</li>
 * </ul>
 * Every scenario run works in its own git worktree of the repo's HEAD, or, for change-request scenarios, in a
 * {@link ReplayWorkspace} that holds only the history up to each session's commit. Turns in one session use --resume;
 * a new session is a new process, so only memory carries over. ANTHROPIC_API_KEY is removed from the
 * child environment so calls go through the user's Claude subscription login.
 */
class ClaudeCodeAgent implements Agent {

    private static final Logger log = LoggerFactory.getLogger(ClaudeCodeAgent.class);

    static final String DISABLE_AUTO_MEMORY = "CLAUDE_CODE_DISABLE_AUTO_MEMORY";
    static final String DISABLE_CLAUDE_MDS = "CLAUDE_CODE_DISABLE_CLAUDE_MDS";

    /** The fields of one {@code claude -p --output-format json} result that the benchmark uses. */
    record CliResult(String answer, String sessionId, String model, int numTurns, long durationMs,
                     double costUsd, int inputTokens, int cacheWriteTokens, int cacheReadTokens,
                     int outputTokens, boolean error, String subtype, int permissionDenials) {

        /** Everything the model processed: uncached input plus cache writes plus cache reads. */
        int totalInputTokens() {
            return inputTokens + cacheWriteTokens + cacheReadTokens;
        }

        static CliResult parse(ObjectMapper mapper, String json, String fallbackModel) throws IOException {
            JsonNode d = mapper.readTree(json);
            JsonNode usage = d.path("usage");
            Iterator<String> models = d.path("modelUsage").fieldNames();
            return new CliResult(
                    d.path("result").asText(""),
                    d.path("session_id").asText(null),
                    models.hasNext() ? models.next() : fallbackModel,
                    d.path("num_turns").asInt(0),
                    d.path("duration_ms").asLong(0),
                    d.path("total_cost_usd").asDouble(0),
                    usage.path("input_tokens").asInt(0),
                    usage.path("cache_creation_input_tokens").asInt(0),
                    usage.path("cache_read_input_tokens").asInt(0),
                    usage.path("output_tokens").asInt(0),
                    d.path("is_error").asBoolean(false),
                    d.path("subtype").asText(""),
                    d.path("permission_denials").size());
        }
    }

    /** State of one scenario run: its worktree, memory folder, and the CLI session per scenario session. */
    private static final class Run {
        final Path root;
        final Path worktree;
        final Path memoryDir;
        final Map<String, String> cliSessions = new HashMap<>();
        final List<String> sessionHistory = new ArrayList<>();
        String lastModel;
        /** Set for change-request scenarios: a history-limited working copy instead of a git worktree. */
        ReplayWorkspace replay;

        Run(Path root) {
            this.root = root;
            this.worktree = root.resolve("wt");
            this.memoryDir = root.resolve("memory");
        }
    }

    private final RunnerProperties.ClaudeCode props;
    private final boolean withMemory;
    private final ObjectMapper mapper;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    ClaudeCodeAgent(RunnerProperties.ClaudeCode props, boolean withMemory, ObjectMapper mapper) {
        this.props = props;
        this.withMemory = withMemory;
        this.mapper = mapper;
    }

    String mode() {
        return withMemory ? "cc-mem" : "cc-nomem";
    }

    @Override
    public void start(String userId, Scenario scenario) {
        // The folder name is recognisable in ~/.claude/projects/ (Claude Code keeps transcripts per cwd)
        Path root = Path.of(props.workDir()).resolve("cc-bench-" + userId);
        finish(userId);
        try {
            deleteRecursively(root);
            // forget worktrees whose folders are gone (e.g. after a crashed run), or "worktree add" refuses
            exec(List.of("git", "-C", props.repo(), "worktree", "prune"));
            Files.createDirectories(root);
            Run run = new Run(root);
            if (scenario.sessions().stream().anyMatch(s -> s.checkout() != null)) {
                // change-request replay: each session checks out its own commit (see startSession)
                run.replay = new ReplayWorkspace(run.worktree, props.repo(), props.hidePaths());
                run.replay.init();
            } else {
                exec(List.of("git", "-C", props.repo(), "worktree", "add", "--detach", run.worktree.toString(), "HEAD"));
                hideAnswerKey(run.worktree);
            }
            Files.createDirectories(run.memoryDir);
            if (withMemory && scenario.memoryFixture() != null) {
                seedMemory(scenario.memoryFixture(), run.worktree, run.memoryDir);
            }
            runs.put(userId, run);
            log.info("[{}] {} in {} (memory: {})", mode(), userId, run.worktree,
                    withMemory ? memoryFiles(run.memoryDir).size() + " files" : "disabled");
        } catch (IOException e) {
            throw new IllegalStateException("could not prepare a worktree for " + userId, e);
        }
    }

    @Override
    public ChatResult chat(String userId, String sessionId, String message) {
        Run run = runs.get(userId);
        if (run == null) {
            throw new IllegalStateException("start() was not called for " + userId);
        }
        List<String> memoryContext = memoryContext(run);
        List<String> historyBefore = new ArrayList<>(run.sessionHistory);
        int factsAvailable = withMemory ? topicFiles(run.memoryDir) : 0;

        String resume = run.cliSessions.get(sessionId);
        CliResult r;
        try {
            r = CliResult.parse(mapper, runCli(run, command(message, resume, run.memoryDir)), props.model());
        } catch (IOException e) {
            throw new IllegalStateException("claude -p failed for " + userId + " " + sessionId, e);
        }
        if (r.error() || !"success".equals(r.subtype())) {
            log.warn("[{}] claude -p ended with {} (is_error={})", mode(), r.subtype(), r.error());
        }
        if (r.permissionDenials() > 0) {
            log.warn("[{}] {} tool call(s) were denied in {} {}", mode(), r.permissionDenials(), userId, sessionId);
        }
        if (r.sessionId() != null) {
            run.cliSessions.put(sessionId, r.sessionId());
        }
        run.sessionHistory.add(message);
        run.sessionHistory.add(r.answer());
        run.lastModel = r.model();

        List<String> filesRead = null;
        List<String> readContext = null;
        if (withMemory && r.sessionId() != null) {
            filesRead = memoryFilesRead(run, r.sessionId());
            if (filesRead != null) {
                readContext = new ArrayList<>();
                readIfExists(run.worktree.resolve("CLAUDE.md"), readContext);
                readIfExists(run.memoryDir.resolve("MEMORY.md"), readContext);
                for (String name : filesRead) {
                    readIfExists(run.memoryDir.resolve(name), readContext);
                }
                readContext.addAll(historyBefore);
            }
        }

        return new ChatResult(r.answer(), mode(), r.model(), r.totalInputTokens(), r.outputTokens(),
                r.durationMs(), factsAvailable, memoryContext,
                r.numTurns(), r.cacheReadTokens(), r.cacheWriteTokens(), r.costUsd(),
                null, filesRead, readContext);
    }

    @Override
    public EndSessionResult endSession(String userId, String sessionId) {
        Run run = runs.get(userId);
        run.cliSessions.remove(sessionId);
        run.sessionHistory.clear();
        // Claude Code writes memory itself during the session; record how much exists now
        int stored = withMemory ? topicFiles(run.memoryDir) : 0;
        List<String> unindexed = null;
        if (withMemory) {
            try {
                unindexed = MemoryTrace.unindexed(run.memoryDir, topicFileList(run.memoryDir));
            } catch (IOException e) {
                log.warn("could not check the memory index for {}: {}", userId, e.getMessage());
            }
        }
        return new EndSessionResult(mode(), run.lastModel, 0, 0, 0, stored, unindexed);
    }

    /**
     * Change-request replay: resets the working copy to the session's commit, so every request starts from the
     * code as it really was and only memory carries over. The CLAUDE.md in the working copy is memory too
     * (seeded, or written by Claude Code), so cc-mem keeps it across the reset.
     */
    @Override
    public void startSession(String userId, Scenario.Session session) {
        Run run = runs.get(userId);
        if (run == null || session.checkout() == null) {
            return;
        }
        if (run.replay == null) {
            throw new IllegalStateException("session " + session.id() + " has a checkout but the run is not a replay");
        }
        Path claudeMd = run.worktree.resolve("CLAUDE.md");
        try {
            byte[] kept = withMemory && Files.isRegularFile(claudeMd) ? Files.readAllBytes(claudeMd) : null;
            run.replay.checkout(session.checkout());
            if (kept != null) {
                Files.write(claudeMd, kept);
            }
            log.info("[{}] {} session {} at {}", mode(), userId, session.id(), session.checkout());
        } catch (IOException e) {
            throw new IllegalStateException("could not check out " + session.checkout() + " for " + userId, e);
        }
    }

    @Override
    public VerifyResult verify(String userId, Scenario.Verify verify) {
        Run run = runs.get(userId);
        if (run == null || run.replay == null) {
            throw new IllegalStateException("verify needs a change-request scenario (sessions with checkout)");
        }
        try {
            ReplayWorkspace.Result r = run.replay.verify(verify, environment(System.getenv()), props.timeout());
            return new VerifyResult(r.passed(), r.failedChecks(), r.output(), r.latencyMs());
        } catch (IOException e) {
            return new VerifyResult(false, List.of("error"), e.getMessage(), 0);
        }
    }

    /** CLAUDE.md and every memory file, one entry each (cc-mem only). */
    @Override
    public List<String> storedFacts(String userId) {
        Run run = runs.get(userId);
        if (!withMemory || run == null) {
            return null;
        }
        return storedFacts(run);
    }

    private List<String> storedFacts(Run run) {
        if (!withMemory) {
            return null;
        }
        List<String> stored = new ArrayList<>();
        readIfExists(run.worktree.resolve("CLAUDE.md"), stored);
        memoryFiles(run.memoryDir).forEach(f -> readIfExists(f, stored));
        return stored;
    }

    /** Removes the worktree; the memory folder stays next to it for inspection. */
    @Override
    public void finish(String userId) {
        Run run = runs.remove(userId);
        if (run == null) {
            return;
        }
        try {
            if (run.replay != null) {
                deleteRecursively(run.worktree);   // a plain repo of our own, not a worktree of the source
            } else {
                exec(List.of("git", "-C", props.repo(), "worktree", "remove", "--force", run.worktree.toString()));
            }
        } catch (IOException e) {
            log.warn("could not remove worktree {}: {}", run.worktree, e.getMessage());
        }
    }

    /** Deletes the configured hide-paths (fixtures, scenarios, their tests) from the worktree, in both arms. */
    void hideAnswerKey(Path worktree) throws IOException {
        if (props.hidePaths() == null) {
            return;
        }
        for (String relative : props.hidePaths()) {
            deleteRecursively(worktree.resolve(relative));
        }
    }

    List<String> command(String message, String resumeSessionId, Path memoryDir) {
        List<String> cmd = new ArrayList<>(List.of(props.binary(), "-p", message,
                "--output-format", "json",
                "--model", props.model(),
                "--effort", props.effort(),
                // edits stay inside the throwaway worktree; anything that would prompt is denied
                "--permission-mode", "acceptEdits",
                "--permission-prompts", "none",
                "--max-budget-usd", String.valueOf(props.maxBudgetUsdPerTurn())));
        if (resumeSessionId != null) {
            cmd.addAll(List.of("--resume", resumeSessionId));
        }
        // Same rules in both arms, so only memory differs
        if (props.allowedTools() != null && !props.allowedTools().isEmpty()) {
            cmd.add("--allowedTools");
            cmd.addAll(props.allowedTools());
        }
        if (props.disallowedTools() != null && !props.disallowedTools().isEmpty()) {
            cmd.add("--disallowedTools");
            cmd.addAll(props.disallowedTools());
        }
        if (withMemory) {
            cmd.addAll(List.of("--settings", "{\"autoMemoryDirectory\":\"" + memoryDir + "\"}"));
        }
        return cmd;
    }

    Map<String, String> environment(Map<String, String> inherited) {
        Map<String, String> env = new HashMap<>(inherited);
        env.remove("ANTHROPIC_API_KEY");   // use the subscription login, never the benchmark's API key
        if (!withMemory) {
            env.put(DISABLE_AUTO_MEMORY, "1");
            env.put(DISABLE_CLAUDE_MDS, "1");
        }
        return env;
    }

    /**
     * What memory offered this turn: CLAUDE.md and every memory file (cc-mem), plus this session's
     * earlier messages. Claude Code loads CLAUDE.md and MEMORY.md up front but reads topic files only
     * when it decides to, so this is what was available, not necessarily what was read.
     */
    private List<String> memoryContext(Run run) {
        List<String> context = new ArrayList<>();
        List<String> stored = storedFacts(run);
        if (stored != null) {
            context.addAll(stored);
        }
        context.addAll(run.sessionHistory);
        return context;
    }

    /** Copies cc-fixtures/{fixture}/CLAUDE.md into the worktree and cc-fixtures/{fixture}/memory/* into memoryDir. */
    static void seedMemory(String fixture, Path worktree, Path memoryDir) throws IOException {
        String base = "cc-fixtures/" + fixture + "/";
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources("classpath*:" + base + "**");
        int copied = 0;
        for (Resource r : resources) {
            String url = r.getURL().toString();
            int at = url.lastIndexOf(base);
            if (at < 0 || !r.isReadable() || url.endsWith("/")) {
                continue;
            }
            String relative = url.substring(at + base.length());
            Path target = relative.startsWith("memory/")
                    ? memoryDir.resolve(relative.substring("memory/".length()))
                    : worktree.resolve(relative);
            Files.createDirectories(target.getParent());
            try (InputStream in = r.getInputStream()) {
                Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            copied++;
        }
        if (copied == 0) {
            throw new IllegalStateException("memory fixture not found on classpath: " + base);
        }
    }

    private String runCli(Run run, List<String> cmd) throws IOException {
        Path out = Files.createTempFile(run.root, "cli-", ".json");
        Path err = run.root.resolve("cli-stderr.log");
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(run.worktree.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .redirectOutput(out.toFile())
                .redirectError(ProcessBuilder.Redirect.appendTo(err.toFile()));
        pb.environment().clear();
        pb.environment().putAll(environment(System.getenv()));
        Process p = pb.start();
        try {
            if (!p.waitFor(props.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new IOException("claude -p timed out after " + props.timeout());
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        String json = Files.readString(out, StandardCharsets.UTF_8);
        if (json.isBlank()) {
            throw new IOException("claude -p exited " + p.exitValue() + " with no output, see " + err);
        }
        return json;
    }

    private static void exec(List<String> cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) {
                throw new IOException(String.join(" ", cmd) + " failed: " + output.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static List<Path> memoryFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** Memory files other than the MEMORY.md index: one per remembered fact or topic. */
    static int topicFiles(Path dir) {
        return topicFileList(dir).size();
    }

    static List<Path> topicFileList(Path dir) {
        return memoryFiles(dir).stream()
                .filter(f -> !f.getFileName().toString().equals("MEMORY.md"))
                .toList();
    }

    /** Topic files this session's tool calls opened, from Claude Code's transcript; null if it can't be found. */
    private List<String> memoryFilesRead(Run run, String cliSessionId) {
        for (Path transcript : MemoryTrace.transcriptCandidates(MemoryTrace.projectsDir(), run.worktree, cliSessionId)) {
            if (Files.isRegularFile(transcript)) {
                try {
                    return MemoryTrace.filesRead(mapper, transcript, topicFileList(run.memoryDir));
                } catch (IOException e) {
                    log.warn("could not read transcript {}: {}", transcript, e.getMessage());
                    return null;
                }
            }
        }
        log.warn("[{}] no transcript found for session {} in {}", mode(), cliSessionId, run.worktree);
        return null;
    }

    /** Settings that change results; the user-level CLAUDE.md is part of the memory arm, so its hash is recorded. */
    @Override
    public Map<String, Object> describe() {
        Map<String, Object> d = new java.util.TreeMap<>();
        d.put("arm", mode());
        d.put("model", props.model());
        d.put("effort", props.effort());
        d.put("maxBudgetUsdPerTurn", props.maxBudgetUsdPerTurn());
        d.put("timeout", String.valueOf(props.timeout()));
        d.put("allowedTools", props.allowedTools());
        d.put("disallowedTools", props.disallowedTools());
        d.put("hidePaths", props.hidePaths());
        d.put("repo", props.repo());
        d.put("repoHead", RunConfig.quiet(List.of("git", "-C", props.repo(), "rev-parse", "HEAD")));
        d.put("cliVersion", RunConfig.quiet(List.of(props.binary(), "--version")));
        if (withMemory) {
            Path userClaudeMd = Path.of(System.getProperty("user.home"), ".claude", "CLAUDE.md");
            try {
                d.put("userClaudeMdSha256", Files.isRegularFile(userClaudeMd)
                        ? RunConfig.sha256(Files.readString(userClaudeMd, StandardCharsets.UTF_8)) : null);
            } catch (IOException e) {
                d.put("userClaudeMdSha256", "unreadable");
            }
        }
        return d;
    }

    private static void readIfExists(Path file, List<String> into) {
        try {
            if (Files.isRegularFile(file)) {
                into.add(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            log.warn("could not read {}: {}", file, e.getMessage());
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
