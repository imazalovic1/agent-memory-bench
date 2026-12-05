package com.memorybench.runner;

import java.util.ArrayList;
import java.util.List;

/**
 * Write-stage check: after a session ends, did memory store what it should and drop what it shouldn't?
 * Runs against the agent's long-term store (smart: the facts in pgvector; cc-mem: CLAUDE.md + memory files),
 * not against what a turn retrieved, so a failure here means the write or consolidation step went wrong.
 */
final class WriteCheck {

    static final String PASS = "PASS";
    static final String FAIL = "FAIL";

    record Result(String label, List<String> failures) {
    }

    private WriteCheck() {
    }

    static Result evaluate(Scenario.ExpectMemory expect, List<String> storedFacts) {
        List<String> stored = storedFacts == null ? List.of() : storedFacts;
        List<String> failures = new ArrayList<>();
        if (expect.contains() != null) {
            expect.contains().stream().filter(p -> !ContextCompleteness.anyMatch(p, stored))
                    .forEach(p -> failures.add("missing:" + p));
        }
        if (expect.absent() != null) {
            expect.absent().stream().filter(p -> ContextCompleteness.anyMatch(p, stored))
                    .forEach(p -> failures.add("present:" + p));
        }
        return new Result(failures.isEmpty() ? PASS : FAIL, failures);
    }
}
