package com.memorybench.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Scores one answer: deterministic regex checks first (cheap, reproducible),
 * then an optional LLM judge for things regexes can't see.
 */
@Component
class Evaluator {

    private static final Logger log = LoggerFactory.getLogger(Evaluator.class);

    private static final String JUDGE_PROMPT = """
            You are grading an AI assistant in a benchmark about long-term memory.
            You get: everything the user told the assistant in EARLIER sessions (ground truth),
            the CURRENT question, what a correct answer must do, and the assistant's ANSWER.

            Decide:
            - pass: does the answer satisfy the expectation, consistent with the ground truth
              (including later corrections overriding earlier statements)?
            - askedForKnownInfo: did the assistant ask the user for information that the user
              had already provided in earlier sessions?

            Respond with JSON only, no prose, no code fences:
            {"pass": true|false, "askedForKnownInfo": true|false, "reason": "<one sentence>"}
            """;

    record Verdict(boolean passed, Boolean askedForKnownInfo, String reason, List<String> failedChecks) {
    }

    private final ChatClient judge;
    private final ObjectMapper mapper;
    private final RunnerProperties props;

    Evaluator(ChatClient.Builder builder, ObjectMapper mapper, RunnerProperties props) {
        this.judge = builder.build();
        this.mapper = mapper;
        this.props = props;
    }

    Verdict evaluate(Scenario.Expect expect, String question, String answer, List<String> earlierUserMessages) {
        List<String> failed = new ArrayList<>();
        String text = answer == null ? "" : answer;

        if (expect.allOf() != null) {
            expect.allOf().stream().filter(p -> !matches(p, text)).forEach(p -> failed.add("allOf:" + p));
        }
        if (expect.anyOf() != null && !expect.anyOf().isEmpty()
                && expect.anyOf().stream().noneMatch(p -> matches(p, text))) {
            failed.add("anyOf:" + expect.anyOf());
        }
        if (expect.noneOf() != null) {
            expect.noneOf().stream().filter(p -> matches(p, text)).forEach(p -> failed.add("noneOf:" + p));
        }

        boolean deterministicPass = failed.isEmpty();

        if (!props.judge().enabled() || expect.judge() == null || expect.judge().isBlank()) {
            return new Verdict(deterministicPass, null, failed.isEmpty() ? "regex checks passed" : "regex checks failed", failed);
        }

        JudgeResult jr = askJudge(expect.judge(), question, text, earlierUserMessages);
        boolean passed = deterministicPass && jr.pass();
        if (!jr.pass()) {
            failed.add("judge");
        }
        return new Verdict(passed, jr.askedForKnownInfo(), jr.reason(), failed);
    }

    private record JudgeResult(boolean pass, Boolean askedForKnownInfo, String reason) {
    }

    private JudgeResult askJudge(String expectation, String question, String answer, List<String> earlier) {
        String content = """
                EARLIER USER MESSAGES (ground truth, oldest first):
                %s

                CURRENT QUESTION:
                %s

                A CORRECT ANSWER MUST:
                %s

                ANSWER:
                %s
                """.formatted(earlier.isEmpty() ? "(none)" : "- " + String.join("\n- ", earlier),
                question, expectation, answer);
        try {
            String raw = judge.prompt()
                    .system(JUDGE_PROMPT)
                    .user(content)
                    .options(AnthropicChatOptions.builder().model(props.judge().model()).maxTokens(512).build())
                    .call()
                    .content();
            String json = raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1);
            JsonNode node = mapper.readTree(json);
            return new JudgeResult(node.path("pass").asBoolean(false),
                    node.has("askedForKnownInfo") ? node.path("askedForKnownInfo").asBoolean() : null,
                    node.path("reason").asText(""));
        } catch (Exception e) {
            log.warn("Judge failed, counting as not passed: {}", e.getMessage());
            return new JudgeResult(false, null, "judge error: " + e.getMessage());
        }
    }

    private static boolean matches(String regex, String text) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(text).find();
    }
}
