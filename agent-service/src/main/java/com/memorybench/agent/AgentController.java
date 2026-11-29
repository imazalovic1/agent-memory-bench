package com.memorybench.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
@Validated
class AgentController {

    private final AgentService agent;
    private final AgentProperties props;

    AgentController(AgentService agent, AgentProperties props) {
        this.agent = agent;
        this.props = props;
    }

    @GetMapping("/info")
    AgentProperties info() {
        return props;
    }

    @PostMapping("/chat")
    Dtos.ChatResult chat(@Valid @RequestBody Dtos.ChatRequest request) {
        return agent.chat(request);
    }

    @PostMapping("/sessions/end")
    Dtos.EndSessionResult endSession(@Valid @RequestBody Dtos.EndSessionRequest request) {
        return agent.endSession(request);
    }

    @GetMapping("/users/{userId}/facts")
    Dtos.FactsView facts(@PathVariable @Pattern(regexp = Dtos.ID_PATTERN) String userId) {
        return agent.facts(userId);
    }

    @DeleteMapping("/users/{userId}")
    ResponseEntity<Void> forget(@PathVariable @Pattern(regexp = Dtos.ID_PATTERN) String userId) {
        agent.forget(userId);
        return ResponseEntity.noContent().build();
    }
}
