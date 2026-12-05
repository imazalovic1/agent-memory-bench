package com.memorybench.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;

/**
 * Sends the same request to every configured agent in parallel, so the browser talks to one origin.
 * A failing agent becomes an {"error": ...} entry instead of failing the whole call.
 * <p>
 * Each agent gets its own user ID ({@code <userId>.<variant>}): the agents share one Postgres, and none and smart
 * both key history as {@code userId:sessionId}, so a shared ID would let them read each other's conversation.
 * The benchmark runner does the same by putting the variant into its user IDs.
 */
@Component
class AgentGateway {

    private final Map<String, RestClient> agents = new TreeMap<>();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    AgentGateway(DashboardProperties props, RestClient.Builder builder) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofMinutes(3));   // real answers with code take a while
        if (props.agents() != null) {
            props.agents().forEach((variant, url) -> {
                if (url != null && !url.isBlank()) {
                    agents.put(variant, builder.clone().baseUrl(url).requestFactory(factory).build());
                }
            });
        }
    }

    Map<String, Object> health() {
        return fanOut((variant, http) -> http.get().uri("/api/info").retrieve().body(JsonNode.class));
    }

    Map<String, Object> chat(String userId, String sessionId, String message) {
        return fanOut((variant, http) -> http.post().uri("/api/chat")
                .body(Map.of("userId", scoped(userId, variant), "sessionId", sessionId, "message", message))
                .retrieve().body(JsonNode.class));
    }

    Map<String, Object> endSession(String userId, String sessionId) {
        return fanOut((variant, http) -> http.post().uri("/api/sessions/end")
                .body(Map.of("userId", scoped(userId, variant), "sessionId", sessionId))
                .retrieve().body(JsonNode.class));
    }

    Map<String, Object> facts(String userId) {
        return fanOut((variant, http) -> http.get().uri("/api/users/{id}/facts", scoped(userId, variant))
                .retrieve().body(JsonNode.class));
    }

    Map<String, Object> forget(String userId) {
        return fanOut((variant, http) -> {
            http.delete().uri("/api/users/{id}", scoped(userId, variant)).retrieve().toBodilessEntity();
            return Map.of("forgotten", true);
        });
    }

    static String scoped(String userId, String variant) {
        return userId + "." + variant;
    }

    private Map<String, Object> fanOut(BiFunction<String, RestClient, Object> call) {
        Map<String, CompletableFuture<Object>> futures = new LinkedHashMap<>();
        agents.forEach((variant, http) -> futures.put(variant, CompletableFuture.supplyAsync(() -> {
            try {
                return call.apply(variant, http);
            } catch (Exception e) {
                return Map.of("error", describe(e));
            }
        }, pool)));
        Map<String, Object> result = new LinkedHashMap<>();
        futures.forEach((variant, f) -> result.put(variant, f.join()));
        return result;
    }

    private static String describe(Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (msg.contains("Connection refused") || msg.contains("I/O error")) {
            return "Agent isn't reachable. Start it with: make agents-local";
        }
        return msg.length() > 300 ? msg.substring(0, 300) + "..." : msg;
    }
}
