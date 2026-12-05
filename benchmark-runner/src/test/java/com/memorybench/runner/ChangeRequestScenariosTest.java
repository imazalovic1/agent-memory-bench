package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Shape checks for change-request scenarios. Whether the checks really test the change is CHECK_ANSWER_KEY's job. */
class ChangeRequestScenariosTest {

    private List<Scenario> scenarios() throws Exception {
        return BenchmarkRunner.loadScenarios(new ObjectMapper(), "classpath*:scenarios-cr/*.json");
    }

    @Test
    void everyVerifyIsWellFormed() throws Exception {
        int verifies = 0;
        for (Scenario s : scenarios()) {
            assertThat(s.sessions().get(0).checkout()).as(s.id() + ": first session needs a checkout").isNotBlank();
            for (Scenario.Session session : s.sessions()) {
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() == null || turn.expect().verify() == null) {
                        continue;
                    }
                    verifies++;
                    Scenario.Verify v = turn.expect().verify();
                    String where = s.id() + " " + session.id();
                    assertThat(session.checkout()).as(where + " checkout").isNotBlank();
                    assertThat(v.checks()).as(where + " checks").isNotEmpty()
                            .allSatisfy(c -> {
                                assertThat(c.name()).isNotBlank();
                                assertThat(c.command()).isNotBlank();
                            });
                    if (v.restore() != null && !v.restore().isEmpty()) {
                        assertThat(v.restoreFrom()).as(where + " restoreFrom").isNotBlank();
                        v.restore().forEach(p -> assertThat(Path.of(p).isAbsolute() || p.contains(".."))
                                .as(where + " restore path " + p).isFalse());
                    }
                }
            }
        }
        assertThat(verifies).isEqualTo(2);
    }

    @Test
    void patternsCompile() throws Exception {
        scenarios().stream()
                .flatMap(s -> s.sessions().stream())
                .flatMap(s -> Stream.concat(
                        s.turns().stream().filter(t -> t.expect() != null)
                                .flatMap(t -> Stream.of(t.expect().allOf(), t.expect().anyOf(), t.expect().noneOf(),
                                        t.expect().requiredFacts(), t.expect().staleFacts())),
                        s.expectMemory() == null ? Stream.empty()
                                : Stream.of(s.expectMemory().contains(), s.expectMemory().absent())))
                .filter(l -> l != null)
                .flatMap(List::stream)
                .forEach(Pattern::compile);
    }

    @Test
    void reviewRuleIsOnlyKnownThroughMemory() throws Exception {
        // the second request must not restate the rule, or memory isn't what's being measured
        Scenario s = scenarios().get(0);
        String secondRequest = s.sessions().get(1).turns().get(0).user();
        assertThat(secondRequest).doesNotContainIgnoringCase("private constructor").doesNotContainIgnoringCase("final class");
        assertThat(s.sessions().get(0).turns().get(1).user()).containsIgnoringCase("private constructor");
    }
}
