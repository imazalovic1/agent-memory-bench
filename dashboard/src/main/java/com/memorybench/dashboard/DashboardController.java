package com.memorybench.dashboard;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
class DashboardController {

    /** agent-service's rule (IDs end up in a vector-store filter there), 20 shorter to leave room for ".<variant>". */
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_.:-]{1,100}$");

    private final ResultsRepository results;
    private final AgentGateway agents;

    DashboardController(ResultsRepository results, AgentGateway agents) {
        this.results = results;
        this.agents = agents;
    }

    @GetMapping("/runs")
    List<Map<String, Object>> runs() {
        return results.runs();
    }

    @GetMapping("/runs/{runId}")
    Map<String, Object> run(@PathVariable String runId) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("summary", results.summary(runId));
        out.put("tokens", results.tokensBySession(runId));
        out.put("events", results.events(runId));
        out.put("categories", results.byCategory(runId));
        out.put("settings", results.settings(runId));   // null for runs from before settings were saved
        return out;
    }

    @GetMapping("/agents")
    Map<String, Object> agentHealth() {
        return agents.health();
    }

    record ChatRequest(String userId, String sessionId, String message) {
    }

    record SessionRequest(String userId, String sessionId) {
    }

    @PostMapping("/chat")
    Map<String, Object> chat(@RequestBody ChatRequest req) {
        requireId(req.userId());
        requireId(req.sessionId());
        if (req.message() == null || req.message().isBlank()) {
            throw new IllegalArgumentException("Type a message first.");
        }
        return agents.chat(req.userId(), req.sessionId(), req.message());
    }

    @PostMapping("/sessions/end")
    Map<String, Object> endSession(@RequestBody SessionRequest req) {
        requireId(req.userId());
        requireId(req.sessionId());
        return agents.endSession(req.userId(), req.sessionId());
    }

    @GetMapping("/users/{userId}/facts")
    Map<String, Object> facts(@PathVariable String userId) {
        requireId(userId);
        return agents.facts(userId);
    }

    @DeleteMapping("/users/{userId}")
    Map<String, Object> forget(@PathVariable String userId) {
        requireId(userId);
        return agents.forget(userId);
    }

    private static void requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("IDs may use letters, digits and . _ : - (max 100).");
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
    Map<String, String> badRequest(IllegalArgumentException e) {
        return Map.of("error", e.getMessage());
    }
}
