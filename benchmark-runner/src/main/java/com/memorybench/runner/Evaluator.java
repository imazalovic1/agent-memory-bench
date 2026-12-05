package com.memorybench.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Scores one answer: deterministic regex checks first (cheap, reproducible),
 * then an optional LLM judge for things regexes can't see.
 */
@Component
class Evaluator {

    private static final Logger log = LoggerFactory.getLogger(Evaluator.class);

    static final String JUDGE_PROMPT = """
            You are grading an AI assistant in a benchmark about long-term memory.
            You get: everything the user told the assistant in EARLIER sessions (ground truth),
            the CURRENT question, what a correct answer must do, and the assistant's ANSWER.

            Decide:
            - pass: does the answer satisfy the expectation, consistent with the ground truth
              (including later corrections overriding earlier statements)?
            - askedForKnownInfo: did the assistant ask the user for information that the user
              had already provided in earlier sessions?

            Grade only what "A CORRECT ANSWER MUST" states. The earlier messages tell you what the user
            said, not extra criteria: don't fail an answer for breaking a rule or convention from them
            unless the expectation names it. When the turn says the code is checked separately, don't
            judge the code at all.

            Respond with JSON only, no prose, no code fences:
            {"pass": true|false, "askedForKnownInfo": true|false, "reason": "<one sentence>"}
            """;

    /**
     * @param passed     null when the regex checks passed but the judge could not give a verdict
     *                   (the turn is then left out of pass% instead of counting as a failure)
     * @param judgeError the judge failed twice (call error or unparseable response)
     */
    record Verdict(Boolean passed, Boolean askedForKnownInfo, String reason, List<String> failedChecks,
                   boolean judgeError) {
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
            return new Verdict(deterministicPass, null, failed.isEmpty() ? "regex checks passed" : "regex checks failed",
                    failed, false);
        }

        // Change requests: tests and convention checks grade the code, so the judge must not grade it too
        String expectation = expect.verify() == null ? expect.judge() : expect.judge()
                + "\n(The code is checked separately by tests and convention checks in the working copy. "
                + "Judge only this expectation, not the code.)";
        JudgeResult jr = askJudge(expectation, question, text, earlierUserMessages);
        if (jr == null) {
            // A judge outage must not look like the agent failing: regex failures still fail, otherwise unknown
            failed.add("judge-error");
            return new Verdict(deterministicPass ? null : false, null, "judge error", failed, true);
        }
        if (!jr.pass()) {
            failed.add("judge");
        }
        return new Verdict(deterministicPass && jr.pass(), jr.askedForKnownInfo(), jr.reason(), failed, false);
    }

    record JudgeResult(boolean pass, Boolean askedForKnownInfo, String reason) {
    }

    /** Parses the judge's JSON, tolerating prose or code fences around it. Throws if there is no usable JSON. */
    static JudgeResult parseJudge(ObjectMapper mapper, String raw) throws Exception {
        int start = raw == null ? -1 : raw.indexOf('{');
        int end = raw == null ? -1 : raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("no JSON object in judge response");
        }
        JsonNode node = mapper.readTree(raw.substring(start, end + 1));
        if (!node.has("pass")) {
            throw new IllegalArgumentException("judge response has no 'pass' field");
        }
        return new JudgeResult(node.path("pass").asBoolean(false),
                node.has("askedForKnownInfo") ? node.path("askedForKnownInfo").asBoolean() : null,
                node.path("reason").asText(""));
    }

    /** Returns null if the judge fails twice. */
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
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                ChatResponse response = judge.prompt()
                        .system(JUDGE_PROMPT)
                        .user(content)
                        // room for adaptive thinking (on by default on Haiku 5.5) plus the JSON verdict
                        .options(AnthropicChatOptions.builder().model(props.judge().model()).maxTokens(2048).build())
                        .call()
                        .chatResponse();
                return parseJudge(mapper, text(response));
            } catch (Exception e) {
                log.warn("Judge attempt {} failed: {}", attempt, e.getMessage());
            }
        }
        return null;
    }

    /**
     * Joins the text of every generation. With thinking on, Spring AI's first generation is usually the
     * thinking block, whose text is empty, so {@code .content()} would return "".
     */
    static String text(ChatResponse response) {
        if (response == null || response.getResults() == null) {
            return "";
        }
        return response.getResults().stream()
                .map(Generation::getOutput)
                .filter(Objects::nonNull)
                .map(m -> m.getText())
                .filter(t -> t != null && !t.isBlank())
                .collect(Collectors.joining("\n"));
    }

    private static boolean matches(String regex, String text) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(text).find();
    }
}
