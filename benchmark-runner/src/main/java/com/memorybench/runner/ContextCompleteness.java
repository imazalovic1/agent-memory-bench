package com.memorybench.runner;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Did memory put every fact the answer needs in front of the model? Measured separately from answer
 * correctness (Zep's "context completeness"), so a failed turn can be blamed on memory or on the answer.
 */
final class ContextCompleteness {

    static final String COMPLETE = "COMPLETE";
    static final String PARTIAL = "PARTIAL";
    static final String INSUFFICIENT = "INSUFFICIENT";

    record Result(String label, List<String> missingFacts) {
    }

    private ContextCompleteness() {
    }

    /**
     * @param requiredFacts one case-insensitive regex per fact
     * @param context       the agent's memory context: injected facts and history messages, one entry each.
     *                      Each entry is matched on its own, so one pattern can't stitch two facts together.
     */
    static Result evaluate(List<String> requiredFacts, List<String> context) {
        List<String> entries = context == null ? List.of() : context;
        List<String> missing = requiredFacts.stream()
                .filter(regex -> {
                    Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
                    return entries.stream().noneMatch(e -> e != null && p.matcher(e).find());
                })
                .toList();
        String label = missing.isEmpty() ? COMPLETE
                : missing.size() == requiredFacts.size() ? INSUFFICIENT
                : PARTIAL;
        return new Result(label, missing);
    }
}
