package com.memorybench.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param mode         which memory variant this instance runs (one image, three Deployments)
 * @param chatModel    model that answers the user (reported back so the runner can price it)
 * @param memoryModel  cheap model used for fact extraction in SMART mode
 * @param topK         how many long-term facts are injected per request in SMART mode
 * @param fullHistoryMaxMessages hard cap for FULL mode so a runaway test can't blow the context window
 */
@ConfigurationProperties(prefix = "agent")
public record AgentProperties(
        MemoryMode mode,
        String chatModel,
        String memoryModel,
        int topK,
        int fullHistoryMaxMessages,
        String systemPrompt
) {
}
