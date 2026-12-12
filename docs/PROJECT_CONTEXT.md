# TaskForge Project Context

Compact orientation map for future maintenance. The issue inventory and review changes are in [PROJECT_AUDIT.md](PROJECT_AUDIT.md).

## Product and Runtime

TaskForge is a Java 21 / Spring Boot API with a React 18 / TypeScript operations UI. It is a database-backed execution demo that makes queues, worker concurrency, retries, DAG dependencies, crash recovery, and SSE telemetry visible. Workload handlers are simulations.

The supported runtime is one backend JVM per database. A PostgreSQL advisory lock rejects a second TaskForge JVM at startup; local H2 relies on its embedded file lock. PostgreSQL persists state, while the priority queue, workers, and SSE broadcaster are process-local. There is no distributed broker or worker lease.

The backend binds to loopback by default. Compose sets its container listener to `0.0.0.0` for the private Compose network, while host ports remain loopback-only. There is no API authentication or authorization.

## Execution Path

1. `JobController` validates REST input and calls `JobService`.
2. `JobService` persists jobs/events in short transactions, then offers ready job IDs to `JobQueue` after commit. Single-job capacity admission is serialized against queue producers; overflow batch jobs remain `QUEUED` in the database for scheduled draining.
3. `ExecutionEngine.WorkerThread` polls by priority and FIFO insertion order for ties. It claims a job and writes a `RUNNING` attempt in a short transaction.
4. A registered `JobHandler` executes outside the database transaction. Success, retryable failure, cancellation, or terminal failure is then persisted with attempt history and lifecycle events.
5. Scheduled tasks drain database-buffered jobs, make due retries eligible, and detect stalled work. Successful DAG parents release dependents; failed/cancelled parents cascade terminal state to descendants.
6. `JobEventPublisher` publishes committed lifecycle changes to the process-local `SseEventBroadcaster`; the frontend consumes them through the event stream.

## Main Code Areas

| Area | Location | Responsibility |
|---|---|---|
| REST API | `backend/src/main/java/com/taskforge/controller/` | Jobs, engine controls, assistant, SSE endpoints |
| Domain and transitions | `backend/src/main/java/com/taskforge/domain/` | `Job`, attempts, events, statuses, workload types |
| Execution engine | `backend/src/main/java/com/taskforge/engine/` | Bounded queue, worker fleet, retries, recovery, watchdog |
| Services | `backend/src/main/java/com/taskforge/service/` | Persistence orchestration, DAG, metrics, rule-based assistant |
| Persistence | `backend/src/main/java/com/taskforge/repository/` and `backend/src/main/resources/db/migration/` | Spring Data repositories and Flyway schema |
| UI | `frontend/src/` | Dashboard, jobs explorer, workers, failure lab, assistant |
| Local deployment | `docker-compose.yml`, `backend/src/main/resources/application*.yml` | H2 local mode and PostgreSQL Compose profile |

## Important Data Semantics

- `idempotencyKey` is unique in the database and deduplicates submissions into one job row. It does not guarantee exactly-once handler side effects across crashes.
- `executionDurationMs` represents the latest attempt; `queueWaitDurationMs` represents the initial wait. Retry backoff and previous attempt durations are not included in the displayed sum.
- New delayed jobs enter `RETRY_WAIT`. Their initial wait can include the requested delay and, for DAG children, prerequisite wait.
- `BatchJobResponse.rejectedCount` is a legacy field name for persisted jobs buffered outside the in-memory queue.
- The offline assistant is a deterministic keyword/rule engine, not a generative model.

## Where to Continue

- Architecture and component relationships: [ARCHITECTURE.md](ARCHITECTURE.md)
- State transitions: [STATE_MACHINE.md](STATE_MACHINE.md)
- Endpoint contracts: [API.md](API.md)
- Concurrency details: [CONCURRENCY.md](CONCURRENCY.md)
- Recovery behavior: [RECOVERY.md](RECOVERY.md)
- Test inventory and commands: [TESTING.md](TESTING.md)
- Confirmed flaws, applied fixes, and open risks: [PROJECT_AUDIT.md](PROJECT_AUDIT.md)

