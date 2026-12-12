# TaskForge Testing Strategy & Test Verification Guide

## 1. Overview

TaskForge employs a multi-tiered automated testing suite to verify system invariants across concurrency, state transitions, retry dynamics, and HTTP interfaces.

The testing strategy is designed around the core principle: **concurrency bugs must be caught deterministically by automated tests, never left to random chance**.

```mermaid
flowchart TD
    subgraph BackendTests ["Backend Automated Tests (JUnit 5 + AssertJ + Mockito)"]
        UT["Unit Tests<br/>(JobStatusTest, RetryPolicyTest, JobHandlerTest)"]
        CT["Concurrency Tests<br/>(ExecutionEngineConcurrencyTest, JobQueueTest)"]
        IT["Integration Tests<br/>(JobControllerIntegrationTest with MockMvc & Spring Context)"]
    end

    subgraph FrontendTests ["Frontend Automated Tests (Vitest + React Testing Library)"]
        FT["Component Tests<br/>(StatusBadge, Rendering, Test IDs)"]
        BT["Production Build Verification<br/>(Vite TypeScript compilation & bundling)"]
    end

    UT --> CT --> IT
    FT --> BT
```

---

## 2. Backend Test Suites

All backend tests are located under `backend/src/test/java/com/taskforge/`:

### 1. `JobStatusTest.java` (Domain & State Machine Invariants)
- **Purpose:** Verifies that the `JobStatus` state machine enforces allowed and forbidden transitions.
- **Key Assertions:**
  - `QUEUED` can transition to `RUNNING`, `FAILED`, or `CANCELLED`.
  - `RUNNING` can transition to `SUCCEEDED`, `RETRY_WAIT`, `FAILED`, or `CANCELLED`.
  - `RETRY_WAIT` can transition to `QUEUED`, `FAILED`, or `CANCELLED`.
  - Terminal states (`SUCCEEDED`, `FAILED`, `CANCELLED`) throw `InvalidStateTransitionException` on any attempted transition.
  - Ensures a job cannot be "resurrected" once terminated by worker threads.

### 2. `JobQueueTest.java` (Bounded Queue & Backpressure)
- **Purpose:** Verifies bounded capacity semantics, priority ordering, deduplication, and thread-safe queue behavior.
- **Key Assertions:**
  - Priority ordering with FIFO tie-breaking; queued work does not preempt an already running job.
  - Non-blocking `offer()` returns `false` when capacity is reached.
  - Timeout `poll(Duration)` returns queued items cleanly and `pollItem()` preserves priority.
  - Concurrent `offer`/`pollItem`/`remove`/`clear` preserves bounds without negative size.

### 3. `RetryPolicyTest.java` (Backoff Mathematics)
- **Purpose:** Verifies exponential backoff calculations and jitter boundaries.
- **Key Assertions:**
  - Attempt 1 produces expected base delay ($initialDelay \times multiplier^0$).
  - Delay increases exponentially with each subsequent attempt ($initialDelay \times multiplier^{attempt - 1}$).
  - Maximum delay cap ($maxDelaySeconds$) is strictly observed and never exceeded.
  - Jitter stays within the configured $\pm jitterPercent$ boundary without negative durations.

### 4. `JobHandlerTest.java` (Deterministic Job Execution)
- **Purpose:** Verifies each deterministic demonstration handler executes and returns correct metadata.
- **Key Assertions:**
  - `ComputeJobHandler`: Computes prime factorization / Fibonacci series deterministically.
  - `DataProcessingJobHandler`: Processes generated payloads and returns mean, median, standard deviation.
  - `ReportGenerationJobHandler`: Generates structured markdown/JSON summary data.
  - `SimulatedIoJobHandler`: Simulates realistic external latency without touching real networks.
  - `FailureDemoJobHandler`: Fails deterministically for the first $N$ attempts and succeeds on attempt $N+1$, enabling reliable retry testing.

### 5. `ExecutionEngineConcurrencyTest.java` (Multithreaded Stress Test)
- **Purpose:** Proves thread safety, mutual exclusion, and zero race conditions under concurrent worker load.
- **Key Assertions:**
  - Submits 20 concurrent jobs across 4 submitter threads into the live worker pool.
  - Verifies all 20 jobs reach terminal `SUCCEEDED` status with `attemptCount == 1`.
  - Asserts that multiple worker threads participate concurrently without deadlocks or double claims.

### 6. `JobControllerIntegrationTest.java` (REST & Web Layer)
- **Purpose:** End-to-end HTTP integration testing using Spring MockMvc and in-memory database.
- **Key Assertions:**
  - `POST /api/v1/jobs`: Submits a job and receives HTTP 201 with populated UUID and `QUEUED` status.
  - `POST /api/v1/jobs/batch`: Submits batch workloads and receives HTTP 202 Accepted with all job IDs.
  - `GET /api/v1/jobs/{id}`: Returns persisted job details with attempt history.
  - `POST /api/v1/jobs/{id}/cancel`: Successfully cancels a queued or running job.
  - `POST /api/v1/engine/settings`: Dynamically updates worker thread pool size and retry backoff.
  - Backpressure test: Flooding the queue beyond capacity triggers HTTP 429 (Too Many Requests).

---

## 3. How to Run Backend Tests

Navigate to `TaskForge/backend` in your terminal:

```powershell
# Run the entire backend test suite
mvn test

# Run a specific test class (e.g. Concurrency Test)
mvn test -Dtest=ExecutionEngineConcurrencyTest

# Run with detailed debug output
mvn test -Dtest=JobControllerIntegrationTest -Dspring.profiles.active=local
```

### Expected Output Summary:
```text
Tests run: 78, Failures: 0, Errors: 0, Skipped: 0 (across 10 test classes)
BUILD SUCCESS
```

---

## 4. Frontend Test Suites

Frontend tests are located under `frontend/src/test/`:

### 1. `JobStatusBadge.test.tsx` (Component & Status Rendering)
- **Purpose:** Verifies that `StatusBadge` renders each `JobStatus` variant with its expected `data-testid` and status label (styled with status-specific indicator dots and color classes in `StatusBadge.tsx`).
- **Key Assertions:**
  - Renders badges for `QUEUED`, `RUNNING`, `RETRY_WAIT`, `SUCCEEDED`, `FAILED`, and `CANCELLED`.
  - Verifies each badge exposes `data-testid="status-badge-<status>"` and displays the corresponding status text label.

---

## 5. How to Run Frontend Tests

Navigate to `TaskForge/frontend` in your terminal:

```powershell
# Run frontend unit tests with Vitest
npm test -- --run

# Verify complete TypeScript compilation and production bundle build
npm run build
```

### Expected Output Summary:
```text
 Test Files  5 passed (5)
      Tests  29 passed (29)
```
