package com.memorybench.runner;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ContextCompletenessTest {

    /** The facts smart memory actually stored for api-integration in real run real-2 (Haiku 5.5). */
    private static final List<String> REAL_2_SMART_FACTS = List.of(
            "Every attempt, including retries, must call the rate limiter's acquire() before sending; GTIN validation happens before acquire().",
            "Every request to the partner API must send the header X-Tenant-Id: acme-eu.",
            "GTIN validation currently checks only the 14-digit format, not the GTIN check digit.",
            "Missing or malformed Retry-After falls back to a default of about 1-2 seconds and logs a warning; 429s are logged at WARN and counted with a metric.",
            "On a 429 after the final attempt, the client should throw PartnerRateLimitedException instead of returning Optional.empty, since empty means 404.",
            "On a 429, the client calls pauseFor(Retry-After) on the shared limiter so all threads back off, and does not add a separate sleep in the retry loop.",
            "Product GTINs are 14 digits and must be validated before calling the partner API.",
            "The current behaviour of PartnerProductClient after the third failed attempt has not yet been shared.",
            "The partner API allows a maximum of 10 requests per second.",
            "The partner API returns HTTP 429 with a Retry-After header in seconds, and the client must honour it.",
            "The partner API uses OAuth2 client credentials for auth.",
            "The partner product client (PartnerProductClient) fetches a product by GTIN, returns Optional.empty on 404, and retries 429 responses up to 3 attempts.",
            "The partner product endpoint path (/products/{gtin}) and the Product response fields are placeholders; the partner's actual spec and sample response have not been provided yet.",
            "The project is assumed to be Java.",
            "The project uses Resilience4j for resilience (retry, rate limiting, circuit breaking).",
            "The project uses Spring's RestClient for HTTP; WebClient and Feign are not used.",
            "The rate limiter is per JVM; with multiple instances the limit must be divided per instance or shared (e.g. Redis or a gateway).",
            "The rate limiter (PartnerRateLimiter) spaces requests evenly by interval (1s / permitsPerSecond) rather than allowing bursts, and is a singleton bean configured by partner.api.max-requests-per-second=10.",
            "User is Petra, building a Spring Boot 3 service that pulls product data from a partner REST API.");

    /** requiredFacts of the api-integration "list all partner constraints" turn. */
    private static final List<String> ALL_CONSTRAINTS = List.of(
            "\\b10\\b[^\\n]{0,40}(request|req)", "client[_ -]?credentials|OAuth2", "acme-eu", "Retry-After", "14[- ]digit");

    @Test
    void allFactsInContextIsComplete() {
        var r = ContextCompleteness.evaluate(ALL_CONSTRAINTS, REAL_2_SMART_FACTS);
        assertThat(r.label()).isEqualTo(ContextCompleteness.COMPLETE);
        assertThat(r.missingFacts()).isEmpty();
    }

    @Test
    void topFiveWithoutTenantFactIsPartial() {
        // The real-2 failure: smart stored the tenant fact, but top-5 retrieval didn't pick it
        List<String> topFive = List.of(
                REAL_2_SMART_FACTS.get(8),   // 10 requests per second
                REAL_2_SMART_FACTS.get(10),  // OAuth2 client credentials
                REAL_2_SMART_FACTS.get(9),   // Retry-After
                REAL_2_SMART_FACTS.get(6),   // 14 digits
                REAL_2_SMART_FACTS.get(14)); // Resilience4j
        var r = ContextCompleteness.evaluate(ALL_CONSTRAINTS, topFive);
        assertThat(r.label()).isEqualTo(ContextCompleteness.PARTIAL);
        assertThat(r.missingFacts()).containsExactly("acme-eu");
    }

    @Test
    void nothingRelevantIsInsufficient() {
        var r = ContextCompleteness.evaluate(ALL_CONSTRAINTS,
                List.of("User is Petra.", "What's a sensible HikariCP pool size on 2 vCPUs?"));
        assertThat(r.label()).isEqualTo(ContextCompleteness.INSUFFICIENT);
        assertThat(r.missingFacts()).hasSize(ALL_CONSTRAINTS.size());
    }

    @Test
    void emptyOrMissingContextIsInsufficient() {
        assertThat(ContextCompleteness.evaluate(List.of("acme-eu"), List.of()).label())
                .isEqualTo(ContextCompleteness.INSUFFICIENT);
        assertThat(ContextCompleteness.evaluate(List.of("acme-eu"), null).label())
                .isEqualTo(ContextCompleteness.INSUFFICIENT);
    }

    @Test
    void matchesAreCaseInsensitive() {
        assertThat(ContextCompleteness.evaluate(List.of("liquibase"), List.of("We use LIQUIBASE.")).label())
                .isEqualTo(ContextCompleteness.COMPLETE);
    }

    @Test
    void aPatternCannotStitchTwoContextEntriesTogether() {
        // "10" in one entry and "requests" in another must not count as the rate-limit fact
        var r = ContextCompleteness.evaluate(List.of("\\b10\\b[^\\n]{0,40}(request|req)"),
                List.of("We run Spring Boot 3.5.10", "requests go through RestClient"));
        assertThat(r.label()).isEqualTo(ContextCompleteness.INSUFFICIENT);
    }

    @Test
    void staleFactNextToTheNewOneIsConflicted() {
        var r = ContextCompleteness.evaluate(List.of("Liquibase"), List.of("^(?![\\s\\S]*liquibase)[\\s\\S]*flyway"),
                List.of("Migrations use Flyway.", "Migrations use Liquibase."));
        assertThat(r.label()).isEqualTo(ContextCompleteness.CONFLICTED);
        assertThat(r.staleFacts()).hasSize(1);
        assertThat(r.missingFacts()).isEmpty();
    }

    @Test
    void staleFactWithoutTheNewOneIsStillInsufficient() {
        // missing facts decide the label; the stale one is still reported
        var r = ContextCompleteness.evaluate(List.of("Liquibase"), List.of("flyway"), List.of("Migrations use Flyway."));
        assertThat(r.label()).isEqualTo(ContextCompleteness.INSUFFICIENT);
        assertThat(r.staleFacts()).containsExactly("flyway");
    }

    @Test
    void noStalePatternsMeansComplete() {
        assertThat(ContextCompleteness.evaluate(List.of("Liquibase"), null, List.of("Liquibase")).label())
                .isEqualTo(ContextCompleteness.COMPLETE);
    }
}
