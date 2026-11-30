package com.memorybench.runner;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Map;

/** Thin HTTP client for one agent-service variant (none / full / smart). */
class HttpAgent implements Agent {

    private final RestClient http;

    HttpAgent(RestClient.Builder builder, String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofMinutes(3));   // long answers with code take a while
        this.http = builder.clone().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public void start(String userId, Scenario scenario) {
        http.delete().uri("/api/users/{id}", userId).retrieve().toBodilessEntity();
    }

    @Override
    public ChatResult chat(String userId, String sessionId, String message) {
        // Fields agent-service doesn't send (numTurns, cache tokens, costUsd) deserialize as null
        return http.post().uri("/api/chat")
                .body(Map.of("userId", userId, "sessionId", sessionId, "message", message))
                .retrieve()
                .body(ChatResult.class);
    }

    @Override
    public EndSessionResult endSession(String userId, String sessionId) {
        return http.post().uri("/api/sessions/end")
                .body(Map.of("userId", userId, "sessionId", sessionId))
                .retrieve()
                .body(EndSessionResult.class);
    }
}
