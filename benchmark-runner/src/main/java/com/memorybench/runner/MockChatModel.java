package com.memorybench.runner;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Stand-in judge under the {@code mock} profile. Passes any non-empty answer, and fails on purpose
 * (every attempt) for questions containing {@code mock.judge-fail-on}, so the judge-error path runs too.
 */
@Component
@Profile("mock")
class MockChatModel implements ChatModel {

    private final String failOn;

    MockChatModel(@Value("${mock.judge-fail-on:}") String failOn) {
        this.failOn = failOn;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        String content = prompt.getInstructions().stream().map(Message::getText).reduce("", String::concat);
        String question = between(content, "CURRENT QUESTION:\n", "\n\nA CORRECT ANSWER MUST:");
        String answer = between(content, "ANSWER:\n", null);

        if (!failOn.isBlank() && question.contains(failOn)) {
            throw new IllegalStateException("mock judge outage");
        }
        boolean pass = !answer.isBlank();
        String output = "{\"pass\": %s, \"askedForKnownInfo\": false, \"reason\": \"mock judge\"}".formatted(pass);

        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(output))))
                .metadata(ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(content.length() / 4, output.length() / 4)).build())
                .build();
    }

    private static String between(String text, String start, String end) {
        int s = text.indexOf(start);
        if (s < 0) {
            return "";
        }
        s += start.length();
        int e = end == null ? text.length() : text.indexOf(end, s);
        return text.substring(s, e < 0 ? text.length() : e).strip();
    }
}
