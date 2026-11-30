package com.memorybench.runner;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

/**
 * @param agents       variant name -> base URL, e.g. none -> http://agent-none:8080
 * @param scenarios    Spring resource pattern for scenario files
 * @param repetitions  how many times each scenario runs per variant (LLMs are non-deterministic)
 * @param judge        LLM-as-judge settings
 * @param pricing      model id -> USD per million tokens
 * @param claudeCode   settings for variants whose URL is claude-code:mem / claude-code:nomem
 */
@ConfigurationProperties(prefix = "runner")
public record RunnerProperties(
        String runId,
        Map<String, String> agents,
        String scenarios,
        int repetitions,
        Judge judge,
        Map<String, Price> pricing,
        ClaudeCode claudeCode
) {
    public record Judge(boolean enabled, String model) {
    }

    /**
     * @param binary                the claude CLI
     * @param repo                  git repo the agent works in; each run gets its own worktree of HEAD
     * @param workDir               where worktrees and per-run memory folders are created
     * @param model                 --model for every call
     * @param effort                --effort for every call
     * @param maxBudgetUsdPerTurn   --max-budget-usd for every call, a guard against runaway sessions
     * @param timeout               a call that takes longer is killed
     * @param hidePaths             repo paths deleted from every worktree (both arms) so the agent can't read
     *                              the answer key: memory fixtures, scenarios, their tests
     * @param allowedTools          pre-approved tool rules (both arms): read-only commands a user would approve,
     *                              so the no-memory arm can investigate the machine instead of being refused
     * @param disallowedTools       deny rules (both arms), e.g. credential files
     */
    public record ClaudeCode(String binary, String repo, String workDir, String model, String effort,
                             double maxBudgetUsdPerTurn, java.time.Duration timeout, List<String> hidePaths,
                             List<String> allowedTools, List<String> disallowedTools) {
    }

    public record Price(double inputPerMtok, double outputPerMtok) {
    }

    public double cost(String model, int inputTokens, int outputTokens) {
        if (model == null || pricing == null || !pricing.containsKey(model)) {
            return 0.0;
        }
        Price p = pricing.get(model);
        return (inputTokens * p.inputPerMtok() + outputTokens * p.outputPerMtok()) / 1_000_000.0;
    }
}
