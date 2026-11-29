package com.memorybench.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Long-term memory for SMART mode: a small set of consolidated facts per user, stored as
 * vectors in pgvector. Retrieval injects only the facts relevant to the current message.
 */
@Component
class LongTermMemory {

    private static final Logger log = LoggerFactory.getLogger(LongTermMemory.class);

    private static final String EXTRACTION_PROMPT = """
            You maintain the long-term memory of an AI assistant.
            You receive the CURRENT list of remembered facts and the TRANSCRIPT of the latest session.
            Return the UPDATED list of facts.

            Rules:
            - Keep only durable facts useful in future sessions: who the user is, project, stack,
              conventions, decisions, preferences, constraints.
            - One short, self-contained statement per fact (it will be retrieved on its own).
            - If the transcript changes or contradicts an existing fact, REPLACE the old fact.
            - Drop small talk, one-off questions and anything already covered.
            - Never invent facts.

            Respond with JSON only, no prose, no code fences:
            {"facts": ["...", "..."]}
            """;

    private final VectorStore vectorStore;
    private final JdbcTemplate jdbc;
    private final ChatClient extractionClient;
    private final ObjectMapper mapper;
    private final AgentProperties props;
    private final TransactionTemplate tx;

    LongTermMemory(VectorStore vectorStore,
                   JdbcTemplate jdbc,
                   @Qualifier("extractionChatClient") ChatClient extractionClient,
                   ObjectMapper mapper,
                   AgentProperties props,
                   TransactionTemplate tx) {
        this.vectorStore = vectorStore;
        this.jdbc = jdbc;
        this.extractionClient = extractionClient;
        this.mapper = mapper;
        this.props = props;
        this.tx = tx;
    }

    List<String> retrieve(String userId, String query) {
        // userId is validated against Dtos.ID_PATTERN, so it is safe inside the filter expression
        SearchRequest request = SearchRequest.builder()
                .query(query)
                .topK(props.topK())
                .filterExpression("userId == '" + userId + "'")
                .build();
        List<Document> docs = vectorStore.similaritySearch(request);
        return docs == null ? List.of() : docs.stream().map(Document::getText).toList();
    }

    List<String> allFacts(String userId) {
        return jdbc.queryForList(
                "SELECT content FROM vector_store WHERE metadata->>'userId' = ? ORDER BY content",
                String.class, userId);
    }

    /** Extract + consolidate facts from a finished session. Returns the token cost of doing so. */
    Dtos.EndSessionResult consolidate(String userId, List<Message> sessionMessages) {
        List<String> existing = allFacts(userId);
        String transcript = sessionMessages.stream()
                .map(m -> m.getMessageType().name() + ": " + m.getText())
                .collect(Collectors.joining("\n\n"));

        String userContent = "CURRENT FACTS:\n" + toJson(existing) + "\n\nTRANSCRIPT:\n" + transcript;

        long t0 = System.nanoTime();
        ChatResponse response = extractionClient.prompt()
                .system(EXTRACTION_PROMPT)
                .user(userContent)
                // room for adaptive thinking (on by default on Haiku 5.5) plus the JSON
                .options(AnthropicChatOptions.builder().model(props.memoryModel()).maxTokens(4096).build())
                .call()
                .chatResponse();
        long latencyMs = (System.nanoTime() - t0) / 1_000_000;
        if (ResponseText.truncated(response)) {
            log.warn("Fact extraction for {} hit max-tokens; the JSON may be cut off", userId);
        }

        List<String> facts = parseFacts(mapper, ResponseText.of(response), existing);

        // Replace atomically: if embedding or insert fails, the delete rolls back and old facts survive.
        // PgVectorStore writes through the same DataSource, so it joins this transaction.
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM vector_store WHERE metadata->>'userId' = ?", userId);
            if (!facts.isEmpty()) {
                List<Document> docs = facts.stream()
                        .map(f -> new Document(f, Map.of("userId", userId)))
                        .toList();
                vectorStore.add(docs);
            }
        });

        TokenUsage usage = TokenUsage.of(response);
        log.info("Consolidated memory for {}: {} facts ({} in / {} out tokens)",
                userId, facts.size(), usage.input(), usage.output());
        return new Dtos.EndSessionResult(MemoryMode.SMART, props.memoryModel(),
                usage.input(), usage.output(), latencyMs, facts.size());
    }

    void forget(String userId) {
        jdbc.update("DELETE FROM vector_store WHERE metadata->>'userId' = ?", userId);
    }

    static List<String> parseFacts(ObjectMapper mapper, String raw, List<String> fallback) {
        try {
            String json = raw.strip();
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start >= 0 && end > start) {
                json = json.substring(start, end + 1);
            }
            JsonNode node = mapper.readTree(json).path("facts");
            List<String> facts = new ArrayList<>();
            node.forEach(n -> {
                String f = n.asText().strip();
                if (!f.isEmpty()) {
                    facts.add(f);
                }
            });
            if (facts.isEmpty() && !fallback.isEmpty()) {
                // An empty list almost always means a bad response, not "forget everything"
                log.warn("Extraction returned no facts, keeping previous memory ({} facts)", fallback.size());
                return fallback;
            }
            return facts;
        } catch (Exception e) {
            // Never wipe memory because of one malformed model response
            log.warn("Could not parse extracted facts, keeping previous memory: {}", e.getMessage());
            return fallback;
        }
    }

    private String toJson(List<String> facts) {
        try {
            return mapper.writeValueAsString(facts);
        } catch (Exception e) {
            return facts.toString();
        }
    }
}
