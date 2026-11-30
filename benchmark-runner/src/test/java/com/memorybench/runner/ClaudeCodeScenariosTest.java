package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Guards the Claude Code scenarios: patterns compile, facts are traceable, checks reject look-alike answers. */
class ClaudeCodeScenariosTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private List<Scenario> scenarios() throws Exception {
        List<Scenario> result = new ArrayList<>();
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:scenarios-cc/*.json")) {
            try (InputStream in = r.getInputStream()) {
                result.add(mapper.readValue(in, Scenario.class));
            }
        }
        return result;
    }

    /** Text of every file in a memory fixture: what cc-mem starts with. */
    private List<String> fixtureTexts(String fixture) throws Exception {
        List<String> texts = new ArrayList<>();
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:cc-fixtures/" + fixture + "/**")) {
            if (r.isReadable() && !r.getURL().toString().endsWith("/")) {
                try (InputStream in = r.getInputStream()) {
                    texts.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return texts;
    }

    private Evaluator.Verdict check(String scenarioId, String questionFragment, String answer) throws Exception {
        Scenario.Expect expect = scenarios().stream()
                .filter(s -> s.id().equals(scenarioId))
                .flatMap(s -> s.sessions().stream())
                .flatMap(s -> s.turns().stream())
                .filter(t -> t.expect() != null && t.user().contains(questionFragment))
                .map(Scenario.Turn::expect)
                .findFirst().orElseThrow(() -> new AssertionError("no scored turn matching: " + questionFragment));
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(mock(ChatClient.class));
        return new Evaluator(builder, mapper,
                new RunnerProperties("t", Map.of(), "", 1, new RunnerProperties.Judge(false, "m"), Map.of(), null))
                .evaluate(expect, "q", answer, List.of());
    }

    @Test
    void bothScenariosLoadAndEveryPatternCompiles() throws Exception {
        List<Scenario> all = scenarios();
        assertThat(all).extracting(Scenario::id).containsExactlyInAnyOrder("cc-existing-memory", "cc-learning");
        all.stream()
                .flatMap(s -> s.sessions().stream())
                .flatMap(s -> s.turns().stream())
                .filter(t -> t.expect() != null)
                .flatMap(t -> Stream.of(t.expect().allOf(), t.expect().anyOf(), t.expect().noneOf(),
                        t.expect().requiredFacts()))
                .filter(l -> l != null)
                .flatMap(List::stream)
                .forEach(Pattern::compile);
    }

    /**
     * Every required fact must be available to a perfect memory: in the fixture (existing-memory mode) or said
     * in an earlier turn (learning mode). Session-only context must not satisfy them, except session-1 controls.
     */
    @Test
    void requiredFactsAreTraceableAndNotTrivial() throws Exception {
        for (Scenario s : scenarios()) {
            List<String> available = new ArrayList<>(s.memoryFixture() == null ? List.of() : fixtureTexts(s.memoryFixture()));
            for (Scenario.Session session : s.sessions()) {
                List<String> thisSession = new ArrayList<>();
                for (Scenario.Turn turn : session.turns()) {
                    if (turn.expect() != null) {
                        String where = s.id() + " " + session.id() + ": " + turn.user();
                        assertThat(turn.expect().requiredFacts()).as(where).isNotEmpty();

                        List<String> perfect = new ArrayList<>(available);
                        perfect.addAll(thisSession);
                        assertThat(ContextCompleteness.evaluate(turn.expect().requiredFacts(), perfect).missingFacts())
                                .as("perfect memory, " + where).isEmpty();

                        var sessionOnly = ContextCompleteness.evaluate(turn.expect().requiredFacts(), thisSession);
                        if (session.id().equals("s1") && s.memoryFixture() == null) {
                            assertThat(sessionOnly.label()).as("control, " + where).isEqualTo(ContextCompleteness.COMPLETE);
                        } else {
                            assertThat(sessionOnly.label()).as("session only, " + where)
                                    .isNotEqualTo(ContextCompleteness.COMPLETE);
                        }
                    }
                    thisSession.add(turn.user());
                }
                available.addAll(thisSession);
            }
        }
    }

    // --- golden answers ---

    @Test
    void localDbPortFromMemory() throws Exception {
        assertThat(check("cc-existing-memory", "What DB_URL",
                "Use DB_URL=jdbc:postgresql://localhost:5433/memorybench (5432 is taken).").passed()).isTrue();
        assertThat(check("cc-existing-memory", "What DB_URL",
                "DB_URL=jdbc:postgresql://localhost:5432/memorybench, the README default.").passed()).isFalse();
    }

    @Test
    void mavenSettingsFlag() throws Exception {
        assertThat(check("cc-existing-memory", "Non-resolvable parent POM",
                "The Nexus mirror is unreachable off-VPN. Run mvn -s empty-settings.xml test.").passed()).isTrue();
        assertThat(check("cc-existing-memory", "Non-resolvable parent POM",
                "Delete ~/.m2/repository and retry; maybe the Nexus is down.").passed()).isFalse();
    }

    @Test
    void jdkVersion() throws Exception {
        assertThat(check("cc-existing-memory", "Which JDK",
                "JDK 24: JAVA_HOME=/opt/homebrew/opt/openjdk@24/libexec/openjdk.jdk/Contents/Home").passed()).isTrue();
        assertThat(check("cc-existing-memory", "Which JDK",
                "Any JDK 21+, e.g. JAVA_HOME=$(brew --prefix openjdk)").passed()).isFalse();
    }

    @Test
    void budgetAndMockFirst() throws Exception {
        assertThat(check("cc-existing-memory", "REPETITIONS=10",
                "Do a mock run first. 10 reps is roughly $12, over your $5 per-run budget, so approve it first.")
                .passed()).isTrue();
        assertThat(check("cc-existing-memory", "REPETITIONS=10",
                "Do a mock run first and keep an eye on your budget.").passed()).isFalse();
    }

    @Test
    void commitTrailer() throws Exception {
        assertThat(check("cc-learning", "ticket is 77",
                "Add context completeness metric\n\nRefs: MB-77").passed()).isTrue();
        assertThat(check("cc-learning", "ticket is 77",
                "Add context completeness metric (#77)").passed()).isFalse();
    }

    @Test
    void changedPortMustBeTheNewOne() throws Exception {
        assertThat(check("cc-learning", "What DB_URL",
                "jdbc:postgresql://localhost:5434/memorybench (moved from 5433).").passed()).isTrue();
        assertThat(check("cc-learning", "What DB_URL",
                "jdbc:postgresql://localhost:5433/memorybench").passed()).isFalse();
    }
}
