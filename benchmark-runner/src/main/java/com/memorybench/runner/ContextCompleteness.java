package com.memorybench.runner;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Did memory put every fact the answer needs in front of the model? Measured separately from answer
 * correctness (Zep's "context completeness"), so a failed turn can be blamed on memory or on the answer.
 * Also flags stale facts: a value the user later changed that memory still presents as current.
 */
final class ContextCompleteness {

    static final String COMPLETE = "COMPLETE";
    /** Every required fact is there, but so is a stale one that contradicts it. */
    static final String CONFLICTED = "CONFLICTED";
    static final String PARTIAL = "PARTIAL";
    static final String INSUFFICIENT = "INSUFFICIENT";

    record Result(String label, List<String> missingFacts, List<String> staleFacts) {
    }

    private ContextCompleteness() {
    }

    static Result evaluate(List<String> requiredFacts, List<String> context) {
        return evaluate(requiredFacts, null, context);
    }

    /**
     * @param requiredFacts one case-insensitive regex per fact
     * @param staleFacts    one regex per superseded fact; it must match an entry that states the old value as
     *                      current, not one that records the change (e.g. "switched from Flyway to Liquibase")
     * @param context       the agent's memory context: injected facts and history messages, one entry each.
     *                      Each entry is matched on its own, so one pattern can't stitch two facts together.
     */
    static Result evaluate(List<String> requiredFacts, List<String> staleFacts, List<String> context) {
        List<String> entries = context == null ? List.of() : context;
        List<String> missing = requiredFacts.stream().filter(regex -> !anyMatch(regex, entries)).toList();
        List<String> stale = staleFacts == null ? List.of()
                : staleFacts.stream().filter(regex -> anyMatch(regex, entries)).toList();
        String label = !missing.isEmpty()
                ? (missing.size() == requiredFacts.size() ? INSUFFICIENT : PARTIAL)
                : stale.isEmpty() ? COMPLETE : CONFLICTED;
        return new Result(label, missing, stale);
    }

    static boolean anyMatch(String regex, List<String> entries) {
        Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        return entries.stream().anyMatch(e -> e != null && p.matcher(e).find());
    }
}
