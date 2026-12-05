package com.memorybench.runner;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BenchmarkRunnerVerifyTest {

    private static Evaluator.Verdict verdict(Boolean passed, boolean judgeError) {
        return new Evaluator.Verdict(passed, false, "r", judgeError ? List.of("judge-error") : List.of(), judgeError);
    }

    @Test
    void failedCheckFailsAnOtherwisePassingTurn() {
        var v = BenchmarkRunner.withVerify(verdict(true, false),
                new Agent.VerifyResult(false, List.of("hidden-tests"), "out", 10));
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).containsExactly("verify:hidden-tests");
    }

    @Test
    void passingChecksKeepTheVerdict() {
        assertThat(BenchmarkRunner.withVerify(verdict(true, false),
                new Agent.VerifyResult(true, List.of(), "", 10)).passed()).isTrue();
        assertThat(BenchmarkRunner.withVerify(verdict(false, false),
                new Agent.VerifyResult(true, List.of(), "", 10)).passed()).isFalse();
        // a judge error stays unknown when the checks pass
        assertThat(BenchmarkRunner.withVerify(verdict(null, true),
                new Agent.VerifyResult(true, List.of(), "", 10)).passed()).isNull();
    }

    @Test
    void failedCheckWinsOverAJudgeError() {
        assertThat(BenchmarkRunner.withVerify(verdict(null, true),
                new Agent.VerifyResult(false, List.of("hidden-tests"), "", 10)).passed()).isFalse();
    }

    @Test
    void agentsWithoutAWorkingCopyFailTheTurn() {
        var v = BenchmarkRunner.withVerify(verdict(true, false), null);
        assertThat(v.passed()).isFalse();
        assertThat(v.failedChecks()).containsExactly("verify:unsupported");
    }
}
