package com.memorybench.agent;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.util.List;

public final class Dtos {

    private Dtos() {
    }

    /** IDs are restricted so they are safe inside a vector-store filter expression. */
    static final String ID_PATTERN = "^[A-Za-z0-9_.:-]{1,120}$";

    public record ChatRequest(
            @NotBlank @Pattern(regexp = ID_PATTERN) String userId,
            @NotBlank @Pattern(regexp = ID_PATTERN) String sessionId,
            @NotBlank String message
    ) {
    }

    public record ChatResult(
            String answer,
            MemoryMode mode,
            String model,
            int inputTokens,
            int outputTokens,
            long latencyMs,
            int retrievedFacts,
            /* injected facts + loaded history, i.e. what memory gave the model this turn */
            List<String> memoryContext,
            /* SMART: the long-term facts retrieval picked for this turn (a trace for diagnosis) */
            List<String> retrieved
    ) {
    }

    public record EndSessionRequest(
            @NotBlank @Pattern(regexp = ID_PATTERN) String userId,
            @NotBlank @Pattern(regexp = ID_PATTERN) String sessionId
    ) {
    }

    /** Cost of maintaining memory (SMART only). Counted honestly as part of the agent's spend. */
    public record EndSessionResult(
            MemoryMode mode,
            String model,
            int inputTokens,
            int outputTokens,
            long latencyMs,
            int factsStored
    ) {
        static EndSessionResult noop(MemoryMode mode) {
            return new EndSessionResult(mode, null, 0, 0, 0, 0);
        }
    }

    /** mode tells the caller whether facts is a real store (SMART) or always empty. */
    public record FactsView(String userId, MemoryMode mode, List<String> facts) {
    }
}
