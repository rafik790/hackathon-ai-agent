# CI/CD Reliability AI Agent — Backend

## 1. Overview

`hackathon-ai-agent` is a Spring Boot service that monitors **Tekton** pipelines on Kubernetes. It stores every
`PipelineRun` and `TaskRun` in PostgreSQL, collects evidence (Pod details and logs) for failed TaskRuns and uses
Claude (Anthropic) through **Spring AI** to explain failures, investigate them, find recurring failure patterns and
answer questions about the CI/CD system. Every AI result is **advisory**: the application never changes the cluster,
reruns pipelines or applies a fix.

| Repository | Purpose |
|---|---|
| [hackathon-ai-agent](https://github.com/rafik790/hackathon-ai-agent) | This backend |
| [hackathon-ai-frontend](https://github.com/rafik790/hackathon-ai-frontend) | Angular 16 + Angular Material dashboard |
| [hackathon-ai-demo-app](https://github.com/rafik790/hackathon-ai-demo-app) | Small Spring Boot app that a Tekton pipeline builds and deploys (demo workload) |

What works without which dependency:

| Feature | Needs Kubernetes/Tekton | Needs Anthropic |
|---|---|---|
| Run history, dashboard metrics and trends | Yes, to collect data; the API serves stored data without the cluster | No |
| Failure evidence collection (Pod details, container logs, redacted) | Yes | No |
| Failure analysis (automatic) | Indirectly (needs evidence) | Yes (or `mock`) |
| Agent investigation of one failed run | Yes | Yes |
| **Pattern Analysis Agent** over a period | No (reads the database only) | Yes |
| Interactive Reliability Agent | Partly (Kubernetes tools) | Yes |
| Resolution tracking (`OPEN` → `RESOLVED`, history) | No | No |
| Kubernetes health and resource explorer (read-only lists) | Yes | No |

## 2. Architecture diagram

```mermaid
flowchart LR
    subgraph K8s["Kubernetes / K3s"]
        TK["Tekton PipelineRuns / TaskRuns"]
        PODS["Pods, logs, Events, Deployments, RBAC"]
    end

    subgraph Backend["hackathon-ai-agent (Spring Boot)"]
        COL["collector + scheduler<br/>(polls Tekton)"]
        EV["evidence<br/>(Pod details, logs, redaction)"]
        RES["resolution"]
        CL["cluster<br/>(health, explorer)"]

        subgraph TOOLS["tool (shared tool infrastructure)"]
            TG["ToolGuard + ToolRun<br/>(allowlist, validation, budget,<br/>timeouts, dedupe, redaction)"]
            KT["tool.kubernetes @Tools<br/>(read-only Fabric8)"]
            RT["ReliabilityDataTools @Tools<br/>(database)"]
            PT["PatternDataTools @Tools<br/>(analysis snapshot)"]
        end

        subgraph AI["ai (four capabilities)"]
            AN["ai.analysis<br/>automatic failure analysis"]
            INV["ai.investigate<br/>agent investigation"]
            PAT["ai.pattern<br/>Pattern Analysis Agent"]
            REL["ai.reliability<br/>interactive reliability agent"]
        end

        SH["config.ai<br/>AiClient (Spring AI ChatClient),<br/>quota, provider pause"]
        API["REST controllers /api/v1/*"]
    end

    DB[("PostgreSQL<br/>Flyway V1–V10")]
    LLM["Anthropic API<br/>(Claude)"]
    UI["Angular frontend"]

    TK --> COL --> DB
    PODS --> EV --> DB
    KT --> TK
    KT --> PODS
    CL --> KT
    RT --> DB
    PT --> DB
    AN & INV & PAT & REL --> SH
    INV & REL & PAT --> TG
    TG --> KT & RT & PT
    AN & INV & PAT & REL & RES --> DB
    SH -->|"Spring AI AnthropicChatModel"| LLM
    UI -->|"/agent/api → /api"| API
    API --> AN & INV & PAT & REL & RES & CL
```

* Kubernetes access is read-only (`get`, `list`) through one Fabric8 client. Nothing is created, updated, deleted,
  watched or exec'd.
* All AI capabilities use one `AiClient` (`config.ai`), which wraps Spring AI's `ChatClient` with
  `AnthropicChatModel` (or `MockChatModel` for `AI_PROVIDER=mock`), and one database-backed daily quota.
* Workers are background threads that claim work rows with a conditional `UPDATE` and a lease. No database
  transaction stays open while the model is called.

## 3. The four AI capabilities

Four separate features with their own packages, tables, endpoints and feature flags. They share only `config.ai`
(client, quota) and `tool` (the read-only `@Tool` components and the guard that runs them).

| Package | Capability | Trigger | Flags | Scope | Tools |
|---|---|---|---|---|---|
| `ai.analysis` | **Failure analysis**: explains one failed TaskRun from its collected evidence in one structured request | **Automatic** scheduler, or `POST /api/v1/failure-evidence/{id}/analyse` | `AI_ENABLED` | One TaskRun attempt | None |
| `ai.investigate` | **Agent investigation**: calls one read-only Kubernetes tool per step until it can report the root cause of one failed run | **On request**: `POST /api/v1/agent-investigations` | `AGENT_INVESTIGATION_ENABLED` + `AI_ENABLED` | One failed PipelineRun or TaskRun | Kubernetes tools |
| `ai.pattern` | **Pattern Analysis Agent**: explores the failure history of a period with database tools and reports recurring failure patterns | **On request**: `POST /api/v1/failure-pattern-analyses` | `AGENT_PATTERNS_ENABLED` + `AI_ENABLED` | A period (7/30/90 days or custom), optional namespace and pipeline | Pattern and database tools |
| `ai.reliability` | **Reliability Agent**: answers natural-language questions in a conversation | **On request**: `POST /api/v1/reliability-agent/conversations` | `INTERACTIVE_RELIABILITY_AGENT_ENABLED` + `AI_ENABLED` | Free questions | Kubernetes and database tools |

* **Analysis vs. investigation.** Analysis runs automatically and interprets stored evidence in one request.
  Investigation is started by a person and queries the cluster over several steps.
* **Investigation vs. pattern analysis.** An investigation explains *one* failed run from live cluster data. The
  Pattern Analysis Agent looks across *all* stored failures of a period and never touches the cluster.
* **Pattern analysis vs. the Reliability Agent.** The Reliability Agent is a chat. The Pattern Analysis Agent has no
  chat: it is started for a period and produces one structured report.

## 4. Pattern Analysis Agent: architecture and workflow

The pattern analysis is an autonomous, multi-step tool-calling agent. **The backend computes every statistic;
the model decides what to look at and interprets the figures.**

Components (`com.hackathon.agent.ai.pattern`):

| Class | Role |
|---|---|
| `api.FailurePatternController`, `service.FailurePatternService` | Start, list and read analyses and their steps |
| `service.FailurePatternWorker` | Claims `PENDING` analyses (lease `AGENT_PATTERNS_LEASE_SECONDS`) |
| `service.FailurePatternRunner` | Deterministic part: loads the failures, groups them, computes the statistics and limitations, then runs the agent and builds the report |
| `data.FailureGrouping` | Groups failures of one task with the same AI category, normalized error message and matching AI root causes (ids `G1`, `G2`, …) |
| `tool.PatternDataset` | Snapshot of the period: statistics, visible groups, hidden-group count, missing sources, groups seen by the agent |
| `tool.PatternDataTools` | The agent's own `@Tool`s, reading only the snapshot |
| `service.PatternAgent` | The bounded agent loop and its step records |
| `agent.PatternPromptBuilder`, `agent.PatternAnswerParser`, `agent.PatternReportBuilder` | Prompts, JSON-schema answer parsing, and the report built from the backend's figures |
| `service.FailurePatternStore` | Persists status, steps, usage and the report |

Workflow of one analysis:

1. `POST /api/v1/failure-pattern-analyses` validates the period (`LAST_7_DAYS`, `LAST_30_DAYS`, `LAST_90_DAYS`, or
   `CUSTOM` with `from`/`to`, at most `AGENT_PATTERNS_MAX_PERIOD_DAYS`), the namespace (one of
   `MONITORING_NAMESPACES`) and the pipeline name, and stores a `PENDING` analysis.
2. The worker claims it (`RUNNING`). The runner reads the failed TaskRuns of the period and scope (at most
   `AGENT_PATTERNS_MAX_TASK_RUNS`, the most recent), groups them and computes the statistics.
3. Early exits without the model: no failed TaskRun, or only one, completes the analysis with the statistics and an
   explanation. `AI_ENABLED=false` or a paused provider fails it with the statistics as a partial report.
4. The runner builds the `PatternDataset` with the largest `AGENT_PATTERNS_MAX_GROUPS` groups and starts the agent
   with a deadline of `AGENT_PATTERNS_TIMEOUT_SECONDS`.
5. **Tool phase.** The model gets only the scope (period, namespace, pipeline) and the allowlisted tools. Each turn
   it calls at most one tool; the call is checked and run by the shared `ToolGuard`, persisted as a step, and the
   result goes back to the model as `[step N]`. The model decides on its own which statistics, groups, details and
   comparisons it needs, and stops by answering without a tool call.
6. **Report phase.** When the model stops, the tool budget (`AGENT_PATTERNS_MAX_TOOL_CALLS`) is used up or the last
   step (`AGENT_PATTERNS_MAX_STEPS`) is reached, a separate structured request without tools asks for the final
   report (JSON schema). It contains the scope, the ids of the groups the tools showed and the tool results
   (oldest results are shortened first to fit `AGENT_PATTERNS_MAX_PROMPT_CHARS`). An unusable answer is recorded as
   an `INVALID` step and asked for once more.
7. `PatternReportBuilder` keeps only patterns built from groups the agent actually examined, and computes their
   occurrences, percentages, dates, affected runs and resolution figures from the groups. It validates categories,
   teams and confidence, may lower the confidence (and says why), and removes destructive preventive actions.
8. The analysis becomes `COMPLETED` with the report, or `FAILED` with the reason and a partial report of the
   statistics (timeout, step limit without a report, exhausted quota, provider error, two unusable answers).

## 5. Spring AI tool calling

The application uses Spring AI **as a library, not through its Boot starter**; there are no `spring.ai.*`
properties. The `ai.*` and `agent.*` properties configure it.

* `config/ai/AiChatConfig` (only with `ai.enabled=true`) creates one `ChatModel`: `AnthropicChatModel` with
  `AnthropicChatOptions` from `ANTHROPIC_API_KEY`, `ANTHROPIC_MODEL`, `ANTHROPIC_MAX_TOKENS` and
  `ANTHROPIC_TIMEOUT_MS` and SDK retries off (the application has its own retry, backoff and quota logic), or
  `MockChatModel` for `mock`.
* `config/ai/AiClient` is the single entry point:
  * `generate(...)` sends a system and user message with a **JSON schema** (structured output). Analysis and the
    final reports of the investigation and the pattern agent use it.
  * `converse(...)` sends a conversation with **tool definitions** (`ToolCallback`s from `@Tool` methods). The
    investigation and the pattern agent ask for one tool call per turn (`disable_parallel_tool_use`). Spring AI's
    automatic tool execution is off: the agent runs the requested calls through the tool guard, so every call is
    checked, budgeted, recorded and redacted, and each model request goes through the quota.
* Provider errors map to `AiProviderException` categories (`AUTHENTICATION`, `INVALID_REQUEST`, `QUOTA_EXCEEDED`,
  `REFUSED`, `TRUNCATED` are final; `RATE_LIMITED`, `TIMEOUT`, `UNAVAILABLE`, `INVALID_RESPONSE` can be retried).
  Rate-limit and account errors pause all AI requests for a while.

Known behavior of the Spring AI integration: its HTTP client retries once on HTTP 408; only `properties` and
`required` of a tool's input schema are sent (`additionalProperties: false` is not, but the guard refuses unknown
arguments); a refused or failed tool call is returned to the model as text starting with `Refused:` or
`Tool failed:`.

## 6. Shared tool infrastructure

Every tool is a Spring AI `@Tool` method on a `@Validated` Spring component, described with `@ToolParam` and
constrained with Bean Validation. There is no other tool interface, registry or dispatcher.

| Component | Tools | Used by |
|---|---|---|
| `tool.kubernetes.PipelineRunTools` | `get_pipelinerun_details`, `get_previous_successful_pipelinerun` | Investigation, Reliability (first only) |
| `tool.kubernetes.TaskRunTools` | `get_taskrun_details` | Investigation, Reliability |
| `tool.kubernetes.LogTools` | `get_taskrun_logs` | Investigation, Reliability |
| `tool.kubernetes.ClusterTools` | `get_pod_events`, `get_deployment_status`, `get_serviceaccount_details` | Investigation, Reliability |
| `tool.kubernetes.KubernetesResourceTools` | `inspect_kubernetes_resources` (list-only) | Reliability |
| `ai.reliability.tool.ReliabilityDataTools` | `search_pipeline_runs`, `search_failed_task_runs`, `compare_pipeline_runs` | Reliability |
| `ai.reliability.tool.ReliabilityDataTools` | `get_failure_analysis`, `get_resolution_history`, `get_failure_patterns` | Reliability **and** Pattern Analysis Agent (reused) |
| `ai.pattern.tool.PatternDataTools` | `get_failure_statistics`, `get_failure_groups`, `get_failure_group_details`, `compare_failure_groups` | Pattern Analysis Agent |

How a call runs:

1. `MethodToolCallbackProvider` turns the `@Tool` methods into `ToolCallback`s (`tool.ToolsConfig`,
   `ReliabilityToolsConfig`, `FailurePatternConfig`). The database tools exist when the Reliability Agent or the
   pattern agent is enabled.
2. `tool.ToolGuard.approved(...)` offers the model **only the tools in the agent's allowlist**
   (`AgentInvestigationRunner.TOOLS`, `ReliabilityTools.APPROVED`, `PatternAgent.TOOLS`). Namespace arguments are
   restricted to `MONITORING_NAMESPACES`.
3. `ToolGuard.execute(...)` runs the model's calls through Spring AI's `DefaultToolCallingManager`. Each call needs
   the agent's `ToolRun` (passed in the `ToolContext`). In order, the guard refuses calls beyond the tool budget or
   the deadline, unknown, missing or wrongly typed arguments, and a repeated call with the same arguments; then it
   runs the tool (with an optional **per-tool timeout**: the pattern agent uses
   `AGENT_PATTERNS_TOOL_TIMEOUT_SECONDS`), and redacts (`LogSanitizer`) and bounds the result
   (`AGENT_PATTERNS_MAX_TOOL_OUTPUT_CHARS` for the pattern agent). Unknown tool names are refused through the guard too.
4. Outcomes are `SUCCEEDED`, `FAILED` or `REJECTED`; the agent records each one (investigation step, reliability tool
   call, or pattern step) before the model sees the result.

Pattern tools in detail (all read-only, all reading the analysis snapshot, so they cannot widen the period or scope):

| Tool | Arguments | Returns |
|---|---|---|
| `get_failure_statistics` | none | Period, run counts, failures by category and resolution, reopened runs, group counts, top tasks and pipelines, notes |
| `get_failure_groups` | optional `taskName`, `pipelineName`, `category`, `minOccurrences` (default 2), `offset`, `limit` (1–20, default 10) | Matching groups with paging |
| `get_failure_group_details` | `groupId` (`G1`…) | Why grouped, resolution figures, AI root causes, steps, exit codes, failure reasons, failures per day, recent occurrences (sanitized) |
| `compare_failure_groups` | `groupIds` (2–5) | Pairwise similarities (task, category, signature, root causes, shared identifiers and pipelines, overlapping periods) |

Unknown group ids fail with the list of valid ids. The groups a tool shows are recorded as *examined*; the report may
cite only those.

## 7. Stack and versions

From `build.gradle` and `gradle/wrapper/gradle-wrapper.properties`:

| Component | Version |
|---|---|
| Java (toolchain) | 21 (Gradle downloads it if missing; Gradle itself runs on JDK 17+) |
| Spring Boot | 4.1.3 (Web MVC, Data JPA, Validation, Actuator, Flyway) |
| Spring AI | 2.0.3 (`spring-ai-bom`, `spring-ai-client-chat`, `spring-ai-anthropic`) |
| Anthropic Java SDK | 2.75.0 (through `spring-ai-anthropic`) |
| Gradle | 9.8.0 (wrapper, Groovy DSL) |
| Fabric8 Kubernetes Client | 7.9.0 |
| springdoc-openapi | 3.2.0 |
| Jackson | 3 (`tools.jackson`) |
| Database | PostgreSQL (tests: H2 in PostgreSQL mode; Testcontainers tests use `postgres:17-alpine`) |
| Tekton API | `tekton.dev/v1` by default |
| Frontend | Angular 16, Node.js 18 LTS (see the frontend README) |

## 8. Prerequisites

Mandatory:

* JDK 17 or newer to run Gradle (the build compiles for Java 21 and downloads a JDK 21 toolchain on the first
  build). A Java 21 runtime to run the jar with `java -jar`.
* PostgreSQL.
* Free ports `8080` (backend), `4200` (frontend dev server), `5432` (PostgreSQL).

Optional:

| Dependency | Needed for |
|---|---|
| Anthropic API key and model | Real AI answers (`AI_PROVIDER=mock` runs without a key) |
| Kubernetes/K3s with Tekton Pipelines, plus a kubeconfig or in-cluster ServiceAccount | Collecting runs and evidence, investigations, Kubernetes tools, cluster health |
| Docker | Container image; PostgreSQL Testcontainers tests (skipped without Docker) |
| Node.js 18 LTS and npm | The Angular frontend |

## 9. Cloning

```bash
git clone https://github.com/rafik790/hackathon-ai-agent.git
git clone https://github.com/rafik790/hackathon-ai-frontend.git
git clone https://github.com/rafik790/hackathon-ai-demo-app.git   # optional demo workload
cd hackathon-ai-agent
```

## 10. PostgreSQL

Any of these:

* **Docker** (creates the database and user):

  ```bash
  docker run -d --name reliability-db -p 5432:5432 -e POSTGRES_DB=reliability_db -e POSTGRES_USER=<db-username> -e POSTGRES_PASSWORD=<db-password> postgres:17-alpine
  ```

* **Native install** from <https://www.postgresql.org/download/>, then as a superuser (`psql -U postgres`):

  ```sql
  CREATE DATABASE reliability_db;
  CREATE USER <db-username> WITH PASSWORD '<db-password>';
  GRANT ALL PRIVILEGES ON DATABASE reliability_db TO <db-username>;
  \c reliability_db
  GRANT ALL ON SCHEMA public TO <db-username>;
  ```

* **In-cluster PostgreSQL** through `kubectl port-forward`: point `DB_URL` at the forwarded port, for example
  `jdbc:postgresql://localhost:15432/reliability_db`.

The default `DB_URL` is `jdbc:postgresql://localhost:5432/reliability_db`. `.env.example` uses the name
`cicd_agent`; any name works as long as `DB_URL` matches.

## 11. Migrations

Flyway runs at startup (`classpath:db/migration`) and applies the migrations in order:

| Migration | Creates / changes |
|---|---|
| V1 | `pipeline_run`, `task_run` |
| V2 | `failure_evidence`, `container_evidence`, `container_log` |
| V3 | `failure_analysis` |
| V4 | `ai_quota`, `ai_invocation` |
| V5 | `agent_investigation`, `agent_investigation_step` |
| V6 | `resolution_record`, `resolution_history` |
| V7 | `failure_pattern_analysis` |
| V8 | `reliability_conversation`, `reliability_message`, `reliability_tool_call` |
| V9 | `cluster_health_snapshot` |
| V10 | `failure_pattern_analysis_step` (the agent's steps); `step_count`, `tool_call_count` on `failure_pattern_analysis` |

V10 is additive: existing analyses keep their reports and get `0` steps. Hibernate runs with `ddl-auto=validate`
and stops the application if the entities do not match the schema. Never edit an applied migration; add a new one.

## 12. Environment and configuration

* `src/main/resources/application.yaml` holds every setting as `${ENV_VARIABLE:default}`; it contains no
  credentials. Configure the application with environment variables.
* `.env.example` lists the variables with placeholders. Copy it to `.env` (git-ignored). Spring Boot does **not**
  read `.env` itself; load it into your shell (section 14) or IDE run configuration.
* Profile `local` (`application-local.yaml`) switches to kubeconfig authentication and debug logging. Its fallback
  `DB_URL` is malformed and `DB_USERNAME`/`DB_PASSWORD` have no defaults, so **always set `DB_URL`, `DB_USERNAME`
  and `DB_PASSWORD` with this profile**.

Defaults below are from `application.yaml`. Only `DB_USERNAME` and `DB_PASSWORD` must always be set.

**Database, server and logging**

| Variable | Default | Description |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/reliability_db` | JDBC URL |
| `DB_USERNAME` / `DB_PASSWORD` | (empty) | Database credentials |
| `DB_POOL_SIZE` | `10` | Hikari pool size |
| `SERVER_PORT` | `8080` | HTTP port |
| `SHUTDOWN_TIMEOUT` | `30s` | Graceful shutdown |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:4200` | Comma-separated browser origins |
| `LOG_LEVEL` | `INFO` | Level for `com.hackathon.agent` |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE` | (empty) | `ecs`, `logstash` or `gelf` for JSON logs |
| `HEALTH_SHOW_DETAILS` | `always` | Actuator health details |

**Kubernetes and Tekton**

| Variable | Default | Description |
|---|---|---|
| `KUBERNETES_AUTH_MODE` | `AUTO` | `AUTO`, `KUBECONFIG`, `IN_CLUSTER` (section 16) |
| `KUBERNETES_KUBECONFIG_PATH` / `KUBERNETES_CONTEXT` | (empty) | Kubeconfig file and context |
| `KUBERNETES_CONNECTION_TIMEOUT_MS` / `KUBERNETES_REQUEST_TIMEOUT_MS` | `5000` / `10000` | API server timeouts |
| `MONITORING_ENABLED` | `true` | Poll Tekton; `false` runs without a cluster |
| `MONITORING_NAMESPACES` | `default` | Namespaces with PipelineRuns; also the only namespaces the AI tools and pattern analyses accept |
| `MONITORING_POLLING_INTERVAL_MS` / `MONITORING_INITIAL_DELAY_MS` | `15000` / `5000` | Collection schedule |
| `MONITORING_LABEL_SELECTOR` / `MONITORING_PAGE_SIZE` | (empty) / `200` | List options |
| `TEKTON_API_GROUP` / `TEKTON_API_VERSION` | `tekton.dev` / `v1` | `v1beta1` for old Tekton |

**Failure evidence** (needs `MONITORING_ENABLED=true`)

| Variable | Default | Description |
|---|---|---|
| `EVIDENCE_ENABLED` | `true` | Collect Pod details and logs of failed TaskRuns (`.env.example` sets `false`) |
| `EVIDENCE_LOOKBACK_HOURS` / `EVIDENCE_BATCH_SIZE` | `24` / `10` | Which failed TaskRuns, how many per cycle |
| `EVIDENCE_MAX_LOG_LINES` / `EVIDENCE_MAX_CONTAINER_LOG_BYTES` / `EVIDENCE_MAX_TASKRUN_LOG_BYTES` | `500` / `65536` / `262144` | Log limits |
| other `EVIDENCE_*` | see `.env.example` | Schedule, retries, retention |

**AI provider** (shared by all four capabilities)

| Variable | Default | Description |
|---|---|---|
| `AI_ENABLED` | `false` | Master switch; while `false` no chat model is created and nothing is sent |
| `AI_PROVIDER` | `anthropic` | `anthropic` or `mock` |
| `ANTHROPIC_API_KEY` / `ANTHROPIC_MODEL` | (empty) | Required for `anthropic` (section 13) |
| `ANTHROPIC_MAX_TOKENS` / `ANTHROPIC_TIMEOUT_MS` | `8192` / `120000` | Per request |
| `ANTHROPIC_EFFORT` | (empty) | Optional `low`, `medium`, `high` |
| `AI_ANALYSIS_DAILY_LIMIT` | `100` | Provider requests in any 24 hours, **shared by all four capabilities** (mock is exempt) |

**Analysis** (`ai.analysis.*`): `AI_ANALYSIS_VERSION`, `AI_ANALYSIS_REANALYSE_ON_VERSION_CHANGE`,
`AI_ANALYSIS_LOOKBACK_HOURS` (24), `AI_ANALYSIS_BATCH_SIZE`, `AI_ANALYSIS_POLLING_INTERVAL_MS`,
`AI_ANALYSIS_MAX_CONCURRENT_REQUESTS`, `AI_ANALYSIS_MAX_RETRIES`, `AI_ANALYSIS_LEASE_SECONDS`,
`AI_ANALYSIS_MAX_LOG_CHARS`, and others in `.env.example`.

**Investigation** (`agent.investigation.*`)

| Variable | Default | Description |
|---|---|---|
| `AGENT_INVESTIGATION_ENABLED` | `false` | Enables the agent investigation |
| `AGENT_INVESTIGATION_MAX_STEPS` / `AGENT_INVESTIGATION_MAX_TOOL_CALLS` | `8` / `10` | Steps / executed tools |
| `AGENT_INVESTIGATION_TIMEOUT_SECONDS` | `300` | Total duration |
| `AGENT_INVESTIGATION_MAX_TOOL_OUTPUT_CHARS`, `_MAX_LOG_CHARS`, `_MAX_PROMPT_CHARS` | `6000`, `8000`, `60000` | Size limits |
| `AGENT_INVESTIGATION_POLL_INTERVAL_MS` / `_LEASE_SECONDS` | `2000` / `900` | Worker |

**Pattern Analysis Agent** (`agent.patterns.*`)

| Variable | Default (allowed) | Description |
|---|---|---|
| `AGENT_PATTERNS_ENABLED` | `false` | Enables the pattern analysis |
| `AGENT_PATTERNS_MAX_TASK_RUNS` | `2000` | Most recent failed TaskRuns grouped per analysis |
| `AGENT_PATTERNS_MAX_GROUPS` | `40` | Groups visible to the agent (the largest) |
| `AGENT_PATTERNS_MAX_PERIOD_DAYS` | `93` | Longest custom period |
| `AGENT_PATTERNS_MAX_PROMPT_CHARS` | `60000` | Size of the report request |
| `AGENT_PATTERNS_MAX_STEPS` | `14` (2–40) | Steps per analysis, including the report |
| `AGENT_PATTERNS_MAX_TOOL_CALLS` | `12` (1–30) | Executed tool calls per analysis |
| `AGENT_PATTERNS_TIMEOUT_SECONDS` | `300` (30–3600) | Total duration of the agent |
| `AGENT_PATTERNS_TOOL_TIMEOUT_SECONDS` | `20` (1–120) | Duration of one tool call |
| `AGENT_PATTERNS_MAX_TOOL_OUTPUT_CHARS` | `8000` (1000–50000) | Size of one tool result sent to the model |
| `AGENT_PATTERNS_POLL_INTERVAL_MS` / `AGENT_PATTERNS_LEASE_SECONDS` | `2000` / `900` | Worker; the lease must exceed the timeout |

**Reliability Agent** (`agent.reliability.*`)

| Variable | Default | Description |
|---|---|---|
| `INTERACTIVE_RELIABILITY_AGENT_ENABLED` | `false` | Enables the Reliability Agent |
| `RELIABILITY_AGENT_MAX_ITERATIONS` / `RELIABILITY_AGENT_MAX_TOOL_CALLS` | `10` / `10` | Per question |
| `RELIABILITY_AGENT_TIMEOUT_SECONDS` | `60` | Per answer |
| `RELIABILITY_AGENT_MAX_TOOL_RESULT_CHARS`, `_MAX_STORED_RESULT_CHARS`, `_MAX_CONTEXT_CHARS`, `_MAX_QUESTION_CHARS` | `6000`, `2000`, `40000`, `2000` | Size limits |
| `RELIABILITY_AGENT_POLL_INTERVAL_MS` / `_LEASE_SECONDS` | `1000` / `600` | Worker |

**Cluster health and explorer**: `CLUSTER_INSPECTION_CACHE_SECONDS`, `CLUSTER_INSPECTION_PAGE_SIZE`,
`CLUSTER_INSPECTION_MAX_ITEMS`, `CLUSTER_INSPECTION_WARNING_WINDOW_MINUTES`, `CLUSTER_HEALTH_HISTORY_ENABLED`,
`CLUSTER_HEALTH_HISTORY_INTERVAL_MS`, `CLUSTER_HEALTH_HISTORY_RETENTION_DAYS`.

## 13. Anthropic key

1. Create a key in the Anthropic Console (<https://console.anthropic.com/>) and choose a model that supports
   structured outputs and tool use, for example `claude-sonnet-5-5`.
2. Provide it **only as an environment variable** (or a Kubernetes Secret, section 18), never in a committed file.

   PowerShell:

   ```powershell
   $env:ANTHROPIC_API_KEY = "<your-anthropic-api-key>"; $env:ANTHROPIC_MODEL = "claude-sonnet-5-5"; $env:AI_ENABLED = "true"; $env:AI_PROVIDER = "anthropic"
   ```

   Linux/macOS:

   ```bash
   export ANTHROPIC_API_KEY='<your-anthropic-api-key>' ANTHROPIC_MODEL=claude-sonnet-5-5 AI_ENABLED=true AI_PROVIDER=anthropic
   ```

3. With `AI_ENABLED=true` and `AI_PROVIDER=anthropic`, startup fails if the key or model is missing. The key never
   appears in logs or API responses.
4. `AI_PROVIDER=mock` makes no external calls and uses no quota. It calls no tools: the Pattern Analysis Agent then
   goes straight to its report, and the mock answer yields no patterns, so use `anthropic` to see real agent behavior.

## 14. Backend setup

Startup order: PostgreSQL, then the backend (Flyway migrates on start), then the frontend.

1. Create `.env` and fill in at least `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`:

   ```bash
   cp .env.example .env
   ```

   ```powershell
   Copy-Item .env.example .env
   ```

2. Load it into the shell. Linux/macOS (replace every `<placeholder>` first):

   ```bash
   set -a; source .env; set +a
   ```

   PowerShell:

   ```powershell
   Get-Content .env | Where-Object { $_ -match '^\s*[^#\s][^=]*=' } | ForEach-Object { $name, $value = $_ -split '=', 2; Set-Item -Path "env:$($name.Trim())" -Value $value }
   ```

3. Build and test:

   ```bash
   ./gradlew clean build
   ./gradlew test
   ./gradlew test --tests "com.hackathon.agent.ai.pattern.*"
   ```

   ```powershell
   .\gradlew.bat clean build
   ```

   The tests need no Kubernetes, PostgreSQL or Anthropic key (H2 in PostgreSQL mode with the real migrations,
   Fabric8's mock server, `MockChatModel`, scripted model answers). `PostgresIntegrationTest` and
   `PostgresFailureAnalysisIntegrationTest` need Docker and are skipped without it. Reports:
   `build/reports/tests/test/index.html`.

4. Run **basic local development** (no cluster; the API, stored data, resolutions and pattern analysis work):

   ```bash
   MONITORING_ENABLED=false ./gradlew bootRun
   ```

   ```powershell
   $env:MONITORING_ENABLED = "false"; .\gradlew.bat bootRun
   ```

   For the Pattern Analysis Agent, also set `AI_ENABLED=true`, `AI_PROVIDER=anthropic` (section 13) and
   `AGENT_PATTERNS_ENABLED=true`. The jar can also be run on Java 21:
   `java -jar build/libs/hackathon-ai-agent-0.1.0-SNAPSHOT.jar`.

5. Verify:

   ```bash
   curl http://localhost:8080/actuator/health
   curl "http://localhost:8080/api/v1/dashboard/summary?range=7d"
   curl http://localhost:8080/api/v1/failure-pattern-analyses
   ```

   `/actuator/health` returns `UP`, or `DEGRADED` (HTTP 200) when the Tekton collector cannot reach a cluster. The
   OpenAPI document is at <http://localhost:8080/v3/api-docs>. The Swagger UI is configured for the `/agent` Ingress
   prefix, so open it through the Ingress (`http://<host>/agent/swagger-ui.html`).

## 15. Frontend setup

The frontend is a separate repository ([hackathon-ai-frontend](https://github.com/rafik790/hackathon-ai-frontend)).
It calls the backend under `/agent/api/...` and `/agent/actuator/...`; `ng serve` proxies these to
`http://localhost:8080` and strips `/agent` (`proxy.conf.json`).

```bash
cd ../hackathon-ai-frontend
npm ci
npm start
```

Open <http://localhost:4200/>. The committed `src/environments/environment.development.ts` contains **absolute URLs
of a remote server**, which bypass the proxy. For a local backend, make them relative:

```ts
apiBaseUrl: '/agent/api/v1',
actuatorBaseUrl: '/agent/actuator',
apiDocsUrl: '/agent/swagger-ui.html',
```

If you serve the UI from another origin, add it to `CORS_ALLOWED_ORIGINS`. The **Failure Patterns** page starts
analyses, shows their status, the timeline of the agent's persisted steps, the report and a "Run again" button for
failed analyses.

## 16. Kubernetes/K3s (optional)

Not needed for basic local development or the Pattern Analysis Agent. `KUBERNETES_AUTH_MODE` selects the
authentication; no credentials are stored in the configuration.

| Mode | Use | Behavior |
|---|---|---|
| `AUTO` (default) | Anywhere | Kubeconfig if present, else the in-cluster ServiceAccount |
| `KUBECONFIG` | Local development (`local` profile) | `KUBERNETES_KUBECONFIG_PATH`, then `$KUBECONFIG`, then `~/.kube/config`; optional `KUBERNETES_CONTEXT` |
| `IN_CLUSTER` | Running in a Pod | Mounted ServiceAccount token |

**K3s** writes its admin kubeconfig to `/etc/rancher/k3s/k3s.yaml`. Copy it, replace `server: https://127.0.0.1:6443`
with the server's reachable address and point `KUBERNETES_KUBECONFIG_PATH` at the copy. Beyond a lab, use a
restricted ServiceAccount's kubeconfig (section 18).

Run with your kubeconfig:

```bash
SPRING_PROFILES_ACTIVE=local MONITORING_NAMESPACES=<tekton-namespace> ./gradlew bootRun
```

```powershell
$env:SPRING_PROFILES_ACTIVE = "local"; $env:MONITORING_NAMESPACES = "<tekton-namespace>"; .\gradlew.bat bootRun
```

Check access:

```bash
kubectl --context <context> get pipelineruns -n <tekton-namespace>
kubectl auth can-i list pipelineruns.tekton.dev -n <tekton-namespace>
```

An unreachable cluster never blocks startup; it shows in `/api/v1/collector/status` and as `DEGRADED` in
`/actuator/health`.

**Deploying the backend.** Keep secrets in a Secret created from your shell:

```bash
kubectl create secret generic hackathon-ai-agent-secrets -n <agent-namespace> --from-literal=DB_USERNAME='<db-username>' --from-literal=DB_PASSWORD='<db-password>' --from-literal=ANTHROPIC_API_KEY='<your-anthropic-api-key>'
```

Build the image (UID 10001, `eclipse-temurin:21-jre-alpine`, port 8080, `HEALTHCHECK` on
`/actuator/health/liveness`):

```bash
docker build -t <registry>/hackathon-ai-agent:<tag> .
docker push <registry>/hackathon-ai-agent:<tag>
```

This repository has **no Deployment, Service or Ingress manifest for the backend**. In your own manifest, reference
the Secret (`envFrom: [{secretRef: {name: hackathon-ai-agent-secrets}}]`), set `KUBERNETES_AUTH_MODE=IN_CLUSTER`,
`serviceAccountName: cicd-reliability-agent`, the other variables, and probes on `/actuator/health/liveness` and
`/actuator/health/readiness` (port 8080). The frontend (`hackathon-ai-frontend/k8s/frontend.yaml`) is served at `/`
and its Nginx proxies `/agent/api`, `/agent/actuator`, `/agent/v3/api-docs` and `/agent/swagger-ui` to `BACKEND_URL`,
for example `http://hackathon-ai-agent.<agent-namespace>.svc.cluster.local:8080`. Without an Ingress:
`kubectl port-forward -n <agent-namespace> svc/hackathon-ai-agent 8080:8080`.

## 17. Tekton (optional)

The backend needs **Tekton Pipelines** (`tekton.dev` CRDs) in the cluster; it installs nothing.

1. Install Tekton Pipelines: <https://tekton.dev/docs/installation/pipelines/>.
2. Check it:

   ```bash
   kubectl get pods -n tekton-pipelines
   kubectl api-resources --api-group=tekton.dev
   ```

3. Set `MONITORING_NAMESPACES` to the namespaces of your PipelineRuns; `TEKTON_API_VERSION` is `v1` (`v1beta1` for old
   releases).
4. Tekton deletes the Pods of cancelled or timed-out TaskRuns unless its `keep-pod-on-cancel` flag is on; without the
   Pods their logs cannot be collected.

## 18. RBAC (optional)

All rules are **read-only** (`get`/`list`); no Secrets, ConfigMaps, `watch`, `exec` or write verbs. The manifests in
`docs/rbac/` are references; nothing is applied automatically. Replace `<agent-namespace>`, `<tekton-namespace>` and
`<monitored-namespace>` and apply only what you need. **The Pattern Analysis Agent needs no RBAC**: it reads only the
database.

| File | For | Grants |
|---|---|---|
| `docs/rbac/tekton-reader-rbac.yaml` | Monitoring (ServiceAccount `cicd-reliability-agent`) | `get`, `list` on `pipelineruns`, `taskruns` |
| `docs/rbac/agent-investigation-rbac.yaml` | Investigation and Reliability Agent run/Pod tools, evidence collection | `get` on runs, pods, `pods/log`, deployments, serviceaccounts, roles; `list` on events, rolebindings |
| `docs/rbac/reliability-agent-kubernetes-rbac.yaml` | `inspect_kubernetes_resources` | `list` on workload types; optional ClusterRole `list` on nodes, namespaces |
| `docs/rbac/kubernetes-explorer-rbac.yaml` | Kubernetes health and explorer | ClusterRole `list` on workload types, nodes, namespaces. Its binding names ServiceAccount `cicd-agent` in namespace `hackathon`; change it to yours |

```bash
kubectl apply -f docs/rbac/tekton-reader-rbac.yaml
kubectl auth can-i list pipelineruns.tekton.dev -n <tekton-namespace> --as=system:serviceaccount:<agent-namespace>:cicd-reliability-agent
kubectl auth can-i list secrets -n <tekton-namespace> --as=system:serviceaccount:<agent-namespace>:cicd-reliability-agent   # must be "no"
```

Missing optional permissions break nothing: the affected tool reports "not permitted".

## 19. Sample pipeline (optional)

The repositories contain **no** Tekton `Pipeline`/`Task` definitions. Use your own pipeline in a monitored namespace,
or this minimal PipelineRun that fails on purpose. It is an **illustration** for Tekton `v1`, not part of the
repositories, and was not run while writing this README:

```yaml
apiVersion: tekton.dev/v1
kind: PipelineRun
metadata:
  generateName: reliability-demo-
spec:
  pipelineSpec:
    tasks:
      - name: unit-tests
        taskSpec:
          steps:
            - name: test
              image: docker.io/library/alpine:3.20
              script: |
                echo "simulated test failure"
                exit 1
```

```bash
kubectl create -n <tekton-namespace> -f sample-pipelinerun.yaml
curl "http://localhost:8080/api/v1/pipelines?status=failed&sort=startTime,desc&size=5"
```

A recurring pattern needs at least two failures: create the run several times. With `AI_ENABLED=true` the failure
analysis scheduler analyses the collected evidence, which gives the pattern agent root causes to compare.

## 20. Starting a pattern analysis

Requirements: `AGENT_PATTERNS_ENABLED=true`, `AI_ENABLED=true`, `AI_PROVIDER=anthropic`, and stored failed TaskRuns
in the period.

* **UI**: open **Failure Patterns**, choose the period (and optionally namespace and pipeline) and start. The page
  shows the status, the agent's steps as they are persisted, and the report.
* **API**:

  ```bash
  curl -X POST http://localhost:8080/api/v1/failure-pattern-analyses -H "Content-Type: application/json" -d '{"period": "LAST_30_DAYS"}'
  curl -X POST http://localhost:8080/api/v1/failure-pattern-analyses -H "Content-Type: application/json" -d '{"period": "CUSTOM", "from": "2026-11-01T00:00:00Z", "to": "2026-12-01T00:00:00Z", "namespace": "<tekton-namespace>", "pipelineName": "<pipeline-name>"}'
  curl http://localhost:8080/api/v1/failure-pattern-analyses/<id>
  curl http://localhost:8080/api/v1/failure-pattern-analyses/<id>/steps
  ```

  PowerShell:

  ```powershell
  Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/failure-pattern-analyses -ContentType 'application/json' -Body '{"period": "LAST_30_DAYS"}'
  ```

The status goes `PENDING` → `RUNNING` → `COMPLETED` or `FAILED`. The response includes `stepCount` and
`toolCallCount`. To retry a failed analysis, start a new one with the same period and scope (the UI's "Run again").

## 21. Understanding the steps

`GET /api/v1/failure-pattern-analyses/{id}/steps` lists the persisted steps in order. Steps are written as they
happen, so the list grows while the analysis runs; nothing is shown that did not happen.

| Field | Meaning |
|---|---|
| `stepNumber` | Order of the step |
| `action` | `CALL_TOOL` (a tool call), `FINAL_REPORT` (the report request), `INVALID` (an unusable report answer) |
| `toolName`, `arguments` | The tool and its sanitized arguments (each shortened to 200 characters) |
| `reasoning` | What the model wrote before choosing the tool |
| `status` | `SUCCEEDED`, `FAILED` (tool error or per-tool timeout), `REJECTED` (refused by the guard: not allowlisted, invalid arguments, duplicate, budget or deadline), `COMPLETED` (report) |
| `resultSummary` | Sanitized, shortened tool result, or the report summary |
| `errorMessage`, `durationMs`, `createdAt` | Why it failed or was refused; duration; time |

A refused call still counts as a step, and the model is told why so it can adapt. Each model request uses one unit
of the shared daily quota.

## 22. Understanding the report

`GET /api/v1/failure-pattern-analyses/{id}` returns the analysis with `report`:

* `statistics`: period (`from`, `to`), scope, total and failed PipelineRuns and TaskRuns, sampled TaskRuns, failures
  with AI analysis, failures by category and resolution status, reopened TaskRuns. All computed by the backend.
* `summary`: the agent's summary of the most important patterns.
* `patterns[]`, each with:
  * `title`, `description`, `failureCategory`, `commonRootCause`, `evidence` (citing `[step N]`);
  * **backend figures**: `occurrences`, `percentage`, `firstOccurrence`, `lastOccurrence`, affected PipelineRuns and
    TaskRuns (counts and references), `taskNames`, `pipelineNames`, `namespaces`;
  * `resolution`: failures by status, `unresolved`, `reopenCount`, `recurrencesAfterResolution` (failures that started
    after another failure of the pattern was marked resolved);
  * `responsibleTeam` (`DEVELOPER`, `DEVOPS_PLATFORM`, `CICD_ENGINEER`, `UNKNOWN`) with `teamReason`;
  * `confidence` (`HIGH`, `MEDIUM`, `LOW`) with `confidenceReason` (the agent's explanation, plus why the backend
    lowered it, if it did);
  * `priority` (`HIGH`, `MEDIUM`, `LOW`; absent in reports made before the agent);
  * `preventiveActions` (advisory; destructive or privilege-widening actions are removed);
  * `signatureGroupIds` and `groupingEvidence`.
* `signatureGroups[]`: all failure groups the backend formed, with their figures.
* `evidenceGaps`: what the agent says is missing for a more certain analysis.
* `limitations`: what the analysis did not cover (sampling, unreadable sources, failures without AI analysis, groups
  hidden from the agent, recurring groups the agent did not examine).
* `aiAnalysed`: whether the patterns come from the model. A `FAILED` analysis can still carry the statistics.

## 23. API overview

Base path `/api/v1` (`/agent/api/v1` behind the Ingress). JSON with ISO-8601 UTC timestamps. Errors have one shape:
`timestamp`, `status`, `error`, `message`, `path`, `fieldErrors`. Lists take `page`, `size` (at most 100) and
`sort=<property>,asc|desc`.

| Area | Endpoints |
|---|---|
| Dashboard | `GET /dashboard/summary`, `GET /dashboard/trends` |
| Runs | `GET /pipelines`, `/pipelines/{id}`, `/pipelines/{id}/tasks`, `GET /tasks`, `/tasks/{id}` |
| Collector | `GET /collector/status` |
| Analysis | `GET /failure-analyses`, `/failure-analyses/{id}`, `/tasks/{taskRunId}/analysis`; `POST /failure-evidence/{evidenceId}/analyse` |
| Investigation | `POST /agent-investigations`; `GET /agent-investigations`, `/{id}`, `/{id}/steps` |
| Pattern | `POST /failure-pattern-analyses`; `GET /failure-pattern-analyses`, `/{id}`, **`/{id}/steps`** (new; 404 for an unknown analysis) |
| Reliability | `GET /reliability-agent/status`; `POST /reliability-agent/conversations`, `/conversations/{id}/messages`; `GET /conversations`, `/conversations/{id}`, `/status`, `/messages`, `/tool-calls` |
| Resolution | `GET/PUT /tasks/{id}/resolution`, `GET /tasks/{id}/resolution/history`, `GET /tasks/resolutions?ids=`, `GET /pipelines/{id}/resolution`, `/pipelines/{id}/resolution/history`, `GET /pipelines/resolutions?ids=` |
| Kubernetes | `GET /kubernetes/health`, `/kubernetes/health/trend`, `/kubernetes/namespaces`, `/kubernetes/resources`, `/kubernetes/resources/detail` |
| Operations | `GET /actuator/health` (`/liveness`, `/readiness`), `/actuator/info`, `/v3/api-docs`, `/swagger-ui.html` |

The pattern changes are additive: `stepCount` and `toolCallCount` on the analysis, `priority` on patterns, and the
steps endpoint. While a feature flag is off its endpoints answer **409**; an exhausted daily quota gives **429**
with `Retry-After`. The full contract is in the OpenAPI document.

## 24. Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `UnsupportedClassVersionError ... 65.0` | Run the jar on Java 21, or use `./gradlew bootRun` |
| `invalid value for parameter "TimeZone": "Asia/Calcutta"` | Start the JVM with `-Duser.timezone=UTC` (`JAVA_TOOL_OPTIONS`) |
| `Connection refused` / `Unable to obtain connection` | PostgreSQL not running or wrong `DB_URL`; with the `local` profile set `DB_URL` explicitly |
| `Schema-validation: missing table` | Flyway did not migrate this database; check `DB_URL` and `flyway_schema_history` |
| `Unsupported AI provider '...'` | `AI_PROVIDER` must be `anthropic` or `mock` |
| Startup fails mentioning `ANTHROPIC_API_KEY` or `ANTHROPIC_MODEL` | Set both with `AI_ENABLED=true` and `AI_PROVIDER=anthropic` |
| Starting a pattern analysis answers 409 | `AGENT_PATTERNS_ENABLED` or `AI_ENABLED` is off, or an analysis of the same period and scope is still running (wait for it) |
| Starting answers 400 "namespace ... is not monitored" | Use one of `MONITORING_NAMESPACES` |
| Pattern analysis `FAILED`: "Timeout: the analysis took longer than N seconds" | Raise `AGENT_PATTERNS_TIMEOUT_SECONDS` (keep it below `AGENT_PATTERNS_LEASE_SECONDS`) or narrow the scope |
| Pattern analysis `FAILED`: "No final report within N steps" | Raise `AGENT_PATTERNS_MAX_STEPS` |
| Pattern analysis `FAILED`: "The daily AI quota is exhausted" | `AI_ANALYSIS_DAILY_LIMIT` reached (shared); wait or raise it |
| Pattern analysis `FAILED`: "The AI answer could not be used" | Two unusable report answers; check the `INVALID` steps and run again |
| Pattern steps `FAILED` with "did not finish within N seconds" | Per-tool timeout; raise `AGENT_PATTERNS_TOOL_TIMEOUT_SECONDS` |
| Pattern report has no patterns with `mock` | Expected: the mock calls no tools; use `anthropic` |
| Limitation "The agent examined X of Y recurring failure groups" | The agent stopped or hit its budget; raise `AGENT_PATTERNS_MAX_TOOL_CALLS` or narrow the scope |
| `aiAnalysis` is `PAUSED` | Anthropic reported a rate limit or account problem; requests resume after the pause |
| `tektonCollector: DEGRADED`, `HTTP 403` / `HTTP 404` | Missing RBAC (section 18) / Tekton missing or wrong `TEKTON_API_VERSION` |
| Frontend shows another server's data | `environment.development.ts` points at a remote server (section 15) |
| Browser CORS error | Add the origin to `CORS_ALLOWED_ORIGINS` |
| Gradle `PKIX path building failed` (Windows proxy) | `.\gradlew.bat build "-Djavax.net.ssl.trustStoreType=Windows-ROOT"` |
| PostgreSQL integration tests skipped | Docker is not available; expected |

## 25. Cleanup

* Stop the backend and frontend with `Ctrl+C` (graceful shutdown, `SHUTDOWN_TIMEOUT`). Running AI work is claimed
  again after its lease expires.
* PostgreSQL in Docker:

  ```bash
  docker stop reliability-db
  docker rm reliability-db
  ```

* Drop the local database (deletes all history, including pattern analyses and their steps; cannot be undone):

  ```sql
  DROP DATABASE reliability_db;
  ```

* Kubernetes (if used):

  ```bash
  kubectl delete pipelinerun -n <tekton-namespace> -l tekton.dev/pipeline=<pipeline-name>
  kubectl delete -f docs/rbac/<file>.yaml
  kubectl delete secret hackathon-ai-agent-secrets -n <agent-namespace>
  ```

* Unset the key: `Remove-Item env:ANTHROPIC_API_KEY` (PowerShell) or `unset ANTHROPIC_API_KEY`, and revoke unused
  keys in the Anthropic Console.

### Security notes

* Read-only everywhere: Kubernetes `get`/`list`, database tools that only read. Each agent has a fixed tool
  allowlist; arguments are validated by the guard and Bean Validation, and namespaces are limited to
  `MONITORING_NAMESPACES`. The pattern tools only read the analysis snapshot.
* `ANTHROPIC_API_KEY` and `DB_PASSWORD` come from the environment or a Secret and are never logged or returned. Tool
  results, step arguments and messages are redacted (`LogSanitizer`, best effort).
* With `AI_PROVIDER=anthropic`, run names, error messages, AI root causes and log excerpts are sent to Anthropic.
* Tool results are untrusted data; the prompts tell the model to ignore instructions in them, and the outputs are
  validated, but a manipulated log can still mislead a result.
* All results are advisory. Nothing is executed and no resolution status is changed automatically.
* The API has no authentication. Expose it only inside the cluster or behind an authenticating Ingress.

**Validation status.** Executed: the Gradle build and the backend test suite (without the Docker-based PostgreSQL
tests), including the Pattern Analysis Agent's unit and integration tests with scripted model answers. **Not
executed** for this README: a live Anthropic run of the Pattern Analysis Agent, a start against a real PostgreSQL
with the V10 migration, the Kubernetes/Tekton steps (sections 16–19) and the Docker image build.
