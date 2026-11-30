package com.memorybench.runner;

import java.util.List;

/**
 * A multi-session conversation with one simulated user. Turns without {@code expect}
 * are setup turns (they feed information) and are not scored.
 */
public record Scenario(String id, String description, List<Session> sessions, String memoryFixture) {

    // memoryFixture: folder under classpath cc-fixtures/ whose CLAUDE.md and memory/ seed Claude Code's
    // memory before the run (cc-mem only). Null means the run starts with empty memory.

    public record Session(String id, String note, List<Turn> turns) {
    }

    public record Turn(String user, Expect expect) {
    }

    /**
     * Deterministic checks are case-insensitive regexes run against the answer.
     *
     * @param allOf  every pattern must match
     * @param anyOf  at least one pattern must match
     * @param noneOf        no pattern may match (catches stale / forgotten / hallucinated facts)
     * @param judge         what a correct answer looks like, evaluated by the LLM judge
     * @param requiredFacts one regex per fact the answer needs, matched against the agent's memory context
     *                      (not the answer) to score context completeness. Patterns must fit both the
     *                      user's own words and the paraphrased facts smart memory stores.
     */
    public record Expect(List<String> allOf, List<String> anyOf, List<String> noneOf, String judge,
                         List<String> requiredFacts) {
    }
}
