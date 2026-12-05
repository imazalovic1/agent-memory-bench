package com.memorybench.dashboard;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * Read-only queries over bench_event, the table the benchmark runner writes.
 * The summary uses the same definitions as the runner's report (ResultStore.summary), so the dashboard
 * and the terminal table agree. Change both together.
 */
@Repository
class ResultsRepository {

    private final JdbcTemplate jdbc;

    ResultsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private volatile boolean columnsChecked;

    /**
     * True once the runner has created bench_event. Tables from older runner versions lack the newer
     * columns; adding them (all nullable) lets the queries below run on any history.
     */
    boolean hasResults() {
        boolean exists = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT to_regclass('public.bench_event') IS NOT NULL", Boolean.class));
        if (exists && !columnsChecked) {
            for (String column : List.of("judge_error BOOLEAN", "facts_stored INT", "context_completeness TEXT",
                    "missing_facts TEXT", "stale_facts TEXT", "stored_completeness TEXT", "write_check TEXT",
                    "write_check_failures TEXT", "verify_passed BOOLEAN", "verify_output TEXT", "verify_ms BIGINT", "category TEXT", "retrieved TEXT",
                    "memory_files_read TEXT", "read_completeness TEXT", "unindexed_files TEXT", "num_turns INT", "cache_read_tokens INT", "cache_write_tokens INT")) {
                jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS " + column);
            }
            columnsChecked = true;
        }
        return exists;
    }

    List<Map<String, Object>> runs() {
        if (!hasResults()) {
            return List.of();
        }
        List<Map<String, Object>> runs = jdbc.queryForList("""
                SELECT run_id,
                       string_agg(DISTINCT variant, ',' ORDER BY variant)  AS variants,
                       string_agg(DISTINCT scenario, ',' ORDER BY scenario) AS scenarios,
                       max(repetition)                                      AS reps,
                       count(*) FILTER (WHERE scored)                       AS scored,
                       min(created_at)                                      AS started,
                       max(created_at)                                      AS finished
                FROM bench_event
                GROUP BY run_id
                ORDER BY min(created_at) DESC""");
        // runs from before settings were saved have no bench_run row
        Map<String, String> hashes = new java.util.HashMap<>();
        if (hasRunTable()) {
            jdbc.queryForList("SELECT run_id, config_hash FROM bench_run")
                    .forEach(r -> hashes.put((String) r.get("run_id"), (String) r.get("config_hash")));
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, Object> r : runs) {
            Map<String, Object> row = new java.util.LinkedHashMap<>(r);
            row.put("config_hash", hashes.get((String) r.get("run_id")));
            out.add(row);
        }
        return out;
    }

    private boolean hasRunTable() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT to_regclass('public.bench_run') IS NOT NULL", Boolean.class));
    }

    /** The run's saved settings (bench_run), or null for runs from before settings were recorded. */
    Map<String, Object> settings(String runId) {
        if (!hasRunTable()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT run_id, started_at, config_hash, git_sha, scenarios_sha256, judge_prompt_sha256,
                       config::text AS config
                FROM bench_run WHERE run_id = ?""", runId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Map<String, Object>> byCategory(String runId) {
        if (!hasResults()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT coalesce(category, 'uncategorized') AS category, variant,
                       count(*) FILTER (WHERE passed IS NOT NULL) AS judged,
                       count(*) FILTER (WHERE passed)             AS passed
                FROM bench_event
                WHERE run_id = ? AND scored
                GROUP BY 1, 2
                ORDER BY 1, 2""", runId);
    }

    List<Map<String, Object>> summary(String runId) {
        if (!hasResults()) {
            return List.of();
        }
        return jdbc.queryForList("""
                WITH per_rep AS (
                    SELECT variant, repetition,
                           100.0 * count(*) FILTER (WHERE scored AND passed)
                                 / NULLIF(count(*) FILTER (WHERE scored AND passed IS NOT NULL), 0) AS pct
                    FROM bench_event WHERE run_id = ?
                    GROUP BY variant, repetition
                ), spread AS (
                    SELECT variant, count(pct) AS reps, round(min(pct), 1) AS min_pct, round(max(pct), 1) AS max_pct,
                           round(stddev_samp(pct), 1) AS sd_pct
                    FROM per_rep GROUP BY variant
                )
                SELECT e.variant, s.reps, s.min_pct, s.max_pct, s.sd_pct,
                       count(*) FILTER (WHERE scored)                                           AS scored_turns,
                       count(*) FILTER (WHERE scored AND passed)                                AS passed_turns,
                       round(100.0 * count(*) FILTER (WHERE scored AND passed)
                             / NULLIF(count(*) FILTER (WHERE scored AND passed IS NOT NULL), 0), 1) AS pass_pct,
                       count(*) FILTER (WHERE judge_error)                                      AS judge_errors,
                       count(*) FILTER (WHERE asked_known)                                      AS asked_known,
                       round(100.0 * count(*) FILTER (WHERE context_completeness IN ('COMPLETE', 'CONFLICTED'))
                             / NULLIF(count(context_completeness), 0), 1)                       AS ctx_pct,
                       count(*) FILTER (WHERE scored AND stale_facts IS NOT NULL)              AS stale_ctx,
                       count(*) FILTER (WHERE passed = false
                                        AND context_completeness IN ('PARTIAL', 'INSUFFICIENT')) AS mem_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness IN ('PARTIAL', 'INSUFFICIENT')
                                        AND stored_completeness <> 'COMPLETE')                  AS write_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness IN ('PARTIAL', 'INSUFFICIENT')
                                        AND stored_completeness = 'COMPLETE')                   AS read_fail,
                       count(stored_completeness)                                              AS store_checked,
                       count(*) FILTER (WHERE passed = false AND context_completeness = 'CONFLICTED') AS stale_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness = 'COMPLETE')  AS ans_fail,
                       -- abstention turns need no memory facts: failing one means the agent invented an answer
                       count(*) FILTER (WHERE passed = false AND context_completeness IS NULL
                                        AND category = 'abstention')                         AS abstain_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness IS NULL
                                        AND category IS DISTINCT FROM 'abstention')          AS unclassified_fail,
                       count(write_check)                                                      AS write_checks,
                       count(*) FILTER (WHERE write_check = 'PASS')                            AS write_pass,
                       count(verify_passed)                                                    AS verify_checks,
                       count(*) FILTER (WHERE verify_passed)                                   AS verify_pass,
                       coalesce(sum(input_tokens)  FILTER (WHERE event_type = 'chat'), 0)       AS chat_in,
                       coalesce(sum(output_tokens) FILTER (WHERE event_type = 'chat'), 0)       AS chat_out,
                       coalesce(sum(input_tokens + output_tokens) FILTER (WHERE event_type = 'memory'), 0) AS memory_tokens,
                       round(sum(cost_usd), 4)                                                  AS cost_usd,
                       round(avg(latency_ms) FILTER (WHERE event_type = 'chat'))                AS avg_latency_ms,
                       round(avg(num_turns) FILTER (WHERE event_type = 'chat'), 1)              AS avg_turns
                FROM bench_event e
                LEFT JOIN spread s ON s.variant = e.variant
                WHERE e.run_id = ?
                GROUP BY e.variant, s.reps, s.min_pct, s.max_pct, s.sd_pct
                ORDER BY e.variant""", runId, runId);
    }

    List<Map<String, Object>> tokensBySession(String runId) {
        if (!hasResults()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT scenario, session_idx, variant, round(avg(input_tokens)) AS avg_input_tokens
                FROM bench_event
                WHERE run_id = ? AND event_type = 'chat'
                GROUP BY scenario, session_idx, variant
                ORDER BY scenario, session_idx, variant""", runId);
    }

    /** Every chat turn and every memory row of the run, oldest first, for the drill-down. */
    List<Map<String, Object>> events(String runId) {
        if (!hasResults()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT id, variant, scenario, repetition, session_idx, session_id, turn_idx, event_type, model,
                       input_tokens, output_tokens, cost_usd, latency_ms, scored, passed, asked_known, judge_error,
                       retrieved_facts, facts_stored, context_completeness, missing_facts, stale_facts,
                       stored_completeness, write_check, write_check_failures, failed_checks, judge_reason,
                       question, answer, num_turns, verify_passed, verify_output, verify_ms,
                       category, retrieved, memory_files_read, read_completeness, unindexed_files
                FROM bench_event
                WHERE run_id = ?
                ORDER BY scenario, repetition, session_idx, turn_idx NULLS LAST, variant""", runId);
    }
}
