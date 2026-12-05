package com.memorybench.runner;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RunConfigTest {

    private static RunnerProperties props(int reps) {
        return new RunnerProperties("t", Map.of(), "classpath*:scenarios/*.json", reps,
                new RunnerProperties.Judge(true, "claude-haiku-5-5"), Map.of(), null);
    }

    private static Map<String, Map<String, Object>> agents(int topK, boolean reversed) {
        Map<String, Object> smart = reversed ? new LinkedHashMap<>() : new HashMap<>();
        if (reversed) {
            smart.put("topK", topK);
            smart.put("mode", "SMART");
        } else {
            smart.put("mode", "SMART");
            smart.put("topK", topK);
        }
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        m.put("smart", smart);
        return m;
    }

    @Test
    void sameSettingsGiveTheSameHashWhateverTheMapOrder() throws Exception {
        assertThat(RunConfig.build(props(3), agents(5, false)).configHash())
                .isEqualTo(RunConfig.build(props(3), agents(5, true)).configHash());
    }

    @Test
    void anySettingThatMovesResultsChangesTheHash() throws Exception {
        String base = RunConfig.build(props(3), agents(5, false)).configHash();
        assertThat(RunConfig.build(props(3), agents(8, false)).configHash()).isNotEqualTo(base);
        assertThat(RunConfig.build(props(1), agents(5, false)).configHash()).isNotEqualTo(base);
    }

    @Test
    void snapshotRecordsScenarioAndJudgePromptHashes() throws Exception {
        var s = RunConfig.build(props(3), agents(5, false));
        assertThat(s.scenariosSha256()).hasSize(64).isEqualTo(RunConfig.scenariosSha256("classpath*:scenarios/*.json"));
        assertThat(s.judgePromptSha256()).isEqualTo(RunConfig.sha256(Evaluator.JUDGE_PROMPT));
        assertThat(s.json()).contains("\"topK\":5", "\"promptSha256\"");
    }
}
