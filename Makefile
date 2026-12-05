NS        := memorybench
CLUSTER   := memorybench
RUN_ID    ?= $(shell date +%Y%m%d-%H%M)
DB_USER   ?= memorybench
DB_PASSWORD ?= memorybench

.PHONY: cluster build load secret deploy status bench logs results facts port-forward clean cc-bench cc-clean \
        agents-local agents-stop dashboard cr-check cr-bench

# Claude Code memory benchmark (runs locally, not in Kubernetes)
JAVA          ?= java
LOCAL_DB_PORT ?= 5432

cluster:            ## Create a local 3-node kind cluster
	kind create cluster --config k8s/kind-config.yaml

build:              ## Build both images
	docker build --build-arg MODULE=agent-service    -t memorybench/agent-service:dev .
	docker build --build-arg MODULE=benchmark-runner -t memorybench/benchmark-runner:dev .

load:               ## Push local images into kind (no registry needed)
	kind load docker-image memorybench/agent-service:dev    --name $(CLUSTER)
	kind load docker-image memorybench/benchmark-runner:dev --name $(CLUSTER)

secret:             ## Create the Secret from your shell's ANTHROPIC_API_KEY
	@test -n "$$ANTHROPIC_API_KEY" || (echo "export ANTHROPIC_API_KEY first" && exit 1)
	kubectl apply -f k8s/00-namespace.yaml
	kubectl -n $(NS) create secret generic memorybench-secrets \
	  --from-literal=ANTHROPIC_API_KEY="$$ANTHROPIC_API_KEY" \
	  --from-literal=DB_USER=$(DB_USER) \
	  --from-literal=DB_PASSWORD=$(DB_PASSWORD) \
	  --dry-run=client -o yaml | kubectl apply -f -

deploy:             ## Postgres + 3 agents
	kubectl apply -k k8s/
	kubectl -n $(NS) rollout status statefulset/postgres --timeout=180s
	kubectl -n $(NS) rollout status deployment/agent-none deployment/agent-full deployment/agent-smart --timeout=300s

status:
	kubectl -n $(NS) get pods,svc,jobs,pvc

bench:              ## Run the benchmark as a Kubernetes Job
	-kubectl -n $(NS) delete job benchmark --ignore-not-found
	sed "s/RUN_ID_PLACEHOLDER/$(RUN_ID)/" k8s/30-benchmark-job.yaml | kubectl apply -f -
	@echo "Run id: $(RUN_ID)  ->  make logs"

logs:               ## Follow the benchmark (results table is printed at the end)
	kubectl -n $(NS) wait --for=condition=Ready pod -l job-name=benchmark --timeout=120s || true
	kubectl -n $(NS) logs -f job/benchmark

results:            ## Query results straight from Postgres
	kubectl -n $(NS) exec -it postgres-0 -- psql -U $(DB_USER) -d memorybench -c \
	  "SELECT run_id, variant, count(*) FILTER (WHERE scored) scored, \
	          round(100.0*count(*) FILTER (WHERE passed)/NULLIF(count(*) FILTER (WHERE scored AND passed IS NOT NULL),0),1) pass_pct, \
	          count(*) FILTER (WHERE judge_error) judge_errors, \
	          round(100.0*count(*) FILTER (WHERE context_completeness='COMPLETE')/NULLIF(count(context_completeness),0),1) ctx_pct, \
	          sum(input_tokens) in_tok, sum(output_tokens) out_tok, round(sum(cost_usd),4) usd \
	   FROM bench_event GROUP BY run_id, variant ORDER BY run_id DESC, variant;"

facts:              ## Show what the SMART agent remembers, e.g. make facts MEMUSER=20261129-1830.smart.dev-assistant.r1
	kubectl -n $(NS) exec -it postgres-0 -- psql -U $(DB_USER) -d memorybench -c \
	  "SELECT content FROM vector_store WHERE metadata->>'userId' = '$(MEMUSER)';"

port-forward:       ## Chat with the agents manually on localhost:8081/8082/8083
	kubectl -n $(NS) port-forward svc/agent-none 8081:8080 & \
	kubectl -n $(NS) port-forward svc/agent-full 8082:8080 & \
	kubectl -n $(NS) port-forward svc/agent-smart 8083:8080 & \
	wait

clean:
	kind delete cluster --name $(CLUSTER)

cc-bench:           ## Claude Code with vs without its memory, on your subscription. Needs a local DB and the runner jar
	@test -f .env && set -a && . ./.env && set +a; \
	SPRING_PROFILES_ACTIVE=cc RUN_ID=cc-$(RUN_ID) \
	DB_URL=jdbc:postgresql://localhost:$(LOCAL_DB_PORT)/memorybench \
	$(JAVA) -jar benchmark-runner/target/benchmark-runner-*.jar

# Demo UI, runs locally. MODE=mock answers for free; MODE=real calls Claude and needs ANTHROPIC_API_KEY.
MODE      ?= mock
AGENT_JAR := agent-service/target/agent-service-0.1.0-SNAPSHOT.jar
LOGS      ?= /tmp/memorybench

agents-local:       ## Start none/full/smart on :8081-8083 against the local DB (MODE=mock|real)
	@mkdir -p $(LOGS)
	@test -f $(AGENT_JAR) || (echo "build first: mvn -pl agent-service -am package -DskipTests" && exit 1)
	@test "$(MODE)" = mock || test -n "$$ANTHROPIC_API_KEY" || (echo "MODE=real needs ANTHROPIC_API_KEY" && exit 1)
	@for m in smart:8083 full:8082 none:8081; do \
	  mode=$${m%%:*}; port=$${m##*:}; \
	  SPRING_PROFILES_ACTIVE=$(if $(filter mock,$(MODE)),mock,default) MEMORY_MODE=$$mode SERVER_PORT=$$port \
	  DB_URL=jdbc:postgresql://localhost:$(LOCAL_DB_PORT)/memorybench \
	  nohup $(JAVA) -jar $(AGENT_JAR) > $(LOGS)/agent-$$mode.log 2>&1 & echo $$! > $(LOGS)/agent-$$mode.pid; \
	  echo "starting $$mode on :$$port ($(MODE))"; \
	  curl -s -f --retry 60 --retry-connrefused --retry-all-errors --retry-delay 2 \
	    localhost:$$port/actuator/health/readiness > /dev/null \
	    && echo "  $$mode ready" || (echo "  $$mode failed, see $(LOGS)/agent-$$mode.log" && exit 1); \
	done

agents-stop:        ## Stop the agents started by agents-local
	@for m in smart full none; do \
	  test -f $(LOGS)/agent-$$m.pid && kill $$(cat $(LOGS)/agent-$$m.pid) 2>/dev/null; \
	  : > $(LOGS)/agent-$$m.pid; \
	done; echo stopped

dashboard:          ## Results + live chat UI on http://localhost:8090 (reads the local DB)
	DB_URL=jdbc:postgresql://localhost:$(LOCAL_DB_PORT)/memorybench \
	$(JAVA) -jar dashboard/target/dashboard-0.1.0-SNAPSHOT.jar

# Change-request replay (Claude Code arms). CC_REPO is the project, CR_SCENARIOS its scenario files.
# The verify commands run with this shell's environment: set JAVA_HOME, MVN_FLAGS etc. as the project needs.
CR_SCENARIOS ?= classpath*:scenarios-cr/*.json

cr-check:           ## Validate change requests without Claude: checks must fail at the base commit and pass at the solution
	@test -f .env && set -a && . ./.env && set +a; \
	SPRING_PROFILES_ACTIVE=cc,cr SCENARIOS='$(CR_SCENARIOS)' RUNNER_CHECK_ANSWER_KEY=true RUN_ID=cr-check-$(RUN_ID) \
	DB_URL=jdbc:postgresql://localhost:$(LOCAL_DB_PORT)/memorybench \
	$(JAVA) -jar benchmark-runner/target/benchmark-runner-*.jar

cr-bench:           ## Replay change requests with vs without Claude Code memory (uses your subscription)
	@test -f .env && set -a && . ./.env && set +a; \
	SPRING_PROFILES_ACTIVE=cc,cr SCENARIOS='$(CR_SCENARIOS)' RUN_ID=cr-$(RUN_ID) \
	DB_URL=jdbc:postgresql://localhost:$(LOCAL_DB_PORT)/memorybench \
	$(JAVA) -jar benchmark-runner/target/benchmark-runner-*.jar

cc-clean:           ## Delete the transcripts Claude Code kept for benchmark worktrees (~/.claude/projects/*cc-bench-*)
	rm -rf $(HOME)/.claude/projects/*cc-bench-*
