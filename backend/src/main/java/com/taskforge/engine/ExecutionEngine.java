package com.taskforge.engine;

import com.taskforge.config.EngineProperties;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobAttempt;
import com.taskforge.domain.JobStatus;
import com.taskforge.dto.response.WorkerInfoResponse;
import com.taskforge.event.JobEventPublisher;
import com.taskforge.exception.EngineShuttingDownException;
import com.taskforge.exception.QueueFullException;
import com.taskforge.handler.JobExecutionResult;
import com.taskforge.handler.JobHandler;
import com.taskforge.handler.JobHandlerRegistry;
import com.taskforge.repository.JobAttemptRepository;
import com.taskforge.repository.JobRepository;
import com.taskforge.security.SecretRedactor;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Central TaskForge Execution Engine.
 * Orchestrates bounded priority queueing, dynamic worker fleet lifecycle,
 * decoupled database transactions, DAG orchestration, crash recovery, and stalled-job watchdog.
 */
@Service
@DependsOn("databaseInstanceGuard")
public class ExecutionEngine {
    private static final Logger log = LoggerFactory.getLogger(ExecutionEngine.class);

    private static final Pattern DEPENDS_ON_PATTERN =
            Pattern.compile("\"dependsOnJobId\"\\s*:\\s*\"([^\"]+)\"");

    private final EngineProperties properties;
    private final JobRepository jobRepository;
    private final JobAttemptRepository attemptRepository;
    private final JobHandlerRegistry handlerRegistry;
    private final JobEventPublisher eventPublisher;
    private final RetryPolicy retryPolicy;
    private final TransactionTemplate transactionTemplate;

    private final ReentrantLock queueAdmissionLock = new ReentrantLock(true);
    private final ReentrantReadWriteLock queueLock = new ReentrantReadWriteLock();
    private final ReentrantReadWriteLock maintenanceLock = new ReentrantReadWriteLock(true);
    private volatile JobQueue queue;

    private final Map<String, WorkerThread> workers = new ConcurrentHashMap<>();
    private final List<String> activeWorkerOrder = new ArrayList<>();
    private final Map<String, WorkerThread> drainingWorkers = new ConcurrentHashMap<>();
    private final Map<String, WorkerContext> workerContexts = new ConcurrentHashMap<>();
    private final AtomicInteger workerSeq = new AtomicInteger(0);

    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final AtomicBoolean isPaused = new AtomicBoolean(false);
    private final AtomicBoolean ecoMode = new AtomicBoolean(true);

    public record ClaimedJob(Job job, String attemptId) {}

    public ExecutionEngine(
            EngineProperties properties,
            JobRepository jobRepository,
            JobAttemptRepository attemptRepository,
            JobHandlerRegistry handlerRegistry,
            JobEventPublisher eventPublisher,
            RetryPolicy retryPolicy,
            PlatformTransactionManager transactionManager
    ) {
        this.properties = properties;
        this.jobRepository = jobRepository;
        this.attemptRepository = attemptRepository;
        this.handlerRegistry = handlerRegistry;
        this.eventPublisher = eventPublisher;
        this.retryPolicy = retryPolicy;
        this.ecoMode.set(properties.isEcoMode());
        this.queue = new JobQueue(properties.getQueueCapacity());
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @PostConstruct
    public synchronized void start() {
        if (!isRunning.get()) {
            log.info("Starting TaskForge Execution Engine with {} workers and queue capacity {}",
                    properties.getWorkerCount(), properties.getQueueCapacity());
            recoverInterruptedJobs();
            isRunning.set(true);
            adjustWorkerCount(properties.getWorkerCount());
        }
    }

    @PreDestroy
    public synchronized void shutdown() {
        if (isRunning.compareAndSet(true, false)) {
            log.info("Shutting down TaskForge Execution Engine (grace period: {}s)...",
                    properties.getDrainTimeoutSeconds());

            for (WorkerThread worker : workers.values()) {
                worker.terminate();
                worker.interrupt();
            }
            for (WorkerThread worker : drainingWorkers.values()) {
                worker.terminate();
                worker.interrupt();
            }

            long deadline = System.currentTimeMillis() + (properties.getDrainTimeoutSeconds() * 1000L);
            for (WorkerThread worker : workers.values()) {
                long waitTime = deadline - System.currentTimeMillis();
                if (waitTime > 0) {
                    try {
                        worker.join(waitTime);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            for (WorkerThread worker : drainingWorkers.values()) {
                long waitTime = deadline - System.currentTimeMillis();
                if (waitTime > 0) {
                    try {
                        worker.join(waitTime);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            workers.clear();
            activeWorkerOrder.clear();
            drainingWorkers.clear();
            workerContexts.clear();
            workerSeq.set(0);
            log.info("Execution Engine shutdown complete.");
        }
    }

    public void enqueue(String jobId) {
        enqueue(jobId, 0);
    }

    public void enqueue(String jobId, int priority) {
        withQueueAdmission(() -> {
            queueLock.readLock().lock();
            try {
                if (!isRunning.get()) {
                    throw new EngineShuttingDownException("Execution Engine is not running or shutting down");
                }
                boolean enqueued = queue.offer(jobId, priority);
                if (!enqueued) {
                    throw new QueueFullException(
                            "Execution queue capacity (" + queue.getCapacity() + ") exceeded. Backpressure applied.",
                            queue.getCapacity());
                }
                return null;
            } finally {
                queueLock.readLock().unlock();
            }
        });
    }

    private boolean offerToCurrentQueue(String jobId, int priority) {
        return withQueueAdmission(() -> {
            queueLock.readLock().lock();
            try {
                return queue.offer(jobId, priority);
            } finally {
                queueLock.readLock().unlock();
            }
        });
    }

    /** Serializes queue capacity checks and additions across all queue producers. */
    public <T> T withQueueAdmission(Supplier<T> action) {
        queueAdmissionLock.lock();
        try {
            return action.get();
        } finally {
            queueAdmissionLock.unlock();
        }
    }

    public boolean removeFromQueue(String jobId) {
        queueLock.readLock().lock();
        try {
            return queue.remove(jobId);
        } finally {
            queueLock.readLock().unlock();
        }
    }

    public void clearQueue() {
        withQueueAdmission(() -> {
            queueLock.readLock().lock();
            try {
                queue.clear();
            } finally {
                queueLock.readLock().unlock();
            }
            return null;
        });
    }

    public synchronized void adjustWorkerCount(int targetCount) {
        targetCount = Math.max(1, Math.min(32, targetCount));
        properties.setWorkerCount(targetCount);

        int currentCount = workers.size();
        if (targetCount > currentCount) {
            int toSpawn = targetCount - currentCount;
            for (int i = 0; i < toSpawn; i++) {
                String workerId = "taskforge-worker-" + workerSeq.getAndIncrement();
                WorkerContext context = new WorkerContext(workerId);
                workerContexts.put(workerId, context);
                WorkerThread thread = new WorkerThread(workerId, context);
                thread.setPriority(workerThreadPriority());
                workers.put(workerId, thread);
                activeWorkerOrder.add(workerId);
                thread.start();
            }
            log.info("Scaled worker pool UP from {} to {}", currentCount, targetCount);
        } else if (targetCount < currentCount) {
            int toRemove = currentCount - targetCount;
            List<WorkerThread> idleToJoin = new ArrayList<>();

            // Prefer retiring idle workers first before draining busy ones
            for (int pass = 0; pass < 2 && toRemove > 0; pass++) {
                boolean targetBusy = (pass == 1);
                for (int idx = activeWorkerOrder.size() - 1; idx >= 0 && toRemove > 0; idx--) {
                    String workerId = activeWorkerOrder.get(idx);
                    WorkerContext ctx = workerContexts.get(workerId);
                    boolean isBusy = ctx != null && ctx.isBusy();
                    if (isBusy != targetBusy) {
                        continue;
                    }
                    activeWorkerOrder.remove(idx);
                    WorkerThread thread = workers.remove(workerId);
                    toRemove--;
                    if (thread != null) {
                        drainingWorkers.put(workerId, thread);
                        thread.terminate();
                        if (!isBusy) {
                            thread.interrupt();
                            idleToJoin.add(thread);
                        }
                        if (!thread.isAlive()) {
                            drainingWorkers.remove(workerId, thread);
                            if (ctx != null) {
                                workerContexts.remove(workerId, ctx);
                            }
                        }
                    }
                }
            }

            for (WorkerThread thread : idleToJoin) {
                try {
                    thread.join(500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                if (!thread.isAlive()) {
                    drainingWorkers.remove(thread.getName(), thread);
                    WorkerContext ctx = workerContexts.get(thread.getName());
                    if (ctx != null) {
                        workerContexts.remove(thread.getName(), ctx);
                    }
                }
            }
            log.info("Scaled worker pool DOWN from {} to {}", currentCount, targetCount);
        }
    }

    public synchronized void updateQueueCapacity(int newCapacity) {
        final int boundedCapacity = Math.max(5, Math.min(1000, newCapacity));
        withQueueAdmission(() -> {
            properties.setQueueCapacity(boundedCapacity);
            queueLock.writeLock().lock();
            try {
                JobQueue oldQueue = this.queue;
                JobQueue newQueue = new JobQueue(boundedCapacity);
                QueuedJobItem item;
                while (newQueue.remainingCapacity() > 0 && (item = oldQueue.pollItem()) != null) {
                    newQueue.offer(item.getJobId(), item.getPriority());
                }
                // Any overflow items remain QUEUED in DB and will be drained as buffer space opens
                oldQueue.clear();
                this.queue = newQueue;
            } finally {
                queueLock.writeLock().unlock();
            }
            return null;
        });
        log.info("Updated queue capacity to {}", boundedCapacity);
    }

    public void setPaused(boolean pause) {
        var lock = maintenanceLock.readLock();
        lock.lock();
        try {
            this.isPaused.set(pause);
        } finally {
            lock.unlock();
        }
        log.info("Engine paused status set to: {}", pause);
    }

    /**
     * Pauses scheduled queue maintenance and holds its write lock until
     * {@link #resumeAfterMaintenance(boolean)} is called.
     */
    public boolean pauseForMaintenance() {
        maintenanceLock.writeLock().lock();
        boolean wasPaused = isPaused.getAndSet(true);
        log.info("Engine paused for maintenance");
        return wasPaused;
    }

    public void resumeAfterMaintenance(boolean wasPaused) {
        try {
            isPaused.set(wasPaused);
            log.info("Engine maintenance pause ended; paused status restored to: {}", wasPaused);
        } finally {
            maintenanceLock.writeLock().unlock();
        }
    }

    public boolean isPaused() {
        return isPaused.get();
    }

    public boolean isEcoMode() {
        return ecoMode.get();
    }

    public synchronized void setEcoMode(boolean enabled) {
        this.ecoMode.set(enabled);
        this.properties.setEcoMode(enabled);
        int priority = workerThreadPriority();
        workers.values().forEach(worker -> worker.setPriority(priority));
        drainingWorkers.values().forEach(worker -> worker.setPriority(priority));
        log.info("Engine Eco-Mode set to: {}", enabled);
    }

    private int workerThreadPriority() {
        return ecoMode.get()
                ? Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1)
                : Thread.NORM_PRIORITY;
    }

    public boolean isRunning() {
        return isRunning.get();
    }

    public JobQueue getQueue() {
        return queue;
    }

    public List<WorkerInfoResponse> getWorkerSnapshots() {
        List<WorkerInfoResponse> list = new ArrayList<>();
        for (WorkerContext ctx : workerContexts.values()) {
            long processed = ctx.getTotalProcessed();
            double avg = processed > 0 ? (double) ctx.getTotalExecutionTimeMs() / processed : 0.0;
            list.add(new WorkerInfoResponse(
                    ctx.getWorkerId(),
                    ctx.isBusy() ? "BUSY" : "IDLE",
                    ctx.getCurrentJobId(),
                    ctx.getCurrentJobName(),
                    ctx.getAttemptNumber(),
                    ctx.getElapsedMs(),
                    ctx.getProgressPercent(),
                    ctx.getCurrentStage(),
                    processed,
                    ctx.getTotalFailed(),
                    Math.round(avg * 10.0) / 10.0
            ));
        }
        list.sort(Comparator.comparingInt(w -> parseWorkerIndex(w.workerId())));
        return list;
    }

    private static int parseWorkerIndex(String workerId) {
        if (workerId == null) return Integer.MAX_VALUE;
        int dash = workerId.lastIndexOf('-');
        if (dash >= 0 && dash + 1 < workerId.length()) {
            try {
                return Integer.parseInt(workerId.substring(dash + 1));
            } catch (NumberFormatException ignored) {
            }
        }
        return Integer.MAX_VALUE;
    }

    public int getActiveWorkerCount() {
        return (int) workerContexts.values().stream().filter(WorkerContext::isBusy).count();
    }

    public boolean interruptJobIfRunning(String jobId) {
        if (jobId == null) return false;
        for (Map.Entry<String, WorkerContext> entry : workerContexts.entrySet()) {
            String workerId = entry.getKey();
            WorkerContext ctx = entry.getValue();
            if (jobId.equals(ctx.getCurrentJobId())) {
                WorkerThread thread = workers.get(workerId);
                if (thread == null) {
                    thread = drainingWorkers.get(workerId);
                }
                if (thread != null && thread.isAlive()) {
                    log.info("Interrupting active worker thread [{}] running cancelled job [{}]", workerId, jobId);
                    thread.interrupt();
                    return true;
                }
            }
        }
        return false;
    }

    // --- Safe Job Claiming & Execution ---

    public ClaimedJob claimJob(String jobId, String workerId) {
        return transactionTemplate.execute(status -> {
            Job job = jobRepository.findById(jobId).orElse(null);
            if (job == null) return null;

            if (job.getStatus() != JobStatus.QUEUED) {
                log.debug("Skipping claim for job {} because status is {}", jobId, job.getStatus());
                return null;
            }

            String parentId = extractDependsOnJobId(job.getPayload());
            if (parentId != null && !parentId.isBlank()) {
                Job parent = jobRepository.findById(parentId).orElse(null);
                if (parent == null) {
                    log.warn("Job {} cannot run: prerequisite job {} does not exist", jobId, parentId);
                    job.markFailed("Prerequisite job " + parentId + " not found", Instant.now());
                    jobRepository.save(job);
                    eventPublisher.publishEvent(job, "JOB_FAILED", "Prerequisite job " + parentId + " not found");
                    cascadeAbortDependents(jobId, "Prerequisite step " + jobId + " failed", JobStatus.FAILED);
                    return null;
                }
                if (parent.getStatus() == JobStatus.FAILED || parent.getStatus() == JobStatus.CANCELLED) {
                    log.warn("Job {} cannot run: prerequisite job {} is {}", jobId, parentId, parent.getStatus());
                    JobStatus targetStatus = parent.getStatus();
                    if (targetStatus == JobStatus.CANCELLED) {
                        String reason = "Prerequisite step " + parentId + " was cancelled";
                        job.markCancelled(reason);
                        jobRepository.save(job);
                        eventPublisher.publishEvent(job, "JOB_CANCELLED", reason);
                    } else {
                        String reason = "Prerequisite step " + parentId + " failed";
                        job.markFailed(reason, Instant.now());
                        jobRepository.save(job);
                        eventPublisher.publishEvent(job, "JOB_FAILED", reason);
                    }
                    cascadeAbortDependents(jobId, "Prerequisite step " + jobId + " is " + targetStatus, targetStatus);
                    return null;
                }
                if (parent.getStatus() != JobStatus.SUCCEEDED) {
                    log.debug("Job {} cannot be claimed yet: waiting on prerequisite job {}", jobId, parentId);
                    return null;
                }
            }

            job.markRunning(workerId, Instant.now());
            jobRepository.save(job);

            JobAttempt attempt = new JobAttempt(jobId, job.getAttemptCount(), workerId, job.getStartedAt());
            attemptRepository.save(attempt);

            eventPublisher.publishEvent(job, "JOB_STARTED", "Execution attempt #" + job.getAttemptCount() + " started by " + workerId);
            return new ClaimedJob(job, attempt.getId());
        });
    }

    public void recordSuccess(String jobId, String attemptId, String workerId, JobExecutionResult result) {
        recordSuccessInternal(jobId, attemptId, workerId, result);
    }

    private JobStatus recordSuccessInternal(String jobId, String attemptId, String workerId, JobExecutionResult result) {
        List<Job> readyToEnqueue = new ArrayList<>();

        JobStatus finalOutcome = transactionTemplate.execute(status -> {
            Job job = jobRepository.findById(jobId).orElse(null);
            JobAttempt attempt = attemptId != null ? attemptRepository.findById(attemptId).orElse(null) : null;
            if (job == null) return null;

            if (job.getStatus() == JobStatus.CANCELLED) {
                if (attempt != null) {
                    attempt.complete("CANCELLED", "Execution cancelled while running", Instant.now());
                    attemptRepository.save(attempt);
                }
                return JobStatus.CANCELLED;
            }
            if (job.getStatus() != JobStatus.RUNNING) {
                log.debug("Skipping success completion for job {} because status is {}", jobId, job.getStatus());
                return job.getStatus();
            }

            Instant now = Instant.now();
            job.markSucceeded(now);
            jobRepository.save(job);

            if (attempt != null) {
                attempt.complete("SUCCEEDED", result != null ? result.output() : null, now);
                attemptRepository.save(attempt);
            }

            eventPublisher.publishEvent(job, "JOB_SUCCEEDED",
                    result != null ? result.message() : "Job completed successfully");

            List<Job> dependentJobs = jobRepository.findDependentJobs(jobId);
            for (Job dep : dependentJobs) {
                if (!jobId.equals(extractDependsOnJobId(dep.getPayload()))) {
                    continue;
                }
                boolean cascadeAborted = (dep.getStatus() == JobStatus.FAILED || dep.getStatus() == JobStatus.CANCELLED)
                        && dep.getLastErrorMessage() != null
                        && (dep.getLastErrorMessage().contains("Dependency failure")
                            || dep.getLastErrorMessage().contains("Prerequisite step")
                            || dep.getLastErrorMessage().contains("Pipeline aborted"));
                if (cascadeAborted) {
                    dep.resetForManualRetry();
                    dep = jobRepository.saveAndFlush(dep);
                    eventPublisher.publishEvent(dep, "JOB_HEALED",
                            "Downstream step healed automatically after prerequisite " + jobId + " succeeded");
                }

                if (dep.getStatus() == JobStatus.QUEUED) {
                    readyToEnqueue.add(dep);
                }
            }
            return JobStatus.SUCCEEDED;
        });

        if (finalOutcome == JobStatus.SUCCEEDED) {
            for (Job dep : readyToEnqueue) {
                try {
                    boolean added = offerToCurrentQueue(dep.getId(), dep.getPriority());
                    if (added) {
                        eventPublisher.publishEvent(dep, "JOB_UNBLOCKED",
                                "Prerequisite step " + jobId + " succeeded; step unblocked and enqueued");
                    }
                } catch (Exception ex) {
                    log.warn("Failed to enqueue dependent job {}: {}", dep.getId(), ex.getMessage());
                }
            }
        }
        return finalOutcome;
    }

    public void recordFailure(String jobId, String attemptId, String workerId, String errorMessage, Throwable error) {
        recordFailureInternal(jobId, attemptId, workerId, errorMessage, error);
    }

    private JobStatus recordFailureInternal(String jobId, String attemptId, String workerId, String errorMessage, Throwable error) {
        return transactionTemplate.execute(status -> {
            Job job = jobRepository.findById(jobId).orElse(null);
            if (job == null) return null;

            JobAttempt attempt = resolveAttempt(jobId, attemptId);

            if (job.getStatus() == JobStatus.CANCELLED) {
                if (attempt != null && "RUNNING".equals(attempt.getOutcome())) {
                    attempt.complete("CANCELLED", "Execution cancelled while running", Instant.now());
                    attemptRepository.save(attempt);
                }
                return JobStatus.CANCELLED;
            }
            if (job.getStatus() != JobStatus.RUNNING) {
                log.debug("Skipping failure record for job {} because status is already {}", jobId, job.getStatus());
                return null;
            }

            Instant now = Instant.now();
            String safeErrorMessage = SecretRedactor.redactText(errorMessage);
            if (attempt != null) {
                attempt.complete("FAILED", safeErrorMessage, now);
                attemptRepository.save(attempt);
            }

            if (job.getAttemptCount() < job.getMaxAttempts()) {
                Instant nextRetryAt = retryPolicy.calculateNextRetryTime(
                        job.getAttemptCount(),
                        properties.getBaseBackoffMs(),
                        properties.getMaxBackoffMs(),
                        properties.getJitterFactor()
                );
                job.markRetryWait(safeErrorMessage, nextRetryAt);
                jobRepository.save(job);

                long delaySec = Math.max(1, Duration.between(now, nextRetryAt).toSeconds());
                eventPublisher.publishEvent(job, "RETRY_SCHEDULED",
                        String.format("Attempt #%d failed (%s). Retry #%d scheduled in %ds",
                                job.getAttemptCount(), safeErrorMessage, job.getAttemptCount() + 1, delaySec));
                return JobStatus.RETRY_WAIT;
            } else {
                job.markFailed(safeErrorMessage, now);
                jobRepository.save(job);

                eventPublisher.publishEvent(job, "JOB_FAILED",
                        String.format("Execution failed permanently after %d attempts: %s",
                                job.getAttemptCount(), safeErrorMessage));

                cascadeAbortDependents(jobId,
                        "Dependency failure: Prerequisite step " + jobId + " failed permanently",
                        JobStatus.FAILED);
                return JobStatus.FAILED;
            }
        });
    }

    private JobAttempt resolveAttempt(String jobId, String attemptId) {
        if (attemptId != null) {
            return attemptRepository.findById(attemptId).orElse(null);
        }
        return attemptRepository.findByJobIdOrderByAttemptNumberAsc(jobId).stream()
                .filter(a -> "RUNNING".equals(a.getOutcome()))
                .reduce((first, second) -> second)
                .orElse(null);
    }

    public void cascadeAbortDependents(String parentJobId, String reason, JobStatus targetStatus) {
        cascadeAbortDependents(parentJobId, reason, targetStatus, new HashSet<>());
    }

    private void cascadeAbortDependents(String parentJobId, String reason, JobStatus targetStatus, Set<String> visited) {
        if (parentJobId == null || parentJobId.isBlank() || !visited.add(parentJobId)) {
            return;
        }
        List<Job> dependents = jobRepository.findDependentJobs(parentJobId);
        Instant now = Instant.now();
        List<String> abortedIds = new ArrayList<>();
        for (Job dep : dependents) {
            if (!parentJobId.equals(extractDependsOnJobId(dep.getPayload()))) {
                continue;
            }
            if (!dep.getStatus().isTerminal()) {
                if (targetStatus == JobStatus.CANCELLED) {
                    dep.markCancelled(reason);
                    jobRepository.save(dep);
                    eventPublisher.publishEvent(dep, "JOB_CANCELLED", reason);
                } else {
                    dep.markFailed(reason, now);
                    jobRepository.save(dep);
                    eventPublisher.publishEvent(dep, "JOB_FAILED", reason);
                }
                abortedIds.add(dep.getId());

                cascadeAbortDependents(dep.getId(),
                        "Pipeline aborted: Prerequisite step " + dep.getId() + " is " + targetStatus,
                        targetStatus,
                        visited);
            }
        }

        if (!abortedIds.isEmpty()) {
            Runnable postCommitCleanup = () -> {
                for (String id : abortedIds) {
                    removeFromQueue(id);
                    interruptJobIfRunning(id);
                }
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()
                    && TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        postCommitCleanup.run();
                    }
                });
            } else {
                postCommitCleanup.run();
            }
        }
    }

    public boolean isJobReadyToRun(Job job) {
        if (job == null) return false;
        String parentId = extractDependsOnJobId(job.getPayload());
        if (parentId == null || parentId.isBlank()) {
            return true;
        }
        Job parent = jobRepository.findById(parentId).orElse(null);
        if (parent == null) {
            log.warn("Job {} references non-existent prerequisite job {}", job.getId(), parentId);
            String reason = "Prerequisite job " + parentId + " not found";
            job.markFailed(reason, Instant.now());
            jobRepository.save(job);
            eventPublisher.publishEvent(job, "JOB_FAILED", reason);
            cascadeAbortDependents(job.getId(), "Prerequisite step " + job.getId() + " failed (parent missing)", JobStatus.FAILED);
            return false;
        }
        if (parent.getStatus() == JobStatus.FAILED || parent.getStatus() == JobStatus.CANCELLED) {
            JobStatus targetStatus = parent.getStatus();
            if (targetStatus == JobStatus.CANCELLED) {
                String reason = "Prerequisite step " + parentId + " was cancelled";
                job.markCancelled(reason);
                jobRepository.save(job);
                eventPublisher.publishEvent(job, "JOB_CANCELLED", reason);
            } else {
                String reason = "Prerequisite step " + parentId + " failed";
                job.markFailed(reason, Instant.now());
                jobRepository.save(job);
                eventPublisher.publishEvent(job, "JOB_FAILED", reason);
            }
            cascadeAbortDependents(job.getId(), "Prerequisite step " + job.getId() + " is " + targetStatus, targetStatus);
            return false;
        }
        return parent.getStatus() == JobStatus.SUCCEEDED;
    }

    public String extractDependsOnJobId(String payload) {
        if (payload == null || payload.isBlank()) return null;
        Matcher matcher = DEPENDS_ON_PATTERN.matcher(payload);
        if (matcher.find()) {
            String id = matcher.group(1).trim();
            return id.isEmpty() ? null : id;
        }
        return null;
    }

    public void resetWorkerContexts() {
        for (WorkerContext ctx : workerContexts.values()) {
            ctx.reset();
        }
    }

    @Scheduled(fixedRate = 10000)
    public void watchdogCheckStalledJobs() {
        if (!isRunning.get()) return;

        int timeoutMinutes = Math.max(1, properties.getStaleJobTimeoutMinutes());
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(timeoutMinutes));

        List<Job> stalledJobs = jobRepository.findByStatusAndStartedAtBefore(JobStatus.RUNNING, cutoff);
        for (Job job : stalledJobs) {
            try {
                log.warn("Stall watchdog detected job [{}]: running since {}", job.getId(), job.getStartedAt());
                JobStatus newStatus = recordFailureInternal(
                        job.getId(),
                        null,
                        job.getWorkerId(),
                        "Execution exceeded configured stale-job timeout (" + timeoutMinutes + "m). Terminated by watchdog.",
                        null
                );
                if (newStatus != null && newStatus != JobStatus.CANCELLED) {
                    interruptJobIfRunning(job.getId());
                    eventPublisher.publishEvent(
                            job.getId(),
                            job.getName(),
                            "JOB_STALLED",
                            newStatus,
                            "Watchdog detected execution timeout (> " + timeoutMinutes + "m). Interrupted and marked for recovery.",
                            job.getWorkerId()
                    );
                }
            } catch (Exception ex) {
                log.debug("Watchdog skipped stalled job {} due to concurrent update: {}", job.getId(), ex.getMessage());
            }
        }
    }

    @Scheduled(fixedDelay = 500)
    public void processScheduledRetries() {
        var lock = maintenanceLock.readLock();
        lock.lock();
        try {
            processScheduledRetriesWhileLocked();
        } finally {
            lock.unlock();
        }
    }

    private void processScheduledRetriesWhileLocked() {
        if (!isRunning.get() || isPaused.get()) return;

        List<Job> readyJobs = jobRepository.findReadyRetries(Instant.now());

        for (Job job : readyJobs) {
            if (!isRunning.get() || isPaused.get()) break;
            try {
                requeueRetryJob(job.getId());
            } catch (Exception ex) {
                log.error("Error requeuing retry job {}: {}", job.getId(), ex.getMessage());
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void drainPendingDbJobs() {
        var lock = maintenanceLock.readLock();
        lock.lock();
        try {
            drainPendingDbJobsWhileLocked();
        } finally {
            lock.unlock();
        }
    }

    private void drainPendingDbJobsWhileLocked() {
        if (!isRunning.get() || isPaused.get()) return;
        if (queue.remainingCapacity() <= 0) return;

        int pageNum = 0;
        final int pageSize = 50;
        final int maxSafetyPages = 10_000;
        Map<String, Job> parentCache = new HashMap<>();
        Set<String> seenIds = new HashSet<>();

        while (queue.remainingCapacity() > 0 && pageNum < maxSafetyPages) {
            if (!isRunning.get() || isPaused.get()) return;
            Pageable page = PageRequest.of(pageNum, pageSize);
            List<Job> queued = jobRepository.findByStatusOrderByPriorityDescCreatedAtAsc(JobStatus.QUEUED, page);
            if (queued.isEmpty()) break;

            for (Job candidate : queued) {
                if (!isRunning.get() || isPaused.get()) return;
                if (queue.remainingCapacity() <= 0) break;
                if (!seenIds.add(candidate.getId())) continue;
                if (queue.contains(candidate.getId())) continue;

                String parentId = extractDependsOnJobId(candidate.getPayload());
                if (parentId != null && !parentId.isBlank()) {
                    Job parent = parentCache.computeIfAbsent(parentId, id -> jobRepository.findById(id).orElse(null));
                    if (parent != null && !parent.getStatus().isTerminal()) {
                        // Prerequisite still active; avoid opening REQUIRES_NEW tx churn every second
                        continue;
                    }
                }

                if (checkAndResolveReadiness(candidate.getId())) {
                    boolean added = offerToCurrentQueue(candidate.getId(), candidate.getPriority());
                    if (!added) return;
                }
            }

            if (queued.size() < pageSize) break;
            pageNum++;
        }
    }

    private boolean checkAndResolveReadiness(String jobId) {
        Boolean ready = transactionTemplate.execute(status -> {
            Job fresh = jobRepository.findById(jobId).orElse(null);
            if (fresh == null || fresh.getStatus() != JobStatus.QUEUED) return false;
            return isJobReadyToRun(fresh);
        });
        return Boolean.TRUE.equals(ready);
    }

    public void requeueRetryJob(String jobId) {
        Job requeued = transactionTemplate.execute(status -> {
            Job job = jobRepository.findById(jobId).orElse(null);
            if (job == null || job.getStatus() != JobStatus.RETRY_WAIT) return null;

            job.markRequeued();
            return jobRepository.save(job);
        });

        if (requeued != null) {
            boolean ready = checkAndResolveReadiness(requeued.getId());
            if (!ready) return;

            boolean enqueued = offerToCurrentQueue(jobId, requeued.getPriority());
            if (enqueued) {
                eventPublisher.publishEvent(requeued, "JOB_REQUEUED",
                        "Backoff delay elapsed. Re-entered queue for attempt #" + (requeued.getAttemptCount() + 1));
            } else {
                eventPublisher.publishEvent(requeued, "JOB_REQUEUED",
                        "Backoff delay elapsed. Waiting for queue buffer capacity.");
            }
        }
    }

    public void recoverInterruptedJobs() {
        transactionTemplate.executeWithoutResult(status -> {
            List<Job> interruptedJobs = jobRepository.findByStatus(JobStatus.RUNNING);
            if (interruptedJobs.isEmpty()) return;

            log.warn("Found {} interrupted jobs from previous shutdown. Initiating recovery...", interruptedJobs.size());
            Instant now = Instant.now();
            for (Job job : interruptedJobs) {
                String errorMsg = "Application restarted while job was in RUNNING state on worker: " + job.getWorkerId();
                List<JobAttempt> runningAttempts = attemptRepository.findByJobIdOrderByAttemptNumberAsc(job.getId());
                for (JobAttempt att : runningAttempts) {
                    if ("RUNNING".equals(att.getOutcome())) {
                        att.completeInterrupted(errorMsg, now);
                        attemptRepository.save(att);
                    }
                }
                if (job.getAttemptCount() < job.getMaxAttempts()) {
                    Instant nextRetry = now.plus(Duration.ofSeconds(2));
                    job.markInterruptedForRetry(errorMsg, nextRetry);
                    jobRepository.save(job);
                    eventPublisher.publishEvent(job, "RECOVERED_RETRY", errorMsg + ". Scheduled for recovery retry.");
                } else {
                    job.markInterruptedFailed(errorMsg + ". Maximum attempts exhausted.", now);
                    jobRepository.save(job);
                    eventPublisher.publishEvent(job, "RECOVERED_FAILED", errorMsg + ". Max attempts reached.");
                    cascadeAbortDependents(job.getId(),
                            "Dependency failure: Prerequisite step " + job.getId() + " failed during crash recovery",
                            JobStatus.FAILED);
                }
            }
        });
    }

    // --- Worker Thread Implementation ---

    private class WorkerThread extends Thread {
        private final String workerId;
        private final WorkerContext context;
        private final AtomicBoolean active = new AtomicBoolean(true);

        public WorkerThread(String workerId, WorkerContext context) {
            super(workerId);
            this.workerId = workerId;
            this.context = context;
        }

        public void terminate() {
            active.set(false);
        }

        @Override
        public void run() {
            try {
                while (isRunning.get() && active.get()) {
                    if (isPaused.get()) {
                        try {
                            Thread.sleep(properties.getPollIntervalMs());
                        } catch (InterruptedException e) {
                            if (!active.get() || !isRunning.get()) break;
                        }
                        continue;
                    }

                    QueuedJobItem item = null;
                    try {
                        item = queue.pollItem(Duration.ofMillis(properties.getPollIntervalMs()));
                    } catch (InterruptedException e) {
                        if (!active.get() || !isRunning.get()) break;
                    }

                    if (item != null) {
                        if (!isRunning.get() || !active.get()) {
                            offerToCurrentQueue(item.getJobId(), item.getPriority());
                            break;
                        }
                        if (isPaused.get()) {
                            // Preserve original priority if engine paused while polling
                            offerToCurrentQueue(item.getJobId(), item.getPriority());
                            try {
                                Thread.sleep(properties.getPollIntervalMs());
                            } catch (InterruptedException e) {
                                if (!active.get() || !isRunning.get()) break;
                            }
                            continue;
                        }
                        processJob(item.getJobId());
                    } else if (ecoMode.get()) {
                        try {
                            Thread.sleep(15);
                        } catch (InterruptedException e) {
                            if (!active.get() || !isRunning.get()) break;
                        }
                    }
                }
            } finally {
                context.setIdle();
                workerContexts.remove(workerId, context);
                drainingWorkers.remove(workerId, this);
            }
        }

        private void processJob(String jobId) {
            ClaimedJob claim;
            try {
                claim = claimJob(jobId, workerId);
            } catch (Exception ex) {
                log.debug("Job {} could not be claimed by {} (concurrent transition): {}", jobId, workerId, ex.getMessage());
                return;
            }

            if (claim == null) {
                return;
            }

            Job job = claim.job();
            context.setBusy(job.getId(), job.getName(), job.getAttemptCount());

            long startNanos = System.nanoTime();
            boolean success = false;
            boolean cancelled = false;
            try {
                JobHandler handler = handlerRegistry.getHandler(job.getJobType());
                JobExecutionResult result = handler.execute(job, workerId, (percent, stage) -> {
                    context.updateProgress(percent, stage);
                    eventPublisher.publishProgress(job.getId(), workerId, percent, stage);
                });

                if (result != null && result.success()) {
                    JobStatus outcome = recordSuccessInternal(job.getId(), claim.attemptId(), workerId, result);
                    if (outcome == JobStatus.SUCCEEDED) {
                        success = true;
                    } else if (outcome == JobStatus.CANCELLED) {
                        cancelled = true;
                    }
                } else {
                    String err = (result != null && result.errorMessage() != null)
                            ? result.errorMessage()
                            : "Handler reported failure";
                    JobStatus outcome = safeRecordFailure(job.getId(), claim.attemptId(), workerId, err, null);
                    if (outcome == JobStatus.CANCELLED) {
                        cancelled = true;
                    }
                }
            } catch (InterruptedException ie) {
                JobStatus outcome = safeRecordFailure(job.getId(), claim.attemptId(), workerId, "Interrupted: " + ie.getMessage(), ie);
                if (outcome == JobStatus.CANCELLED) {
                    cancelled = true;
                }
                if (!isRunning.get() || !active.get()) {
                    Thread.currentThread().interrupt();
                }
            } catch (Throwable t) {
                log.warn("Worker {} caught unhandled exception during job {}: {}", workerId, job.getId(), t.getMessage());
                JobStatus outcome = safeRecordFailure(job.getId(), claim.attemptId(), workerId,
                        "Unhandled " + t.getClass().getSimpleName() + ": " + t.getMessage(), t);
                if (outcome == JobStatus.CANCELLED) {
                    cancelled = true;
                }
            } finally {
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
                context.recordJobFinished(success, cancelled, durationMs);
                context.setIdle();
            }
        }

        private JobStatus safeRecordFailure(String jobId, String attemptId, String workerId, String errorMessage, Throwable error) {
            boolean wasInterrupted = Thread.interrupted();
            try {
                try {
                    return recordFailureInternal(jobId, attemptId, workerId, errorMessage, error);
                } catch (OptimisticLockingFailureException conflict) {
                    return recordFailureInternal(jobId, attemptId, workerId, errorMessage, error);
                }
            } catch (Throwable ex) {
                log.warn("Worker {} failed to persist failure outcome for job {}: {}", workerId, jobId, ex.getMessage());
                return null;
            } finally {
                if (wasInterrupted && (!isRunning.get() || !active.get())) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
