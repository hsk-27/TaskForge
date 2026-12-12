# TaskForge Project Audit

**Review date:** 2026-12-12  
**Review type:** Static review of application source, frontend, database migrations, configuration, documentation, tests, and CI workflow. Tests and builds were not run during this review.

This is a record of confirmed findings from the repository review, not a guarantee that static inspection found every possible defect.

## Fixes Applied

| Finding | Change |
|---|---|
| Reset could delete a `RUNNING` job row while its handler continued. | Reset now blocks new ingress/replay operations, pauses dispatch and retry draining, marks active jobs cancelled, interrupts running attempts, waits up to the configured drain timeout, and only then deletes records. If handlers do not stop in time, reset returns a conflict and preserves the database records. Worker counters are reset after a successful clear. |
| A second PostgreSQL-backed JVM could run startup recovery against another instance's active jobs. | Startup now acquires a PostgreSQL advisory lock before the execution engine starts; a second TaskForge JVM using the same database fails startup. The local H2 profile relies on H2's file lock. |
| A single-job capacity check could race with another queue producer; ready DAG children could bypass admission locking. | Every non-delayed single-job submission now shares a fair queue-admission lock with queue producers and capacity changes. Immediately ready jobs (no prerequisite or a succeeded prerequisite) are checked before persistence; delayed and prerequisite-blocked jobs remain eligible for later processing. |
| Terminal purge loaded all terminal job entities before chunked deletion. | Purge now scans IDs by keyset in batches of 200 and deletes each batch; active DAG jobs are scanned in bounded pages while preserving their terminal ancestors. |
| Eco Mode could not restore worker priority after being disabled. | Worker priority now follows Eco Mode for existing, draining, and newly created worker threads. |
| A new retry attempt could display the previous attempt's duration while still running. | Starting an attempt clears the job-level duration; completed attempt durations remain in attempt history. |
| Latency bar forced a 4% queue segment even when queue wait was zero, and labels implied cumulative latency. | Segment widths now reflect the recorded values. UI and documentation describe the values as initial wait plus latest attempt, excluding retries and backoff. |
| UI showed a hard-coded `PROD` badge and a fictitious cluster name in local mode. | Replaced them with a neutral operations label. Docker Compose frontend binding is now loopback-only, matching the backend and database bindings. |
| Assistant copy said replay resets attempts and described event history as immutable. | Copy now states that replay retains attempt history/counters and that lifecycle records are operational history, not tamper-evident evidence. |
| UI and assistant copy overstated submission deduplication as distributed or exactly-once execution. | Copy now describes the unique database key and notes that crash recovery may retry a handler. |
| Dashboard status called the absence of failed jobs “SLA NORMAL,” although no SLA is measured; several screens also implied a cluster deployment. | Status now reflects running, paused, stopped, unknown, and DLQ alert states. UI and assistant copy now describes the single engine. |
| Recovery guidance used a different downstream idempotency key on each attempt. | It now recommends a stable key across retries, derived from the job ID and stable side-effect name. |
| README presented the unauthenticated PostgreSQL demo stack as a production deployment. | Deployment copy now identifies it as a PostgreSQL demo stack and separates profile checks from API authentication. |
| State-machine docs omitted jobs created with `delaySeconds`. | Added the initial `RETRY_WAIT` path for delayed jobs and documented manual-retry counter behavior. |
| UI, tests, and docs called queued priority ordering “preemption.” | Copy now describes priority ordering with FIFO ties; it does not interrupt a job already running. |
| Frontend metric tests expected labels that had been renamed to match actual measurements. | Existing expectations now match the UI labels. |

## Open Findings and Boundaries

### A-01 — No API authentication or authorization — High

There is no authentication/authorization layer in the backend dependencies or request pipeline. Job creation, cancellation, engine settings, assistant actions, terminal purge, and full reset are callable by any client that can reach the API. The backend now binds to loopback by default; Compose binds the backend and frontend host ports to loopback while the backend listens on the container network. Setting `SERVER_ADDRESS` to a non-loopback interface can expose the unauthenticated API, so use an authenticated gateway before doing so. CORS and secret redaction are not access control.

**Relevant areas:** `backend/pom.xml`, `backend/src/main/java/com/taskforge/controller/`, `backend/src/main/resources/application.yml`, `docker-compose.yml`.

### A-02 — Runtime remains single-instance, with a startup guard — Medium residual risk

`JobQueue`, worker contexts, and SSE emitters remain process-local, and there is no shared broker or worker lease. A PostgreSQL advisory lock now prevents a second TaskForge JVM from completing startup against the same database; H2's embedded file lock covers the local profile. This blocks accidental duplicate startup but does not provide distributed execution or protect against loss of the PostgreSQL lock session while handlers are active. The supported runtime remains one backend JVM per database.

**Relevant areas:** `backend/src/main/java/com/taskforge/config/DatabaseInstanceGuard.java`, `backend/src/main/java/com/taskforge/engine/ExecutionEngine.java`, `backend/src/main/java/com/taskforge/event/SseEventBroadcaster.java`.

### A-03 — Batch response field name is misleading — Low

`BatchJobResponse.rejectedCount` counts jobs persisted in the database but staged outside the in-memory queue. They are eligible for periodic draining; they were not rejected. The field name is retained for API compatibility and is now documented as legacy.

**Relevant areas:** `backend/src/main/java/com/taskforge/dto/response/BatchJobResponse.java`, `docs/API.md`.

### A-04 — Audit records are not tamper-evident — High for compliance use

Attempt rows are updated from `RUNNING` to a final outcome, and purge/reset operations delete attempt and event history. There is no hash chain, append-only storage guarantee, or external audit sink. The assistant and docs no longer call these records immutable; they are useful operational history, not compliance-grade evidence.

**Relevant areas:** `backend/src/main/java/com/taskforge/domain/JobAttempt.java`, `backend/src/main/java/com/taskforge/service/JobService.java`, `backend/src/main/java/com/taskforge/event/JobEventPublisher.java`.

### A-05 — Metrics are attempt-level, not cumulative job turnaround — Medium

`executionDurationMs` holds the latest attempt duration; `queueWaitDurationMs` holds the initial wait. Retry delay and prior attempt durations are available only in attempt history. DAG dependency wait can be included in the initial wait because queued jobs record their timestamp before their parent completes. A requested initial delay can also be included because delayed jobs use creation time as the wait start. UI labels now avoid presenting these values as total end-to-end latency.

**Relevant areas:** `backend/src/main/java/com/taskforge/domain/Job.java`, `backend/src/main/java/com/taskforge/metrics/MetricsService.java`, `frontend/src/components/jobs/JobDetailsModal.tsx`.

## Review Notes

- The assistant is a local keyword/persona rule engine with explicit operational actions, not a generative model.
- Workload handlers simulate compute, data processing, report generation, I/O delay, and failure injection; they are not production integrations.
- Recovery is at-least-once. If a handler performs an external side effect and the process fails before recording success, recovery can execute that side effect again.
- The startup singleton guard is a safety boundary, not distributed execution support. PostgreSQL advisory locks are session-scoped and are released if their JDBC session is lost.
- The repository documents 78 backend and 29 frontend tests and CI runs those suites, but this audit did not execute them or validate the current build.
- No additional dead code was confirmed during the source-reference scan.
