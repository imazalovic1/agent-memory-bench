package com.memorybench.agent;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The answer text of a response. Claude 5.5 models think by default, and Spring AI turns every content block
 * into its own generation, so the first one is often a thinking block with empty text (thinking display is
 * "omitted" by default). Reading only {@code getResult()} would return "".
 */
final class ResponseText {

    private ResponseText() {
    }

    static String of(ChatResponse response) {
        if (response == null || response.getResults() == null) {
            return "";
        }
        return response.getResults().stream()
                .map(Generation::getOutput)
                .filter(Objects::nonNull)
                .map(m -> m.getText())
                .filter(t -> t != null && !t.isBlank())
                .collect(Collectors.joining("\n"));
    }

    /** True if the model stopped because it ran out of max-tokens (the answer is cut off). */
    static boolean truncated(ChatResponse response) {
        return response != null && response.getResults() != null && response.getResults().stream()
                .map(g -> g.getMetadata() == null ? null : g.getMetadata().getFinishReason())
                .anyMatch(r -> r != null && r.equalsIgnoreCase("max_tokens"));
    }
}
