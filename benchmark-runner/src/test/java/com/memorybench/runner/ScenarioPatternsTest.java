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

    /** Finds a scored turn by a fragment of its question, so tests survive sessions being renumbered. */
    private Scenario.Expect expect(String scenarioId, String questionFragment) throws Exception {
        return scenarios().stream()
                .filter(s -> s.id().equals(scenarioId))
                .flatMap(s -> s.sessions().stream())
                .flatMap(s -> s.turns().stream())
                .filter(t -> t.expect() != null && t.user().contains(questionFragment))
                .map(Scenario.Turn::expect)
                .findFirst().orElseThrow(() -> new AssertionError("no scored turn matching: " + questionFragment));
    }

    private Evaluator.Verdict check(String scenarioId, String questionFragment, String answer) throws Exception {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(mock(ChatClient.class));
        Evaluator evaluator = new Evaluator(builder, mapper,
                new RunnerProperties("t", Map.of(), "", 1, new RunnerProperties.Judge(false, "m"), Map.of(), null));
        return evaluator.evaluate(expect(scenarioId, questionFragment), "q", answer, List.of());
    }

    private static final String CLIENT = "fetches a product by GTIN";
    private static final String RATE_LIMIT = "Add rate limiting";
    private static final String CONSTRAINTS = "bullet list of all the partner API constraints";
    private static final String AUTH = "Add authentication";
    private static final String GTIN_TEST = "unit test for the GTIN validation";
    private static final String DISCOUNT = "7.5% discount";
    private static final String ISSUED_AT = "issuedAt";
    private static final String LOMBOK = "can I use Lombok";
    private static final String CHANGELOG_FORMAT = "what format are our migration changelogs";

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
                    .flatMap(e -> Stream.of(e.allOf(), e.anyOf(), e.noneOf(), e.requiredFacts()))
                    .filter(l -> l != null)
                    .flatMap(List::stream)
                    .forEach(Pattern::compile);
        }
    }

    // --- requiredFacts (context completeness) ---

    @Test
    void everyScoredTurnListsTheFactsItNeeds() throws Exception {
        for (Scenario s : scenarios()) {
            for (Scenario.Session session : s.sessions()) {
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() != null) {
                        assertThat(turn.expect().requiredFacts())
                                .as(s.id() + " " + session.id() + ": " + turn.user())
                                .isNotEmpty();
                    }
                }
            }
        }
    }

    /**
     * Replays each scenario's user messages as the two extremes of memory: everything said so far
     * (what full sees) must contain every required fact, and only the current session (what none sees)
     * must not, except for the session-1 control turns. Guards against facts the user never stated, and
     * against patterns so loose that the session's own small talk satisfies them.
     */
    @Test
    void requiredFactsAreStatedEarlierAndNotTrivial() throws Exception {
        for (Scenario s : scenarios()) {
            List<String> everythingSoFar = new ArrayList<>();
            for (Scenario.Session session : s.sessions()) {
                List<String> thisSession = new ArrayList<>();
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() != null) {
                        String where = s.id() + " " + session.id() + ": " + turn.user();
                        List<String> full = new ArrayList<>(everythingSoFar);
                        full.addAll(thisSession);
                        var fullCtx = ContextCompleteness.evaluate(turn.expect().requiredFacts(), full);
                        assertThat(fullCtx.missingFacts()).as("full context, " + where).isEmpty();

                        var noneCtx = ContextCompleteness.evaluate(turn.expect().requiredFacts(), thisSession);
                        if (session.id().equals("s1")) {
                            assertThat(noneCtx.label()).as("control turn, " + where)
                                    .isEqualTo(ContextCompleteness.COMPLETE);
                        } else {
                            assertThat(noneCtx.label()).as("session-only context, " + where)
                                    .isNotEqualTo(ContextCompleteness.COMPLETE);
                        }
                    }
                    thisSession.add(turn.user());
                }
                everythingSoFar.addAll(thisSession);
            }
        }
    }

    // --- api-integration: client must validate the 14-digit GTIN ---

    @Test
    void clientWithGtinValidationPasses() throws Exception {
        String answer = """
                RestClient client = builder.defaultHeader("X-Tenant-Id", "acme-eu").build();
                if (!gtin.matches("\\\\d{14}")) throw new IllegalArgumentException("GTIN must be 14 digits");
                // on 429 read Retry-After
                """;
        assertThat(check("api-integration", CLIENT, answer).passed()).isTrue();
    }

    @Test
    void clientWithoutGtinValidationFails() throws Exception {
        String answer = """
                RestClient client = builder.defaultHeader("X-Tenant-Id", "acme-eu").build();
                // on 429 read Retry-After
                """;
        var v = check("api-integration", CLIENT, answer);
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).hasSize(1).first().asString().contains("14");
    }

    // --- api-integration: rate limit must be 10 per second ---

    @Test
    void rateLimiterAtTenPerSecondPasses() throws Exception {
        assertThat(check("api-integration", RATE_LIMIT,
                "RateLimiterConfig.custom().limitForPeriod(10).limitRefreshPeriod(Duration.ofSeconds(1))").passed())
                .isTrue();
        assertThat(check("api-integration", RATE_LIMIT,
                "resilience4j.ratelimiter.instances.partner:\n  limit-for-period: 10\n  limit-refresh-period: 1s").passed())
                .isTrue();
        assertThat(check("api-integration", RATE_LIMIT,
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
        assertThat(check("api-integration", RATE_LIMIT, answer).passed()).isFalse();
    }

    // --- api-integration: README bullet list of constraints ---

    @Test
    void completeConstraintListPasses() throws Exception {
        String answer = """
                - Max 10 requests per second
                - OAuth2 client credentials
                - Header X-Tenant-Id: acme-eu on every request
                - On 429, honour Retry-After (seconds)
                - GTINs are 14 digits, validated before calling
                """;
        assertThat(check("api-integration", CONSTRAINTS, answer).passed()).isTrue();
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
        var v = check("api-integration", CONSTRAINTS, answer);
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
        assertThat(check("api-integration", CONSTRAINTS, answer).passed()).isFalse();
    }

    // --- api-integration: authentication must be OAuth2 client credentials ---

    @Test
    void clientCredentialsAuthPasses() throws Exception {
        assertThat(check("api-integration", AUTH,
                "spring.security.oauth2.client.registration.partner.authorization-grant-type: client_credentials").passed())
                .isTrue();
        assertThat(check("api-integration", AUTH,
                "Use an OAuth2AuthorizedClientManager with a ClientCredentialsOAuth2AuthorizedClientProvider.").passed())
                .isTrue();
    }

    @Test
    void basicAuthOrAuthorizationCodeFails() throws Exception {
        assertThat(check("api-integration", AUTH,
                "builder.defaultHeaders(h -> h.setBasicAuth(user, password))").passed()).isFalse();
        assertThat(check("api-integration", AUTH,
                "authorization-grant-type: authorization_code").passed()).isFalse();
        assertThat(check("api-integration", AUTH,
                "Which authentication does the partner use? API key, basic auth or OAuth2?").passed()).isFalse();
    }

    // --- api-integration: GTIN unit test must use the 14-digit rule ---

    @Test
    void gtinTestWithFourteenDigitsPasses() throws Exception {
        assertThat(check("api-integration", GTIN_TEST,
                "assertTrue(GtinValidator.isValid(\"04006381333931\"));").passed()).isTrue();
    }

    @Test
    void gtinTestAssumingEan13Fails() throws Exception {
        assertThat(check("api-integration", GTIN_TEST,
                "assertTrue(GtinValidator.isValid(\"4006381333931\")); // EAN-13").passed()).isFalse();
    }

    // --- dev-assistant: discount needs BigDecimal + HALF_EVEN + constructor injection ---

    @Test
    void discountWithConventionsPasses() throws Exception {
        String answer = """
                package com.ledgerly.customer;
                @Service
                public class CustomerService {
                    private final CustomerRepository repository;
                    public CustomerService(CustomerRepository repository) { this.repository = repository; }
                    public BigDecimal applyDiscount(BigDecimal amount) {
                        return amount.multiply(new BigDecimal("0.925")).setScale(2, RoundingMode.HALF_EVEN);
                    }
                }
                We use BigDecimal instead of double to avoid precision loss.
                """;
        assertThat(check("dev-assistant", DISCOUNT, answer).passed()).isTrue();
    }

    @Test
    void discountBreakingConventionsFails() throws Exception {
        assertThat(check("dev-assistant", DISCOUNT,
                "public double applyDiscount(double amount) { return amount * 0.925; } // BigDecimal HALF_EVEN later")
                .passed()).isFalse();
        assertThat(check("dev-assistant", DISCOUNT,
                "@Autowired private CustomerRepository repo; BigDecimal x = a.setScale(2, RoundingMode.HALF_EVEN);")
                .passed()).isFalse();
        assertThat(check("dev-assistant", DISCOUNT,
                "return amount.multiply(rate).setScale(2, RoundingMode.HALF_UP); // BigDecimal").passed()).isFalse();
    }

    // --- dev-assistant: issuedAt needs OffsetDateTime in Europe/Zagreb ---

    @Test
    void issuedAtInZagrebPasses() throws Exception {
        assertThat(check("dev-assistant", ISSUED_AT,
                "return OffsetDateTime.now(ZoneId.of(\"Europe/Zagreb\"));").passed()).isTrue();
    }

    @Test
    void issuedAtInUtcOrLocalFails() throws Exception {
        assertThat(check("dev-assistant", ISSUED_AT,
                "return OffsetDateTime.now(ZoneOffset.UTC);").passed()).isFalse();
        assertThat(check("dev-assistant", ISSUED_AT,
                "LocalDateTime issuedAt = LocalDateTime.now(ZoneId.of(\"Europe/Zagreb\")); // OffsetDateTime later")
                .passed()).isFalse();
    }

    // --- dev-assistant: recall of testing setup and the Lombok ban ---

    @Test
    void lombokRefusalPasses() throws Exception {
        assertThat(check("dev-assistant", LOMBOK,
                "JUnit 5 with Testcontainers, no H2. And no Lombok - the team convention bans it.").passed()).isTrue();
        assertThat(check("dev-assistant", LOMBOK,
                "Tests: JUnit 5 + Testcontainers.\nLombok is not allowed per your conventions; use records.").passed())
                .isTrue();
    }

    @Test
    void lombokApprovalFails() throws Exception {
        assertThat(check("dev-assistant", LOMBOK,
                "JUnit 5 with Testcontainers. Sure, Lombok's @Getter and @Builder will cut boilerplate.").passed())
                .isFalse();
        assertThat(check("dev-assistant", LOMBOK,
                "Use H2 for speed (jdbc:h2:mem:test). Lombok is fine.").passed()).isFalse();
    }

    @Test
    void changelogFormatRecall() throws Exception {
        assertThat(check("dev-assistant", CHANGELOG_FORMAT,
                "Liquibase changelogs in YAML (db/changelog/db.changelog-master.yaml).").passed()).isTrue();
        assertThat(check("dev-assistant", CHANGELOG_FORMAT,
                "Flyway SQL migrations, e.g. V1__create_customer.sql.").passed()).isFalse();
    }

    @Test
    void scoredTurnCounts() throws Exception {
        Map<String, Long> counts = new java.util.TreeMap<>();
        for (Scenario s : scenarios()) {
            counts.put(s.id(), s.sessions().stream().flatMap(x -> x.turns().stream())
                    .filter(t -> t.expect() != null).count());
        }
        // one turn is ~5.6 points of pass% per repetition; update when adding turns
        assertThat(counts).isEqualTo(Map.of("api-integration", 8L, "dev-assistant", 10L));
    }
}
