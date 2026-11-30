package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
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
        List<Scenario> scenarios = loadScenarios();
        log.info("Run {}: {} scenario(s) x {} variant(s) x {} repetition(s)",
                runId, scenarios.size(), props.agents().size(), props.repetitions());

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            props.agents().forEach((variant, url) -> futures.add(pool.submit(() -> {
                AgentClient client = new AgentClient(restClientBuilder, url);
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

    private void runScenario(String runId, String variant, AgentClient client, Scenario scenario, int rep) {
        // Unique user per run/variant/scenario/repetition: runs never see each other's memory
        String userId = "%s.%s.%s.r%d".formatted(runId, variant, scenario.id(), rep);
        client.forget(userId);
        log.info("[{}] {} rep {} starting as {}", variant, scenario.id(), rep, userId);

        List<String> earlierUserMessages = new ArrayList<>();   // ground truth for the judge

        for (int s = 0; s < scenario.sessions().size(); s++) {
            Scenario.Session session = scenario.sessions().get(s);
            List<String> thisSession = new ArrayList<>();

            for (int t = 0; t < session.turns().size(); t++) {
                Scenario.Turn turn = session.turns().get(t);
                AgentClient.ChatResult r = client.chat(userId, session.id(), turn.user());

                Evaluator.Verdict v = null;
                ContextCompleteness.Result ctx = null;
                if (turn.expect() != null) {
                    List<String> context = new ArrayList<>(earlierUserMessages);
                    context.addAll(thisSession);
                    v = evaluator.evaluate(turn.expect(), turn.user(), r.answer(), context);
                    if (turn.expect().requiredFacts() != null && !turn.expect().requiredFacts().isEmpty()) {
                        ctx = ContextCompleteness.evaluate(turn.expect().requiredFacts(), r.memoryContext());
                    }
                    String outcome = v.passed() == null ? "JUDGE_ERROR" : v.passed() ? "PASS" : "FAIL";
                    log.info("[{}] {} {} turn {}: {} {} ctx={}{}", variant, scenario.id(), session.id(), t,
                            outcome, v.failedChecks(), ctx == null ? "-" : ctx.label(),
                            ctx == null || ctx.missingFacts().isEmpty() ? "" : " missing=" + ctx.missingFacts());
                }

                store.save(new ResultStore.Event(runId, variant, scenario.id(), rep, s + 1, session.id(), t,
                        "chat", r.model(), r.inputTokens(), r.outputTokens(),
                        props.cost(r.model(), r.inputTokens(), r.outputTokens()), r.latencyMs(),
                        v != null, v == null ? null : v.passed(), v == null ? null : v.askedForKnownInfo(),
                        v == null ? null : v.judgeError(), r.retrievedFacts(), null,
                        ctx == null ? null : ctx.label(),
                        ctx == null || ctx.missingFacts().isEmpty() ? null : String.join("; ", ctx.missingFacts()),
                        v == null ? null : String.join("; ", v.failedChecks()),
                        v == null ? null : v.reason(), turn.user(), r.answer()));

                thisSession.add(turn.user());
            }

            AgentClient.EndSessionResult m = client.endSession(userId, session.id());
            if (m.inputTokens() + m.outputTokens() > 0) {
                store.save(new ResultStore.Event(runId, variant, scenario.id(), rep, s + 1, session.id(), null,
                        "memory", m.model(), m.inputTokens(), m.outputTokens(),
                        props.cost(m.model(), m.inputTokens(), m.outputTokens()), m.latencyMs(),
                        false, null, null, null, null, m.factsStored(), null, null, null, null, null, null));
            }
            earlierUserMessages.addAll(thisSession);
        }
    }

    private List<Scenario> loadScenarios() throws Exception {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources(props.scenarios());
        List<Scenario> scenarios = new ArrayList<>();
        for (Resource r : resources) {
            try (InputStream in = r.getInputStream()) {
                scenarios.add(mapper.readValue(in, Scenario.class));
            }
        }
        scenarios.sort(Comparator.comparing(Scenario::id));
        if (scenarios.isEmpty()) {
            throw new IllegalStateException("No scenarios found at " + props.scenarios());
        }
        return scenarios;
    }

    private void printReport(String runId) {
        StringBuilder sb = new StringBuilder("\n\n=== RESULTS run=").append(runId).append(" ===\n");
        String format = "%-7s %4s %7s %7s %6s %6s %5s %6s %6s %8s %6s %6s %10s %9s %9s %10s %9s%n";
        sb.append(String.format(format, "variant", "reps", "scored", "pass%", "min%", "max%", "sd",
                "errors", "asked", "ctx%", "mem_f", "ans_f", "chat_in", "chat_out", "mem_tok", "cost_usd", "avg_ms"));
        for (Map<String, Object> row : store.summary(runId)) {
            sb.append(String.format(format,
                    row.get("variant"), cell(row, "reps"), row.get("scored_turns"), cell(row, "pass_pct"),
                    cell(row, "min_pct"), cell(row, "max_pct"), cell(row, "sd_pct"),
                    row.get("judge_errors"), row.get("asked_known"),
                    cell(row, "ctx_pct"), row.get("mem_fail"), row.get("ans_fail"),
                    row.get("chat_in"), row.get("chat_out"), row.get("memory_tokens"),
                    row.get("cost_usd"), row.get("avg_latency_ms")));
        }
        sb.append("min/max/sd: pass% across repetitions. A gap between variants within that range is likely noise.\n");
        sb.append("ctx%: turns where memory put every needed fact in context. Failed turns split into "
                + "mem_f (facts missing from context) and ans_f (facts there, answer still wrong).\n");

        sb.append("\nAvg input tokens per request, by session:\n");
        Map<Object, Map<Object, Object>> pivot = new TreeMap<>();
        Set<Object> variants = new TreeSet<>();
        for (Map<String, Object> row : store.inputTokensBySession(runId)) {
            pivot.computeIfAbsent(row.get("session_idx"), k -> new HashMap<>())
                    .put(row.get("variant"), row.get("avg_input_tokens"));
            variants.add(row.get("variant"));
        }
        sb.append(String.format("%-8s", "session"));
        variants.forEach(v -> sb.append(String.format("%10s", v)));
        sb.append('\n');
        pivot.forEach((session, byVariant) -> {
            sb.append(String.format("%-8s", session));
            variants.forEach(v -> sb.append(String.format("%10s", byVariant.getOrDefault(v, "-"))));
            sb.append('\n');
        });
        log.info(sb.toString());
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
