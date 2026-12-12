# TaskForge Enterprise — Concurrent Workflow Orchestration & Resilience Engine

[![Java 21](https://img.shields.io/badge/Java-21%20LTS-orange.svg)](https://www.oracle.com/java/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.4-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![React](https://img.shields.io/badge/React-18-blue.svg)](https://react.dev/)
[![TypeScript](https://img.shields.io/badge/TypeScript-5-blue.svg)](https://www.typescriptlang.org/)
[![Vite](https://img.shields.io/badge/Vite-5-purple.svg)](https://vitejs.dev/)
[![Tailwind CSS](https://img.shields.io/badge/Tailwind%20CSS-3.4-38bdf8.svg)](https://tailwindcss.com/)
[![Flyway](https://img.shields.io/badge/Flyway-10-red.svg)](https://flywaydb.org/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue.svg)](https://www.postgresql.org/)
[![Tests](https://img.shields.io/badge/Automated%20Tests-107%2F107%20Passed-success.svg)](backend/src/test/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

**TaskForge Enterprise** is an observable, database-backed job execution demo built with Java 21, Spring Boot, PostgreSQL/H2, React, and TypeScript. It demonstrates concurrency and distributed-systems patterns through a bounded priority queue, a per-process worker fleet, short database transactions, database-enforced idempotency keys, sequential workflows, crash recovery, and SSE telemetry. The queue, workers, and event broadcaster are local to one JVM; a PostgreSQL advisory lock and H2's file lock prevent a second TaskForge process from using the same database, but the project does not provide a shared broker or distributed worker coordination.

---

## Architecture Overview

```mermaid
flowchart TD
    subgraph Client ["Developer Console (React 18 / TypeScript / Vite / Tailwind)"]
        UI["Linear Obsidian Ops Console (#08090a)"]
        DAG_UI["Interactive DAG Visualizer & Latency Breakdown"]
        COPILOT_UI["TaskForge Ops Copilot Drawer (SRE / Ops / Dev / Audit)"]
        SSE_CLIENT["SSE Telemetry Stream Listener (/api/v1/events/stream)"]
    end

    subgraph API ["Ingress & REST API Layer (Spring Boot 3.3.4)"]
        JC["JobController (/api/v1/jobs)"]
        DAG_API["DAG Hierarchy Endpoint (/api/v1/jobs/{id}/dag)"]
        EC["EngineController (/api/v1/engine)"]
        MC["MetricsController (/api/v1/metrics)"]
        AC["AssistantController (/api/v1/assistant)"]
        ESC["EventStreamController (/api/v1/events)"]
        GEH["GlobalExceptionHandler (400, 404, 405, 409, 429, 503)"]
    end

    subgraph CoreEngine ["Execution Engine Subsystem"]
        IDEM["Database-Enforced Idempotency (Unique Index)"]
        JQ["Bounded Priority JobQueue (Capacity: 100, Backpressure HTTP 429)"]
        WP["Dynamic Worker Thread Fleet (taskforge-worker-0..N)"]
        RP["Retry Policy (Exponential Backoff + Full Randomized Jitter)"]
        DAG_ENG["DAG Topological Pipeline Scheduler & Cascade Aborter"]
        WATCH["Stall Watchdog & Startup Crash Reconciler (@Scheduled)"]
        REG["Job Handlers (Compute, Data Processing, Report, Simulated I/O, Failure Demo)"]
    end

    subgraph Persistence ["Persistence Layer (Flyway Migrations / PostgreSQL 16 / H2)"]
        FLYWAY["Flyway Migrations (V1 Schema, V2 Idempotency Key, V3 Queued At)"]
        REPO["JobRepository, AttemptRepository, EventRepository"]
        DB[("PostgreSQL 16 / Embedded H2 Postgres Mode")]
    end

    subgraph Telemetry ["Observability & Event Bus"]
        PUB["JobEventPublisher (Post-Commit SSE Dispatch)"]
        SSE_BUS["SseEventBroadcaster (Concurrent SseEmitter Fleet)"]
    end

    UI -->|HTTP POST/GET/DELETE| JC & DAG_API & EC & MC & AC
    SSE_CLIENT <-->|Live SSE Push| ESC
    ESC --> SSE_BUS

    JC --> IDEM
    IDEM -->|Dedup Existing| REPO
    IDEM -->|Enqueue New| JQ

    WP -->|Take Prioritized Job| JQ
    WP -->|Tx1: Claim RUNNING| REPO
    WP -->|Execute Outside DB Tx| REG
    WP -->|Tx2: Commit Outcome| REPO
    WP -->|Trigger Downstream DAG Step| DAG_ENG
    DAG_ENG -->|Topological Step Enqueue| JQ

    WP -->|Publish Event| PUB
    WATCH -->|Reconcile Zombie Jobs| REPO
    WATCH -->|Publish Alert| PUB
    PUB --> SSE_BUS
    SSE_BUS -->|350ms Throttled Stream| SSE_CLIENT
    REPO --> DB
    FLYWAY --> DB
```

---

## Core Enterprise Engineering Capabilities

### 1. True Multi-Threaded Execution Engine & Dynamic Worker Fleet
- Dedicated OS-level worker threads named `taskforge-worker-0..N` running inside a managed pool.
- Real-time thread state inspection (`IDLE`, `BUSY`, current Job ID, active attempt, elapsed execution milliseconds).
- Live pool auto-scaling (1 to 32 threads) and Eco-Mode tuning at runtime without losing active workloads.

### 2. Bounded Ingress Queue & HTTP 429 Backpressure
- In-memory lock-guarded `PriorityQueue<QueuedJobItem>` + `HashSet<String>` deduplication index with configurable bounded capacity (default: 100).
- Limits the in-memory buffer during traffic bursts. An immediately enqueueable single-job submission receives **HTTP 429 Too Many Requests** when the queue is full. A fair admission lock spans its capacity check, persistence, and enqueue. Batch submissions persist overflow jobs in the database for later draining.

### 3. Short Transaction Boundaries
- **Phase 1 (Claim):** A short database transaction claims the job (`RUNNING`), increments attempt count, commits, and releases its database connection.
- **Execution Phase:** Heavy task workloads (CPU bound, remote I/O, report generation) execute completely **outside** database transactions.
- **Phase 2 (Finalization):** A short database transaction commits the final outcome (`SUCCEEDED`, `RETRY_WAIT`, or `FAILED`). Handler execution does not hold a database transaction open.

### 4. Database-Enforced Idempotency & Deduplication
- **Flyway Migration `V2__add_idempotency_key.sql`:** Enforces an absolute unique index `idx_jobs_idempotency_key` on `jobs(idempotency_key)`.
- **Atomic Deduplication:** Inbound submissions supplying a duplicate `idempotencyKey` return the existing task immediately without creating a second job row, logging a `JOB_DEDUPLICATED` event. This deduplicates submissions; it does not guarantee exactly-once handler execution after crashes.

### 5. Sequential DAG Pipelines & Cascading Aborts
- Supports sequential multi-step workflow chains (`dependsOnJobId`, `pipelineStep`).
- **Post-Commit Queueing:** Child steps are only enqueued after the parent task's `SUCCEEDED` status has been fully committed to the database.
- **Cascading Failure Abort:** If an upstream prerequisite fails permanently or is cancelled by an operator, all downstream dependent tasks are automatically aborted, preventing orphaned tasks from lingering in `QUEUED`.

### 6. Interactive DAG Hierarchy Visualizer (`GET /api/v1/jobs/{id}/dag`)
- The developer console dynamically queries and renders the complete workflow pipeline:
  $$\text{Prerequisite Upstream Node} \longrightarrow \mathbf{\text{Current Active Node}} \longrightarrow \text{Downstream Dependent Node(s)}$$
- Features interactive clickable node cards, status badges, stage numbering (`Step #N`), and truncated UUID identifiers.

### 7. Dual-Segment Latency Trace Bar & Diagnostic JSON Export
- Temporal/Datadog-grade execution timeline breakdown in the task drawer:
  - **Initial Wait (ms):** Time from the stored queue timestamp (or creation time fallback) to the first worker assignment. For DAG children this can include time waiting on the prerequisite.
  - **Latest Attempt Duration (ms):** Duration of the most recent execution attempt (the final attempt for a terminal job).
  - The displayed measured time is the sum of those two fields; it excludes retry backoff and earlier attempt durations, so it is not full end-to-end turnaround.
- **One-Click Diagnostic Trace:** Downloads a complete postmortem JSON bundle (`trace-{name}-{id}.json`) containing job metadata, DAG dependencies, execution attempts, and the lifecycle audit trail.

### 8. Exponential Backoff with Randomized Jitter
- Retries calculate delays using bounded exponential backoff with randomized jitter:
  $$\text{Delay} = \min(\text{MaxBackoff}, \, \text{BaseBackoff} \times 2^{\text{attempt} - 1}) \pm (\text{Delay} \times \text{JitterFactor} \times \text{random}())$$
- Breaks synchronization across failing tasks to avoid the "thundering herd" problem on downstream services.

### 9. Startup Crash Reconciliation & Stall Watchdog
- On JVM boot or worker node failure, the crash reconciliation hook scans the database for tasks stranded in `RUNNING` state, marks the interrupted attempt as failed, and safely reschedules them.
- A background `@Scheduled` watchdog detects jobs that have exceeded the configured stale-job timeout.

### 10. Embedded Offline Ops Assistant (Zero External LLM APIs)
- A deterministic, rule-based assistant that reads live database state and queue metrics; it does not call or use a generative model.
- Four authentic operational modes:
  - **🛡️ SRE & Incident Triage (`SRE`):** Root cause analysis, DLQ failure triage, crash recovery diagnostics.
  - **⚡ Engine Operations (`OPERATOR`):** Worker scaling, backpressure tuning, bulk maintenance triggers.
  - **💻 API & SDK Integration (`DEVELOPER`):** `curl`, Python, TypeScript snippets, and JSON schemas.
  - **📋 Audit & Operations (`AUDITOR`):** Attempt history, transaction boundaries, and lifecycle event records. These records are operational history, not tamper-evident compliance evidence.

### 11. "Linear Obsidian" Technical Design System
- Modern dark engineering console styled after Linear, Vercel Geist, and Temporal:
  - Slate canvas (`#08090a`), panel surfaces (`#0f1012`), elevated cards (`#141518`), hairline borders (`border-white/[0.08]`).
  - Restrained indigo interactive accents (`#4f46e5` / `#6366f1`).
  - Client-side event throttling (350ms window) ensures a responsive 60 FPS UI even during 100-job bursts.
  - Global Command Palette (`Ctrl+K` / `Cmd+K`) for quick navigation and action execution.

---

## Project Structure

```
TaskForge/
├── backend/                             # Java 21 LTS / Spring Boot 3.3.4 Subsystem
│   ├── src/main/java/com/taskforge/
│   │   ├── config/                      # EngineProperties, OpenApiConfig, WebConfig, ProductionConfigValidator
│   │   ├── controller/                  # REST Controllers (Jobs, Engine, Metrics, Assistant, SSE)
│   │   ├── domain/                      # JPA Entities (Job, JobAttempt, JobEvent)
│   │   ├── dto/                         # Request / Response Records (JobDagResponse, etc.)
│   │   ├── engine/                      # ExecutionEngine (+ Watchdog), JobQueue, WorkerContext, RetryPolicy
│   │   ├── handler/                     # Job Handlers (Compute, Data, I/O, Report, FailureDemo)
│   │   ├── repository/                  # Spring Data JPA Repositories
│   │   ├── security/                    # SecretRedactor (Log, Error, Payload & Export Masking)
│   │   └── service/                     # JobService, AssistantService, MetricsService, EngineService
│   ├── src/main/resources/
│   │   ├── db/migration/                # Flyway Migrations (V1__init_schema.sql, V2__add_idempotency_key.sql, V3__add_queued_at.sql)
│   │   └── application.yml              # Profiles (local H2 Postgres mode, prod PostgreSQL 16)
│   ├── Dockerfile                       # Backend Multi-Stage Container Build
│   └── pom.xml                          # Maven build specification
├── frontend/                            # React 18 / TypeScript 5 / Vite 5 Subsystem
│   ├── src/
│   │   ├── api/                         # REST & SSE Client
│   │   ├── components/
│   │   │   ├── assistant/               # TaskForge Ops Copilot Drawer
│   │   │   ├── benchmark/               # Concurrency Scalability Benchmarks
│   │   │   ├── dashboard/               # Metrics Cards, Workers Overview, Chart Views
│   │   │   ├── jobs/                    # Job Table, Create Job Modal, Job Details Modal, DAG Graph
│   │   │   ├── laboratory/              # Failure & Recovery Lab (5 Fault Scenarios)
│   │   │   ├── workers/                 # Live Worker Fleet View
│   │   │   └── layout/                  # Ops TopBar, Navigation Sidebar, Command Palette Modal
│   │   ├── types/                       # TypeScript Domain Definitions
│   │   └── App.tsx                      # Root Application & Telemetry Throttler
│   ├── Dockerfile                       # Frontend Multi-Stage Build + Nginx
│   ├── nginx.conf                       # SPA Routing + Unbuffered SSE Reverse Proxy
│   ├── package.json
│   ├── tsconfig.json
│   └── vite.config.ts
├── docs/                                # Technical Architecture Specifications
│   ├── ARCHITECTURE.md                  # Component Deep-Dive & Transaction Decoupling
│   ├── API.md                           # Comprehensive REST API Specification
│   ├── CONCURRENCY.md                   # Thread Safety & Worker Loop Invariants
│   ├── RECOVERY.md                      # Crash Reconciliation, Retries & Watchdog Recovery
│   ├── STATE_MACHINE.md                 # State Transitions & Terminal Guarantees
│   └── TESTING.md                       # Verification & Test Suite Specification
├── docker-compose.yml                   # Local PostgreSQL Demo Stack
├── MANUAL_TESTING_GUIDE.md              # Operational Verification & Testing Runbook
└── README.md                            # Primary Documentation
```

---

## Quick Start Guide

### Option 1: Local Development Mode (Zero Docker Prerequisites)

The platform includes an embedded persistent H2 database pre-configured in PostgreSQL compatibility mode with Flyway schema migrations.

#### 1. Start Backend Server
```powershell
# In a terminal:
cd backend
mvn spring-boot:run
```
*The backend API initializes on `http://localhost:8080`.*  
*Swagger UI is available at `http://localhost:8080/swagger-ui.html`.*

#### 2. Start Frontend Dev Console
```powershell
# In a second terminal:
cd frontend
npm install
npm run dev
```
*Open your browser at **[http://localhost:5173](http://localhost:5173)**.*

---

### Option 2: PostgreSQL Docker Compose

1. Create `.env` from the placeholder template and set a strong `DB_PASSWORD`:

```powershell
cp .env.example .env
# Edit .env and replace DB_PASSWORD with a strong non-default secret
```

2. Run the full containerized stack (PostgreSQL 16 + Spring Boot Backend + Nginx/React Frontend):

```powershell
docker compose up --build
```

- **Frontend Console:** [http://localhost:3000](http://localhost:3000)
- **Backend REST API:** [http://localhost:8080](http://localhost:8080)
- **PostgreSQL Database:** `127.0.0.1:5432` (default DB `taskforge`, user `${DB_USER:-taskforge_app}`, password required via `.env`)
- **PostgreSQL Profile Checks:** `ProductionConfigValidator` fails fast if database credentials are unset or weak or if `TASKFORGE_CORS_ALLOWED_ORIGINS` contains unrestricted wildcards (`*`, `https://*`, etc.). Actuator health details are hidden and Swagger UI/api-docs default to disabled. These checks do not add API authentication.

### Security Boundary

The application does not implement user authentication or authorization. The backend binds to loopback by default; Compose listens on all interfaces inside its private container network but publishes its host ports on loopback. Database credential checks, CORS restrictions, and secret redaction do not protect endpoints from an untrusted client. If you set `SERVER_ADDRESS` to expose the backend beyond localhost, put it behind an authenticated gateway.

---

## Automated Verification & Test Suite

The system has **107 automated tests (78 backend + 29 frontend)** verifying security configuration, secret redaction, concurrency, state transitions, fault injection, and frontend UI behavior.

### Backend Test Suite (JUnit 5, Mockito, AssertJ, Spring Boot Test)
```powershell
cd backend
mvn clean test
```
*Executes **78 unit and integration tests** across 10 test suites:*
- `JobControllerIntegrationTest`: 23/23 passed (CRUD, batching, idempotency race deduplication, HTTP 429 backpressure, DAG hierarchy & cycle rejection, `EngineProperties.getMaxAttempts()` wiring, DLQ replay ordering, terminal purge DAG protection, payload/export secret redaction, 405 & sanitized 400 handling)
- `WorkflowAndWatchdogTest`: 17/17 passed (DAG readiness checks, cascade aborts & healing, delayed `queueWaitDurationMs` tracking, watchdog paused-mode & duplicate guards, post-commit SSE `JobEventPublisher`, `updateQueueCapacity` shrink safety, draining worker interruption, paged DB drain, crash recovery)
- `AssistantControllerIntegrationTest`: 8/8 passed (Enterprise personas, suggested prompts, SRE DLQ routing, Q&A intent guard, action pills)
- `JobQueueTest`: 7/7 passed (Bounded queue capacity, priority ordering, backpressure guards, multithreaded atomicity)
- `DagPipelineIntegrationTest`: 5/5 passed (Multi-step DAG pipelines, cascading aborts, cooperative cancellation, cascade-cancelled healing on parent retry)
- `JobHandlerTest`: 5/5 passed (Compute, data processing, report generation, I/O latency, deterministic failure lab, `failureRate`/`durationMs` payload support)
- `SecurityHardeningTest`: 6/6 passed (Production startup credential, YAML list CORS & wildcard CORS validation, credential redaction across URIs, quoted/unquoted/JSON-escaped KV, nested JSON-escaped & numeric/string payloads, bearer/auth tokens & key prefixes)
- `JobStatusTest`: 4/4 passed (Lifecycle transition matrix, terminal state immutability)
- `RetryPolicyTest`: 2/2 passed (Exponential backoff formula, jitter bounds)
- `ExecutionEngineConcurrencyTest`: 1/1 passed (Multi-worker thread pool concurrency stress testing)

### Frontend Test Suite (Vitest + React Testing Library)
```powershell
cd frontend
npm test -- --run
```
*Executes **29 component and integration tests** across 5 test suites:*
- `FrontendStabilisation.test.tsx`: 14/14 passed
- `JobStatusBadge.test.tsx`: 6/6 passed
- `ChatbotDrawer.test.tsx`: 5/5 passed
- `CommandPaletteModal.test.tsx`: 2/2 passed
- `MetricsCards.test.tsx`: 2/2 passed

### Production TypeScript Build
```powershell
cd frontend
npm run build
```
*Type-checks all TypeScript interfaces and compiles an optimized production bundle.*

---

## REST API Reference

| HTTP Method | Endpoint | Description | Status Code |
| :--- | :--- | :--- | :---: |
| `POST` | `/api/v1/jobs` | Submit a single task (supports optional `idempotencyKey` and `delaySeconds`; deduplicated hits return existing job) | `201 Created` |
| `POST` | `/api/v1/jobs/batch` | Ingest a batch workload (supports `failureRate`, `isSequential` DAG pipeline) | `202 Accepted` |
| `GET` | `/api/v1/jobs` | List tasks with pagination, search, status filtering, and sorting | `200 OK` |
| `GET` | `/api/v1/jobs/dlq` | List permanently failed tasks in the Dead Letter Queue | `200 OK` |
| `POST` | `/api/v1/jobs/dlq/replay` | Re-queue permanently failed DLQ tasks for retry | `200 OK` |
| `GET` | `/api/v1/jobs/export` | Export diagnostic JSON snapshot with telemetry, attempts, and events | `200 OK` |
| `GET` | `/api/v1/jobs/{id}` | Retrieve task details, timing metrics, and worker node assignment | `200 OK` |
| `GET` | `/api/v1/jobs/{id}/dag` | Fetch DAG hierarchy (parent task, current task, downstream dependent tasks) | `200 OK` |
| `GET` | `/api/v1/jobs/{id}/attempts` | List execution attempt history with output/error messages and duration | `200 OK` |
| `GET` | `/api/v1/jobs/{id}/events` | Retrieve chronological lifecycle event audit trail | `200 OK` |
| `POST` | `/api/v1/jobs/{id}/retry` | Manually retry a failed or cancelled task | `200 OK` |
| `POST` | `/api/v1/jobs/{id}/cancel` | Cancel a queued task or interrupt a running worker thread | `200 OK` |
| `POST` | `/api/v1/jobs/bulk/cancel` | Cancel all currently pending queued/retry-wait tasks in bulk | `200 OK` |
| `DELETE` | `/api/v1/jobs/bulk/terminal` | Bulk purge finished tasks (`SUCCEEDED`, `FAILED`, `CANCELLED`) | `200 OK` |
| `DELETE` | `/api/v1/jobs/clear` | Clear all jobs, execution attempts, and event logs | `204 No Content` |
| `GET` | `/api/v1/engine/status` | Real-time status of worker threads, queue occupancy, and JVM memory | `200 OK` |
| `POST` | `/api/v1/engine/settings` | Dynamically update worker fleet size, queue capacity, and retry settings | `200 OK` |
| `POST` | `/api/v1/engine/eco` | Toggle Eco-Mode (`?enabled=true\|false`) for conservative polling | `200 OK` |
| `POST` | `/api/v1/engine/pause` | Pause task ingestion without terminating active running workers | `200 OK` |
| `POST` | `/api/v1/engine/resume` | Resume normal ingestion from paused state | `200 OK` |
| `GET` | `/api/v1/metrics` | System telemetry, throughput per minute, and top failure reasons | `200 OK` |
| `POST` | `/api/v1/assistant/chat` | TaskForge Ops Copilot query and remediation execution | `200 OK` |
| `GET` | `/api/v1/events/stream` | Server-Sent Events (SSE) live push stream for the developer console | `200 OK (text/event-stream)` |

---

## Operational Documentation

Comprehensive architectural and engineering runbooks are maintained in the [`docs/`](docs/) directory:

| Document | Focus Area |
| :--- | :--- |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Component architecture, decoupled two-phase transactions, and SSE pipeline |
| [`docs/API.md`](docs/API.md) | Complete OpenAPI / REST specification, request/response schemas, and SSE contracts |
| [`docs/CONCURRENCY.md`](docs/CONCURRENCY.md) | Thread safety guarantees, worker loops, ReentrantLock-guarded priority queue, and @Version optimistic locking |
| [`docs/STATE_MACHINE.md`](docs/STATE_MACHINE.md) | Task lifecycle states, transition matrices, and terminal state invariants |
| [`docs/RECOVERY.md`](docs/RECOVERY.md) | Startup crash reconciliation, exponential backoff retries, and watchdog recovery |
| [`docs/TESTING.md`](docs/TESTING.md) | Automated JUnit/Vitest suite details and expected output |
| [`docs/PROJECT_CONTEXT.md`](docs/PROJECT_CONTEXT.md) | Compact codebase map, execution path, and important data semantics |
| [`docs/PROJECT_AUDIT.md`](docs/PROJECT_AUDIT.md) | Static review findings, fixes applied, and open risks |
| [`MANUAL_TESTING_GUIDE.md`](MANUAL_TESTING_GUIDE.md) | End-to-end verification runbook covering fault injection and resilience testing |

---

## Contributing

Contributions, issues, and feature requests are welcome. Please refer to [`CONTRIBUTING.md`](CONTRIBUTING.md) for branch naming conventions, pull request workflows, and code style guidelines.

---

## License

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.
