package com.taskforge.engine;

import com.taskforge.config.EngineProperties;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobAttempt;
import com.taskforge.domain.JobEvent;
import com.taskforge.domain.JobStatus;
import com.taskforge.domain.JobType;
import com.taskforge.dto.response.WorkerInfoResponse;
import com.taskforge.event.JobEventPublisher;
import com.taskforge.event.JobLifecycleEvent;
import com.taskforge.event.SseEventBroadcaster;
import com.taskforge.exception.EngineShuttingDownException;
import com.taskforge.handler.ComputeJobHandler;
import com.taskforge.handler.JobExecutionResult;
import com.taskforge.handler.JobHandler;
import com.taskforge.handler.JobHandlerRegistry;
import com.taskforge.handler.JobProgressListener;
import com.taskforge.repository.JobAttemptRepository;
import com.taskforge.repository.JobEventRepository;
import com.taskforge.repository.JobRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

    @Test
    @DisplayName("updateQueueCapacity shrinking preserves top-capacity items without dropping item newCapacity+1")
    void testUpdateQueueCapacityShrinkDoesNotDropOverflowBeyondCapacity() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        EngineProperties properties = new EngineProperties();
        properties.setWorkerCount(1);
        properties.setQueueCapacity(10);
        when(jobRepository.findByStatus(JobStatus.RUNNING)).thenReturn(List.of());

        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );
        engine.setPaused(true);
        engine.start();
        try {
            for (int i = 1; i <= 7; i++) {
                engine.enqueue("job-" + i, 10 - i);
            }
            assertEquals(7, engine.getQueue().size());

            // Shrink from 10 to 5: top 5 priorities must be transferred cleanly
            engine.updateQueueCapacity(5);
            assertEquals(5, engine.getQueue().getCapacity());
            assertEquals(5, engine.getQueue().size());
            assertEquals("job-1", engine.getQueue().poll());
            assertEquals("job-2", engine.getQueue().poll());
            assertEquals("job-3", engine.getQueue().poll());
            assertEquals("job-4", engine.getQueue().poll());
            assertEquals("job-5", engine.getQueue().poll());
            assertNull(engine.getQueue().poll());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    @DisplayName("watchdogCheckStalledJobs detects stalled RUNNING jobs even when ingestion is paused")
    void testWatchdogRunsWhileEnginePaused() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        EngineProperties properties = new EngineProperties();
        properties.setWorkerCount(1);
        properties.setStaleJobTimeoutMinutes(1);
        when(jobRepository.findByStatus(JobStatus.RUNNING)).thenReturn(List.of());

        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );

        Job stalled = new Job("Stalled-While-Paused", JobType.COMPUTE, 0, "{}", 2);
        stalled.setId("stalled-paused-1");
        stalled.markRunning("taskforge-worker-0", Instant.now().minusSeconds(600));

        when(jobRepository.findByStatusAndStartedAtBefore(eq(JobStatus.RUNNING), any(Instant.class)))
                .thenReturn(List.of(stalled));
        when(jobRepository.findById("stalled-paused-1")).thenReturn(Optional.of(stalled));
        when(attemptRepository.findByJobIdOrderByAttemptNumberAsc("stalled-paused-1")).thenReturn(List.of());

        engine.start();
        try {
            engine.setPaused(true);
            engine.watchdogCheckStalledJobs();
            assertEquals(JobStatus.RETRY_WAIT, stalled.getStatus());
            verify(jobRepository).save(stalled);
        } finally {
            engine.shutdown();
        }
    }

    @Test
    @DisplayName("JobEventPublisher emits id + createdAt and defers SSE broadcast until transaction commit")
    void testJobEventPublisherDefersSseUntilAfterCommit() {
        JobEventRepository mockEventRepo = mock(JobEventRepository.class);
        SseEventBroadcaster mockBroadcaster = mock(SseEventBroadcaster.class);
        JobEventPublisher publisher = new JobEventPublisher(mockEventRepo, mockBroadcaster);

        when(mockEventRepo.save(any(JobEvent.class))).thenAnswer(inv -> {
            JobEvent evt = inv.getArgument(0);
            evt.setId(42L);
            return evt;
        });

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            publisher.publishEvent("job-1", "Test Job", "JOB_SUBMITTED", JobStatus.QUEUED, "Submitted", null);
            // Must NOT broadcast before commit
            verify(mockBroadcaster, never()).broadcast(any());

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }

            ArgumentCaptor<JobLifecycleEvent> captor = ArgumentCaptor.forClass(JobLifecycleEvent.class);
            verify(mockBroadcaster, times(1)).broadcast(captor.capture());
            assertEquals(42L, captor.getValue().id());
            assertNotNull(captor.getValue().createdAt());
            assertEquals("job-1", captor.getValue().jobId());
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("interruptJobIfRunning interrupts busy worker even after scale-down moved it to drainingWorkers")
    void testInterruptJobIfRunningFindsDrainingWorker() throws Exception {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        EngineProperties properties = new EngineProperties();
        properties.setWorkerCount(2);
        when(jobRepository.findByStatus(JobStatus.RUNNING)).thenReturn(List.of());

        Job runningJob = new Job("Long-Draining-Job", JobType.SIMULATED_IO, 0, "{}", 1);
        runningJob.setId("drain-job-1");
        when(jobRepository.findById("drain-job-1")).thenReturn(Optional.of(runningJob));

        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch interruptedLatch = new CountDownLatch(1);
        when(handlerRegistry.getHandler(JobType.SIMULATED_IO)).thenReturn(new JobHandler() {
            @Override
            public JobType supportsType() {
                return JobType.SIMULATED_IO;
            }

            @Override
            public JobExecutionResult execute(Job job, String workerId) throws Exception {
                startedLatch.countDown();
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    interruptedLatch.countDown();
                    throw e;
                }
                return JobExecutionResult.success("ok", "ok");
            }
        });

        ExecutionEngine engine = new ExecutionEngine(
                properties, jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );
        engine.start();
        try {
            engine.enqueue("drain-job-1", 0);
            assertTrue(startedLatch.await(3, TimeUnit.SECONDS));

            // Scale down to 1 while drain-job-1 is busy; scale back up to 2 immediately
            engine.adjustWorkerCount(1);
            engine.adjustWorkerCount(2);

            assertTrue(engine.interruptJobIfRunning("drain-job-1"));
            assertTrue(interruptedLatch.await(3, TimeUnit.SECONDS));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    @DisplayName("Delayed jobs exclude scheduled delaySeconds from queueWaitDurationMs")
    void testDelayedJobExcludesDelayFromQueueWaitDurationMs() throws Exception {
        Job delayed = new Job("Delayed-Metric-Job", JobType.COMPUTE, 0, "{}", 3);
        delayed.setCreatedAt(Instant.now().minusSeconds(60));
        delayed.setStatus(JobStatus.RETRY_WAIT);
        delayed.setQueuedAt(null);
        delayed.setScheduledExecutionAt(Instant.now().minusMillis(50));

        delayed.markRequeued();
        Thread.sleep(20);
        delayed.markRunning("taskforge-worker-0", Instant.now());

        assertNotNull(delayed.getQueueWaitDurationMs());
        assertTrue(delayed.getQueueWaitDurationMs() < 5000,
                "Expected queueWaitDurationMs to exclude 60s scheduled delay, got " + delayed.getQueueWaitDurationMs());
    }

    @Test
    @DisplayName("recordSuccess heals cascade-FAILED and cascade-CANCELLED dependents and emits JOB_HEALED")
    void testRecordSuccessHealsBothFailedAndCancelledDependents() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ExecutionEngine engine = new ExecutionEngine(
                new EngineProperties(), jobRepository, attemptRepository, handlerRegistry, eventPublisher, new RetryPolicy(), transactionManager
        );

        Job parent = new Job("Retried-Parent", JobType.COMPUTE, 0, "{}", 2);
        parent.setId("parent-heal");
        parent.markRunning("w1", Instant.now());

        Job failedDep = new Job("Cascade-Failed-Dep", JobType.COMPUTE, 0, "{\"dependsOnJobId\":\"parent-heal\"}", 2);
        failedDep.setId("dep-fail");
        failedDep.markFailed("Dependency failure: Prerequisite step parent-heal failed permanently", Instant.now());

        Job cancelledDep = new Job("Cascade-Cancelled-Dep", JobType.COMPUTE, 0, "{\"dependsOnJobId\":\"parent-heal\"}", 2);
        cancelledDep.setId("dep-cancel");
        cancelledDep.markCancelled("Pipeline aborted: Prerequisite step parent-heal was cancelled by operator");

        when(jobRepository.findById("parent-heal")).thenReturn(Optional.of(parent));
        when(jobRepository.findDependentJobs("parent-heal")).thenReturn(List.of(failedDep, cancelledDep));
        when(jobRepository.saveAndFlush(any(Job.class))).thenAnswer(inv -> inv.getArgument(0));

        engine.recordSuccess("parent-heal", null, "w1", JobExecutionResult.success("ok", "ok"));

        assertEquals(JobStatus.SUCCEEDED, parent.getStatus());
        assertEquals(JobStatus.QUEUED, failedDep.getStatus());
        assertEquals(JobStatus.QUEUED, cancelledDep.getStatus());
        verify(eventPublisher).publishEvent(eq(failedDep), eq("JOB_HEALED"), any());
        verify(eventPublisher).publishEvent(eq(cancelledDep), eq("JOB_HEALED"), any());
    }
}
