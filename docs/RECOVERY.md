# TaskForge Crash Recovery & Interruption Policy

## 1. The Interruption Problem

In distributed systems and asynchronous job processors, backend processes can terminate abruptly at any moment due to:
- Operating system termination (`SIGKILL`, OOM killer).
- Hardware or power interruption.
- Container eviction or rolling deployment restarts.
- Unhandled JVM fatal errors.

When a process dies while worker threads are actively executing jobs:
1. The in-memory thread pool and queue are instantly obliterated.
2. The database rows for those jobs still reflect `status = 'RUNNING'`.
3. In-flight jobs will remain trapped in the `RUNNING` state indefinitely (orphaned or "zombie" jobs) unless explicit recovery logic is executed upon system startup.

---

## 2. Startup Reconciliation Protocol

TaskForge implements a safe startup recovery routine executed by `ExecutionEngine.recoverInterruptedJobs()` on `@PostConstruct`:

```mermaid
flowchart TD
    Start["Application Boot & DB Connection Established"] --> Query["Query: SELECT * FROM jobs WHERE status = 'RUNNING'"]
    Query --> Check{"Found Interrupted Jobs?"}
    Check -- No --> Normal["Resume Normal Engine Dispatch"]
    Check -- Yes --> Loop["Iterate Over Each Interrupted Job"]
    
    Loop --> AttemptCheck{"job.attemptCount < maxAttempts?"}
    
    AttemptCheck -- Yes --> Requeue["1. Mark attempt 'INTERRUPTED'\n2. Update status to 'RETRY_WAIT'\n3. Set scheduled_execution_at = now + 2s\n4. Record 'RECOVERED_RETRY' event"]
    AttemptCheck -- No --> Fail["1. Mark attempt 'INTERRUPTED'\n2. Update status to 'FAILED'\n3. Set completed_at = now\n4. Record 'RECOVERED_FAILED' event & cascade DAG"]
    
    Requeue --> Normal
    Fail --> Normal
```

### Recovery Principles:
1. **Never Blindly Re-run Without Recording**:
   TaskForge records an explicit `RECOVERED_RETRY` or `RECOVERED_FAILED` event in the audit trail, logging the worker ID and the fact that a process restart occurred while the job was active.
2. **Respect Maximum Attempts**:
   If a job had already reached its maximum retry attempts, it is transitioned to `FAILED` rather than looped indefinitely.
3. **Grace Period Delay**:
   Re-scheduled recovery jobs are assigned a small delay (2 seconds) to allow database connections, worker threads, and dependent subsystems to stabilize before reprocessing.

---

## 3. Why "Exactly-Once" Execution Is Impossible

> [!WARNING]
> **No Exactly-Once Execution Guarantee**
> Recovering database records is **not** equivalent to guaranteeing that external side effects were executed exactly once.

This engine cannot atomically commit both its local job state and an independent external side effect. A distributed transaction protocol can coordinate some systems, but it adds operational complexity; downstream idempotency is usually the simpler protection.

Consider this failure window:
1. A worker thread executes a payment charge or external email API call.
2. The external call succeeds.
3. Before the worker thread can execute `recordSuccess()` in PostgreSQL, power is lost.
4. Upon restart, TaskForge detects `status = 'RUNNING'` and re-attempts the job.
5. The email or charge is sent a second time (**at-least-once execution**).

### Recommended Solution: Idempotency
Crash recovery can cause **at-least-once attempts** when a handler performed an external side effect before the job result was committed. Production handlers should make those side effects **idempotent**:
- Use a stable idempotency key derived from `job.getId()` and reuse it on every attempt. If one job makes multiple external calls, add a stable side-effect name, not the attempt number.
- Ensure downstream database updates use upserts (`INSERT ... ON CONFLICT DO UPDATE`) rather than raw inserts.
- Rely on external APIs that accept client request tokens to discard duplicate calls.
