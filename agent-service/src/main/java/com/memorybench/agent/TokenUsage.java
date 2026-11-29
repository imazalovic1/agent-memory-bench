package com.memorybench.agent;

import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

/** Token counts as reported by the Anthropic API in the response's usage block. */
record TokenUsage(int input, int output) {

    static TokenUsage of(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return new TokenUsage(0, 0);
        }
        Usage usage = response.getMetadata().getUsage();
        if (usage == null) {
            return new TokenUsage(0, 0);
        }
        return new TokenUsage(nz(usage.getPromptTokens()), nz(usage.getCompletionTokens()));
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }
}
