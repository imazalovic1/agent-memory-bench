package com.memorybench.runner;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * @param agents       variant name -> base URL, e.g. none -> http://agent-none:8080
 * @param scenarios    Spring resource pattern for scenario files
 * @param repetitions  how many times each scenario runs per variant (LLMs are non-deterministic)
 * @param judge        LLM-as-judge settings
 * @param pricing      model id -> USD per million tokens
 */
@ConfigurationProperties(prefix = "runner")
public record RunnerProperties(
        String runId,
        Map<String, String> agents,
        String scenarios,
        int repetitions,
        Judge judge,
        Map<String, Price> pricing
) {
    public record Judge(boolean enabled, String model) {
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
