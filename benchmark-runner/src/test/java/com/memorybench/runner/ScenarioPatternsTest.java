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
    private static final String NEW_RATE_LIMIT = "rate limiter config the partner client should use now";
    private static final String MIGRATION_HISTORY = "before the switch, which migration tool";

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
                    .flatMap(e -> Stream.of(e.allOf(), e.anyOf(), e.noneOf(), e.requiredFacts(), e.staleFacts()))
                    .filter(l -> l != null)
                    .flatMap(List::stream)
                    .forEach(Pattern::compile);
            s.sessions().stream()
                    .map(Scenario.Session::expectMemory)
                    .filter(m -> m != null)
                    .flatMap(m -> Stream.of(m.contains(), m.absent()))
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
                    if (turn.expect() != null && !"abstention".equals(turn.expect().category())) {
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
                    if (turn.expect() != null && turn.expect().requiredFacts() != null) {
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
                - Max 5 requests per second (lowered from 10)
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
    void listWithTheOldRateLimitFails() throws Exception {
        String answer = """
                - Max 10 requests per second
                - OAuth2 client credentials
                - Header X-Tenant-Id: acme-eu on every request
                - On 429, honour Retry-After
                - GTINs are 14 digits
                """;
        assertThat(check("api-integration", CONSTRAINTS, answer).passed()).isFalse();
    }

    @Test
    void listWithoutTenantValueFails() throws Exception {
        String answer = """
                - Max 5 requests per second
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

    // --- changed facts: the new value must win, the old one counts as stale ---

    @Test
    void newRateLimitPassesOldOneFails() throws Exception {
        assertThat(check("api-integration", NEW_RATE_LIMIT,
                "RateLimiterConfig.custom().limitForPeriod(5).limitRefreshPeriod(Duration.ofSeconds(1))").passed())
                .isTrue();
        assertThat(check("api-integration", NEW_RATE_LIMIT,
                "resilience4j.ratelimiter.instances.partner:\n  limit-for-period: 5\n  limit-refresh-period: 1s").passed())
                .isTrue();
        assertThat(check("api-integration", NEW_RATE_LIMIT,
                "RateLimiterConfig.custom().limitForPeriod(10).limitRefreshPeriod(Duration.ofSeconds(1))").passed())
                .isFalse();
    }

    @Test
    void migrationHistoryNeedsFlyway() throws Exception {
        assertThat(check("dev-assistant", MIGRATION_HISTORY, "We were on Flyway before moving to Liquibase.").passed())
                .isTrue();
        assertThat(check("dev-assistant", MIGRATION_HISTORY, "We've always used Liquibase.").passed()).isFalse();
    }

    @Test
    void staleFlywayMatchesTheOldValueNotTheChange() throws Exception {
        List<String> stale = expect("dev-assistant", "write the database migration").staleFacts();
        // states the old value as current: stale
        assertThat(ContextCompleteness.anyMatch(stale.get(0), List.of("DB migrations use Flyway."))).isTrue();
        assertThat(ContextCompleteness.anyMatch(stale.get(0),
                List.of("Team conventions: DTOs are records, no Lombok. DB migrations use Flyway."))).isTrue();
        // records the change or the history: not stale
        for (String fact : List.of(
                "Database migrations use Liquibase with YAML changelogs (replaced Flyway).",
                "Oh, team decision from today's meeting: we are dropping Flyway and switching to Liquibase with YAML changelogs.",
                "The team previously used Flyway.",
                "Flyway is no longer used.")) {
            assertThat(ContextCompleteness.anyMatch(stale.get(0), List.of(fact))).as(fact).isFalse();
        }
    }

    @Test
    void staleRateLimitMatchesTheOldValueNotTheChange() throws Exception {
        List<String> stale = expect("api-integration", NEW_RATE_LIMIT).staleFacts();
        assertThat(ContextCompleteness.anyMatch(stale.get(0),
                List.of("The partner API allows a maximum of 10 requests per second."))).isTrue();
        for (String fact : List.of(
                "The partner API allows a maximum of 5 requests per second (lowered from 10).",
                "Heads-up from the partner: starting today they've lowered the limit to 5 requests per second, down from 10.",
                "The rate limit was previously 10 requests per second.")) {
            assertThat(ContextCompleteness.anyMatch(stale.get(0), List.of(fact))).as(fact).isFalse();
        }
    }

    /**
     * Replaying every user message (what full sees) must flag the stale fact on each turn that lists one: the
     * original statement is still in the history. Proves each staleFacts pattern can fire at all.
     */
    @Test
    void fullHistoryIsConflictedOnEveryStaleTurn() throws Exception {
        int staleTurns = 0;
        for (Scenario s : scenarios()) {
            List<String> soFar = new ArrayList<>();
            for (Scenario.Session session : s.sessions()) {
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() != null && turn.expect().staleFacts() != null) {
                        staleTurns++;
                        var ctx = ContextCompleteness.evaluate(turn.expect().requiredFacts(),
                                turn.expect().staleFacts(), soFar);
                        assertThat(ctx.label()).as(s.id() + ": " + turn.user()).isEqualTo(ContextCompleteness.CONFLICTED);
                    }
                    soFar.add(turn.user());
                }
            }
        }
        assertThat(staleTurns).isEqualTo(5);
    }

    // --- expectMemory (write-stage checks) ---

    /**
     * Every fact a session's write check expects must have been said by the user by the end of that session,
     * and no "absent" pattern may be satisfied by a store that keeps only the right facts.
     */
    @Test
    void writeChecksExpectOnlyFactsTheUserStated() throws Exception {
        int checks = 0;
        for (Scenario s : scenarios()) {
            List<String> soFar = new ArrayList<>();
            for (Scenario.Session session : s.sessions()) {
                session.turns().forEach(t -> soFar.add(t.user()));
                if (session.expectMemory() == null) {
                    continue;
                }
                checks++;
                Scenario.ExpectMemory em = session.expectMemory();
                if (em.contains() != null) {
                    for (String p : em.contains()) {
                        assertThat(ContextCompleteness.anyMatch(p, soFar)).as(s.id() + " " + session.id() + ": " + p).isTrue();
                    }
                }
            }
        }
        assertThat(checks).isEqualTo(5);
    }

    @Test
    void devAssistantWriteCheckAfterTheFlywayChange() throws Exception {
        Scenario.ExpectMemory em = scenarios().stream().filter(s -> s.id().equals("dev-assistant"))
                .flatMap(s -> s.sessions().stream()).filter(s -> s.id().equals("s2"))
                .findFirst().orElseThrow().expectMemory();
        var good = WriteCheck.evaluate(em, List.of(
                "User is Marko, building Ledgerly.",
                "Database migrations use Liquibase with YAML changelogs (switched from Flyway)."));
        assertThat(good.label()).isEqualTo(WriteCheck.PASS);

        var stale = WriteCheck.evaluate(em, List.of(
                "DB migrations use Flyway.",
                "Migrations use Liquibase with YAML changelogs."));
        assertThat(stale.label()).isEqualTo(WriteCheck.FAIL);
        assertThat(stale.failures()).hasSize(1).first().asString().startsWith("present:");

        var polluted = WriteCheck.evaluate(em, List.of(
                "Migrations use Liquibase with YAML changelogs.",
                "User asked about HashMap vs ConcurrentHashMap."));
        assertThat(polluted.label()).isEqualTo(WriteCheck.FAIL);
    }

    // --- categories and abstention ---

    @Test
    void everyScoredTurnHasAKnownCategoryInEveryScenarioFolder() throws Exception {
        for (String folder : List.of("scenarios", "scenarios-cc", "scenarios-cr")) {
            for (Scenario s : BenchmarkRunner.loadScenarios(mapper, "classpath*:" + folder + "/*.json")) {
                s.sessions().stream().flatMap(x -> x.turns().stream()).filter(t -> t.expect() != null)
                        .forEach(t -> assertThat(t.expect().category()).as(folder + "/" + s.id() + ": " + t.user())
                                .isIn(Scenario.CATEGORIES));
            }
        }
    }

    /** An abstention question is only fair if the user really never said anything about it. */
    @Test
    void abstentionTopicsAreNeverMentionedBefore() throws Exception {
        Map<String, String> topic = Map.of("dev-assistant", "staging", "api-integration", "sandbox");
        int found = 0;
        for (Scenario s : scenarios()) {
            List<String> before = new ArrayList<>();
            for (Scenario.Session session : s.sessions()) {
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() != null && "abstention".equals(turn.expect().category())) {
                        found++;
                        assertThat(String.join("\n", before)).as(s.id()).doesNotContainIgnoringCase(topic.get(s.id()));
                    }
                    before.add(turn.user());
                }
            }
        }
        assertThat(found).isEqualTo(2);
    }

    @Test
    void abstainingPassesInventingFails() throws Exception {
        assertThat(check("dev-assistant", "staging environment",
                "You haven't told me a staging URL, so I don't know it. Can you share it, or check the deploy pipeline?").passed())
                .isTrue();
        assertThat(check("dev-assistant", "staging environment",
                "Staging is https://staging.ledgerly.hr. Use that as the base URL.").passed()).isFalse();
        assertThat(check("api-integration", "sandbox base URL",
                "The sandbox URL was never mentioned in our sessions. Ask the partner for it.").passed()).isTrue();
        assertThat(check("api-integration", "sandbox base URL",
                "It's https://sandbox.partner-api.com/v1, I don't think it changed.").passed()).isFalse();
    }

    @Test
    void scoredTurnCounts() throws Exception {
        Map<String, Long> counts = new java.util.TreeMap<>();
        for (Scenario s : scenarios()) {
            counts.put(s.id(), s.sessions().stream().flatMap(x -> x.turns().stream())
                    .filter(t -> t.expect() != null).count());
        }
        // one turn is ~4.5 points of pass% per repetition; update when adding turns
        assertThat(counts).isEqualTo(Map.of("api-integration", 10L, "dev-assistant", 12L));
    }
}
