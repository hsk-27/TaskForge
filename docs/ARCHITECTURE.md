# TaskForge Architecture Guide

## 1. System Overview

TaskForge is an observable, concurrent job execution engine built with Java 21, Spring Boot 3.3, PostgreSQL (with an embedded H2 fallback mode), and a React 18 TypeScript frontend.

The platform is designed to make distributed-systems and concurrency patterns (worker pools, queues, transactions, retries, backpressure, and crash recovery) visible and inspectable in real time. Runtime execution is single-process: the priority queue, worker fleet, and SSE broadcaster live in one JVM. PostgreSQL stores job state, but there is no cross-instance broker, lease, or event bus. A PostgreSQL advisory lock rejects a second TaskForge JVM before startup recovery scans `RUNNING` jobs; the supported runtime remains one JVM per database.

```mermaid
flowchart TD
    subgraph Client ["Client Layer"]
        UI["React 18 Dashboard (TypeScript / Vite / Tailwind)"]
        SSE_CLIENT["SSE Event Listener (/api/v1/events/stream)"]
    end

    subgraph API ["REST API Layer"]
        JC["JobController (/api/v1/jobs)"]
        EC["EngineController (/api/v1/engine)"]
        MC["MetricsController (/api/v1/metrics)"]
        ESC["EventStreamController (/api/v1/events)"]
        GEH["GlobalExceptionHandler (400, 404, 405, 409, 429, 503)"]
    end

    subgraph Engine ["Execution Engine Subsystem"]
        JQ["JobQueue (ReentrantLock + PriorityQueue)"]
        WP["Worker Pool (taskforge-worker-0..N)"]
        WC["WorkerContext (Real-time thread state)"]
        RP["RetryPolicy (Exponential Backoff + Jitter)"]
        RD["Retry Dispatcher (@Scheduled)"]
        REG["JobHandlerRegistry"]
        H1["ComputeJobHandler"]
        H2["DataProcessingJobHandler"]
        H3["ReportGenerationJobHandler"]
        H4["SimulatedIoJobHandler"]
        H5["FailureDemoJobHandler"]
    end

    subgraph Persistence ["Persistence Layer (PostgreSQL / H2)"]
        REPO["JobRepository, AttemptRepository, EventRepository"]
        DB[("PostgreSQL / H2 Database")]
    end

    subgraph Messaging ["Event Subsystem"]
        PUB["JobEventPublisher (Post-Commit SSE Dispatch)"]
        SSE["SseEventBroadcaster (CopyOnWriteArrayList SseEmitter)"]
    end

    UI -->|HTTP POST/GET/DELETE| JC & EC & MC
    SSE_CLIENT <-->|EventStream| ESC
    ESC --> SSE

    JC -->|Submit / Batch| JQ
    JC -->|Read / Cancel| REPO

    WP -->|Take Job| JQ
    WP -->|Execute| REG
    REG --> H1 & H2 & H3 & H4 & H5

    WP -->|Tx1: Claim| REPO
    WP -->|Tx2: Complete/Fail| REPO
    RD -->|Re-enqueue due retries| JQ
    REPO --> DB

    WP -->|Publish Event| PUB
    RD -->|Publish Event| PUB
    JC -->|Publish Event| PUB
    PUB --> SSE
    SSE -->|JSON Event Push| SSE_CLIENT
```

---

## 2. Layered Responsibilities

TaskForge separates HTTP handling, orchestration, domain state, persistence, events, and workload handlers:

| Layer | Responsibility | Components |
|---|---|---|
| **Controllers** | HTTP request parsing, DTO validation, HTTP response status codes. No business logic. | `JobController`, `EngineController`, `MetricsController`, `EventStreamController` |
| **Services / Engine** | State machine validation, concurrency coordination, worker thread lifecycle, retry math. | `ExecutionEngine`, `JobService`, `RetryPolicy`, `WorkerContext` |
| **Domain** | Entities, value objects, lifecycle state machine, optimistic locking versioning. | `Job`, `JobAttempt`, `JobEvent`, `JobStatus`, `JobType` |
| **Repository** | Data access abstraction, custom queries (`findReadyRetries`, status counts, metrics). | `JobRepository`, `JobAttemptRepository`, `JobEventRepository` |
| **Event Subsystem** | Transactional event persistence with post-commit SSE notifications. | `JobEventPublisher`, `SseEventBroadcaster` |
| **Handlers** | Deterministic business workloads (CPU compute, matrix math, data transforms, simulated I/O). | `JobHandlerRegistry`, `JobHandler` implementations |

---

## 3. Transaction Boundaries & The Two-Phase Claim Pattern

A critical anti-pattern in concurrent systems is **holding a database transaction open while performing long-running computations or network I/O**. Doing so exhausts database connection pools (HikariCP), increases lock contention, and leads to system starvation.

TaskForge implements a strict **Decoupled Two-Phase Transaction** model:

```mermaid
sequenceDiagram
    autonumber
    participant W as Worker Thread
    participant DB as PostgreSQL
    participant H as JobHandler

    Note over W,DB: Phase 1: Claim Job (Short Transaction)
    W->>DB: BEGIN TRANSACTION (REQUIRES_NEW)
    W->>DB: SELECT * FROM jobs WHERE id = ? FOR UPDATE (or state check)
    W->>DB: UPDATE jobs SET status = 'RUNNING', worker_id = 'worker-1'
    W->>DB: INSERT INTO job_attempts (attempt_number, status = 'RUNNING')
    W->>DB: INSERT INTO job_events (event_type = 'JOB_STARTED')
    W->>DB: COMMIT TRANSACTION

    Note over W,H: Phase 2: Compute Workload (NO DB CONNECTION HELD)
    W->>H: execute(payload)
    Note over H: CPU math / Data processing / Simulated I/O<br/>(100ms - 5000ms duration)
    H-->>W: ExecutionResult (SUCCESS / FAILURE)

    Note over W,DB: Phase 3: Finalize Outcome (Short Transaction)
    W->>DB: BEGIN TRANSACTION (REQUIRES_NEW)
    alt Result is SUCCESS
        W->>DB: UPDATE jobs SET status = 'SUCCEEDED', completed_at = NOW()
        W->>DB: UPDATE job_attempts SET status = 'SUCCEEDED'
        W->>DB: INSERT INTO job_events (event_type = 'JOB_SUCCEEDED')
    else Result is FAILURE and attempts remaining
        W->>DB: UPDATE jobs SET status = 'RETRY_WAIT', next_retry_at = NOW() + backoff
        W->>DB: UPDATE job_attempts SET status = 'FAILED', error_message = ?
        W->>DB: INSERT INTO job_events (event_type = 'JOB_RETRY_SCHEDULED')
    else Result is FAILURE and attempts exhausted
        W->>DB: UPDATE jobs SET status = 'FAILED', completed_at = NOW()
        W->>DB: UPDATE job_attempts SET status = 'FAILED'
        W->>DB: INSERT INTO job_events (event_type = 'JOB_FAILED')
    end
    W->>DB: COMMIT TRANSACTION
```

### Why this matters:
1. **Connection Pool Health:** Handler execution does not hold database connections. The pool serves short claim/finalization transactions and other API work; throughput depends on configured pool size and database latency.
2. **Crash Resilience:** If a worker thread or the JVM crashes during handler execution, the database already records that the job was `RUNNING` with its start time and attempt record. Recovery can safely identify and reconcile it upon restart.

---

## 4. Concurrency & Worker Pool Design

TaskForge does not use indiscriminate `new Thread()` instantiation or raw unbounded cached thread pools. Instead, it manages dedicated worker threads with predictable resource utilization.

### Worker Threads
- Named monotonically: `taskforge-worker-0`, `taskforge-worker-1`, ... (`workerSeq`), retiring idle workers first on scale-down and draining busy threads cleanly via `drainingWorkers`.
- Each worker executes a continuous polling loop:
  ```java
  while (isRunning.get() && active.get()) {
      if (isPaused.get()) {
          Thread.sleep(properties.getPollIntervalMs());
          continue;
      }
      QueuedJobItem item = queue.pollItem(Duration.ofMillis(properties.getPollIntervalMs()));
      if (item != null) {
          processJob(item.getJobId());
      }
  }
  ```
- Exceptions thrown by handlers are caught and the engine attempts to record them as job failures. A persistence failure may still prevent the outcome from being recorded until recovery.

### Bounded In-Memory Queue & Backpressure
- Backed by a lock-guarded `PriorityQueue<QueuedJobItem>` with O(1) deduplication and configurable bounded capacity (default: `100`).
- Every non-delayed single-job submission shares a fair admission lock with queue producers and capacity changes. The service checks capacity before persistence when the job can run immediately (no prerequisite, or an already-succeeded prerequisite) and returns HTTP 429 if the buffer is full. Delayed jobs and jobs waiting on an active prerequisite remain persisted for scheduled processing.

---

## 5. Event Publishing & Server-Sent Events (SSE)

Real-time UI telemetry must be non-blocking and low-latency without constant frontend polling.

1. **Transactional Persistence + Post-Commit SSE:** `JobEventPublisher` persists `JobEvent` inside the active transaction (`Propagation.REQUIRED`) and schedules `SseEventBroadcaster.broadcast(JobLifecycleEvent)` via `TransactionSynchronization.afterCommit()` so uncommitted/rolled-back transactions never leak phantom events or hold HikariCP connections open across network I/O.
2. **SseEventBroadcaster:** Distributes serialized `JOB_EVENT`, `JOB_PROGRESS`, `CONNECTED`, and `HEARTBEAT` events across active `SseEmitter` connections.
3. **Dead Connection Cleanup:** Emitted events handle `IOException` or client disconnect by gracefully removing dead emitters from a `CopyOnWriteArrayList`.
4. **Keepalive Heartbeat:** Every 15 seconds, a `HEARTBEAT` SSE event with the server epoch timestamp is sent to prevent intermediate HTTP proxies or browser timeouts from closing idle connections.

---

## 6. Database-Enforced Idempotency & Deduplication

In high-concurrency distributed systems, network retries from upstream clients often resubmit the same task. Without deduplication, this leads to double-execution bugs (e.g. charging a payment twice).

TaskForge implements a database-enforced submission deduplication mechanism:
1. **Flyway Migrations:**
   - `V2__add_idempotency_key.sql` enforces unique index `idx_jobs_idempotency_key` on `jobs(idempotency_key)`.
   - `V3__add_queued_at.sql` tracks active queue entry time separately from creation time for delayed tasks.
2. **Atomic Verification in `JobService.createJob()`:**
   - Checks if `request.idempotencyKey()` is non-null.
   - Queries `jobRepository.findByIdempotencyKey(key)`.
   - If present, returns the existing job immediately (`201 Created`) and logs a `JOB_DEDUPLICATED` event without enqueuing any duplicate workload.

---

## 7. Sequential DAG Pipeline Hierarchy

Workflows composed of multiple sequential stages declare dependencies via `dependsOnJobId`:
1. **Post-Commit Queueing:** A dependent child task is only submitted to the in-memory queue after its parent task completes with status `SUCCEEDED` and commits to disk.
2. **Cascading Abort:** If an upstream step fails permanently (exhausting retries) or is cancelled by an operator, `ExecutionEngine.cascadeAbortDependents()` immediately traverses downstream descendants and transitions them to `FAILED` (on upstream failure) or `CANCELLED` (on upstream cancellation), emitting `JOB_FAILED` / `JOB_CANCELLED` audit events.
3. **DAG Resolution Endpoint (`GET /api/v1/jobs/{id}/dag`):** Dynamically reconstructs the pipeline graph by finding the upstream parent and all downstream dependents.

---

## 8. Monorepo Directory Structure

```
taskforge/
├── .env.example              # Environment variables template
├── docker-compose.yml        # Multi-container orchestration (PostgreSQL + Backend + Frontend)
├── README.md                 # Project root documentation & quickstart
├── docs/                     # Detailed architectural specifications
│   ├── ARCHITECTURE.md       # Layered design, transaction boundaries, diagrams
│   ├── STATE_MACHINE.md      # State transitions, invariants, and guard conditions
│   ├── CONCURRENCY.md        # Concurrency primitives, locks, thread safety
│   ├── RECOVERY.md           # Interruption recovery & crash reconciliation
│   ├── API.md                # REST API endpoints and SSE event schemas
│   └── TESTING.md            # Test strategy, execution, and coverage
├── backend/                  # Spring Boot 3.3 / Java 21 Backend
│   ├── Dockerfile            # Multi-stage Maven + Eclipse Temurin 21 JRE
│   ├── pom.xml               # Maven dependencies and build plugins
│   └── src/
│       ├── main/
│       │   ├── java/com/taskforge/
│       │   │   ├── config/      # Spring beans, OpenAPI, CORS, Async config
│       │   │   ├── controller/  # REST controllers & global exception handler
│       │   │   ├── dto/         # Request and Response transfer objects
│       │   │   ├── engine/      # Worker pool, JobQueue, RetryPolicy, Context
│       │   │   ├── event/       # Application events and SSE Broadcaster
│       │   │   ├── handler/     # Deterministic job handlers (Compute, I/O, etc.)
│       │   │   ├── domain/      # JPA entities (Job, JobAttempt, JobEvent, Enums)
│       │   │   ├── repository/  # Spring Data JPA repositories
│       │   │   └── service/     # Business logic & transaction boundaries
│       │   └── resources/
│       │       ├── application.yml           # Default local profile (H2 PostgreSQL mode)
│       │       ├── application-postgres.yml  # Docker/prod profile (PostgreSQL 16)
│       │       └── db/migration/             # Flyway DDL schema migrations
│       └── test/java/com/taskforge/          # JUnit 5 integration & concurrency tests
└── frontend/                 # React 18 / TypeScript / Vite / Tailwind Frontend
    ├── Dockerfile            # Multi-stage Node.js build + Nginx static server
    ├── nginx.conf            # Nginx reverse proxy with unbuffered SSE support
    ├── package.json          # npm dependencies (React, Vite, Recharts, Lucide)
    ├── vite.config.ts        # Vite configuration with API reverse proxy
    ├── tailwind.config.js    # Tailwind styling configuration
    └── src/
        ├── api/              # Fetch API client and SSE EventSource listener
        ├── components/       # UI views, modal dialogs, cards, charts, badges
        ├── test/             # Vitest unit and component tests
        └── types/            # TypeScript interfaces matching backend DTOs
```
