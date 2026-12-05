package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates change-request scenarios before any agent runs (runner.check-answer-key=true). For every verify:
 * <ul>
 *   <li>at the session's base commit the checks must FAIL, or they don't test the change at all</li>
 *   <li>at the solution commit (restoreFrom) they must PASS, or the command or the restore list is wrong</li>
 * </ul>
 * Uses the same ReplayWorkspace as the Claude Code agent, so the commands run exactly as they will in a run.
 * No Claude calls are made.
 */
@Component
@ConditionalOnProperty(name = "runner.check-answer-key", havingValue = "true")
class AnswerKeyCheck implements CommandLineRunner, ExitCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(AnswerKeyCheck.class);

    private final RunnerProperties props;
    private final ObjectMapper mapper;
    private int exitCode = 0;

    AnswerKeyCheck(RunnerProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @Override
    public void run(String... args) throws Exception {
        RunnerProperties.ClaudeCode cc = props.claudeCode();
        Map<String, String> env = new HashMap<>(System.getenv());
        env.remove("ANTHROPIC_API_KEY");
        Path root = Path.of(cc.workDir()).resolve("answer-key-" + props.runId());
        Files.createDirectories(root);

        List<String> report = new ArrayList<>();
        int checked = 0;
        for (Scenario s : BenchmarkRunner.loadScenarios(mapper, props.scenarios())) {
            for (Scenario.Session session : s.sessions()) {
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() == null || turn.expect().verify() == null) {
                        continue;
                    }
                    Scenario.Verify v = turn.expect().verify();
                    String where = s.id() + " " + session.id();
                    if (session.checkout() == null) {
                        report.add("FAIL  " + where + ": verify needs the session to have a checkout");
                        exitCode = 1;
                        continue;
                    }
                    checked++;
                    ReplayWorkspace ws = new ReplayWorkspace(root.resolve(s.id() + "-" + session.id()),
                            cc.repo(), cc.hidePaths());
                    ws.init();

                    ws.checkout(session.checkout());
                    ReplayWorkspace.Result atBase = ws.verify(v, env, cc.timeout());
                    ws.checkout(v.restoreFrom());
                    ReplayWorkspace.Result atSolution = ws.verify(v, env, cc.timeout());

                    boolean ok = !atBase.passed() && atSolution.passed();
                    report.add("%s  %s: base %s, solution %s".formatted(ok ? "OK  " : "FAIL", where,
                            atBase.passed() ? "passes (checks don't test the change)" : "fails " + atBase.failedChecks(),
                            atSolution.passed() ? "passes" : "fails " + atSolution.failedChecks()));
                    if (!ok) {
                        exitCode = 1;
                        log.warn("{} at solution:\n{}", where, atSolution.output());
                    }
                }
            }
        }
        if (checked == 0) {
            report.add("No verify turns found at " + props.scenarios());
            exitCode = 1;
        }
        log.info("\n\n=== ANSWER KEY ({} change request(s)) ===\n{}\n", checked, String.join("\n", report));
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
