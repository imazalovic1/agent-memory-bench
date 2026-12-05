package com.memorybench.runner;

import java.util.List;

/**
 * A multi-session conversation with one simulated user. Turns without {@code expect}
 * are setup turns (they feed information) and are not scored.
 */
public record Scenario(String id, String description, List<Session> sessions, String memoryFixture) {

    // memoryFixture: folder under classpath cc-fixtures/ whose CLAUDE.md and memory/ seed Claude Code's
    // memory before the run (cc-mem only). Null means the run starts with empty memory.

    /**
     * @param expectMemory optional write-stage check, run against the agent's store after the session ends
     * @param checkout     change-request replay: reset the working copy to this commit of the repo before the
     *                     session starts (Claude Code agents only). The working copy holds only this commit's
     *                     ancestors, so later commits, including the real solution, aren't reachable.
     */
    public record Session(String id, String note, List<Turn> turns, ExpectMemory expectMemory, String checkout) {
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
     * @param staleFacts    one regex per superseded fact. If one matches an entry in the memory context, the
     *                      turn is CONFLICTED instead of COMPLETE: memory still offers the old value as current.
     * @param verify        change request: after the turn, run commands in the agent's working copy and grade
     *                      the outcome (hidden tests, conventions) instead of only the answer text
     * @param category      what memory has to do for this turn, for per-category pass rates (see CATEGORIES)
     */
    public record Expect(List<String> allOf, List<String> anyOf, List<String> noneOf, String judge,
                         List<String> requiredFacts, List<String> staleFacts, Verify verify, String category) {
    }

    /**
     * control: same-session sanity check. recall: one fact from an earlier session. combine: facts from several
     * sessions together. update: a fact that changed, current value needed. history: the value before a change.
     * procedural: apply a rule or convention while doing a task. abstention: never told, must say so instead of
     * inventing. baseline: a task that needs no memory (change-request control).
     */
    public static final java.util.Set<String> CATEGORIES = java.util.Set.of(
            "control", "recall", "combine", "update", "history", "procedural", "abstention", "baseline");

    /**
     * @param restoreFrom    commit to copy the hidden files from, usually the real solution of the change request
     * @param restore        repo-relative paths copied in before the checks (the tests the solution added) and
     *                       removed again afterwards
     * @param checks         shell commands run in the working copy, in order; each must exit 0
     * @param timeoutSeconds per command; default is the Claude Code call timeout
     */
    public record Verify(String restoreFrom, List<String> restore, List<Check> checks, Integer timeoutSeconds) {
    }

    /** @param command run with /bin/sh -c in the working copy, with the runner's environment */
    public record Check(String name, String command) {
    }

    /**
     * @param contains each pattern must match at least one stored fact
     * @param absent   no stored fact may match (stale values, small talk that should not have been kept)
     */
    public record ExpectMemory(List<String> contains, List<String> absent) {
    }
}
