package com.memorybench.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ResponseTextTest {

    private static Generation gen(String text) {
        return new Generation(new AssistantMessage(text));
    }

    private static Generation gen(String text, String finishReason) {
        return new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason(finishReason).build());
    }

    @Test
    void skipsEmptyThinkingGenerationLikeClaude55() {
        // What Spring AI 1.1.8 returns for Sonnet 5.5: thinking block (empty text) first, then the answer
        var response = new ChatResponse(List.of(gen(""), gen("Use RestClient with X-Tenant-Id: acme-eu.")));
        assertThat(ResponseText.of(response)).isEqualTo("Use RestClient with X-Tenant-Id: acme-eu.");
    }

    @Test
    void joinsSeveralTextParts() {
        var response = new ChatResponse(List.of(gen("Part one."), gen(""), gen("Part two.")));
        assertThat(ResponseText.of(response)).isEqualTo("Part one.\nPart two.");
    }

    @Test
    void nullAndEmptyResponsesGiveEmptyText() {
        assertThat(ResponseText.of(null)).isEmpty();
        assertThat(ResponseText.of(new ChatResponse(List.of()))).isEmpty();
    }

    @Test
    void detectsMaxTokensTruncation() {
        assertThat(ResponseText.truncated(new ChatResponse(List.of(gen("", "max_tokens"))))).isTrue();
        assertThat(ResponseText.truncated(new ChatResponse(List.of(gen("ok", "end_turn"))))).isFalse();
        assertThat(ResponseText.truncated(new ChatResponse(List.of(gen("ok"))))).isFalse();
    }
}
