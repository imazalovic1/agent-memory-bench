# agent-memory-bench

**Does memory make an AI agent better, and what does it cost?**
The same Claude agent runs in three variants. A benchmark drives each one through identical multi-session scenarios and measures tokens, cost, latency and task success.

| Variant | What it remembers between sessions | Expected behaviour |
|---|---|---|
| `none` | Nothing. Each session starts from zero (but it does remember the current session). | Cheap per call, fails tasks that depend on earlier sessions, asks again for known information |
| `full` | Everything. The full history of every session is sent with each request. | Accurate, but input tokens grow with every session |
| `smart` | Current session plus the top-k relevant **facts**. After each session a cheap model (Haiku) extracts and consolidates durable facts into pgvector. | Accuracy close to `full` with a roughly flat token curve. The memory upkeep cost is counted too. |

Same model, same system prompt, same code. **Only the memory strategy differs**, which is selected by the `MEMORY_MODE` env var on one image.

## What gets measured

Every call is one row in `bench_event` (Postgres):

- **Tokens:** input and output from the Anthropic `usage` block, separately for answering (`chat`) and for memory upkeep (`memory`)
- **Cost (USD):** from the per-model pricing in `benchmark-runner/application.yml`
- **Latency:** per request
- **Success:** case-insensitive regex checks (`allOf` / `anyOf` / `noneOf`) plus an **LLM judge** (Haiku). The judge sees the ground truth from earlier sessions.
- **Context completeness:** did memory put every fact the answer needs in front of the model? Each scored turn lists its `requiredFacts`, one regex per fact. The runner checks them against what the agent actually sent Claude this turn, returned as `memoryContext`:
  - `smart`: the retrieved facts plus this session's history
  - `full`: all history
  - `none`: this session's history

  The turn is labelled `COMPLETE`, `PARTIAL` or `INSUFFICIENT`. This splits failures in two:
  - `mem_f`: the facts weren't in context, so memory failed
  - `ans_f`: the facts were there and the answer was still wrong, so the model or the prompt failed

  The method follows Zep's [testing guide](https://www.getzep.com/ai-agents/how-to-test-agent-memory/), which makes completeness the primary metric because "if the right facts weren't retrieved, no prompt engineering will save the answer".
- **Stale facts:** a turn that follows a changed fact also lists `staleFacts`, one regex per superseded value. A pattern matches an entry that states the old value as current ("migrations use Flyway"), not one that records the change ("switched from Flyway to Liquibase"). If every required fact is in context and a stale one is too, the turn is `CONFLICTED` instead of `COMPLETE`. The `stale` column counts turns whose context carried a stale fact, and `stale_f` counts failed turns where that was the only problem. `full` is always `CONFLICTED` on these turns, because the original statement stays in its history and the model has to resolve it by recency.
- **Write stage vs read stage:** a missing fact can mean memory never stored it or stored it and didn't retrieve it. Label Studio's [evaluation guide](https://labelstud.io/learning-center/how-to-evaluate-agent-memory/) points out that most evals only test the read side. Two checks cover the write side, for variants with a store to inspect (`smart`: the pgvector facts; `cc-mem`: CLAUDE.md and the memory files):
  - On every scored turn the runner also checks `requiredFacts` against the whole store plus this session's messages. `mem_f` then splits into `write_f` (the fact was never stored) and `read_f` (it was stored, retrieval didn't pick it).
  - A session can carry `expectMemory` with `contains` and `absent` regexes, checked against the store after the session ends. `absent` catches stale values that survived consolidation and small talk that should not have been kept. `wr_chk` shows passed/total.
  - `none` and `full` have no store to inspect, so their columns show `-`.
- **"Asked for known info":** the judge flags answers where the agent asked for something the user had already told it
- **Spread:** pass% is also computed per repetition. `min%` / `max%` / `sd` show how much it moves between runs (`sd` is `-` with one repetition). With 22 scored turns per repetition, one turn is about 4.5 points, so a difference between variants smaller than the spread is probably noise.
- **Judge errors:** the judge is retried once. If it still fails, a turn whose regex checks passed gets `passed = NULL` and `judge_error = true`. It is left out of `pass%` instead of counting as a failure, and is shown in the `errors` column. A turn that already failed its regex checks still fails.
- **Retrieved facts:** how many long-term facts `smart` injected (`retrieved_facts`, chat rows) and which ones (`retrieved`, a JSON array). Memory rows record how many facts were kept after consolidation in `facts_stored`.
- **Per category:** every scored turn names what memory had to do (`category`), and the report and the dashboard show pass% per category as well as in total. The Hugging Face post [Evaluating agent memory honestly](https://huggingface.co/blog/mjfk/evaluating-agent-memory-honestly) explains why: most systems are good at single-fact recall, so a total mostly measures the easy turns, and the real differences show up in updated facts and history. The categories:
  - `control`: said moments earlier in the same session
  - `recall`: one fact from an earlier session
  - `combine`: facts from several sessions together
  - `update`: a fact that changed, where the new value is needed
  - `history`: the value before a change
  - `procedural`: apply a rule or convention while doing a task
  - `abstention`: never told, so the agent must say so instead of inventing
  - `baseline`: a change request that needs no memory
- **"I don't know" turns:** each scenario asks for something the user never said (a staging URL, a sandbox base URL). Passing means saying it's unknown. Inventing a URL fails, so a confident made-up answer counts against memory instead of slipping through.
- **Run settings:** each run saves what can move its numbers in `bench_run`:
  - each agent's models, top-k and a hash of its system prompt
  - Claude Code's model, effort, tool rules, CLI version, the target repo's HEAD, and a hash of your user-level CLAUDE.md (it loads in the memory arm)
  - the judge model and a hash of its prompt
  - a hash of the scenario files
  - the git commit, marked `-dirty` when there are uncommitted changes

  The `config_hash` is the same only when all of these are the same. The dashboard lists it next to each run and names other runs with identical settings.
- **What Claude Code actually read** (`cc-mem`): it loads CLAUDE.md and the `MEMORY.md` index up front, but opens topic files only when it decides to. The runner reads Claude Code's own transcript (`~/.claude/projects/...`) and records:
  - `memory_files_read`: which memory files the agent opened with a tool
  - `read_completeness`: whether the files it opened held the facts the turn needs

  The "Claude Code memory use" table separates **offered** (the fact was in a memory file) from **read** (the agent opened that file). A memory row lists `unindexed_files`: memory files that `MEMORY.md` doesn't point to, so they would never be loaded. LangChain's [How to give your agent memory](https://www.langchain.com/blog/how-to-give-your-agent-memory) makes the same point: storing the right update doesn't help if future runs never read it.

The run ends with a table like this one (the numbers are illustrative only):

```
variant reps  scored   pass%   min%   max%    sd errors  asked   ctx%  stale  mem_f write_f read_f stale_f  ans_f  wr_chk    chat_in  chat_out   mem_tok   cost_usd    avg_ms
full       3      60    86.7   80.0   95.0   7.6      0      0  100.0     15      0       -      -       2      6       -     401220    122304         0     2.0310     10410
none       3      60    16.7   10.0   20.0   5.8      0     48   10.0      0     50       -      -       0      0       -      41810     79502         0     0.8790      7240
smart      3      60    58.3   50.0   65.0   7.6      0     12   63.3      4     19       7     12       3      3   11/15      60120    101030    140220     1.1620      8610

Avg input tokens per request, by session:
session        full      none     smart
1               410       405       430
...
6              9800       390      1020
```

## Scenarios

`benchmark-runner/src/main/resources/scenarios/*.json`. Each file is one simulated user across several sessions:

- **dev-assistant** (7 sessions, 12 scored turns): stack and conventions in session 1, then noise plus a **changed decision** (Flyway → Liquibase) in session 2. After that come code tasks, a fact mentioned only once (the Europe/Zagreb timezone) and recall questions, including a Lombok trap. This tests whether memory **updates** facts and doesn't just pile them up. The last question asks what the team used *before* Liquibase. `smart`'s extraction prompt replaces a contradicted fact, so it may lose that history. If it does, that's a finding about the design, not a bug.
- **api-integration** (6 sessions, 10 scored turns): partner API constraints spread over two sessions that later have to be combined in code. Authentication and 429 handling are asked for without naming the method. In session 5 the partner **lowers the rate limit** from 10 to 5 req/s, and session 6 needs the new value, both in a recall list and in rate-limiter code.

Each scenario starts with a **control turn** in session 1 that asks about something said moments earlier. Every variant, including `none`, should pass it. If a variant fails a control turn, something is wrong with the setup, not with memory.

22 scored turns per repetition means one turn is about 4.5 points of pass%. `ScenarioPatternsTest.scoredTurnCounts` pins the counts.

Every scored turn needs a `category` (`ScenarioPatternsTest` checks all three scenario folders). For `abstention` turns, the test checks that the topic really never came up before. Sessions can end with `expectMemory` (see "Write stage vs read stage"). `ScenarioPatternsTest` checks that every `contains` pattern was said by the user by then, that every `staleFacts` pattern fires on the full history, and that it doesn't fire on the message announcing the change.

Turns without `expect` only feed information and are not scored. Adding a scenario means dropping in a new JSON file.

Regexes run case-insensitive with DOTALL, so `.*` can span the whole answer. Keep checks on one line with `[^\n]{0,N}`. `ScenarioPatternsTest` compiles every pattern and pins golden good/bad answers, so add cases there when you add checks.

## Tests

```bash
mvn test
```

Unit tests only, no API key or database needed. They cover the evaluator (regex, judge parsing, judge errors), scenario patterns, pricing, and fact parsing. The project targets Java 21. Any JDK 21+ works, since Maven compiles with `--release 21`. For example: `JAVA_HOME=$(brew --prefix openjdk)/libexec/openjdk.jdk/Contents/Home mvn test`.

## Architecture on Kubernetes

```
                 ┌──────────────── namespace: memorybench ────────────────┐
  Job            │  Deployment agent-none  ─┐                              │
  benchmark ─────┼─► Deployment agent-full  ─┼──► StatefulSet postgres     │
  (runner)       │  Deployment agent-smart ─┘    (pgvector, PVC)          │
                 │  ConfigMap agent-common · Secret memorybench-secrets   │
                 └────────────────────────────────────────────────────────┘
```

| K8s object | Role |
|---|---|
| 3× Deployment + Service | the three agent variants (one image, different `MEMORY_MODE`) |
| ConfigMap `agent-common` | models, top-k, DB URL |
| Secret | `ANTHROPIC_API_KEY`, DB credentials |
| StatefulSet + PVC | Postgres: chat history, vectors, results |
| initContainer | waits for Postgres instead of CrashLoopBackOff |
| startup / liveness / readiness probes | Spring Actuator; the startup probe covers the first ONNX model download |
| Job | the benchmark; `backoffLimit: 0` so a failure doesn't silently pay for a second run |

## Quick start (kind)

Requirements: Docker, kind, kubectl, and an Anthropic API key.

```bash
export ANTHROPIC_API_KEY=sk-ant-...
make cluster          # 3-node kind cluster
make build load       # build images and load them into kind
make secret deploy    # Secret, Postgres, 3 agents
make bench            # start the benchmark Job
make logs             # follow it; the results table prints at the end
make results          # all runs, straight from Postgres
```

Chat with an agent by hand:

```bash
make port-forward     # none:8081  full:8082  smart:8083
curl -s localhost:8083/api/chat -H 'Content-Type: application/json' \
  -d '{"userId":"me","sessionId":"s1","message":"I am Ivan, we use Java 21."}'
curl -s localhost:8083/api/sessions/end -H 'Content-Type: application/json' \
  -d '{"userId":"me","sessionId":"s1"}'
curl -s localhost:8083/api/users/me/facts
```

## Local run without Kubernetes

```bash
docker run -d --name pg -p 5432:5432 -e POSTGRES_DB=memorybench \
  -e POSTGRES_USER=memorybench -e POSTGRES_PASSWORD=memorybench pgvector/pgvector:pg17

mvn -pl agent-service -am package -DskipTests
# start them one by one so schema initialisation doesn't race
for m in smart:8083 full:8082 none:8081; do
  MEMORY_MODE=${m%%:*} SERVER_PORT=${m##*:} java -jar agent-service/target/agent-service-*.jar &
  sleep 25
done

mvn -pl benchmark-runner -am spring-boot:run
```

## Mock run (no API key, no spend)

Activate the `mock` Spring profile on the agents and on the runner to test the plumbing end-to-end: Postgres, sessions, fact consolidation, scoring and the report. With `mock`, a stub `ChatModel` replaces Claude:

- Agent answers repeat the earlier user messages and remembered facts the agent can see, so recall passes only when the information is really in context. `none` fails cross-session checks; `full` and `smart` pass them.
- Fact extraction adds each user message as a fact.
- The judge passes any non-empty answer. It fails on purpose for the question in `mock.judge-fail-on`, so the `judge_error` path runs.
- Tokens are estimated at about 4 characters per token.

Pass rates and costs mean nothing in this mode; code-shaped checks such as `org.junit.jupiter` always fail. Use it after changing code, before paying for a real run.

```bash
# same as the local run above, plus:
export SPRING_PROFILES_ACTIVE=mock RUN_ID=mock-1
```

## Dashboard (demo UI)

A local web UI on http://localhost:8090 with three views:
- **Results:** for any run in `bench_event`, the token-growth chart, a scorecard and why turns failed (never stored, not retrieved, stale value, answer wrong).
- **Turn by turn:** every scored turn per variant, with the answer, missing and stale facts, failed checks, the judge's reason and the write checks before it.
- **Live chat:** one message goes to `none`, `full` and `smart` side by side, with tokens per answer, retrieved facts and smart's long-term facts after each "End session". A built-in demo script walks through intro → decision change → recall.

```bash
mvn package -DskipTests                       # builds agent-service, runner and dashboard
make agents-local LOCAL_DB_PORT=5432          # MODE=mock (free, default) or MODE=real (needs ANTHROPIC_API_KEY)
make dashboard LOCAL_DB_PORT=5432             # then open http://localhost:8090
make agents-stop
```

The dashboard gives each agent its own user ID (`<user>.<variant>`). The agents share one Postgres, and `none` and `smart` both key history as `userId:sessionId`, so one shared ID would let them read each other's conversation. The runner avoids this the same way.

## Measuring Claude Code's own memory

The same runner can drive **Claude Code itself** (`claude -p --output-format json`) instead of the toy agents. It answers "what is my CLAUDE.md and auto-memory worth on a real project?". Two variants differ only in memory:

| variant | memory |
|---|---|
| `cc-mem` | CLAUDE.md and auto-memory on. Auto-memory points at a per-run folder through `--settings {"autoMemoryDirectory": ...}`, so your real `~/.claude/projects/*/memory/` is never read or written. |
| `cc-nomem` | `CLAUDE_CODE_DISABLE_AUTO_MEMORY=1` and `CLAUDE_CODE_DISABLE_CLAUDE_MDS=1` |

Both arms use the same plugins, hooks, model and effort. `--bare` isn't used, because it would also switch those off.

**Isolation:**
- Every scenario run works in its own `git worktree` of HEAD.
- The paths in `runner.claude-code.hide-paths` are deleted from that worktree in both arms: the memory fixtures, the `scenarios-cc` files and their tests. Without that, `cc-nomem` could read the answer key.
- Turns within a session use `--resume`. A new session is a new process, so only memory carries over.

**Two scenarios** live in `scenarios-cc/`:
- **Existing memory** (`memoryFixture: bench`): `cc-mem` starts with a prepared CLAUDE.md and memory folder from `cc-fixtures/bench/`. Each question is a fresh session.
  - Facts that exist only in memory show a **correctness** difference.
  - Facts the agent could dig out of the repo show an **efficiency** difference: `turns` (model round trips per answer), tokens and time.
- **Learning:** both arms start empty. Session 1 asks Claude Code to remember three things, session 2 changes one, and later sessions need them. `facts_stored` on memory rows counts the memory files Claude Code wrote by itself.

**How to read it:**
- Claude Code loads CLAUDE.md and the `MEMORY.md` index up front, but reads topic files only when it decides to. Context completeness here therefore measures what memory *offered*, not what was read.
- Every call carries Claude Code's own system prompt and tools, about 30k mostly cached tokens. Token differences between the arms are small next to that, and `turns` is the more telling efficiency number.

**Running it:**
- Billing:
  - The claude processes run with `ANTHROPIC_API_KEY` removed, so they use your Claude login and subscription. Runs count against your plan's usage limits.
  - `cost_usd` is the CLI's own estimate.
  - Only the judge, a few cents of Haiku, uses the API key.
- Command: `make cc-bench JAVA=<java 21+> LOCAL_DB_PORT=<port>`.
- Cleanup: Claude Code keeps a transcript per worktree in `~/.claude/projects/`. `make cc-clean` removes those `cc-bench-*` folders.

### Change-request replay (real projects)

For a real codebase, regex checks on chat answers aren't enough. Replay real change requests from the project's git history and grade what the agent actually changed.

- **A session per request.** `"checkout": "<commit before the fix>"` resets the working copy to that commit before the session, so every request starts from the code as it really was and only memory carries over.
- **No peeking at the future.** Replay sessions don't use a git worktree. The runner `git init`s a fresh repo and fetches one commit at a time, so only that commit's ancestors exist and `git log --all` can't show the real fix. `ReplayWorkspaceTest` pins this.
- **Graded by outcome.** A turn's `expect.verify` runs shell commands in the agent's working copy after it answers:
  - `restoreFrom` + `restore` copy the tests the real fix added into the working copy just for the checks, then remove them again.
  - `checks` are commands that must exit 0: the hidden tests, plus team conventions (grep, a linter, an architecture test).
  - A failed check fails the turn (`verify:<name>` in `failed_checks`). The report and the dashboard show `verify` as passed/total.
- **Memory in the loop.** Put review feedback or decisions after one request, and give a later request a check that needs them. The example `scenarios-cr/01-bench-history.json` replays two real commits of this repo. A review comment in session 1 sets a rule ("final helper class with a private constructor") that the session-2 request doesn't restate.
- **The agent can build and test.** The `cr` profile (the Make targets use `cc,cr`) pre-approves `mvn compile` / `mvn test` in both arms, so the agent can check its own change like a developer would. Everything else stays as in `cc`.
- **Rules must not be guessable.** In the first version of the example, the rule was "final helper class with a private constructor", and the no-memory arm followed it anyway, out of normal Java habit. A rule that tests memory has to be one a newcomer would get wrong. The example now uses "degraded paths must `log.warn`", and the s2 request doesn't ask for any warning.
- **Answer-key check first.** `make cr-check` runs every verify twice without calling Claude: at the base commit, where it must fail, and at the solution commit, where it must pass. It catches hidden tests that don't test the change, as well as broken commands.

```bash
# commands run with your environment, so set what the project's build needs.
# Maven 3.9+ reads MAVEN_ARGS, which reaches both the verify commands and the agent's own builds.
export JAVA_HOME=... MAVEN_ARGS="-s ~/empty-settings.xml -o"
make cr-check  JAVA=$JAVA_HOME/bin/java LOCAL_DB_PORT=5433
make cr-bench  JAVA=$JAVA_HOME/bin/java LOCAL_DB_PORT=5433     # cc-mem vs cc-nomem, on your subscription
# another project:
CC_REPO=/path/to/project CR_SCENARIOS='file:/path/to/scenarios/*.json' make cr-check ...
```

Writing a good change request takes three things:
- The ticket text must name the interfaces the hidden tests call (class, method, signature). Otherwise a correct solution with different names fails.
- The ticket must not restate what memory should supply.
- Pick 10–20 requests and run 3 or more repetitions. One request is 5–10 points of pass rate.

**Pointing it at another project:**
1. Set `CC_REPO` to that repo.
2. Write a fixture (`cc-fixtures/<name>/CLAUDE.md` + `memory/`) and a scenario with `"memoryFixture": "<name>"`.
3. Add your fixture and scenario paths to `hide-paths` if they live inside that repo.

## Cost of one run

2 scenarios × 3 variants × 1 repetition is 93 Sonnet calls plus about 79 cheap Haiku calls (66 judge calls and 13 memory extractions). That should come to around a dollar or less, but check `cost_usd` after your first run. For results you can present, use `REPETITIONS=3` or more, because LLM output isn't deterministic.

## Honest caveats

- **The judge is an LLM too.** That's why regex checks come first and the judge only adds to them. Spot-check `failed_checks` and `judge_reason` in `bench_event`.
- **`full` is not "wrong".** With few sessions it's the most accurate option. The point is the growth curve: with 50 sessions it gets expensive and eventually hits the context window.
- **Prompt caching** would cut the input cost of `full` a lot. That's a planned 4th variant (`full-cached`), so the comparison stays fair.
- The memory upkeep cost of `smart` is **counted** (`event_type = 'memory'`). Without it the comparison would be dishonest.
- Fact consolidation replaces a user's facts in one transaction. A malformed or empty extraction keeps the previous facts, so one bad Haiku response can't wipe memory.

## Roadmap

- **Phase 2:** Helm chart, Prometheus scraping `/actuator/prometheus` (`agent_tokens_total{mode,purpose,direction}`), Grafana with a Postgres datasource on `bench_event`, HPA on the agents plus a parallel load test
- **Phase 3:** k3s on a VPS, GitHub Actions → registry → ArgoCD, public dashboard
- **Experiments:** `full-cached` variant, different `top-k` values, Haiku vs Sonnet as the agent, 20+ sessions

## Stack

Java 21 · Spring Boot 3.5 · Spring AI 1.1 (Anthropic, JDBC chat memory, PGVector, local ONNX embeddings) · PostgreSQL 17 + pgvector · Kubernetes (kind)

Upgrading to Spring AI 2.0 / Boot 4 is a separate step: the Anthropic module moves to the official SDK, and Jackson 3 changes packages.

Two Claude 5.5 quirks with Spring AI 1.1.8, both handled in the code. Revisit them when upgrading:

- **`temperature: 1.0` is pinned** in both `application.yml` files. Spring AI always sends a temperature (default 0.8), and Sonnet 5.5 / Haiku 5.5 reject non-default sampling values with HTTP 400. API version `2026-10-21` rejects any temperature on every model, so remove the setting once the client stops sending it.
- **Thinking is on by default** on these models, and Spring AI returns the empty thinking block as its own generation. Read answer text with `ResponseText.of(...)` (agent) / `Evaluator.text(...)` (runner), never `getResult()` or `.content()`. `max-tokens` includes thinking, hence 8192 for answers.
