package com.memorybench.agent;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Service
class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;
    private final LongTermMemory longTermMemory;
    private final JdbcTemplate jdbc;
    private final AgentProperties props;

    private final Counter inputTokens;
    private final Counter outputTokens;
    private final Counter memoryInputTokens;
    private final Counter memoryOutputTokens;
    private final Timer latency;

    AgentService(@Qualifier("agentChatClient") ChatClient chatClient,
                 ChatMemory chatMemory,
                 LongTermMemory longTermMemory,
                 JdbcTemplate jdbc,
                 AgentProperties props,
                 MeterRegistry registry) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
        this.longTermMemory = longTermMemory;
        this.jdbc = jdbc;
        this.props = props;

        String mode = props.mode().name().toLowerCase();
        this.inputTokens = tokenCounter(registry, mode, "chat", "input");
        this.outputTokens = tokenCounter(registry, mode, "chat", "output");
        this.memoryInputTokens = tokenCounter(registry, mode, "memory", "input");
        this.memoryOutputTokens = tokenCounter(registry, mode, "memory", "output");
        this.latency = Timer.builder("agent.chat.latency").tag("mode", mode).register(registry);
    }

    Dtos.ChatResult chat(Dtos.ChatRequest req) {
        String systemPrompt = props.systemPrompt();
        List<String> facts = List.of();

        if (props.mode() == MemoryMode.SMART) {
            facts = longTermMemory.retrieve(req.userId(), req.message());
            if (!facts.isEmpty()) {
                systemPrompt += "\n\nWhat you know about this user and their project from previous sessions:\n- "
                        + String.join("\n- ", facts);
            }
        }

        String conversationId = conversationId(req.userId(), req.sessionId());
        String finalSystemPrompt = systemPrompt;

        // Everything memory puts in front of the model for this turn: injected facts + the history the
        // memory advisor will add. The runner checks it for the facts the answer needs (context completeness).
        List<String> memoryContext = new ArrayList<>(facts);
        chatMemory.get(conversationId).forEach(m -> memoryContext.add(m.getText()));

        long t0 = System.nanoTime();
        ChatResponse response = chatClient.prompt()
                .system(finalSystemPrompt)
                .user(req.message())
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .chatResponse();
        long latencyMs = (System.nanoTime() - t0) / 1_000_000;

        TokenUsage usage = TokenUsage.of(response);
        inputTokens.increment(usage.input());
        outputTokens.increment(usage.output());
        latency.record(Duration.ofMillis(latencyMs));
        if (ResponseText.truncated(response)) {
            log.warn("Answer for {} hit max-tokens ({} output tokens) and is cut off", conversationId, usage.output());
        }

        return new Dtos.ChatResult(
                ResponseText.of(response),
                props.mode(),
                props.chatModel(),
                usage.input(),
                usage.output(),
                latencyMs,
                facts.size(),
                memoryContext,
                facts);
    }

    Dtos.EndSessionResult endSession(Dtos.EndSessionRequest req) {
        if (props.mode() != MemoryMode.SMART) {
            return Dtos.EndSessionResult.noop(props.mode());
        }
        var messages = chatMemory.get(conversationId(req.userId(), req.sessionId()));
        if (messages.isEmpty()) {
            return Dtos.EndSessionResult.noop(props.mode());
        }
        Dtos.EndSessionResult result = longTermMemory.consolidate(req.userId(), messages);
        memoryInputTokens.increment(result.inputTokens());
        memoryOutputTokens.increment(result.outputTokens());
        return result;
    }

    Dtos.FactsView facts(String userId) {
        return new Dtos.FactsView(userId, props.mode(), longTermMemory.allFacts(userId));
    }

    /** Wipes everything this agent remembers about a user (used by the runner before each run). */
    void forget(String userId) {
        jdbc.update("DELETE FROM spring_ai_chat_memory WHERE conversation_id = ? OR conversation_id LIKE ?",
                userId, userId + ":%");
        longTermMemory.forget(userId);
    }

    /**
     * The heart of the experiment:
     * NONE and SMART keep history per session; FULL keeps one conversation across all sessions.
     */
    private String conversationId(String userId, String sessionId) {
        return props.mode() == MemoryMode.FULL ? userId : userId + ":" + sessionId;
    }

    private static Counter tokenCounter(MeterRegistry registry, String mode, String purpose, String direction) {
        return Counter.builder("agent.tokens")
                .tag("mode", mode)
                .tag("purpose", purpose)
                .tag("direction", direction)
                .register(registry);
    }
}
