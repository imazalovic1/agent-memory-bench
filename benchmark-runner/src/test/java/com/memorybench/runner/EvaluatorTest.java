package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class EvaluatorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static RunnerProperties props(boolean judgeEnabled) {
        return new RunnerProperties("test", Map.of(), "", 1,
                new RunnerProperties.Judge(judgeEnabled, "claude-haiku-5-5"), Map.of(), null);
    }

    private Evaluator evaluator(boolean judgeEnabled, ChatClient client) {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(client);
        return new Evaluator(builder, mapper, props(judgeEnabled));
    }

    private Evaluator regexOnly() {
        return evaluator(false, mock(ChatClient.class));
    }

    private static Scenario.Expect expect(List<String> allOf, List<String> anyOf, List<String> noneOf) {
        return new Scenario.Expect(allOf, anyOf, noneOf, "judge text", null, null, null, null);
    }

    // --- deterministic checks ---

    @Test
    void allOfRequiresEveryPatternCaseInsensitive() {
        var e = expect(List.of("record", "BigDecimal"), null, null);
        assertThat(regexOnly().evaluate(e, "q", "public RECORD X(bigdecimal v) {}", List.of()).passed()).isTrue();

        var v = regexOnly().evaluate(e, "q", "public record X(double v) {}", List.of());
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).containsExactly("allOf:BigDecimal");
    }

    @Test
    void anyOfRequiresAtLeastOne() {
        var e = expect(null, List.of("liquibase", "changeSet"), null);
        assertThat(regexOnly().evaluate(e, "q", "databaseChangeLog:\n  - changeSet:", List.of()).passed()).isTrue();
        assertThat(regexOnly().evaluate(e, "q", "V1__create.sql", List.of()).passed()).isFalse();
    }

    @Test
    void noneOfRejectsAnyMatch() {
        var e = expect(null, null, List.of("import\\s+lombok"));
        var v = regexOnly().evaluate(e, "q", "import lombok.Data;", List.of());
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).containsExactly("noneOf:import\\s+lombok");
    }

    @Test
    void nullAnswerIsTreatedAsEmpty() {
        var e = expect(List.of("x"), null, null);
        assertThat(regexOnly().evaluate(e, "q", null, List.of()).passed()).isFalse();
    }

    // --- judge parsing ---

    @Test
    void parseJudgeHandlesFencesAndProse() throws Exception {
        var r = Evaluator.parseJudge(mapper, """
                Sure:
                ```json
                {"pass": true, "askedForKnownInfo": false, "reason": "ok"}
                ```""");
        assertThat(r.pass()).isTrue();
        assertThat(r.askedForKnownInfo()).isFalse();
        assertThat(r.reason()).isEqualTo("ok");
    }

    @Test
    void parseJudgeAllowsMissingAskedFlag() throws Exception {
        assertThat(Evaluator.parseJudge(mapper, "{\"pass\": false}").askedForKnownInfo()).isNull();
    }

    @Test
    void parseJudgeRejectsGarbage() {
        assertThatThrownBy(() -> Evaluator.parseJudge(mapper, "I cannot grade this")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> Evaluator.parseJudge(mapper, "{\"reason\": \"no verdict\"}")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> Evaluator.parseJudge(mapper, null)).isInstanceOf(Exception.class);
    }

    // --- judge integration ---

    @Test
    void judgeErrorWithPassingRegexIsUnknownNotFail() {
        ChatClient client = mock(ChatClient.class);
        when(client.prompt()).thenThrow(new RuntimeException("overloaded"));

        var v = evaluator(true, client).evaluate(expect(List.of("ok"), null, null), "q", "ok", List.of());

        assertThat(v.passed()).isNull();
        assertThat(v.judgeError()).isTrue();
        assertThat(v.failedChecks()).containsExactly("judge-error");
        verify(client, times(2)).prompt();   // retried once
    }

    @Test
    void judgeErrorWithFailingRegexStillFails() {
        ChatClient client = mock(ChatClient.class);
        when(client.prompt()).thenThrow(new RuntimeException("overloaded"));

        var v = evaluator(true, client).evaluate(expect(List.of("missing"), null, null), "q", "ok", List.of());

        assertThat(v.passed()).isFalse();
        assertThat(v.judgeError()).isTrue();
    }

    /** Shaped like a real Claude 5.5 response in Spring AI: an empty thinking generation, then the text. */
    private static ChatResponse thinkingThenText(String text) {
        return new ChatResponse(List.of(
                new Generation(new AssistantMessage("")),
                new Generation(new AssistantMessage(text))));
    }

    @Test
    void textSkipsEmptyThinkingGenerations() {
        assertThat(Evaluator.text(thinkingThenText("{\"pass\": true}"))).isEqualTo("{\"pass\": true}");
        assertThat(Evaluator.text(null)).isEmpty();
    }

    @Test
    void judgeVerdictIsCombinedWithRegex() {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(client.prompt().system(anyString()).user(anyString()).options(any()).call().chatResponse())
                .thenReturn(thinkingThenText("{\"pass\": false, \"askedForKnownInfo\": true, \"reason\": \"asked again\"}"));

        var v = evaluator(true, client).evaluate(expect(List.of("ok"), null, null), "q", "ok", List.of("earlier"));

        assertThat(v.passed()).isFalse();
        assertThat(v.judgeError()).isFalse();
        assertThat(v.askedForKnownInfo()).isTrue();
        assertThat(v.failedChecks()).containsExactly("judge");
    }

    @Test
    void judgePromptLimitsGradingToTheStatedExpectation() {
        // In run cr-example-2 the judge failed a passing change request by applying an earlier team rule itself
        assertThat(Evaluator.JUDGE_PROMPT)
                .contains("Grade only what \"A CORRECT ANSWER MUST\" states")
                .contains("judge the code at all");
    }
}
