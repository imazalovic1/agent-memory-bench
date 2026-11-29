package com.memorybench.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stand-in for Claude under the {@code mock} profile, for testing the plumbing end-to-end without API spend.
 * Answers echo the earlier user messages and remembered facts the agent can see, so recall only
 * succeeds when the information really is in context. Token counts are estimated at ~4 chars per token.
 */
@Component
@Profile("mock")
class MockChatModel implements ChatModel {

    private static final String FACTS_HEADER = "from previous sessions:\n";

    private final ObjectMapper mapper;

    MockChatModel(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();
        String system = messages.stream().filter(SystemMessage.class::isInstance)
                .map(Message::getText).reduce("", String::concat);

        String output = system.contains("long-term memory of an AI assistant")
                ? extractFacts(lastUserText(messages))
                : answer(system, messages);

        int input = messages.stream().mapToInt(m -> tokens(m.getText())).sum();
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(output))))
                .metadata(ChatResponseMetadata.builder().usage(new DefaultUsage(input, tokens(output))).build())
                .build();
    }

    /** Everything the agent was told before the current message: earlier user turns plus injected facts. */
    private String answer(String system, List<Message> messages) {
        List<String> seen = new ArrayList<>();
        int facts = system.indexOf(FACTS_HEADER);
        if (facts >= 0) {
            seen.add(system.substring(facts + FACTS_HEADER.length()));
        }
        List<Message> users = messages.stream().filter(UserMessage.class::isInstance).toList();
        // the last user message is the current question; echoing it would let it satisfy its own checks
        users.subList(0, Math.max(0, users.size() - 1)).forEach(m -> seen.add(m.getText()));
        return "[mock answer] Context I can see:\n" + (seen.isEmpty() ? "(nothing)" : String.join("\n", seen));
    }

    /** Keeps every existing fact and adds each user message from the transcript as a new one. */
    private String extractFacts(String content) {
        try {
            int factsStart = content.indexOf("CURRENT FACTS:\n") + "CURRENT FACTS:\n".length();
            int transcriptStart = content.indexOf("\n\nTRANSCRIPT:\n");
            Set<String> facts = new LinkedHashSet<>(mapper.readValue(
                    content.substring(factsStart, transcriptStart), new TypeReference<List<String>>() { }));
            for (String entry : content.substring(transcriptStart + "\n\nTRANSCRIPT:\n".length()).split("\n\n")) {
                if (entry.startsWith("USER: ")) {
                    facts.add(entry.substring("USER: ".length()).strip());
                }
            }
            return mapper.writeValueAsString(Map.of("facts", facts));
        } catch (Exception e) {
            throw new IllegalStateException("mock extraction could not read its prompt", e);
        }
    }

    private static String lastUserText(List<Message> messages) {
        return messages.stream().filter(UserMessage.class::isInstance)
                .reduce((a, b) -> b).map(Message::getText).orElse("");
    }

    private static int tokens(String text) {
        return text == null ? 0 : Math.max(1, text.length() / 4);
    }
}
