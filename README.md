# CI/CD Reliability AI Agent — Backend

## 1. Project overview

`hackathon-ai-agent` is a Spring Boot service that monitors **Tekton** pipelines on Kubernetes. It stores every
`PipelineRun` and `TaskRun` in PostgreSQL, collects evidence (Pod details and logs) for failed TaskRuns and uses
Claude (Anthropic) through **Spring AI** to explain failures, investigate them, find recurring patterns and answer
questions about the CI/CD system. A separate Angular dashboard
([hackathon-ai-frontend](https://github.com/rafik790/hackathon-ai-frontend)) displays the data.

| Repository | Purpose |
|---|---|
| [hackathon-ai-agent](https://github.com/rafik790/hackathon-ai-agent) | This backend |
| [hackathon-ai-frontend](https://github.com/rafik790/hackathon-ai-frontend) | Angular 16 + Angular Material dashboard |
| [hackathon-ai-demo-app](https://github.com/rafik790/hackathon-ai-demo-app) | Small Spring Boot app that a Tekton pipeline builds and deploys (demo workload) |

## 2. Problem statement and solution

**Problem.** When a pipeline fails, engineers dig through Tekton runs, Pod logs, Events, Deployments and RBAC to find
the cause. Tekton prunes old runs, so history and trends are lost, and the same failures come back without anyone
noticing the pattern.

**Solution.** The backend keeps the run history in PostgreSQL. It computes reliability metrics such as success rate,
P95 duration and trends. It captures evidence of failed TaskRuns before the Pods disappear, and adds four
independent AI capabilities on top. Every AI result is **advisory**: the application never changes the cluster,
reruns pipelines or applies a fix.

## 3. Main features

| Feature | Needs Kubernetes/Tekton | Needs Anthropic |
|---|---|---|
| Run history, dashboard metrics and trends (`/api/v1/dashboard`, `/pipelines`, `/tasks`) | Yes, to collect data. The API serves stored data without the cluster | No |
| Failure evidence collection (Pod details, container logs, redacted) | Yes | No |
| **Analysis**: automatic AI failure analysis of collected evidence | Indirectly (needs evidence) | Yes (or `mock`) |
| **Investigate**: an AI agent investigates one failed run with read-only tools | Yes | Yes |
| **Pattern**: an AI looks for recurring failures over a period (database only) | No (needs stored data) | Yes |
| **Reliability**: an interactive agent answers questions using read-only tools | Partly (Kubernetes tools) | Yes |
| Resolution tracking of failed TaskRuns (`OPEN` → `RESOLVED`, history) | No | No |
| Overview Kubernetes health and resource explorer (read-only lists) | Yes | No |

## 4. Architecture diagram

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
        KT["kubernetes + tool<br/>(read-only Fabric8 client,<br/>shared @Tool components, tool guard)"]

        subgraph AI["ai (four capabilities)"]
            AN["ai.analysis<br/>automatic failure analysis"]
            INV["ai.investigate<br/>agent investigation"]
            PAT["ai.pattern<br/>failure pattern analysis"]
            REL["ai.reliability<br/>interactive reliability agent"]
        end

        SH["config.ai<br/>AiClient (Spring AI ChatClient),<br/>AiChatConfig, quota, provider pause"]
        API["REST controllers /api/v1/*"]
    end

    DB[("PostgreSQL<br/>Flyway V1–V9")]
    LLM["Anthropic API<br/>(Claude)"]
    UI["Angular frontend"]

    TK --> COL --> DB
    PODS --> EV --> DB
    KT --> TK
    KT --> PODS
    CL --> KT
    AN --> SH
    INV --> SH
    PAT --> SH
    REL --> SH
    INV --> KT
    REL --> KT
    AN --> DB
    INV --> DB
    PAT --> DB
    REL --> DB
    RES --> DB
    SH -->|"Spring AI AnthropicChatModel"| LLM
    UI -->|"/agent/api → /api"| API
    API --> AN & INV & PAT & REL & RES & CL
```

Key points:

* The application only reads from Kubernetes: `get` and `list`, through one Fabric8 client. It never creates,
  updates, deletes, watches or execs.
* All AI capabilities use one `AiClient` (`config.ai`). It wraps Spring AI's `ChatClient` and
  `AnthropicChatModel`, or `MockChatModel` for `AI_PROVIDER=mock`, plus one shared database-backed daily quota.
* Workers are background threads that claim work rows in the database with a conditional `UPDATE` and a lease.
  No database transaction stays open while the model is called.

## 5. Four AI capabilities and their responsibilities

These are four separate features with their own packages, tables, endpoints and feature flags. They share only
`config.ai` (client, quota) and `tool` (the read-only `@Tool` components and the guard that runs them; see section 17).

| Package | Capability | Trigger | Flag | Scope | Talks to Kubernetes |
|---|---|---|---|---|---|
| `ai.analysis` | **Failure analysis**: explains one failed TaskRun from its collected evidence (structured JSON output, validated against the evidence) | **Automatic** scheduler for newly collected evidence, or `POST /api/v1/failure-evidence/{id}/analyse` | `AI_ENABLED` | One TaskRun attempt | No (reads the database) |
| `ai.investigate` | **Agent investigation**: a step-by-step agent calls one read-only tool per step (native Spring AI tool calling) until it can report the root cause; the report is a separate structured answer | **On request**: `POST /api/v1/agent-investigations` (the "Investigate" button in the UI) | `AGENT_INVESTIGATION_ENABLED` + `AI_ENABLED` | One failed PipelineRun or TaskRun | Yes, read-only tools |
| `ai.pattern` | **Failure pattern analysis**: groups all failures of a period and asks the model once to combine groups into recurring patterns | **On request**: `POST /api/v1/failure-pattern-analyses` | `AGENT_PATTERNS_ENABLED` + `AI_ENABLED` | A period (7/30/90 days or custom) | No (database only) |
| `ai.reliability` | **Interactive reliability agent**: answers natural-language questions in a conversation using **native Spring AI tool calling** within a bounded loop | **On request**: questions on the Reliability Agent page or `POST /api/v1/reliability-agent/conversations` | `INTERACTIVE_RELIABILITY_AGENT_ENABLED` + `AI_ENABLED` | Free questions about runs, failures, resolutions and the cluster | Yes, read-only tools |

Do not confuse these:

* **Analysis vs. investigation.** Analysis runs automatically and only interprets stored evidence in one request.
  Investigation is started by a person and actively queries the cluster over several steps.
* **Investigation vs. the Reliability Agent.** An investigation explains one failed run and produces a report.
  The Reliability Agent is a chat that answers any question and can search across runs.

## 6. Technology stack and verified versions

These versions come from `build.gradle` and `gradle/wrapper/gradle-wrapper.properties`, and the build and tests ran
with them (see the validation notes in section 33).

| Component | Version |
|---|---|
| Java (toolchain) | 21 (Gradle downloads it if missing; Gradle itself runs on JDK 17+) |
| Spring Boot | 4.1.3 (Web MVC, Data JPA, Validation, Actuator, Flyway) |
| Spring AI | 2.0.3 (`spring-ai-bom`, modules `spring-ai-client-chat`, `spring-ai-anthropic`) |
| Anthropic Java SDK | 2.75.0 (brought in by `spring-ai-anthropic`; not declared directly) |
| Gradle | 9.8.0 (wrapper, Groovy DSL) |
| Fabric8 Kubernetes Client | 7.9.0 |
| springdoc-openapi | 3.2.0 |
| Jackson | 3 (`tools.jackson`) |
| Database | PostgreSQL (migrations tested on H2 in PostgreSQL mode; the Testcontainers tests use `postgres:17-alpine`) |
| Tekton API | `tekton.dev/v1` by default (configurable) |
| Frontend | Angular 16, Node.js 18 LTS (see the frontend README) |

## 7. Prerequisites

**Mandatory** to start the backend:

* JDK 17 or newer to run Gradle. The build compiles for **Java 21**, and the Gradle toolchain resolver downloads a
  JDK 21 automatically on the first build. To run the built jar with `java -jar`, you need a Java 21 runtime.
* PostgreSQL (any recent version; the integration tests use 17).

**Optional**, depending on the features you want:

| Dependency | Needed for |
|---|---|
| Anthropic API key and model | The four AI capabilities with real answers. `AI_PROVIDER=mock` runs the analysis without any key |
| Kubernetes or K3s cluster with Tekton Pipelines, plus a kubeconfig or in-cluster ServiceAccount | Collecting runs, evidence, investigations, Kubernetes tools, cluster health |
| Docker | Building the container image; running the PostgreSQL Testcontainers tests (skipped without Docker) |
| Node.js 18 LTS and npm | Running the Angular frontend |

## 8. Local machine requirements

* Windows 10/11, Linux or macOS, with a terminal (PowerShell or bash).
* About 1 GB of free disk space for the Gradle distribution, the JDK 21 toolchain and dependencies (first build).
* Internet access on the first build (Gradle, Maven Central, JDK download) and for calls to `api.anthropic.com`.
* Free ports: `8080` for the backend, `4200` for the frontend dev server and `5432` for PostgreSQL. All are
  configurable.

**Setup-time estimate.** With a JDK and PostgreSQL already installed, starting the backend locally (with `mock` or an
Anthropic key) takes about **15 minutes**, most of it the first Gradle download. Adding the frontend takes another
5–10 minutes (`npm ci`). A Kubernetes/Tekton integration from scratch, including installing K3s and Tekton and
applying RBAC, typically takes **1–2 hours** and depends on your environment.

## 9. Repository structure

```
hackathon-ai-agent/
├── build.gradle, settings.gradle, gradlew, gradlew.bat, gradle/   Gradle build (wrapper 9.8.0)
├── Dockerfile                                                      Multi-stage image (JDK 21 build, JRE 21 runtime, UID 10001)
├── .env.example                                                    All environment variables with placeholders
├── docs/rbac/                                                      Optional read-only RBAC references (apply yourself)
└── src/main/
    ├── resources/application.yaml, application-local.yaml          Configuration (every value has an env variable)
    ├── resources/db/migration/V1..V9__*.sql                        Flyway migrations
    └── java/com/hackathon/agent/
        ├── ai/analysis/      Failure analysis: scheduler, processor, prompt, parser and evidence validation, API
        ├── ai/investigate/   Agent investigation: prompts, report parser and validator, runner/worker, API
        ├── ai/pattern/       Failure pattern analysis: grouping, prompt, report builder, worker, API
        ├── ai/reliability/   Interactive reliability agent: database @Tools, its tool allowlist, bounded loop, API
        ├── config/ai/        Shared AI infrastructure: AiChatConfig, AiClient (ChatClient), MockChatModel,
        │                     AiProviderException, quota (AiQuotaService), provider pause, properties
        ├── kubernetes/       Fabric8 client config, Tekton client, read-only readers used by the agent tools
        ├── tool/             Agent tools: ToolGuard, ToolRun, validation constraints; tool/kubernetes: shared @Tool components
        ├── collector/, scheduler/, service/, repository/, entity/, dto/, mapper/, controller/   Tekton history, metrics, API
        ├── evidence/         Failure evidence collection and log sanitizer
        ├── resolution/       Resolution tracking
        ├── cluster/          Kubernetes health, explorer and health history
        └── exception/, enums/, config/   Error handling, enums, common configuration
```

## 10. Repository cloning instructions

The frontend expects to be next to the backend only by convention; the repositories are independent.

```bash
git clone https://github.com/rafik790/hackathon-ai-agent.git
git clone https://github.com/rafik790/hackathon-ai-frontend.git
git clone https://github.com/rafik790/hackathon-ai-demo-app.git   # optional, demo workload for a pipeline
cd hackathon-ai-agent
```

## 11. PostgreSQL installation and setup

Use any of these:

* **Native install**: install PostgreSQL from <https://www.postgresql.org/download/> (Windows installer, `apt`,
  `brew`, and so on) and make sure it listens on `localhost:5432`.
* **Docker**:

  ```bash
  docker run -d --name reliability-db -p 5432:5432 -e POSTGRES_DB=reliability_db -e POSTGRES_USER=<db-username> -e POSTGRES_PASSWORD=<db-password> postgres:17-alpine
  ```

  The container already creates the database and the user, so you can skip section 12.
* **In-cluster PostgreSQL** reached through `kubectl port-forward`: point `DB_URL` at the forwarded port, for example
  `jdbc:postgresql://localhost:15432/reliability_db`.

## 12. Database creation

Connect as a superuser (`psql -U postgres`) and create a database and an owner:

```sql
CREATE DATABASE reliability_db;
CREATE USER <db-username> WITH PASSWORD '<db-password>';
GRANT ALL PRIVILEGES ON DATABASE reliability_db TO <db-username>;
\c reliability_db
GRANT ALL ON SCHEMA public TO <db-username>;
```

The default `DB_URL` is `jdbc:postgresql://localhost:5432/reliability_db`. `.env.example` uses the name
`cicd_agent`; any name works as long as `DB_URL` matches.

## 13. Flyway migration behavior

* Flyway runs at startup (`spring.flyway.enabled=true`, `classpath:db/migration`) and applies `V1`–`V9` to an
  empty database:

  | Migration | Creates |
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

* Hibernate runs with `ddl-auto=validate`: it never changes the schema and stops the application if the
  entities do not match it.
* Applied migrations are recorded in `flyway_schema_history`. Never edit an applied migration; add a new `V10__...`.
* The database user needs the right to create tables in the schema (section 12).

## 14. Application configuration

* `src/main/resources/application.yaml` holds every setting. Each value is `${ENV_VARIABLE:default}`, so you
  configure the application with environment variables only. The file contains no credentials.
* `application-local.yaml` (profile `local`, `SPRING_PROFILES_ACTIVE=local`) switches to kubeconfig
  authentication, debug logging and a 2 s initial delay. Its fallback `DB_URL` is malformed
  (`jdbc:jdbc:postgresql://...`), and `DB_USERNAME`/`DB_PASSWORD` have no defaults, so **always set `DB_URL`,
  `DB_USERNAME` and `DB_PASSWORD` when you use this profile**.
* `.env.example` lists the variables. Copy it to `.env` (git-ignored) and replace the placeholders. Spring Boot
  does **not** read `.env` by itself; load it into your shell (section 19) or your IDE run configuration.

## 15. Environment variables and configuration table

The defaults below are the ones in `application.yaml`. Only `DB_USERNAME` and `DB_PASSWORD` must always be set.

**Database, server and logging**

| Variable | Default | Description |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/reliability_db` | JDBC URL |
| `DB_USERNAME` / `DB_PASSWORD` | (empty) | Database credentials; inject them from a Secret in Kubernetes |
| `DB_POOL_SIZE` | `10` | Hikari max pool size |
| `SERVER_PORT` | `8080` | HTTP port |
| `SHUTDOWN_TIMEOUT` | `30s` | Graceful shutdown timeout |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:4200` | Comma-separated browser origins of the frontend |
| `LOG_LEVEL` | `INFO` | Level for `com.hackathon.agent` |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE` | (empty) | `ecs`, `logstash` or `gelf` for JSON logs |
| `HEALTH_SHOW_DETAILS` | `always` | Actuator health details (`never` to hide) |

**Kubernetes and Tekton monitoring**

| Variable | Default | Description |
|---|---|---|
| `KUBERNETES_AUTH_MODE` | `AUTO` | `AUTO` (kubeconfig if present, else in-cluster), `KUBECONFIG`, `IN_CLUSTER` |
| `KUBERNETES_KUBECONFIG_PATH` | (empty) | Kubeconfig file; else `$KUBECONFIG`, then `~/.kube/config` |
| `KUBERNETES_CONTEXT` | (empty) | Kubeconfig context; else current-context |
| `KUBERNETES_CONNECTION_TIMEOUT_MS` / `KUBERNETES_REQUEST_TIMEOUT_MS` | `5000` / `10000` | API server timeouts |
| `MONITORING_ENABLED` | `true` | Poll Tekton. Set it to `false` to run without a cluster |
| `MONITORING_NAMESPACES` | `default` | Comma-separated namespaces with PipelineRuns. The AI tools only access these |
| `MONITORING_POLLING_INTERVAL_MS` / `MONITORING_INITIAL_DELAY_MS` | `15000` / `5000` | Collection schedule |
| `MONITORING_LABEL_SELECTOR` | (empty) | Optional label selector for list calls |
| `MONITORING_PAGE_SIZE` | `200` | List page size |
| `TEKTON_API_GROUP` / `TEKTON_API_VERSION` | `tekton.dev` / `v1` | Use `v1beta1` for old Tekton releases |

**Failure evidence** (needs `MONITORING_ENABLED=true`)

| Variable | Default | Description |
|---|---|---|
| `EVIDENCE_ENABLED` | `true` | Collect Pod details and logs of failed TaskRuns (`.env.example` sets `false`) |
| `EVIDENCE_LOOKBACK_HOURS` / `EVIDENCE_BATCH_SIZE` | `24` / `10` | Which failed TaskRuns, how many per cycle |
| `EVIDENCE_MAX_LOG_LINES` / `EVIDENCE_MAX_CONTAINER_LOG_BYTES` / `EVIDENCE_MAX_TASKRUN_LOG_BYTES` | `500` / `65536` / `262144` | Log limits |
| `EVIDENCE_POLLING_INTERVAL_MS`, `EVIDENCE_INITIAL_DELAY_MS`, `EVIDENCE_MAX_CONCURRENT_LOG_REQUESTS`, `EVIDENCE_RETENTION_DAYS`, `EVIDENCE_MAX_FETCH_ATTEMPTS`, `EVIDENCE_RETRY_BACKOFF_SECONDS`, `EVIDENCE_REQUEST_TIMEOUT_MS` | see `.env.example` | Schedule, retries, limits |

**AI provider (shared by all four capabilities)**

| Variable | Default | Description |
|---|---|---|
| `AI_ENABLED` | `false` | Master switch. While `false`, no chat model or client is created and nothing is sent anywhere |
| `AI_PROVIDER` | `anthropic` | `anthropic` or `mock` (no external calls). Any other value stops startup |
| `ANTHROPIC_API_KEY` | (empty) | Required for `anthropic` |
| `ANTHROPIC_MODEL` | (empty) | Required for `anthropic`, for example `claude-opus-5-5`, `claude-sonnet-5-5` or `claude-haiku-5-5`; must support structured outputs and tool use |
| `ANTHROPIC_MAX_TOKENS` | `8192` | Output limit per request |
| `ANTHROPIC_TIMEOUT_MS` | `120000` | Timeout of one request |
| `ANTHROPIC_EFFORT` | (empty) | Optional `low`, `medium`, `high`; not supported by every model |
| `AI_ANALYSIS_DAILY_LIMIT` | `100` | Provider invocations in any 24 hours, **shared by all four capabilities** (mock is exempt) |

**Analysis** (`ai.analysis.*`)

| Variable | Default | Description |
|---|---|---|
| `AI_ANALYSIS_VERSION` / `AI_ANALYSIS_REANALYSE_ON_VERSION_CHANGE` | `1` / `false` | Raise the version to allow re-analysis |
| `AI_ANALYSIS_LOOKBACK_HOURS` | `24` | Evidence analysed automatically |
| `AI_ANALYSIS_BATCH_SIZE`, `AI_ANALYSIS_POLLING_INTERVAL_MS`, `AI_ANALYSIS_INITIAL_DELAY_MS` | `5`, `30000`, `15000` | Schedule |
| `AI_ANALYSIS_MAX_CONCURRENT_REQUESTS`, `AI_ANALYSIS_MAX_RETRIES`, `AI_ANALYSIS_RETRY_BACKOFF_SECONDS`, `AI_ANALYSIS_LEASE_SECONDS`, `AI_ANALYSIS_MAX_LOG_CHARS` | `2`, `3`, `60`, `600`, `60000` | Concurrency, retries, lease, prompt size |

**Investigate** (`agent.investigation.*`)

| Variable | Default | Description |
|---|---|---|
| `AGENT_INVESTIGATION_ENABLED` | `false` | Enables the agent investigation |
| `AGENT_INVESTIGATION_MAX_STEPS` / `AGENT_INVESTIGATION_MAX_TOOL_CALLS` | `8` / `10` | Model questions / executed tools per investigation |
| `AGENT_INVESTIGATION_TIMEOUT_SECONDS` | `300` | Total duration |
| `AGENT_INVESTIGATION_MAX_TOOL_OUTPUT_CHARS`, `_MAX_LOG_CHARS`, `_MAX_PROMPT_CHARS` | `6000`, `8000`, `60000` | Size limits |
| `AGENT_INVESTIGATION_POLL_INTERVAL_MS` / `_LEASE_SECONDS` | `2000` / `900` | Worker; the lease must exceed the timeout |

**Pattern** (`agent.patterns.*`)

| Variable | Default | Description |
|---|---|---|
| `AGENT_PATTERNS_ENABLED` | `false` | Enables the failure pattern analysis |
| `AGENT_PATTERNS_MAX_TASK_RUNS` / `AGENT_PATTERNS_MAX_GROUPS` | `2000` / `40` | Failed TaskRuns grouped / groups sent to the model |
| `AGENT_PATTERNS_MAX_PERIOD_DAYS` / `AGENT_PATTERNS_MAX_PROMPT_CHARS` | `93` / `60000` | Longest custom period, prompt size |
| `AGENT_PATTERNS_POLL_INTERVAL_MS` / `AGENT_PATTERNS_LEASE_SECONDS` | `2000` / `900` | Worker |

**Reliability** (`agent.reliability.*`)

| Variable | Default | Description |
|---|---|---|
| `INTERACTIVE_RELIABILITY_AGENT_ENABLED` | `false` | Enables the Reliability Agent (and its sidebar item in the UI) |
| `RELIABILITY_AGENT_MAX_ITERATIONS` / `RELIABILITY_AGENT_MAX_TOOL_CALLS` | `10` / `10` | Model questions / executed tools per user question |
| `RELIABILITY_AGENT_TIMEOUT_SECONDS` | `60` | Total duration of one answer (checked between steps) |
| `RELIABILITY_AGENT_MAX_TOOL_RESULT_CHARS`, `_MAX_STORED_RESULT_CHARS`, `_MAX_CONTEXT_CHARS`, `_MAX_QUESTION_CHARS` | `6000`, `2000`, `40000`, `2000` | Size limits |
| `RELIABILITY_AGENT_POLL_INTERVAL_MS` / `_LEASE_SECONDS` | `1000` / `600` | Worker |

**Cluster health and explorer** (`cluster-inspection.*`)

| Variable | Default | Description |
|---|---|---|
| `CLUSTER_INSPECTION_CACHE_SECONDS`, `CLUSTER_INSPECTION_PAGE_SIZE`, `CLUSTER_INSPECTION_MAX_ITEMS`, `CLUSTER_INSPECTION_WARNING_WINDOW_MINUTES` | `30`, `500`, `5000`, `60` | List caching and limits |
| `CLUSTER_HEALTH_HISTORY_ENABLED`, `CLUSTER_HEALTH_HISTORY_INTERVAL_MS`, `CLUSTER_HEALTH_HISTORY_RETENTION_DAYS` | `true`, `300000`, `30` | Health snapshots (also need `MONITORING_ENABLED=true`) |

## 16. Anthropic API key configuration

1. Create a key in the Anthropic Console (<https://console.anthropic.com/>) and choose a model, for example
   `claude-sonnet-5-5`.
2. Provide it **only as an environment variable**, never in a committed file:

   PowerShell (current session only):

   ```powershell
   $env:ANTHROPIC_API_KEY = "<your-anthropic-api-key>"
   $env:ANTHROPIC_MODEL = "claude-sonnet-5-5"
   $env:AI_ENABLED = "true"
   $env:AI_PROVIDER = "anthropic"
   ```

   Linux/macOS:

   ```bash
   export ANTHROPIC_API_KEY='<your-anthropic-api-key>'
   export ANTHROPIC_MODEL=claude-sonnet-5-5
   export AI_ENABLED=true AI_PROVIDER=anthropic
   ```

   In Kubernetes, use a Secret (section 24).
3. With `AI_ENABLED=true` and `AI_PROVIDER=anthropic`, startup fails with a clear message if `ANTHROPIC_API_KEY` or
   `ANTHROPIC_MODEL` is missing. The key never appears in logs, `toString()` output or API responses.
4. To try the application without a key, use `AI_PROVIDER=mock`. It answers analyses with a valid placeholder marked
   `[MOCK]`, answers Reliability Agent questions without calling tools, cannot drive an investigation (its answer is
   not a decision), and does not use the quota.

## 17. Spring AI configuration

The application uses Spring AI **as a library, not through its Boot starter**. There are no `spring.ai.*`
properties; the existing `ai.*` properties and environment variables configure it.

* `config/ai/AiChatConfig` (active only with `ai.enabled=true`) creates one Spring AI `ChatModel`:
  * `anthropic`: `AnthropicChatModel` with `AnthropicChatOptions` taken from `ANTHROPIC_API_KEY`, `ANTHROPIC_MODEL`,
    `ANTHROPIC_MAX_TOKENS` and `ANTHROPIC_TIMEOUT_MS`, with SDK retries **off** (`maxRetries=0`), because the
    application has its own retry, backoff and quota logic;
  * `mock`: `MockChatModel`, which makes no network calls.
* `config/ai/AiClient` is the one entry point of all four capabilities. It uses Spring AI's `ChatClient`:
  * `generate(...)` sends a system and user message with a **JSON schema** (Anthropic structured output, plus
    `ANTHROPIC_EFFORT` if set). Analysis, pattern analysis and the investigation's final report use it.
  * `converse(...)` sends a conversation with **tool definitions** (`ToolCallback`s). Both agents use it; the
    investigation asks for one tool call per turn (`disable_parallel_tool_use`). Spring AI's automatic tool
    execution is switched off for these requests: the agent runs the requested calls through the tool guard
    (below). The Reliability Agent's final turn is sent with `tool_choice: none`.
* Errors are mapped to `AiProviderException` categories: `AUTHENTICATION`, `INVALID_REQUEST`, `QUOTA_EXCEEDED`,
  `REFUSED` and `TRUNCATED` are final; `RATE_LIMITED` (with `retry-after`), `TIMEOUT`, `UNAVAILABLE` and
  `INVALID_RESPONSE` can be retried. Refusals, `max_tokens` truncation and empty answers are rejected, but their
  tokens are counted. Rate-limit and account errors pause all AI requests for a while.

Known behavior differences from the earlier direct SDK integration:

1. Spring AI's HTTP client retries a request once on its own when Anthropic answers HTTP 408 (timeout). Other
   errors are not retried by the client.
2. Spring AI sends only `properties` and `required` of a tool's top-level input schema to the model.
   `additionalProperties: false` is not sent, but the tool guard still refuses unknown arguments.
3. A refused or failed tool call is returned to the model as text starting with `Refused:` or `Tool failed:`
   instead of with Anthropic's `is_error` flag.

Fields inside an object argument (the `filters` of `inspect_kubernetes_resources`) show the model only a length
limit, not their regular expression. With the long label-selector pattern in the schema, the model often put filters
such as `ready` or `phase` at the top level, which was refused and cost a tool call. Bean Validation still checks the
full patterns before a tool runs.

### Agent tools (`@Tool`)

Every tool the agents can call is a Spring AI `@Tool` method on a Spring component; its parameters are described with
`@ToolParam` and constrained with Bean Validation. There is no other tool interface or registry.

| Component | Tools | Used by |
|---|---|---|
| `tool.kubernetes.PipelineRunTools` | `get_pipelinerun_details`, `get_previous_successful_pipelinerun` | both agents (the second: investigation only) |
| `tool.kubernetes.TaskRunTools` | `get_taskrun_details` | both agents |
| `tool.kubernetes.LogTools` | `get_taskrun_logs` (logs stored by evidence collection, else the live Pod) | both agents |
| `tool.kubernetes.ClusterTools` | `get_pod_events`, `get_deployment_status`, `get_serviceaccount_details` | both agents |
| `tool.kubernetes.KubernetesResourceTools` | `inspect_kubernetes_resources` (list-only, allowlisted types) | Reliability Agent |
| `ai.reliability.tool.ReliabilityDataTools` | `search_pipeline_runs`, `search_failed_task_runs`, `get_failure_analysis`, `get_failure_patterns`, `get_resolution_history`, `compare_pipeline_runs` | Reliability Agent |

How a tool call runs:

1. `MethodToolCallbackProvider` turns the `@Tool` methods into `ToolCallback`s with generated JSON schemas
   (`tool.ToolsConfig`, `ai.reliability.tool.ReliabilityToolsConfig`).
2. `tool.ToolGuard` collects them. **A tool is offered to the model only if the agent names it in its allowlist**
   (`AgentInvestigationRunner.TOOLS`, `ReliabilityTools.APPROVED`); being a Spring bean is not enough. The guard adds
   the monitored namespaces as the allowed values of every `namespace` argument.
3. The model's tool calls are executed by Spring AI's `DefaultToolCallingManager`. Each approved callback is wrapped by
   the guard, which, in this order: requires the agent run (`ToolRun`, passed in Spring AI's `ToolContext`; without it
   no tool runs), refuses calls beyond the run's tool budget or deadline, refuses unknown, missing or wrongly typed
   arguments, refuses a repeated call with the same arguments, runs the tool, and redacts (`LogSanitizer`) and bounds
   the result. Unknown tool names are refused by the manager's fallback resolver, also through the guard.
4. The tool components are `@Validated`: Spring checks the constraints on every invocation, whoever calls them.
   `@KubernetesName` (RFC 1123 name, at most 253 characters) and `@MonitoredNamespace` (one of
   `MONITORING_NAMESPACES`) are the shared constraints; `inspect_kubernetes_resources` also validates its filters
   and refuses combinations that do not fit the resource type.
5. The guard classifies the outcome (`SUCCEEDED`, `FAILED`, `REJECTED`) and the agent records it (investigation
   step or reliability tool call) before the model sees the result.

Extensions of Spring AI, and why: the guard wrapper and the fallback resolver for unknown names are the only ones.
Spring AI's automatic tool execution would run tools inside one model request, without the per-request quota, the
run's budget, the audit record of refused calls, or result redaction. The agents' loops stay in the application for
the same reasons (quota per model request, usage records, context compaction, the forced final turn or report).

## 18. Gradle build instructions

Linux/macOS:

```bash
./gradlew clean build        # compile, run all tests, build the jar
./gradlew test               # tests only
./gradlew bootJar            # build/libs/hackathon-ai-agent-0.1.0-SNAPSHOT.jar, without running tests
```

Windows PowerShell:

```powershell
.\gradlew.bat clean build
```

```powershell
.\gradlew.bat test
```

* The tests need **no Kubernetes, no PostgreSQL and no Anthropic key**. They use H2 in PostgreSQL mode with the
  real Flyway migrations, Fabric8's mock API server, `MockChatModel` and a local HTTP server that imitates the
  Anthropic API.
* `PostgresIntegrationTest` and `PostgresFailureAnalysisIntegrationTest` run on PostgreSQL 17 through
  Testcontainers and are **skipped automatically when Docker is not available**.
* Reports: `build/reports/tests/test/index.html`.
* Run one capability's tests: `./gradlew test --tests "com.hackathon.agent.ai.analysis.*"` (or `ai.investigate`,
  `ai.pattern`, `ai.reliability`, `config.ai`).

## 19. Running the backend locally

**Startup order**: 1) PostgreSQL, 2) the backend (Flyway migrates on start), 3) the frontend (optional). Kubernetes
and Anthropic are needed only for the features listed in section 3.

1. Create `.env` from the template and fill in at least `DB_URL`, `DB_USERNAME` and `DB_PASSWORD`:

   ```bash
   cp .env.example .env
   ```

   ```powershell
   Copy-Item .env.example .env
   ```

2. Load `.env` into the current shell.

   Linux/macOS (replace every `<placeholder>` first; unquoted `<...>` values break `source`):

   ```bash
   set -a; source .env; set +a
   ```

   PowerShell:

   ```powershell
   Get-Content .env | Where-Object { $_ -match '^\s*[^#\s][^=]*=' } | ForEach-Object { $name, $value = $_ -split '=', 2; Set-Item -Path "env:$($name.Trim())" -Value $value }
   ```

3. Choose a mode.

   **Local-only mode** (no cluster): the API, metrics on stored data, resolutions and the pattern analysis work.

   ```bash
   MONITORING_ENABLED=false ./gradlew bootRun
   ```

   ```powershell
   $env:MONITORING_ENABLED = "false"; .\gradlew.bat bootRun
   ```

   **With AI**: add the variables from section 16, or `AI_ENABLED=true` and `AI_PROVIDER=mock`, plus the feature
   flags you want (`AGENT_PATTERNS_ENABLED=true`, `INTERACTIVE_RELIABILITY_AGENT_ENABLED=true`, and so on).

   **With your kubeconfig** (cluster integration, section 21): use the `local` profile and set `DB_URL` explicitly:

   ```bash
   SPRING_PROFILES_ACTIVE=local MONITORING_NAMESPACES=<tekton-namespace> ./gradlew bootRun
   ```

   ```powershell
   $env:SPRING_PROFILES_ACTIVE = "local"; $env:MONITORING_NAMESPACES = "<tekton-namespace>"; .\gradlew.bat bootRun
   ```

   Or run the jar on a Java 21 runtime: `java -jar build/libs/hackathon-ai-agent-0.1.0-SNAPSHOT.jar`.

4. Verify:

   ```bash
   curl http://localhost:8080/actuator/health
   curl "http://localhost:8080/api/v1/dashboard/summary?range=7d"
   curl http://localhost:8080/api/v1/reliability-agent/status
   ```

   A healthy start logs `Started AgentApplication`, and `/actuator/health` returns `"status":"UP"`. It may also
   return `DEGRADED` with HTTP 200 when the Tekton collector cannot reach a cluster. The OpenAPI document is at
   <http://localhost:8080/v3/api-docs>. The Swagger UI is configured for the `/agent` Ingress prefix
   (`springdoc.swagger-ui.config-url: /agent/v3/api-docs/swagger-config`), so open it through the Ingress
   (`http://<host>/agent/swagger-ui.html`) rather than directly on port 8080.

## 20. Running the Angular frontend locally

The frontend lives in a separate repository,
[hackathon-ai-frontend](https://github.com/rafik790/hackathon-ai-frontend) (Angular 16, Node.js 18 LTS). It calls
the backend under the `/agent` prefix: `/agent/api/...` and `/agent/actuator/...`. In development, `ng serve` proxies
these paths to `http://localhost:8080` and strips `/agent` (`proxy.conf.json`).

```bash
cd ../hackathon-ai-frontend
npm ci
npm start
```

Open <http://localhost:4200/>.

**Important:** `src/environments/environment.development.ts`, which `ng serve` uses, currently contains
**absolute URLs of a remote server** (`apiBaseUrl: 'http://<remote-ip>/agent/api/v1'`, and so on). These
requests bypass the proxy. To use your local backend, change the three URLs in that file to relative ones, for
example:

```ts
apiBaseUrl: '/agent/api/v1',
actuatorBaseUrl: '/agent/actuator',
apiDocsUrl: '/agent/swagger-ui.html',
```

`environment.model.ts` documents that relative values are resolved against the document base. Requests to the
backend are then same-origin through the proxy, so no CORS change is needed. If you serve the UI from another origin,
add it to `CORS_ALLOWED_ORIGINS`.

## 21. Connecting to Kubernetes/K3s

`KUBERNETES_AUTH_MODE` selects how the backend authenticates. No credentials are stored in the application's
configuration.

| Mode | Use | Behavior |
|---|---|---|
| `AUTO` (default) | Anywhere | Kubeconfig if present, else the in-cluster ServiceAccount |
| `KUBECONFIG` | Local development (`local` profile) | `KUBERNETES_KUBECONFIG_PATH`, then `$KUBECONFIG`, then `~/.kube/config`; optional `KUBERNETES_CONTEXT`. Fails fast if the file is missing |
| `IN_CLUSTER` | Running in a Pod | Mounted ServiceAccount token; fails fast if none is mounted |

**K3s**: K3s writes its admin kubeconfig to `/etc/rancher/k3s/k3s.yaml` on the server. To use it from your machine,
copy it, replace `server: https://127.0.0.1:6443` with the server's reachable address, and point
`KUBERNETES_KUBECONFIG_PATH` at the copy. For anything beyond a lab, use a kubeconfig of a restricted
ServiceAccount (section 23) instead of the admin kubeconfig.

Verify access with the identity the backend will use:

```bash
kubectl --context <context> get pipelineruns -n <tekton-namespace>
kubectl auth can-i list pipelineruns.tekton.dev -n <tekton-namespace>
```

The backend contacts the API server only from its background cycles and on request, so an unreachable cluster
never blocks startup. It shows up in `/api/v1/collector/status` and as `DEGRADED` in `/actuator/health`.

## 22. Tekton installation and configuration

The backend needs **Tekton Pipelines** (the `tekton.dev` CRDs) in the cluster; it does not install anything.

1. Install Tekton Pipelines with the official instructions:
   <https://tekton.dev/docs/installation/pipelines/>.
2. Check it:

   ```bash
   kubectl get pods -n tekton-pipelines
   kubectl api-resources --api-group=tekton.dev
   ```

3. Configure the backend: `MONITORING_NAMESPACES` lists the namespaces where your PipelineRuns are created.
   `TEKTON_API_VERSION` is `v1`; use `v1beta1` only for old Tekton releases. `MONITORING_LABEL_SELECTOR` is optional.
4. Optional: Tekton deletes the Pods of cancelled or timed-out TaskRuns unless its `keep-pod-on-cancel` feature flag
   is enabled. Without the Pods, the backend cannot collect their logs.

## 23. Kubernetes ServiceAccount and RBAC setup

All rules are **read-only** (`get`/`list`). They grant no Secrets, ConfigMaps, `watch`, `exec` or write verbs. The
manifests in `docs/rbac/` are **references**: nothing is applied automatically. Review them, replace
`<agent-namespace>`, `<tekton-namespace>` and `<monitored-namespace>`, and apply only what you need.

| File | For | Grants |
|---|---|---|
| `docs/rbac/tekton-reader-rbac.yaml` | Mandatory with monitoring: ServiceAccount `cicd-reliability-agent`, Role per monitored namespace | `get`, `list` on `pipelineruns`, `taskruns` |
| `docs/rbac/agent-investigation-rbac.yaml` | Investigation and Reliability Agent run/Pod tools, plus evidence collection (`pods`, `pods/log`) | `get` on runs, pods, `pods/log`, deployments, serviceaccounts, roles; `list` on events, rolebindings |
| `docs/rbac/reliability-agent-kubernetes-rbac.yaml` | The Reliability Agent's `inspect_kubernetes_resources` tool | `list` on workload types per namespace; optional ClusterRole `list` on nodes and namespaces |
| `docs/rbac/kubernetes-explorer-rbac.yaml` | Overview health and Kubernetes explorer across all namespaces | ClusterRole `list` on workload types, nodes and namespaces. **Note:** its binding names the ServiceAccount `cicd-agent` in namespace `hackathon`; change it to the ServiceAccount you actually run as |

```bash
kubectl apply -f docs/rbac/tekton-reader-rbac.yaml
kubectl auth can-i list pipelineruns.tekton.dev -n <tekton-namespace> --as=system:serviceaccount:<agent-namespace>:cicd-reliability-agent
kubectl auth can-i get pods/log -n <tekton-namespace> --as=system:serviceaccount:<agent-namespace>:cicd-reliability-agent
kubectl auth can-i list secrets -n <tekton-namespace> --as=system:serviceaccount:<agent-namespace>:cicd-reliability-agent   # must be "no"
```

Missing optional permissions do not break anything: the affected tool or page reports "not permitted", and the
agent says what it could not check.

## 24. Creating Kubernetes Secrets

Keep the database password and the Anthropic key in a Secret and pass them to the backend container as environment
variables. Create it from your shell, not from a committed file:

```bash
kubectl create secret generic hackathon-ai-agent-secrets -n <agent-namespace> --from-literal=DB_USERNAME='<db-username>' --from-literal=DB_PASSWORD='<db-password>' --from-literal=ANTHROPIC_API_KEY='<your-anthropic-api-key>'
```

In your Deployment's container spec, reference it with `envFrom: [{secretRef: {name: hackathon-ai-agent-secrets}}]`,
or with individual `env[].valueFrom.secretKeyRef` entries. This repository contains **no Deployment manifest for the
backend**, so add the reference to your own manifest. Set `KUBERNETES_AUTH_MODE=IN_CLUSTER`,
`serviceAccountName: cicd-reliability-agent` and the non-secret variables (section 15) there as well, plus probes on
`/actuator/health/liveness` and `/actuator/health/readiness` (port 8080).

Build and publish the image:

```bash
docker build -t <registry>/hackathon-ai-agent:<tag> .
docker push <registry>/hackathon-ai-agent:<tag>
```

The image runs as UID 10001 on `eclipse-temurin:21-jre-alpine`, exposes 8080 and has a `HEALTHCHECK` on
`/actuator/health/liveness`.

## 25. Ingress and application access URLs

The deployed layout that the frontend and the springdoc settings expect is:

* the frontend served at `/`, as in `hackathon-ai-frontend/k8s/frontend.yaml`: Deployment, Service and Ingress
  with `ingressClassName: nginx`, no host;
* the backend reachable under `/agent`, with the prefix stripped before it reaches the backend. The frontend's
  Nginx also proxies `/agent/api`, `/agent/actuator`, `/agent/v3/api-docs` and `/agent/swagger-ui` to `BACKEND_URL`,
  a fully qualified Service name such as `http://hackathon-ai-agent.<agent-namespace>.svc.cluster.local:8080`.

The backend's own Service and Ingress are not part of this repository. Create a Service named `hackathon-ai-agent`
on port 8080 in your namespace and set `BACKEND_URL` in `frontend.yaml` to its FQDN.

| URL | What |
|---|---|
| `http://<host>/` | Dashboard |
| `http://<host>/agent/api/v1/...` | REST API |
| `http://<host>/agent/actuator/health` | Health |
| `http://<host>/agent/swagger-ui.html` | Swagger UI |
| `http://localhost:8080/api/v1/...`, `http://localhost:8080/v3/api-docs` | Local backend without a prefix |
| `http://localhost:4200/` | Local frontend (`npm start`) |

For a quick look without an Ingress, run `kubectl port-forward -n <agent-namespace> svc/hackathon-ai-agent 8080:8080`.

## 26. Running a sample pipeline

The repositories do **not** contain Tekton `Pipeline`/`Task` definitions. The pipeline that builds
`hackathon-ai-demo-app` (Clone → Build → Unit Test → Build and Push → Deploy → Rollout Status) is described in the
demo app's README but is not stored there. Use any pipeline of your own in a monitored namespace.

To produce a failed run for testing, this minimal PipelineRun uses inline specs and fails on purpose. It is an
**illustration** for Tekton `v1`; it is not part of the repositories and was not run while writing this README:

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
kubectl get pipelineruns -n <tekton-namespace>
```

Within one polling interval (15 s by default), the run appears in the backend:

```bash
curl "http://localhost:8080/api/v1/pipelines?status=failed&sort=startTime,desc&size=5"
curl http://localhost:8080/api/v1/collector/status
```

## 27. Triggering and verifying automatic investigation

What happens **automatically** and what happens **on request**:

1. **Automatic**: the collector stores the failed run. Evidence collection (`EVIDENCE_ENABLED`) fetches the Pod
   details and logs of the failed TaskRun. The **failure analysis** scheduler (`AI_ENABLED=true`) then analyses
   new evidence on its own, within `AI_ANALYSIS_LOOKBACK_HOURS`, up to the daily limit.

   ```bash
   curl "http://localhost:8080/api/v1/failure-analyses?status=COMPLETED&sort=analysedAt,desc"
   curl http://localhost:8080/api/v1/tasks/<taskRunId>/analysis
   ```

   To queue it yourself: `POST /api/v1/failure-evidence/<evidenceId>/analyse`, with `?force=true` to analyse again.
   Health: the `aiAnalysis` component in `/actuator/health`.

2. **On request**: the **agent investigation** is never started automatically. A user clicks Investigate in the
   UI, or any client calls the API (`AGENT_INVESTIGATION_ENABLED=true`, `AI_ENABLED=true`, `AI_PROVIDER=anthropic`):

   ```bash
   curl -X POST http://localhost:8080/api/v1/agent-investigations -H "Content-Type: application/json" -d '{"taskRunName": "<taskrun-name>", "namespace": "<tekton-namespace>"}'
   curl http://localhost:8080/api/v1/agent-investigations/<id>
   curl http://localhost:8080/api/v1/agent-investigations/<id>/steps
   ```

   PowerShell:

   ```powershell
   Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/agent-investigations -ContentType 'application/json' -Body '{"taskRunName": "<taskrun-name>", "namespace": "<tekton-namespace>"}'
   ```

   You can use `pipelineRunName` instead of `taskRunName`. The response is 202 with the queued investigation, or the
   one already running for that run. The status goes from `PENDING` to `RUNNING` to `COMPLETED` (root cause,
   confidence, report) or `FAILED` (with the reason). `/steps` shows each tool, its arguments, the reasoning and the
   result summary.

   How it works: the model is offered seven read-only tools (`get_pipelinerun_details`, `get_taskrun_details`,
   `get_taskrun_logs`, `get_pod_events`, `get_deployment_status`, `get_serviceaccount_details`,
   `get_previous_successful_pipelinerun`) and calls one per turn; each call is one step, and its result is shown to
   the model as `[step N]`. When the model stops calling tools, or the tool budget (`AGENT_INVESTIGATION_MAX_TOOL_CALLS`)
   or the last step is reached, it is asked for the final report in a separate structured request without tools. The
   report's evidence must quote the cited step; an invalid report is recorded as a step and asked for again. Other answers: 409 while the feature or AI is disabled or the run did not fail; 429 when the
   quota is exhausted.

## 28. Using the interactive Reliability Agent

Enable it with `INTERACTIVE_RELIABILITY_AGENT_ENABLED=true`, `AI_ENABLED=true` and `AI_PROVIDER=anthropic`. With
`mock` it answers without tools.

* **UI**: open the "Reliability Agent" page and ask, for example, "Which PipelineRuns failed because of image pull
  errors?", "How many Pods are Running in namespace x?" or "Why did this deployment failure happen again after
  resolution?". The page shows the answer (facts, conclusions, recommendations, missing evidence) and every tool
  call.
* **API**:

  ```bash
  curl http://localhost:8080/api/v1/reliability-agent/status
  curl -X POST http://localhost:8080/api/v1/reliability-agent/conversations -H "Content-Type: application/json" -d '{"question": "Which PipelineRuns failed in the last 24 hours?"}'
  curl http://localhost:8080/api/v1/reliability-agent/conversations/<conversationId>/status
  curl http://localhost:8080/api/v1/reliability-agent/conversations/<conversationId>
  ```

  Send follow-up questions to `POST /api/v1/reliability-agent/conversations/<id>/messages`.

How it works: the model gets the question, the conversation and the tool definitions, and asks for tools through
Spring AI tool calling. The shared tool guard (section 17) checks each call before it runs: only allowlisted tools,
known and typed arguments, monitored namespaces only, no duplicate calls, and the budget. Results are redacted and
bounded. The loop stops at the final answer or at a limit (iterations, tool calls, timeout, quota). The last
iteration forbids tools. In the final answer, facts must cite successful tool calls, and destructive
recommendations are removed.

Tools, all read-only: `search_pipeline_runs`, `search_failed_task_runs`, `get_pipelinerun_details`,
`get_taskrun_details`, `get_taskrun_logs`, `get_serviceaccount_details`, `get_deployment_status`, `get_pod_events`,
`get_failure_analysis`, `get_failure_patterns`, `get_resolution_history`, `compare_pipeline_runs`,
`inspect_kubernetes_resources` (list-only; no Secrets or ConfigMaps). The Kubernetes tools are the same components the
investigation uses.

## 29. API endpoint overview

The base path is `/api/v1` (`/agent/api/v1` behind the Ingress). The responses are JSON with ISO-8601 UTC
timestamps. Errors have one shape: `timestamp`, `status`, `error`, `message`, `path`, `fieldErrors`. Lists take
`page`, `size` (at most 100) and `sort=<property>,asc|desc`.

| Area | Endpoints |
|---|---|
| Dashboard | `GET /dashboard/summary`, `GET /dashboard/trends` (`range=24h\|7d\|30d` or `from`/`to`; `namespace`, `pipelineName`) |
| Runs | `GET /pipelines`, `/pipelines/{id}`, `/pipelines/{id}/tasks`, `GET /tasks`, `/tasks/{id}` |
| Collector | `GET /collector/status` |
| Analysis | `GET /failure-analyses`, `/failure-analyses/{id}`, `/tasks/{taskRunId}/analysis`; `POST /failure-evidence/{evidenceId}/analyse` |
| Investigate | `POST /agent-investigations`; `GET /agent-investigations`, `/{id}`, `/{id}/steps` |
| Pattern | `POST /failure-pattern-analyses` (`{"period": "LAST_7_DAYS"}`, `LAST_30_DAYS`, `LAST_90_DAYS` or `CUSTOM` with `from`/`to`; optional `namespace`, `pipelineName`); `GET /failure-pattern-analyses`, `/{id}` |
| Reliability | `GET /reliability-agent/status`; `POST /reliability-agent/conversations`, `/conversations/{id}/messages`; `GET /conversations`, `/conversations/{id}`, `/status`, `/messages`, `/tool-calls` |
| Resolution | `GET/PUT /tasks/{id}/resolution`, `GET /tasks/{id}/resolution/history`, `GET /tasks/resolutions?ids=`, `GET /pipelines/{id}/resolution`, `/pipelines/{id}/resolution/history`, `GET /pipelines/resolutions?ids=` |
| Kubernetes | `GET /kubernetes/health`, `/kubernetes/health/trend`, `/kubernetes/namespaces`, `/kubernetes/resources`, `/kubernetes/resources/detail` |
| Operations | `GET /actuator/health` (`/liveness`, `/readiness`), `/actuator/info`, `/v3/api-docs`, `/swagger-ui.html` |

While a disabled AI feature's flag is off, its endpoints answer **409** with an explanation (except
`/reliability-agent/status`, which always answers 200). An exhausted daily quota gives **429** with `Retry-After`.
The full contract is in the OpenAPI document.

## 30. Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `UnsupportedClassVersionError ... class file version 65.0` | The jar was built for Java 21 and you ran it on an older JVM. Use a Java 21 runtime, or `./gradlew bootRun` |
| `FATAL: invalid value for parameter "TimeZone": "Asia/Calcutta"` | The JVM sends a legacy time zone name that this PostgreSQL does not know. Start the JVM with `-Duser.timezone=UTC` (`$env:JAVA_TOOL_OPTIONS="-Duser.timezone=UTC"` or `export JAVA_TOOL_OPTIONS=-Duser.timezone=UTC`) |
| `Unable to obtain connection from database` / `Connection refused` | PostgreSQL is not running or `DB_URL` is wrong. With the `local` profile, set `DB_URL` explicitly (section 14) |
| `Schema-validation: missing table` | Flyway did not migrate the same database. Check `DB_URL` and `flyway_schema_history` |
| `Unsupported AI provider '...'` at startup | `AI_PROVIDER` must be `anthropic` or `mock` |
| Startup fails mentioning `ANTHROPIC_API_KEY` or `ANTHROPIC_MODEL` | Set both when `AI_ENABLED=true` and `AI_PROVIDER=anthropic` |
| Analyses `FAILED` with `AUTHENTICATION` | Invalid or revoked key. Replace the key, then queue the analysis again |
| AI features return 429 / `aiAnalysis` is `QUOTA_EXHAUSTED` | `AI_ANALYSIS_DAILY_LIMIT` was reached (shared by all four capabilities). Wait, or raise the limit |
| `aiAnalysis` is `PAUSED` | Anthropic reported a rate limit or account problem. Requests resume after the pause |
| Investigation or Reliability Agent endpoints answer 409 | The feature flag or `AI_ENABLED` is off; check `/api/v1/reliability-agent/status` |
| Investigation fails at once with `mock` | Expected: the mock answer is not an investigation decision. Use `anthropic` |
| `tektonCollector: DEGRADED`, `HTTP 403` | Missing `list` on runs in that namespace (section 23) |
| `HTTP 404` from the collector | Tekton not installed, or wrong `TEKTON_API_VERSION` |
| Tools report "not permitted" | The optional read-only RBAC for that tool is missing (section 23) |
| `Kubeconfig file not found` | `KUBECONFIG` mode without a file. Set `KUBERNETES_KUBECONFIG_PATH` or use `AUTO` |
| Frontend shows data from another server, or nothing | `environment.development.ts` points at a remote IP; make the URLs relative (section 20) |
| Browser CORS error | Add the exact origin to `CORS_ALLOWED_ORIGINS` |
| Gradle: `PKIX path building failed` (Windows, TLS-inspecting proxy) | `.\gradlew.bat build "-Djavax.net.ssl.trustStoreType=Windows-ROOT"` |
| PostgreSQL integration tests skipped | Docker is not available; this is expected |

## 31. Cleanup and shutdown instructions

* Stop the backend and the frontend with `Ctrl+C`. The backend shuts down gracefully (`SHUTDOWN_TIMEOUT`, 30 s).
  Running AI work rows are claimed again after their lease expires.
* PostgreSQL in Docker:

  ```bash
  docker stop reliability-db
  docker rm reliability-db
  ```

* Drop the local database (this deletes all history; it cannot be undone):

  ```sql
  DROP DATABASE reliability_db;
  ```

* Kubernetes: delete the sample runs and anything you applied:

  ```bash
  kubectl delete pipelinerun -n <tekton-namespace> -l tekton.dev/pipeline=<pipeline-name>
  kubectl delete -f docs/rbac/<file>.yaml
  kubectl delete secret hackathon-ai-agent-secrets -n <agent-namespace>
  ```

* Unset the API key in your shell: `Remove-Item env:ANTHROPIC_API_KEY` (PowerShell) or `unset ANTHROPIC_API_KEY`.
* Revoke keys you no longer need in the Anthropic Console.

## 32. Security and responsible-AI considerations

* **Read-only Kubernetes access.** One Fabric8 client, `get`/`list` only. No shell, `kubectl`, `exec`, SQL or
  arbitrary API paths are reachable from the model. Each agent has a fixed tool allowlist; arguments are validated
  by the tool guard and by Bean Validation on the tool components, and limited to `MONITORING_NAMESPACES`. Secrets and ConfigMaps are never read. Sensitive-looking Tekton parameters are
  hidden.
* **Least-privilege RBAC.** The references grant only what the existing features use (section 23).
* **Credentials.** `ANTHROPIC_API_KEY` and `DB_PASSWORD` come from the environment or a Secret. They are never logged
  or returned. Prompts and answers are not logged, and `last_error` holds only the kind of error.
* **Data leaves the cluster** when `AI_PROVIDER=anthropic`: run names, messages and log excerpts go to Anthropic.
  The application redacts recognizable credentials before sending, but **redaction is best effort**, so treat
  stored logs (`container_log`) as sensitive.
* **Advisory only.** Analyses, reports, patterns and answers are recommendations for people. Nothing is executed,
  no resolution status is changed automatically, and destructive or privilege-widening recommendations are
  removed. Models can be wrong: verify before acting.
* **Grounding.** Analysis evidence must be found in its source, and unverifiable facts become hypotheses. Investigation
  evidence must be quoted from the cited step. Reliability Agent facts must cite a successful tool call. Without
  evidence, confidence is capped.
* **Prompt injection.** Logs and cluster data are untrusted. The prompts tell the model to ignore instructions in
  them, and the outputs are validated, but a manipulated log can still mislead a result.
* **Cost control.** A single database-backed daily quota covers all four capabilities. Batch sizes, concurrency,
  steps, tool calls, prompt sizes and timeouts are bounded.
* **No authentication.** The API has no login, and CORS is configurable. Anyone who can reach it can read data,
  start paid AI requests and change resolutions (`changedBy` is whatever the caller sends). Expose it only inside
  the cluster or behind an authenticating Ingress.

## 33. Known limitations

* Tekton is polled, not watched. Changes appear after up to one polling interval, and runs created and pruned
  within one interval can be missed.
* Run a single replica. Several replicas are safe for the data but wasteful, and the collector status is in memory.
* Logs of cancelled or timed-out TaskRuns are usually gone (Tekton deletes their Pods). Expired evidence logs are not
  deleted automatically yet.
* The agent investigation runs one investigation at a time per instance and does not retry provider errors. With the
  mock provider it calls no tools, so its report holds only the mock's placeholder text.
* The Reliability Agent's time limit is checked between steps, so one slow model request can exceed it. That request
  is bounded by `ANTHROPIC_TIMEOUT_MS`.
* Behavior differences of the Spring AI integration are listed in section 17: one automatic retry on HTTP 408,
  `additionalProperties` not sent for tools, and tool errors sent as text.
* No authentication or user accounts (section 32).
* No backend Deployment, Service or Ingress manifest is included, and no Tekton pipeline definition (sections 24–26).

**Validation status of this README.** The following were executed: the Gradle build and the full test suite (no
PostgreSQL Testcontainers tests, because Docker was unavailable); a live Anthropic call through Spring AI (structured
output and native tool calling); and a startup against PostgreSQL. The following were **not** executed: the
Kubernetes/Tekton steps (sections 21–26), the Docker image build and the frontend steps. They are based on the
repositories' manifests and configuration.
