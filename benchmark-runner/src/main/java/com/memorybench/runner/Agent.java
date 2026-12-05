package com.memorybench.runner;

import java.util.List;

/**
 * One agent variant under test. {@link HttpAgent} drives the Spring AI agent-service over HTTP;
 * {@link ClaudeCodeAgent} drives the Claude Code CLI itself, with or without its memory.
 */
interface Agent {

    /**
     * @param memoryContext    what memory put in front of the model this turn (for context completeness)
     * @param numTurns         model round trips inside this one answer (Claude Code only; null otherwise)
     * @param cacheReadTokens  part of inputTokens served from the prompt cache (Claude Code only)
     * @param cacheWriteTokens part of inputTokens written to the prompt cache (Claude Code only)
     * @param costUsd          cost reported by the agent itself; null means "price it from the runner's table"
     * @param retrieved        smart: the long-term facts retrieval picked this turn (trace)
     * @param memoryFilesRead  cc-mem: memory topic files the agent opened with a tool this session (trace)
     * @param readContext      cc-mem: what the agent actually saw of its memory: CLAUDE.md, MEMORY.md, the topic
     *                         files it opened, plus this session's history. Null when not measured.
     */
    record ChatResult(String answer, String mode, String model, int inputTokens, int outputTokens,
                      long latencyMs, int retrievedFacts, List<String> memoryContext,
                      Integer numTurns, Integer cacheReadTokens, Integer cacheWriteTokens, Double costUsd,
                      List<String> retrieved, List<String> memoryFilesRead, List<String> readContext) {
    }

    /** @param unindexed cc-mem: memory files the MEMORY.md index doesn't point to, so they'd never be loaded */
    record EndSessionResult(String mode, String model, int inputTokens, int outputTokens,
                            long latencyMs, int factsStored, List<String> unindexed) {
    }

    /** Settings that change results (models, top-k, tool rules...), saved with every run for comparability. */
    default java.util.Map<String, Object> describe() {
        return java.util.Map.of();
    }

    /** Called before each scenario run: wipe whatever the agent remembers about this user, set up memory. */
    void start(String userId, Scenario scenario);

    ChatResult chat(String userId, String sessionId, String message);

    EndSessionResult endSession(String userId, String sessionId);

    /**
     * Everything in the agent's long-term store right now, one entry per fact or file, for write-stage checks.
     * Null when the variant has no store to inspect (none, full, cc-nomem).
     */
    default List<String> storedFacts(String userId) {
        return null;
    }

    /** Result of a change request's verify commands. */
    record VerifyResult(boolean passed, List<String> failedChecks, String output, long latencyMs) {
    }

    /** Called before the first turn of every session, e.g. to reset the working copy to the session's commit. */
    default void startSession(String userId, Scenario.Session session) {
    }

    /**
     * Runs a change request's checks in the agent's working copy. Null means the agent has no working copy
     * (the HTTP agents), and the turn fails with "verify:unsupported".
     */
    default VerifyResult verify(String userId, Scenario.Verify verify) {
        return null;
    }

    /** Called after each scenario run to release resources (worktrees etc.). */
    default void finish(String userId) {
    }
}
