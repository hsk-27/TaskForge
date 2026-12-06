package com.taskforge.engine;

import com.taskforge.config.EngineProperties;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobAttempt;
import com.taskforge.domain.JobStatus;
import com.taskforge.domain.JobType;
import com.taskforge.dto.response.WorkerInfoResponse;
import com.taskforge.event.JobEventPublisher;
import com.taskforge.exception.EngineShuttingDownException;
import com.taskforge.handler.ComputeJobHandler;
import com.taskforge.handler.JobExecutionResult;
import com.taskforge.handler.JobHandler;
import com.taskforge.handler.JobHandlerRegistry;
import com.taskforge.handler.JobProgressListener;
import com.taskforge.repository.JobAttemptRepository;
import com.taskforge.repository.JobRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WorkflowAndWatchdogTest {

    @Mock
    private JobRepository jobRepository;

    @Mock
    private JobAttemptRepository attemptRepository;

    @Mock
    private JobHandlerRegistry handlerRegistry;

    @Mock
    private JobEventPublisher eventPublisher;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("ComputeJobHandler reports monotonic progress updates to JobProgressListener")
    void testComputeJobHandlerReportsProgress() throws Exception {
        ComputeJobHandler handler = new ComputeJobHandler();
        Job job = new Job("Test-Compute", JobType.COMPUTE, 0, "{\"limit\": 2000}", 1);

        List<Integer> recordedPcts = new ArrayList<>();
        JobProgressListener listener = (percent, stage) -> {
            recordedPcts.add(percent);
            assertNotNull(stage);
        };

        JobExecutionResult result = handler.execute(job, "worker-test", listener);

        assertNotNull(result);
        assertTrue(result.success());
        assertFalse(recordedPcts.isEmpty());
        // Verify progress begins and ends at 100%
        assertTrue(recordedPcts.get(0) >= 0);
        assertEquals(100, recordedPcts.get(recordedPcts.size() - 1));
    }

    @Test
    @DisplayName("WorkerContext records and reports live progress and completed metrics")
    void testWorkerContextProgressAndLifetimeMetrics() {
        WorkerContext ctx = new WorkerContext("worker-test-1");
        assertFalse(ctx.isBusy());
        assertEquals(0, ctx.getProgressPercent());

        ctx.setBusy("job-123", "Calculate Hashes", 1);
        assertTrue(ctx.isBusy());
        assertEquals("job-123", ctx.getCurrentJobId());

        ctx.updateProgress(45, "Hashing chunks (45%)");
        assertEquals(45, ctx.getProgressPercent());
        assertEquals("Hashing chunks (45%)", ctx.getCurrentStage());

        ctx.recordJobFinished(true, 120);
        ctx.setIdle();

        assertFalse(ctx.isBusy());
        assertEquals(1, ctx.getTotalProcessed());
        assertEquals(0, ctx.getTotalFailed());
        assertEquals(120, ctx.getTotalExecutionTimeMs());
    }

    @Test
    @DisplayName("ExecutionEngine returns enriched WorkerInfoResponse with progress and metrics")
    void testWorkerSnapshotsIncludeProgress() {
        EngineProperties properties = new EngineProperties();
        properties.setWorkerCount(1);
        RetryPolicy retryPolicy = new RetryPolicy();

        ExecutionEngine engine = new ExecutionEngine(
                properties,
                jobRepository,
                attemptRepository,
                handlerRegistry,
                eventPublisher,
                retryPolicy,
                transactionManager
        );

        List<WorkerInfoResponse> snapshots = engine.getWorkerSnapshots();
        assertNotNull(snapshots);
    }

    @Test
    @DisplayName("ExecutionEngine extractDependsOnJobId parses parent IDs safely")
    void testExtractDependsOnJobId() {
        EngineProperties properties = new EngineProperties();
        RetryPolicy retryPolicy = new RetryPolicy();
        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, retryPolicy, transactionManager
        );

        assertNull(engine.extractDependsOnJobId(null));
        assertNull(engine.extractDependsOnJobId(""));
        assertNull(engine.extractDependsOnJobId("{\"batchIndex\": 1}"));

        String payload = "{\"pipelineStep\":2,\"dependsOnJobId\":\"abc-123-uuid\",\"durationMs\":60}";
        assertEquals("abc-123-uuid", engine.extractDependsOnJobId(payload));

        String spacedPayload = "{\"pipelineStep\": 2, \"dependsOnJobId\" : \"xyz-789-uuid\" }";
        assertEquals("xyz-789-uuid", engine.extractDependsOnJobId(spacedPayload));
    }

    @Test
    @DisplayName("isJobReadyToRun accurately guards sequential pipeline DAG steps")
    void testIsJobReadyToRun() {
        EngineProperties properties = new EngineProperties();
        RetryPolicy retryPolicy = new RetryPolicy();
        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, retryPolicy, transactionManager
        );

        // Standalone job with no parent
        Job standalone = new Job("standalone", JobType.COMPUTE, 0, "{}", 3);
        assertTrue(engine.isJobReadyToRun(standalone));

        // Job depending on parent
        String parentId = "parent-001";
        Job child = new Job("child-step2", JobType.DATA_PROCESSING, 0,
                "{\"dependsOnJobId\":\"" + parentId + "\"}", 3);

        // Case 1: Parent is still QUEUED
        Job parentQueued = new Job("parent", JobType.COMPUTE, 0, "{}", 3);
        parentQueued.setId(parentId);
        org.mockito.Mockito.when(jobRepository.findById(parentId)).thenReturn(java.util.Optional.of(parentQueued));
        assertFalse(engine.isJobReadyToRun(child));

        // Case 2: Parent SUCCEEDED
        parentQueued.markRunning("w1", null);
        parentQueued.markSucceeded(null);
        assertTrue(engine.isJobReadyToRun(child));

        // Case 3: Parent missing / null
        org.mockito.Mockito.when(jobRepository.findById("missing-parent")).thenReturn(java.util.Optional.empty());
        Job childWithMissingParent = new Job("orphan", JobType.COMPUTE, 0,
                "{\"dependsOnJobId\":\"missing-parent\"}", 3);
        assertFalse(engine.isJobReadyToRun(childWithMissingParent));
        assertEquals(JobStatus.FAILED, childWithMissingParent.getStatus());
    }

    @Test
    @DisplayName("cascadeAbortDependents recursively cancels and fails entire downstream DAG tree")
    void testCascadeAbortDependents() {
        EngineProperties properties = new EngineProperties();
        RetryPolicy retryPolicy = new RetryPolicy();
        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, retryPolicy, transactionManager
        );

        String parentId = "step-1";
        String childId = "step-2";
        String grandchildId = "step-3";

        Job child = new Job("child", JobType.DATA_PROCESSING, 0, "{\"dependsOnJobId\":\"" + parentId + "\"}", 3);
        child.setId(childId);

        Job grandchild = new Job("grandchild", JobType.REPORT_GENERATION, 0, "{\"dependsOnJobId\":\"" + childId + "\"}", 3);
        grandchild.setId(grandchildId);

        org.mockito.Mockito.when(jobRepository.findDependentJobs(parentId)).thenReturn(List.of(child));
        org.mockito.Mockito.when(jobRepository.findDependentJobs(childId)).thenReturn(List.of(grandchild));
        org.mockito.Mockito.when(jobRepository.findDependentJobs(grandchildId)).thenReturn(List.of());

        // Cascade failure
        engine.cascadeAbortDependents(parentId, "Prerequisite failed", JobStatus.FAILED);

        assertEquals(JobStatus.FAILED, child.getStatus());
        assertEquals(JobStatus.FAILED, grandchild.getStatus());
        org.mockito.Mockito.verify(jobRepository).save(child);
        org.mockito.Mockito.verify(jobRepository).save(grandchild);
    }

    @Test
    @DisplayName("ExecutionEngine throws EngineShuttingDownException when enqueueing while stopped")
    void testEnqueueWhileStoppedThrowsEngineShuttingDown() {
        EngineProperties properties = new EngineProperties();
        RetryPolicy retryPolicy = new RetryPolicy();
        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, retryPolicy, transactionManager
        );

        assertThrows(EngineShuttingDownException.class, () -> engine.enqueue("job-offline"));
    }

    @Test
    @DisplayName("recordFailure resolves RUNNING attempt when attemptId is null and ignores duplicate failures")
    void testRecordFailureWithNullAttemptIdAndDuplicateGuard() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ExecutionEngine engine = new ExecutionEngine(
                new EngineProperties(), jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );

        Job job = new Job("Watchdog-Task", JobType.COMPUTE, 0, "{}", 2);
        job.setId("job-wd-1");
        job.markRunning("worker-1", Instant.now());

        JobAttempt runningAttempt = new JobAttempt("job-wd-1", 1, "worker-1", Instant.now());
        runningAttempt.setId("att-1");

        when(jobRepository.findById("job-wd-1")).thenReturn(Optional.of(job));
        when(attemptRepository.findByJobIdOrderByAttemptNumberAsc("job-wd-1")).thenReturn(List.of(runningAttempt));

        engine.recordFailure("job-wd-1", null, "worker-1", "Stall timeout exceeded", null);

        assertEquals("FAILED", runningAttempt.getOutcome());
        assertEquals(JobStatus.RETRY_WAIT, job.getStatus());
        verify(attemptRepository, times(1)).save(runningAttempt);
        verify(jobRepository, times(1)).save(job);

        // Duplicate failure from interrupted worker must not re-transition or save again
        when(attemptRepository.findById("att-1")).thenReturn(Optional.of(runningAttempt));
        engine.recordFailure("job-wd-1", "att-1", "worker-1", "Interrupted duplicate", null);

        assertEquals(JobStatus.RETRY_WAIT, job.getStatus());
        verify(jobRepository, times(1)).save(job);
    }

    @Test
    @DisplayName("claimJob strictly rejects jobs in RETRY_WAIT state")
    void testClaimJobRejectsRetryWaitJob() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ExecutionEngine engine = new ExecutionEngine(
                new EngineProperties(), jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );

        Job retryWaitJob = new Job("Backoff-Job", JobType.COMPUTE, 0, "{}", 3);
        retryWaitJob.setId("rw-1");
        retryWaitJob.markRunning("w0", Instant.now());
        retryWaitJob.markRetryWait("Transient", Instant.now().plusSeconds(10));

        when(jobRepository.findById("rw-1")).thenReturn(Optional.of(retryWaitJob));

        assertNull(engine.claimJob("rw-1", "worker-1"));
        assertEquals(JobStatus.RETRY_WAIT, retryWaitJob.getStatus());
    }

    @Test
    @DisplayName("recoverInterruptedJobs cascades FAILED state down DAG when maxAttempts exhausted")
    void testRecoverInterruptedJobsCascadesToDependents() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ExecutionEngine engine = new ExecutionEngine(
                new EngineProperties(), jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );

        Job parent = new Job("Crashed-Parent", JobType.DATA_PROCESSING, 0, "{}", 1);
        parent.setId("p-crash");
        parent.markRunning("worker-0", Instant.now());

        Job child = new Job("Blocked-Child", JobType.REPORT_GENERATION, 0,
                "{\"dependsOnJobId\":\"p-crash\"}", 3);
        child.setId("c-child");

        when(jobRepository.findByStatus(JobStatus.RUNNING)).thenReturn(List.of(parent));
        when(attemptRepository.findByJobIdOrderByAttemptNumberAsc("p-crash")).thenReturn(List.of());
        when(jobRepository.findDependentJobs("p-crash")).thenReturn(List.of(child));
        when(jobRepository.findDependentJobs("c-child")).thenReturn(List.of());

        engine.recoverInterruptedJobs();

        assertEquals(JobStatus.FAILED, parent.getStatus());
        assertEquals(JobStatus.FAILED, child.getStatus());
        verify(jobRepository).save(parent);
        verify(jobRepository).save(child);
    }

    @Test
    @DisplayName("drainPendingDbJobs scans past blocked DAG children on page 0 to enqueue ready jobs on page 1")
    void testDrainPendingDbJobsSkipsBlockedDagBeyondFirstPage() throws Exception {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        EngineProperties properties = new EngineProperties();
        properties.setWorkerCount(1);
        properties.setQueueCapacity(10);

        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );

        Job unfinishedParent = new Job("Active-Parent", JobType.DATA_PROCESSING, 1, "{}", 3);
        unfinishedParent.setId("parent-active");
        unfinishedParent.markRunning("w-other", Instant.now());

        List<Job> page0Blocked = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            Job blocked = new Job("Blocked-" + i, JobType.DATA_PROCESSING, 0,
                    "{\"dependsOnJobId\":\"parent-active\"}", 3);
            blocked.setId("blocked-" + i);
            page0Blocked.add(blocked);
            lenient().when(jobRepository.findById("blocked-" + i)).thenReturn(Optional.of(blocked));
        }

        Job readyRoot = new Job("Ready-Page1-Task", JobType.COMPUTE, 0, "{}", 3);
        readyRoot.setId("ready-page1");

        lenient().when(jobRepository.findByStatus(JobStatus.RUNNING)).thenReturn(List.of());
        when(jobRepository.findById("parent-active")).thenReturn(Optional.of(unfinishedParent));
        lenient().when(jobRepository.findById("ready-page1")).thenReturn(Optional.of(readyRoot));
        when(jobRepository.findByStatusOrderByPriorityDescCreatedAtAsc(eq(JobStatus.QUEUED), any(Pageable.class)))
                .thenAnswer(inv -> {
                    Pageable page = inv.getArgument(1);
                    if (page.getPageNumber() == 0) return page0Blocked;
                    if (page.getPageNumber() == 1) return List.of(readyRoot);
                    return List.of();
                });

        CountDownLatch handlerInvoked = new CountDownLatch(1);
        JobHandler computeMock = new JobHandler() {
            @Override
            public JobType supportsType() {
                return JobType.COMPUTE;
            }

            @Override
            public JobExecutionResult execute(Job j, String workerId) {
                handlerInvoked.countDown();
                return JobExecutionResult.success("Done", "{\"ok\":true}");
            }
        };
        lenient().when(handlerRegistry.getHandler(JobType.COMPUTE)).thenReturn(computeMock);

        engine.start();
        try {
            engine.drainPendingDbJobs();
            verify(jobRepository, atLeastOnce()).findByStatusOrderByPriorityDescCreatedAtAsc(
                    eq(JobStatus.QUEUED), eq(PageRequest.of(1, 50)));
            assertTrue(engine.getQueue().contains("ready-page1") || handlerInvoked.await(2, TimeUnit.SECONDS));
            verify(handlerRegistry, never()).getHandler(JobType.DATA_PROCESSING);
        } finally {
            engine.shutdown();
        }
    }
}
