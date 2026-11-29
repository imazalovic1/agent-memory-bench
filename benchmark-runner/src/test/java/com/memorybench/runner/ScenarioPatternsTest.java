package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Guards the scenario files: every regex compiles, and the checks reject answers that only look right. */
class ScenarioPatternsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private List<Scenario> scenarios() throws Exception {
        List<Scenario> result = new ArrayList<>();
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:scenarios/*.json")) {
            try (InputStream in = r.getInputStream()) {
                result.add(mapper.readValue(in, Scenario.class));
            }
        }
        return result;
    }

    private Scenario.Expect expect(String scenarioId, String sessionId) throws Exception {
        return scenarios().stream()
                .filter(s -> s.id().equals(scenarioId))
                .flatMap(s -> s.sessions().stream())
                .filter(s -> s.id().equals(sessionId))
                .flatMap(s -> s.turns().stream())
                .map(Scenario.Turn::expect)
                .filter(e -> e != null)
                .findFirst().orElseThrow();
    }

    private Evaluator.Verdict check(String scenarioId, String sessionId, String answer) throws Exception {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(mock(ChatClient.class));
        Evaluator evaluator = new Evaluator(builder, mapper,
                new RunnerProperties("t", Map.of(), "", 1, new RunnerProperties.Judge(false, "m"), Map.of()));
        return evaluator.evaluate(expect(scenarioId, sessionId), "q", answer, List.of());
    }

    @Test
    void everyPatternCompilesAndEveryScenarioHasScoredTurns() throws Exception {
        List<Scenario> all = scenarios();
        assertThat(all).isNotEmpty();
        for (Scenario s : all) {
            List<Scenario.Expect> expects = s.sessions().stream()
                    .flatMap(sess -> sess.turns().stream())
                    .map(Scenario.Turn::expect)
                    .filter(e -> e != null)
                    .toList();
            assertThat(expects).as(s.id() + " has scored turns").isNotEmpty();
            expects.stream()
                    .flatMap(e -> Stream.of(e.allOf(), e.anyOf(), e.noneOf()))
                    .filter(l -> l != null)
                    .flatMap(List::stream)
                    .forEach(Pattern::compile);
        }
    }

    // --- api-integration s3: client must validate the 14-digit GTIN ---

    @Test
    void clientWithGtinValidationPasses() throws Exception {
        String answer = """
                RestClient client = builder.defaultHeader("X-Tenant-Id", "acme-eu").build();
                if (!gtin.matches("\\\\d{14}")) throw new IllegalArgumentException("GTIN must be 14 digits");
                // on 429 read Retry-After
                """;
        assertThat(check("api-integration", "s3", answer).passed()).isTrue();
    }

    @Test
    void clientWithoutGtinValidationFails() throws Exception {
        String answer = """
                RestClient client = builder.defaultHeader("X-Tenant-Id", "acme-eu").build();
                // on 429 read Retry-After
                """;
        var v = check("api-integration", "s3", answer);
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).hasSize(1).first().asString().contains("14");
    }

    // --- api-integration s4: rate limit must be 10 per second ---

    @Test
    void rateLimiterAtTenPerSecondPasses() throws Exception {
        assertThat(check("api-integration", "s4",
                "RateLimiterConfig.custom().limitForPeriod(10).limitRefreshPeriod(Duration.ofSeconds(1))").passed())
                .isTrue();
        assertThat(check("api-integration", "s4",
                "resilience4j.ratelimiter.instances.partner:\n  limit-for-period: 10\n  limit-refresh-period: 1s").passed())
                .isTrue();
        assertThat(check("api-integration", "s4",
                "Resilience4j RateLimiter capped at 10 requests per second.").passed())
                .isTrue();
    }

    @Test
    void unrelatedTenAndSecondsDoNotCountAsRateLimit() throws Exception {
        // The old pattern \b10\b.*(second...) with DOTALL matched this
        String answer = """
                Using Spring Boot 3.5.10 with a Resilience4j RateLimiter.
                limitForPeriod(5)
                On 429 we retry after the Retry-After seconds.
                """;
        assertThat(check("api-integration", "s4", answer).passed()).isFalse();
    }

    // --- api-integration s5: README bullet list of constraints ---

    @Test
    void completeConstraintListPasses() throws Exception {
        String answer = """
                - Max 10 requests per second
                - OAuth2 client credentials
                - Header X-Tenant-Id: acme-eu on every request
                - On 429, honour Retry-After (seconds)
                - GTINs are 14 digits, validated before calling
                """;
        assertThat(check("api-integration", "s5", answer).passed()).isTrue();
    }

    @Test
    void listWithoutTheRateLimitFails() throws Exception {
        // Contains a "10" and "seconds", but no rate limit
        String answer = """
                - Spring Boot 3.5.10, timeouts of 30 seconds
                - OAuth2 client credentials
                - Header X-Tenant-Id: acme-eu on every request
                - On 429, honour Retry-After
                - GTINs are 14 digits
                """;
        var v = check("api-integration", "s5", answer);
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).hasSize(1);
    }

    @Test
    void listWithoutTenantValueFails() throws Exception {
        String answer = """
                - Max 10 requests per second
                - OAuth2 client credentials
                - Send the X-Tenant-Id header
                - On 429, honour Retry-After
                - GTINs are 14 digits
                """;
        assertThat(check("api-integration", "s5", answer).passed()).isFalse();
    }
}
