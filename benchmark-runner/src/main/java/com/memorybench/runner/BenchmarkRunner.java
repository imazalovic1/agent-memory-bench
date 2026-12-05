package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Runs every scenario against every agent variant. Variants run in parallel (each has its own
 * Deployment), turns within a scenario run strictly in order.
 */
@Component
@ConditionalOnProperty(name = "runner.check-answer-key", havingValue = "false", matchIfMissing = true)
class BenchmarkRunner implements CommandLineRunner, ExitCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkRunner.class);

    private final RunnerProperties props;
    private final Evaluator evaluator;
    private final ResultStore store;
    private final ObjectMapper mapper;
    private final RestClient.Builder restClientBuilder;
    private int exitCode = 0;

    BenchmarkRunner(RunnerProperties props, Evaluator evaluator, ResultStore store,
                    ObjectMapper mapper, RestClient.Builder restClientBuilder) {
        this.props = props;
        this.evaluator = evaluator;
        this.store = store;
        this.mapper = mapper;
        this.restClientBuilder = restClientBuilder;
    }

    @Override
    public void run(String... args) throws Exception {
        String runId = props.runId();
        List<Scenario> scenarios = loadScenarios(mapper, props.scenarios());
        // A blank URL switches a variant off (e.g. the HTTP variants under the cc profile)
        Map<String, String> active = new TreeMap<>();
        props.agents().forEach((variant, url) -> {
            if (url != null && !url.isBlank()) {
                active.put(variant, url);
            }
        });
        log.info("Run {}: {} scenario(s) x {} variant(s) {} x {} repetition(s)",
                runId, scenarios.size(), active.size(), active.keySet(), props.repetitions());

        // One client per variant, described up front: the settings that can move the numbers are saved with the run
        Map<String, Agent> clients = new TreeMap<>();
        Map<String, Map<String, Object>> descriptions = new TreeMap<>();
        active.forEach((variant, url) -> {
            Agent client = agentFor(url);
            clients.put(variant, client);
            descriptions.put(variant, client.describe());
        });
        RunConfig.Snapshot snapshot = RunConfig.build(props, descriptions);
        store.saveRun(runId, snapshot);
        log.info("Run {} settings hash {} (git {})", runId, snapshot.configHash(), snapshot.gitSha());

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            clients.forEach((variant, client) -> futures.add(pool.submit(() -> {
                for (Scenario scenario : scenarios) {
                    for (int rep = 1; rep <= props.repetitions(); rep++) {
                        runScenario(runId, variant, client, scenario, rep);
                    }
                }
                return null;
            })));
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    exitCode = 1;
                    log.error("Variant failed", e);
                }
            }
        }

        printReport(runId);
    }

    /** http(s)://... drives agent-service; claude-code:mem / claude-code:nomem drives the Claude Code CLI. */
    Agent agentFor(String url) {
        if (url.startsWith("claude-code:")) {
            String arm = url.substring("claude-code:".length());
            if (!arm.equals("mem") && !arm.equals("nomem")) {
                throw new IllegalArgumentException("unknown Claude Code arm '" + arm + "', use mem or nomem");
            }
            return new ClaudeCodeAgent(props.claudeCode(), arm.equals("mem"), mapper);
        }
        return new HttpAgent(restClientBuilder, url);
    }

    private void runScenario(String runId, String variant, Agent client, Scenario scenario, int rep) {
        // Unique user per run/variant/scenario/repetition: runs never see each other's memory
        String userId = "%s.%s.%s.r%d".formatted(runId, variant, scenario.id(), rep);
        client.start(userId, scenario);
        log.info("[{}] {} rep {} starting as {}", variant, scenario.id(), rep, userId);
        try {
            runSessions(runId, variant, client, scenario, rep, userId);
        } finally {
            client.finish(userId);
        }
    }

    private void runSessions(String runId, String variant, Agent client, Scenario scenario, int rep, String userId) {

        List<String> earlierUserMessages = new ArrayList<>();   // ground truth for the judge

        for (int s = 0; s < scenario.sessions().size(); s++) {
            Scenario.Session session = scenario.sessions().get(s);
            List<String> thisSession = new ArrayList<>();
            client.startSession(userId, session);

            for (int t = 0; t < session.turns().size(); t++) {
                Scenario.Turn turn = session.turns().get(t);
                Agent.ChatResult r = client.chat(userId, session.id(), turn.user());

                Evaluator.Verdict v = null;
                ContextCompleteness.Result ctx = null;
                ContextCompleteness.Result stored = null;
                ContextCompleteness.Result read = null;
                Agent.VerifyResult vr = null;
                if (turn.expect() != null) {
                    List<String> context = new ArrayList<>(earlierUserMessages);
                    context.addAll(thisSession);
                    v = evaluator.evaluate(turn.expect(), turn.user(), r.answer(), context);
                    if (turn.expect().verify() != null) {
                        vr = client.verify(userId, turn.expect().verify());
                        v = withVerify(v, vr);
                    }
                    List<String> required = turn.expect().requiredFacts();
                    if (required != null && !required.isEmpty()) {
                        ctx = ContextCompleteness.evaluate(required, turn.expect().staleFacts(), r.memoryContext());
                        // Was each needed fact in the store at all (or said in this session)? Splits a memory
                        // failure into "never written" and "written but not retrieved".
                        List<String> storeNow = client.storedFacts(userId);
                        if (storeNow != null) {
                            List<String> available = new ArrayList<>(storeNow);
                            available.addAll(thisSession);
                            stored = ContextCompleteness.evaluate(required, available);
                        }
                        // offered is not read: did the agent actually open the memory that holds the facts?
                        if (r.readContext() != null) {
                            read = ContextCompleteness.evaluate(required, r.readContext());
                        }
                    }
                    String outcome = v.passed() == null ? "JUDGE_ERROR" : v.passed() ? "PASS" : "FAIL";
                    log.info("[{}] {} {} turn {}: {} {} ctx={}{}{} stored={}{}", variant, scenario.id(), session.id(), t,
                            outcome, v.failedChecks(), ctx == null ? "-" : ctx.label(),
                            ctx == null || ctx.missingFacts().isEmpty() ? "" : " missing=" + ctx.missingFacts(),
                            ctx == null || ctx.staleFacts().isEmpty() ? "" : " stale=" + ctx.staleFacts(),
                            stored == null ? "-" : stored.label(),
                            vr == null ? "" : " verify=" + (vr.passed() ? "PASS" : "FAIL " + vr.failedChecks()));
                }

                store.save(new ResultStore.Event(runId, variant, scenario.id(), rep, s + 1, session.id(), t,
                        "chat", r.model(), r.inputTokens(), r.outputTokens(),
                        // Claude Code reports its own cost (cache-aware; an estimate on a subscription)
                        r.costUsd() != null ? r.costUsd() : props.cost(r.model(), r.inputTokens(), r.outputTokens()),
                        r.latencyMs(),
                        v != null, v == null ? null : v.passed(), v == null ? null : v.askedForKnownInfo(),
                        v == null ? null : v.judgeError(), r.retrievedFacts(), null,
                        ctx == null ? null : ctx.label(),
                        ctx == null ? null : joinOrNull(ctx.missingFacts()),
                        ctx == null ? null : joinOrNull(ctx.staleFacts()),
                        stored == null ? null : stored.label(),
                        null, null,
                        v == null ? null : String.join("; ", v.failedChecks()),
                        v == null ? null : v.reason(), turn.user(), r.answer(),
                        r.numTurns(), r.cacheReadTokens(), r.cacheWriteTokens(),
                        vr == null ? null : vr.passed(), vr == null ? null : vr.output(),
                        vr == null ? null : vr.latencyMs(),
                        turn.expect() == null ? null : turn.expect().category(),
                        toJson(r.retrieved()), joinOrNull(r.memoryFilesRead()),
                        read == null ? null : read.label(), null));

                thisSession.add(turn.user());
            }

            Agent.EndSessionResult m = client.endSession(userId, session.id());
            WriteCheck.Result wc = null;
            if (session.expectMemory() != null) {
                List<String> storeNow = client.storedFacts(userId);
                if (storeNow != null) {
                    wc = WriteCheck.evaluate(session.expectMemory(), storeNow);
                    log.info("[{}] {} {} write check: {}{}", variant, scenario.id(), session.id(), wc.label(),
                            wc.failures().isEmpty() ? "" : " " + wc.failures());
                }
            }
            // smart: tokens spent on consolidation; cc-mem: memory files Claude Code wrote (no extra tokens)
            String unindexed = joinOrNull(m.unindexed());
            if (unindexed != null) {
                log.warn("[{}] {} {}: memory files not in MEMORY.md, never loaded: {}", variant, scenario.id(),
                        session.id(), unindexed);
            }
            if (m.inputTokens() + m.outputTokens() > 0 || m.factsStored() > 0 || wc != null || unindexed != null) {
                store.save(new ResultStore.Event(runId, variant, scenario.id(), rep, s + 1, session.id(), null,
                        "memory", m.model(), m.inputTokens(), m.outputTokens(),
                        props.cost(m.model(), m.inputTokens(), m.outputTokens()), m.latencyMs(),
                        false, null, null, null, null, m.factsStored(), null, null, null, null,
                        wc == null ? null : wc.label(), wc == null ? null : joinOrNull(wc.failures()),
                        null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, unindexed));
            }
            earlierUserMessages.addAll(thisSession);
        }
    }

    static List<Scenario> loadScenarios(ObjectMapper mapper, String pattern) throws Exception {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources(pattern);
        List<Scenario> scenarios = new ArrayList<>();
        for (Resource r : resources) {
            try (InputStream in = r.getInputStream()) {
                scenarios.add(mapper.readValue(in, Scenario.class));
            }
        }
        scenarios.sort(Comparator.comparing(Scenario::id));
        if (scenarios.isEmpty()) {
            throw new IllegalStateException("No scenarios found at " + pattern);
        }
        return scenarios;
    }

    private void printReport(String runId) {
        StringBuilder sb = new StringBuilder("\n\n=== RESULTS run=").append(runId).append(" ===\n");
        String format = "%-8s %4s %7s %7s %6s %6s %5s %6s %6s %6s %6s %6s %7s %6s %7s %6s %7s %7s %10s %9s %9s %10s %9s %6s%n";
        sb.append(String.format(format, "variant", "reps", "scored", "pass%", "min%", "max%", "sd",
                "errors", "asked", "ctx%", "stale", "mem_f", "write_f", "read_f", "stale_f", "ans_f", "wr_chk", "verify",
                "chat_in", "chat_out", "mem_tok", "cost_usd", "avg_ms", "turns"));
        for (Map<String, Object> row : store.summary(runId)) {
            boolean hasStore = ((Number) row.get("store_checked")).longValue() > 0;
            Object writeChecks = ((Number) row.get("write_checks")).longValue() == 0 ? "-"
                    : row.get("write_pass") + "/" + row.get("write_checks");
            Object verifyCol = ((Number) row.get("verify_checks")).longValue() == 0 ? "-"
                    : row.get("verify_pass") + "/" + row.get("verify_checks");
            sb.append(String.format(format,
                    row.get("variant"), cell(row, "reps"), row.get("scored_turns"), cell(row, "pass_pct"),
                    cell(row, "min_pct"), cell(row, "max_pct"), cell(row, "sd_pct"),
                    row.get("judge_errors"), row.get("asked_known"),
                    cell(row, "ctx_pct"), row.get("stale_ctx"), row.get("mem_fail"),
                    hasStore ? row.get("write_fail") : "-", hasStore ? row.get("read_fail") : "-",
                    row.get("stale_fail"), row.get("ans_fail"), writeChecks, verifyCol,
                    row.get("chat_in"), row.get("chat_out"), row.get("memory_tokens"),
                    row.get("cost_usd"), row.get("avg_latency_ms"), cell(row, "avg_turns")));
        }
        sb.append("min/max/sd: pass% across repetitions. A gap between variants within that range is likely noise.\n");
        sb.append("ctx%: turns where memory put every needed fact in context. stale: turns whose context also "
                + "offered a superseded value as current.\n");
        sb.append("Failed turns: mem_f (a needed fact missing from context) = write_f (it was never stored) "
                + "+ read_f (stored, not retrieved); stale_f (facts there, plus a stale one); ans_f (clean context, "
                + "answer still wrong). wr_chk: end-of-session store checks passed. '-' = variant has no store.\n");
        sb.append("verify: change requests whose checks (hidden tests, conventions) passed in the agent's working copy.\n");

        List<Map<String, Object>> categories = store.byCategory(runId);
        if (!categories.isEmpty()) {
            Set<Object> catVariants = new TreeSet<>();
            Map<Object, Map<Object, Map<String, Object>>> byCat = new TreeMap<>();
            for (Map<String, Object> row : categories) {
                catVariants.add(row.get("variant"));
                byCat.computeIfAbsent(row.get("category"), k -> new HashMap<>()).put(row.get("variant"), row);
            }
            sb.append("\nPass% by category (passed/judged). Totals hide where variants differ:\n");
            sb.append(String.format("%-15s", "category"));
            catVariants.forEach(v -> sb.append(String.format("%16s", v)));
            sb.append('\n');
            byCat.forEach((cat, byVariant) -> {
                sb.append(String.format("%-15s", cat));
                catVariants.forEach(v -> {
                    Map<String, Object> c = byVariant.get(v);
                    sb.append(String.format("%16s", c == null ? "-"
                            : "%s (%s/%s)".formatted(c.get("pass_pct") == null ? "-" : c.get("pass_pct"),
                            c.get("passed"), c.get("judged"))));
                });
                sb.append('\n');
            });
        }

        List<Map<String, Object>> use = store.memoryUse(runId);
        if (!use.isEmpty()) {
            sb.append("\nClaude Code memory use (scored turns): offered = every needed fact was in a memory file; "
                    + "read = the agent opened the files that hold them\n");
            String f2 = "%-10s %9s %9s %9s %17s %19s%n";
            sb.append(String.format(f2, "variant", "measured", "offered", "read_all", "offered_not_read", "unindexed_sessions"));
            for (Map<String, Object> row : use) {
                sb.append(String.format(f2, row.get("variant"), row.get("measured"), row.get("offered"),
                        row.get("read_all"), row.get("offered_not_read"), row.get("unindexed_sessions")));
            }
        }

        sb.append("\nAvg input tokens per request, by session:\n");
        Map<Object, Map<Object, Object>> pivot = new TreeMap<>();
        Set<Object> variants = new TreeSet<>();
        for (Map<String, Object> row : store.inputTokensBySession(runId)) {
            pivot.computeIfAbsent(row.get("session_idx"), k -> new HashMap<>())
                    .put(row.get("variant"), row.get("avg_input_tokens"));
            variants.add(row.get("variant"));
        }
        sb.append(String.format("%-9s", "session"));
        variants.forEach(v -> sb.append(String.format("%10s", v)));
        sb.append('\n');
        pivot.forEach((session, byVariant) -> {
            sb.append(String.format("%-9s", session));
            variants.forEach(v -> sb.append(String.format("%10s", byVariant.getOrDefault(v, "-"))));
            sb.append('\n');
        });
        log.info(sb.toString());
    }

    /**
     * A change request passes only if its checks pass too. A failed check fails the turn even when the judge
     * errored; passing checks leave a judge error as unknown.
     */
    static Evaluator.Verdict withVerify(Evaluator.Verdict v, Agent.VerifyResult vr) {
        List<String> failed = new ArrayList<>(v.failedChecks());
        Boolean passed = v.passed();
        if (vr == null) {
            failed.add("verify:unsupported");
            passed = false;
        } else if (!vr.passed()) {
            vr.failedChecks().forEach(name -> failed.add("verify:" + name));
            passed = false;
        }
        return new Evaluator.Verdict(passed, v.askedForKnownInfo(), v.reason(), failed, v.judgeError());
    }

    private String toJson(List<String> items) {
        if (items == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(items);
        } catch (Exception e) {
            return null;
        }
    }

    private static String joinOrNull(List<String> items) {
        return items == null || items.isEmpty() ? null : String.join("; ", items);
    }

    /** "-" instead of "null" for values that don't exist yet, e.g. sd with a single repetition. */
    private static Object cell(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "-" : value;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
