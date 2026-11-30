package com.memorybench.runner;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Thin HTTP client for one agent variant. */
class AgentClient {

    record ChatResult(String answer, String mode, String model, int inputTokens, int outputTokens,
                      long latencyMs, int retrievedFacts, List<String> memoryContext) {
    }

    record EndSessionResult(String mode, String model, int inputTokens, int outputTokens,
                            long latencyMs, int factsStored) {
    }

    private final RestClient http;

    AgentClient(RestClient.Builder builder, String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofMinutes(3));   // long answers with code take a while
        this.http = builder.clone().baseUrl(baseUrl).requestFactory(factory).build();
    }

    ChatResult chat(String userId, String sessionId, String message) {
        return http.post().uri("/api/chat")
                .body(Map.of("userId", userId, "sessionId", sessionId, "message", message))
                .retrieve()
                .body(ChatResult.class);
    }

    EndSessionResult endSession(String userId, String sessionId) {
        return http.post().uri("/api/sessions/end")
                .body(Map.of("userId", userId, "sessionId", sessionId))
                .retrieve()
                .body(EndSessionResult.class);
    }

    void forget(String userId) {
        http.delete().uri("/api/users/{id}", userId).retrieve().toBodilessEntity();
    }
}
