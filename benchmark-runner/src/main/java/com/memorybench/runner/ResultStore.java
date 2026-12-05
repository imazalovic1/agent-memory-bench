package com.memorybench.runner;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Every agent call and every memory-maintenance call becomes one row in bench_event.
 * Phase 2: point Grafana's Postgres datasource at this table.
 */
@Component
class ResultStore {

    record Event(String runId, String variant, String scenario, int repetition,
                 int sessionIdx, String sessionId, Integer turnIdx, String eventType,
                 String model, int inputTokens, int outputTokens, double costUsd, long latencyMs,
                 boolean scored, Boolean passed, Boolean askedKnown, Boolean judgeError,
                 Integer retrievedFacts, Integer factsStored,
                 String contextCompleteness, String missingFacts, String staleFacts, String storedCompleteness,
                 String writeCheck, String writeCheckFailures,
                 String failedChecks, String judgeReason, String question, String answer,
                 Integer numTurns, Integer cacheReadTokens, Integer cacheWriteTokens,
                 Boolean verifyPassed, String verifyOutput, Long verifyMs,
                 String category, String retrieved, String memoryFilesRead, String readCompleteness,
                 String unindexedFiles) {
    }

    private final JdbcTemplate jdbc;

    ResultStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS bench_event (
                    id              BIGSERIAL PRIMARY KEY,
                    run_id          TEXT        NOT NULL,
                    variant         TEXT        NOT NULL,
                    scenario        TEXT        NOT NULL,
                    repetition      INT         NOT NULL,
                    session_idx     INT         NOT NULL,
                    session_id      TEXT        NOT NULL,
                    turn_idx        INT,
                    event_type      TEXT        NOT NULL,   -- 'chat' | 'memory'
                    model           TEXT,
                    input_tokens    INT         NOT NULL,
                    output_tokens   INT         NOT NULL,
                    cost_usd        NUMERIC(12,6) NOT NULL,
                    latency_ms      BIGINT      NOT NULL,
                    scored          BOOLEAN     NOT NULL,
                    passed          BOOLEAN,                -- NULL when scored but the judge errored
                    asked_known     BOOLEAN,
                    judge_error     BOOLEAN,
                    retrieved_facts INT,                    -- chat rows: facts injected (smart)
                    facts_stored    INT,                    -- memory rows: facts kept after consolidation
                    context_completeness TEXT,              -- scored rows: COMPLETE | PARTIAL | INSUFFICIENT
                    missing_facts   TEXT,                   -- requiredFacts patterns absent from the context
                    stale_facts     TEXT,                   -- staleFacts patterns present in the context
                    stored_completeness TEXT,               -- scored rows: requiredFacts vs the store (+ session)
                    write_check     TEXT,                   -- memory rows: PASS | FAIL of expectMemory
                    write_check_failures TEXT,
                    verify_passed   BOOLEAN,                -- change requests: did every check pass
                    verify_output   TEXT,                   -- tail of each check's output
                    verify_ms       BIGINT,
                    category        TEXT,                   -- scored rows: recall | update | history | combine | ...
                    retrieved       TEXT,                   -- smart: JSON array of the facts retrieved this turn
                    memory_files_read TEXT,                 -- cc-mem: memory topic files opened this session
                    read_completeness TEXT,                 -- cc-mem: requiredFacts vs what the agent actually read
                    unindexed_files TEXT,                   -- cc-mem memory rows: files MEMORY.md doesn't point to
                    num_turns       INT,                    -- Claude Code: model round trips in this answer
                    cache_read_tokens  INT,                 -- Claude Code: part of input_tokens read from cache
                    cache_write_tokens INT,                 -- Claude Code: part of input_tokens written to cache
                    failed_checks   TEXT,
                    judge_reason    TEXT,
                    question        TEXT,
                    answer          TEXT,
                    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
                )""");
        // Tables created before these columns existed
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS judge_error BOOLEAN");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS facts_stored INT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS context_completeness TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS missing_facts TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS num_turns INT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS cache_read_tokens INT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS cache_write_tokens INT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS stale_facts TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS stored_completeness TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS write_check TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS write_check_failures TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS verify_passed BOOLEAN");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS verify_output TEXT");
        jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS verify_ms BIGINT");
        for (String column : List.of("category TEXT", "retrieved TEXT", "memory_files_read TEXT",
                "read_completeness TEXT", "unindexed_files TEXT")) {
            jdbc.execute("ALTER TABLE bench_event ADD COLUMN IF NOT EXISTS " + column);
        }
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS bench_run (
                    run_id              TEXT PRIMARY KEY,
                    started_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
                    config_hash         TEXT NOT NULL,   -- equal hashes = equal settings (models, top-k, judge, scenarios, code)
                    git_sha             TEXT,
                    scenarios_sha256    TEXT,
                    judge_prompt_sha256 TEXT,
                    config              JSONB NOT NULL
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS bench_event_run_idx ON bench_event (run_id, variant)");
    }

    void save(Event e) {
        jdbc.update("""
                        INSERT INTO bench_event (run_id, variant, scenario, repetition, session_idx, session_id,
                            turn_idx, event_type, model, input_tokens, output_tokens, cost_usd, latency_ms,
                            scored, passed, asked_known, judge_error, retrieved_facts, facts_stored,
                            context_completeness, missing_facts, stale_facts, stored_completeness,
                            write_check, write_check_failures, failed_checks, judge_reason, question, answer,
                            num_turns, cache_read_tokens, cache_write_tokens, verify_passed, verify_output, verify_ms,
                            category, retrieved, memory_files_read, read_completeness, unindexed_files)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                e.runId(), e.variant(), e.scenario(), e.repetition(), e.sessionIdx(), e.sessionId(),
                e.turnIdx(), e.eventType(), e.model(), e.inputTokens(), e.outputTokens(), e.costUsd(),
                e.latencyMs(), e.scored(), e.passed(), e.askedKnown(), e.judgeError(), e.retrievedFacts(),
                e.factsStored(), e.contextCompleteness(), e.missingFacts(), e.staleFacts(), e.storedCompleteness(),
                e.writeCheck(), e.writeCheckFailures(), e.failedChecks(), e.judgeReason(),
                e.question(), e.answer(), e.numTurns(), e.cacheReadTokens(), e.cacheWriteTokens(),
                e.verifyPassed(), e.verifyOutput(), e.verifyMs(),
                e.category(), e.retrieved(), e.memoryFilesRead(), e.readCompleteness(), e.unindexedFiles());
    }

    void saveRun(String runId, RunConfig.Snapshot s) {
        jdbc.update("""
                        INSERT INTO bench_run (run_id, config_hash, git_sha, scenarios_sha256, judge_prompt_sha256, config)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb)
                        ON CONFLICT (run_id) DO UPDATE SET config_hash = EXCLUDED.config_hash,
                            git_sha = EXCLUDED.git_sha, scenarios_sha256 = EXCLUDED.scenarios_sha256,
                            judge_prompt_sha256 = EXCLUDED.judge_prompt_sha256, config = EXCLUDED.config""",
                runId, s.configHash(), s.gitSha(), s.scenariosSha256(), s.judgePromptSha256(), s.json());
    }

    /** Pass rate per category and variant: aggregates hide where memory systems differ (updates, history...). */
    List<Map<String, Object>> byCategory(String runId) {
        return jdbc.queryForList("""
                SELECT coalesce(category, 'uncategorized') AS category, variant,
                       count(*) FILTER (WHERE passed IS NOT NULL)                         AS judged,
                       count(*) FILTER (WHERE passed)                                     AS passed,
                       round(100.0 * count(*) FILTER (WHERE passed)
                             / NULLIF(count(*) FILTER (WHERE passed IS NOT NULL), 0), 1)  AS pass_pct
                FROM bench_event
                WHERE run_id = ? AND scored
                GROUP BY coalesce(category, 'uncategorized'), variant
                ORDER BY 1, 2""", runId);
    }

    /** Claude Code memory use: offered vs actually read, and memory files the index doesn't point to. */
    List<Map<String, Object>> memoryUse(String runId) {
        return jdbc.queryForList("""
                SELECT variant,
                       count(*) FILTER (WHERE scored AND read_completeness IS NOT NULL)      AS measured,
                       count(*) FILTER (WHERE scored AND context_completeness IN ('COMPLETE', 'CONFLICTED')) AS offered,
                       count(*) FILTER (WHERE scored AND read_completeness = 'COMPLETE')     AS read_all,
                       count(*) FILTER (WHERE scored AND context_completeness IN ('COMPLETE', 'CONFLICTED')
                                        AND read_completeness IS NOT NULL AND read_completeness <> 'COMPLETE') AS offered_not_read,
                       count(*) FILTER (WHERE event_type = 'memory' AND unindexed_files IS NOT NULL) AS unindexed_sessions
                FROM bench_event
                WHERE run_id = ?
                GROUP BY variant
                HAVING count(*) FILTER (WHERE read_completeness IS NOT NULL) > 0
                    OR count(*) FILTER (WHERE unindexed_files IS NOT NULL) > 0
                ORDER BY variant""", runId);
    }

    /**
     * Headline numbers per variant. The spread columns (reps, min/max/sd of pass%) come from pass% computed
     * per repetition: with few scored turns, a gap between variants smaller than the spread is likely noise.
     */
    List<Map<String, Object>> summary(String runId) {
        return jdbc.queryForList("""
                WITH per_rep AS (
                    SELECT variant, repetition,
                           100.0 * count(*) FILTER (WHERE scored AND passed)
                                 / NULLIF(count(*) FILTER (WHERE scored AND passed IS NOT NULL), 0) AS pct
                    FROM bench_event
                    WHERE run_id = ?
                    GROUP BY variant, repetition
                ), spread AS (
                    SELECT variant,
                           count(pct)                      AS reps,
                           round(min(pct), 1)              AS min_pct,
                           round(max(pct), 1)              AS max_pct,
                           round(stddev_samp(pct), 1)      AS sd_pct   -- NULL with a single repetition
                    FROM per_rep
                    GROUP BY variant
                )
                SELECT e.variant,
                       s.reps, s.min_pct, s.max_pct, s.sd_pct,
                       count(*) FILTER (WHERE scored)                                        AS scored_turns,
                       round(100.0 * count(*) FILTER (WHERE scored AND passed)
                             / NULLIF(count(*) FILTER (WHERE scored AND passed IS NOT NULL), 0), 1)
                                                                                             AS pass_pct,
                       count(*) FILTER (WHERE judge_error)                                   AS judge_errors,
                       count(*) FILTER (WHERE asked_known)                                   AS asked_known,
                       round(100.0 * count(*) FILTER (WHERE context_completeness IN ('COMPLETE', 'CONFLICTED'))
                             / NULLIF(count(context_completeness), 0), 1)                    AS ctx_pct,
                       count(*) FILTER (WHERE scored AND stale_facts IS NOT NULL)           AS stale_ctx,
                       -- failed turns, by what memory gave the model:
                       -- a needed fact missing (split by whether it was ever stored) | facts there plus a stale
                       -- one | clean context and the answer was still wrong
                       count(*) FILTER (WHERE passed = false
                                        AND context_completeness IN ('PARTIAL', 'INSUFFICIENT')) AS mem_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness IN ('PARTIAL', 'INSUFFICIENT')
                                        AND stored_completeness <> 'COMPLETE')               AS write_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness IN ('PARTIAL', 'INSUFFICIENT')
                                        AND stored_completeness = 'COMPLETE')                AS read_fail,
                       count(stored_completeness)                                           AS store_checked,
                       count(*) FILTER (WHERE passed = false AND context_completeness = 'CONFLICTED') AS stale_fail,
                       count(*) FILTER (WHERE passed = false AND context_completeness = 'COMPLETE')  AS ans_fail,
                       count(write_check)                                                   AS write_checks,
                       count(*) FILTER (WHERE write_check = 'PASS')                         AS write_pass,
                       count(verify_passed)                                                 AS verify_checks,
                       count(*) FILTER (WHERE verify_passed)                                AS verify_pass,
                       sum(input_tokens)  FILTER (WHERE event_type = 'chat')                 AS chat_in,
                       sum(output_tokens) FILTER (WHERE event_type = 'chat')                 AS chat_out,
                       coalesce(sum(input_tokens + output_tokens)
                                FILTER (WHERE event_type = 'memory'), 0)                     AS memory_tokens,
                       round(sum(cost_usd), 4)                                               AS cost_usd,
                       round(avg(latency_ms) FILTER (WHERE event_type = 'chat'))             AS avg_latency_ms,
                       round(avg(num_turns) FILTER (WHERE event_type = 'chat'), 1)           AS avg_turns
                FROM bench_event e
                LEFT JOIN spread s ON s.variant = e.variant
                WHERE e.run_id = ?
                GROUP BY e.variant, s.reps, s.min_pct, s.max_pct, s.sd_pct
                ORDER BY e.variant""", runId, runId);
    }

    /** The key chart: average input tokens per request, by session number. */
    List<Map<String, Object>> inputTokensBySession(String runId) {
        return jdbc.queryForList("""
                SELECT session_idx, variant, round(avg(input_tokens)) AS avg_input_tokens
                FROM bench_event
                WHERE run_id = ? AND event_type = 'chat'
                GROUP BY session_idx, variant
                ORDER BY session_idx, variant""", runId);
    }
}
