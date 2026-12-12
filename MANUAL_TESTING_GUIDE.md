# TaskForge — Comprehensive Manual Testing & Verification Guide

This guide provides a step-by-step manual test plan to evaluate all features, edge cases, failure scenarios, and concurrency guarantees in TaskForge. Follow these hands-on steps to verify that every component functions properly.

---

## 1. Quick Launch (Environment Setup)

Open two separate terminals (PowerShell or Bash):

### Terminal 1: Start Backend (Port 8080)
```powershell
cd backend
mvn spring-boot:run
```
- **REST API:** `http://localhost:8080/api/v1/jobs`
- **Swagger UI:** `http://localhost:8080/swagger-ui.html`
- **Actuator Health:** `http://localhost:8080/actuator/health`

### Terminal 2: Start Frontend (Port 5173)
```powershell
cd frontend
npm run dev
```
- **Developer Console:** `http://localhost:5173`

---

## 2. Test Scenarios

### Test 1: Single Job Dispatch & Execution Lifecycle
**Goal:** Verify standard job lifecycle (`QUEUED -> RUNNING -> SUCCEEDED`), execution duration tracking, and live SSE event stream.

1. In the dashboard controls or header bar, click **"Ingest Job"**.
2. Fill out the modal:
   - **Job Name:** `manual-test-compute-01`
   - **Workload Type:** `COMPUTE`
   - **Priority:** `5`
   - **Max Attempts:** `3`
   - **Delay (Seconds):** `0`
   - **Payload JSON:** `{"limit": 15000, "durationMs": 300}`
3. Click **"Dispatch Job"**.
4. **Observations to verify:**
   - A success notification appears in the top-right.
   - The job appears in the **Job Queues & DLQ** table.
   - In **Engine Event Telemetry**, a `JOB_SUBMITTED` event appears instantly.
   - In the **Worker Fleet** panel, an idle worker thread changes to `BUSY`, with its progress bar and elapsed duration ticking.
   - The job transitions to `RUNNING`, then cleanly to `SUCCEEDED`.
   - Click on the job row to open the **Job Details Modal**:
     - Verify attempt #1 is recorded with worker ID, start time, and duration (~300ms).
     - Verify the lifecycle event chain records `JOB_SUBMITTED`, `JOB_STARTED`, and `JOB_SUCCEEDED`.

---

### Test 2: Priority Queue Ordering
**Goal:** Prove that the bounded queue prioritizes high-priority jobs over lower-priority jobs regardless of submission order.

1. In the header bar, click **"Pause Engine"** (turns amber **`Resume Processing`**).
2. Dispatch a Low-Priority Job:
   - Click **"Ingest Job"**.
   - Name: `low-pri-task`, Workload: `COMPUTE`, Priority: `1`. Click **Dispatch Job**.
3. Dispatch a High-Priority Job:
   - Click **"Ingest Job"**.
   - Name: `high-pri-task`, Workload: `COMPUTE`, Priority: `10`. Click **Dispatch Job**.
4. In the **Job Queues & DLQ** tab, observe both jobs are waiting in `QUEUED`.
5. Click **"Resume Processing"** in the header.
6. **Observations to verify:**
   - In **Worker Fleet**, notice `high-pri-task` (Priority 10) is claimed and processed **first**, even though `low-pri-task` (Priority 1) was submitted earlier.
   - Once `high-pri-task` completes, workers pick up `low-pri-task`.

---

### Test 3: Sequential DAG Pipeline (Happy Path)
**Goal:** Verify multi-step sequential execution where step $N$ only starts when step $N-1$ succeeds.

1. In the dashboard controls bar, click the **"ETL Pipeline (5)"** quick-action button.
2. Navigate to **Job Queues & DLQ**.
3. **Observations to verify:**
   - 5 jobs are created: `etl-step-step01` through `etl-step-step05`.
   - `etl-step-step01` executes immediately.
   - Steps 2 through 5 remain in `QUEUED` in the database awaiting their respective prerequisites.
   - In **Engine Event Telemetry**, observe sequential events:
     - `JOB_STARTED` for step 1 -> `JOB_SUCCEEDED` for step 1 -> `JOB_UNBLOCKED` for step 2 -> `JOB_STARTED` for step 2 ... down to step 5.
   - Click **Inspect** on step 2:
     - In the modal, locate the **Workflow Pipeline DAG Hierarchy** card:
       - Displays: `Step #2`
       - Upstream node matches step 1's ID.
   - Verify all 5 steps complete with `SUCCEEDED` status.

---

### Test 4: DAG Cascading Abort & Orphan Prevention (Fault Injection)
**Goal:** Verify that a mid-pipeline failure cleanly cascades down the entire DAG tree, preventing orphaned tasks from lingering in `QUEUED`.

1. Click **"Ingest Job"**.
   - Create Step 1:
     - Name: `dag-fail-step1`, Type: `SIMULATED_IO`, Priority: `5`, Max Attempts: `1`.
     - Payload: `{"durationMs": 100}`
     - Click **Dispatch Job**. Note its generated Job ID (e.g. `id-1`).
2. Create Step 2 (The Failing Step):
   - Name: `dag-fail-step2`, Type: `FAILURE_DEMO`, Priority: `5`, Max Attempts: `1`.
   - Payload: `{"dependsOnJobId": "<paste-id-1>", "mode": "alwaysFail"}`
   - Click **Dispatch Job**. Note its generated Job ID (e.g. `id-2`).
3. Create Step 3 (The Dependent Child):
   - Name: `dag-fail-step3`, Type: `REPORT_GENERATION`, Priority: `5`, Max Attempts: `1`.
   - Payload: `{"dependsOnJobId": "<paste-id-2>"}`
   - Click **Dispatch Job**.
4. **Observations to verify:**
   - Step 1 executes and finishes `SUCCEEDED`.
   - Step 2 is unblocked, executes, and fails permanently (`FAILED`).
   - Step 3 **immediately cascades to `FAILED`** without worker execution!
   - Event Stream logs: `JOB_FAILED` on Step 3 with reason: `"Dependency failure: Prerequisite step ... failed permanently"`.
   - No tasks remain stranded in `QUEUED`.

---

### Test 5: Operator Cancellation & Worker Thread Interruption
**Goal:** Verify cooperative thread interruption and cascading cancellation.

1. Click **"Ingest Job"**.
   - Name: `long-running-job`
   - Type: `SIMULATED_IO`
   - Priority: `5`
   - Payload: `{"durationMs": 10000}` (runs for 10 seconds)
   - Click **Dispatch Job**.
2. Immediately go to **Worker Fleet**:
   - Locate the worker thread running `long-running-job`.
3. In **Job Queues & DLQ**, click the red **"Interrupt"** / **"Cancel"** button on this job row (or open **Inspect** and click **"Interrupt Worker"**).
4. **Observations to verify:**
- The worker responds to cooperative interruption and returns to `IDLE` after the handler exits.
   - The job status transitions to `CANCELLED`.
   - The attempt record logs outcome: `CANCELLED`.

---

### Test 6: Exponential Backoff & Retry with Jitter
**Goal:** Verify automated retries with backoff delay for transient faults.

1. Navigate to the **"Failure & Recovery Lab"** tab.
2. Click **"Dispatch Self-Heal (15)"** (Scenario 4).
3. Switch back to **Job Queues & DLQ** or watch the **Engine Overview**:
   - Attempt 1 executes and fails.
   - Status changes to `RETRY_WAIT`.
   - Event stream shows: `RETRY_SCHEDULED: Attempt #1 failed ... Retry #2 scheduled in 2s`.
   - The system waits for the scheduled delay.
   - The background poller re-enqueues the job to `QUEUED`.
   - Attempt 2 executes and fails. Scheduled retry in ~4s.
   - Attempt 3 executes and **succeeds**.
   - Job final state is `SUCCEEDED` with `attemptCount = 3`.
4. Open the **Job Details Modal** to review the 3 distinct attempt cards with their respective durations and error logs.

---

### Test 7: Queue Backpressure & HTTP 429 Response
**Goal:** Verify the bounded queue handles saturation and single-job admission returns HTTP 429 when it is full.

1. In the header bar, click **"Pause Engine"**.
2. Navigate to the **Failure & Recovery Lab** tab.
3. Click **"Saturate (120 Jobs)"** (Scenario 3).
4. **Observations to verify:**
   - The batch endpoint returns `202 Accepted`, enqueuing tasks up to queue capacity (default: 100 in local/Compose) and staging excess tasks in DB for periodic drain.
   - A notification displays the buffered/backpressured count (`rejectedCount = 20`; this legacy field counts persisted jobs staged for later drain).
   - Submitting an additional single job via **Ingest Job** (`POST /api/v1/jobs`) while the queue is full returns HTTP `429 Too Many Requests`.
   - The database and JVM remain responsive and do not crash with `OutOfMemoryError`.
5. Click **"Resume Processing"** to allow the workers to drain the queue.

---

### Test 8: Dead Letter Queue (DLQ) & Targeted Replay
**Goal:** Verify quarantine of failed jobs and safe replay without orphan cascades.

1. In **Job Queues & DLQ**, click the **"Dead Letter Queue"** filter button.
2. Locate jobs that failed from previous tests.
3. Click **"Retry"** on an individual failed job, or click **"Replay All"**:
   - Job resets its status to `QUEUED`.
   - `maxAttempts` is extended (`maxAttempts = attemptCount + 3`).
   - Error messages are cleared.
   - For DAG pipelines, only root steps or steps whose parents already succeeded are enqueued; downstream steps wait safely.

---

### Test 9: Delayed Execution (`delaySeconds`)
**Goal:** Verify scheduling tasks into the future.

1. Click **"Ingest Job"**.
   - Name: `delayed-task-10s`
   - Type: `REPORT_GENERATION`
   - Delay (Seconds): `10`
   - Click **Dispatch Job**.
2. **Observations to verify:**
   - Job is created immediately with status `RETRY_WAIT`.
   - In **Job Details Modal**, `Scheduled Retry Window` shows `T + 10s`.
   - For 10 seconds, workers ignore this task.
   - At second 10, the background retry poller detects the elapsed delay, moves the task to `QUEUED`, and a worker processes it to `SUCCEEDED`.

---

### Test 10: Dynamic Worker Pool Scaling
**Goal:** Verify increasing and decreasing worker threads at runtime without restart.

1. In the **Worker Fleet** tab, locate the **Fleet Size** controls (or **Engine Ingress & Capacity Tuning** in the Failure & Recovery Lab).
2. Default local config runs `2` workers (`taskforge-worker-0..1`; Docker Compose defaults to `4`).
3. Scale workers up to `8` (pool supports `1` to `32`):
   - Click **Save** or submit.
   - Immediately, 4 new OS worker threads (`taskforge-worker-4` through `taskforge-worker-7`) appear in `IDLE` state.
4. Scale workers down to `2`:
   - System gracefully signals excess threads to stop after their current job finishes.
   - Active worker count drops cleanly to 2.

---

### Test 11: TaskForge Ops Copilot
**Goal:** Verify the local rule-based assistant's guidance and remediation actions without external API calls.

1. Press `Ctrl + /` (or click the **Ops Copilot** button in the header) to open the copilot drawer.
2. **Test Persona Switching:**
   - Click **"SRE Triage"**:
     - Type: *"Why are jobs failing in the Dead Letter Queue?"*
     - Verify response provides engine diagnostics and triage details.
   - Click **"Engine Ops"**:
     - Type: *"Show engine status and load"*
     - Verify response provides live active workers, queue size, and actionable execution buttons (e.g. "Run 5-Job Smoke Test", "Replay All DLQ").
     - Click an action pill (e.g. **"Run 5-Job Smoke Test"**):
       - Notice 5 jobs are automatically submitted and processed in the background!
   - Click **"API & SDK"**:
     - Type: *"Show me the curl command to submit an idempotent job."*
     - Verify it provides accurate cURL and JSON payloads without triggering sample job dispatch.

---

### Test 12: Server Crash & Startup Recovery
**Goal:** Verify fault tolerance when the JVM process is abruptly killed mid-execution.

1. In the header bar, click **"Pause Engine"**.
2. Create a slow I/O job (`SIMULATED_IO`, payload `{"durationMs": 10000}`).
3. Click **"Resume Processing"** so a worker claims the job (`status = RUNNING`).
4. In the backend terminal, forcefully kill the process (`Ctrl + C` or terminate terminal).
5. Restart the backend:
   ```powershell
   mvn spring-boot:run
   ```
6. **Observations to verify:**
   - Look at the console startup logs:
     ```text
     WARN ... [main] c.t.engine.ExecutionEngine : Found 1 interrupted jobs from previous shutdown. Initiating recovery...
     ```
   - Refresh the frontend:
     - The interrupted job was automatically rescued from `RUNNING` limbo and requeued.
     - The attempt record logs `outcome = INTERRUPTED` with crash timestamp.

---

## 3. Invariants & Acceptance Checklist

| Feature | Expected Invariant | Status |
| :--- | :--- | :---: |
| **Worker Threads** | Only execute outside database transactions (`PlatformTransactionManager`). | Verified |
| **Optimistic Locking** | `@Version` prevents race conditions on simultaneous state transitions. | Verified |
| **DAG Pipelines** | No downstream jobs execute out of order or spin-drop during commit. | Verified |
| **Cascading Aborts** | When parent fails/cancels, 100% of downstream descendants abort. | Verified |
| **Backpressure** | In-memory queue never exceeds capacity; returns HTTP 429 when full. | Verified |
| **Heartbeat SSE** | Zero polling; disconnects cleanly remove emitters without memory leaks. | Verified |
| **Zero External AI** | Chatbot assistant operates 100% offline with zero cloud API keys or fees. | Verified |
| **Production Architecture** | Enterprise-grade, clean domain-driven design with explicit transaction decoupling. | Verified |
