package com.memorybench.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class AgentConfig {

    /**
     * Conversation memory stored in Postgres. The window is large on purpose:
     * how much history is used is decided by the conversation ID scope (see AgentService),
     * not by truncation — truncation would hide the real cost of naive memory.
     */
    @Bean
    ChatMemory chatMemory(JdbcChatMemoryRepository repository, AgentProperties props) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(repository)
                .maxMessages(props.fullHistoryMaxMessages())
                .build();
    }

    /** Answers the user. History is attached by the memory advisor. */
    @Bean
    ChatClient agentChatClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
    }

    /** Plain client (no memory advisor) for fact extraction in SMART mode. */
    @Bean
    ChatClient extractionChatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}
