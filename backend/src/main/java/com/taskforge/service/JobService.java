package com.taskforge.service;

import com.taskforge.domain.Job;
import com.taskforge.domain.JobStatus;
import com.taskforge.domain.JobType;
import com.taskforge.dto.request.BatchJobRequest;
import com.taskforge.dto.request.CreateJobRequest;
import com.taskforge.dto.response.BatchJobResponse;
import com.taskforge.dto.response.JobAttemptResponse;
import com.taskforge.dto.response.JobDagResponse;
import com.taskforge.dto.response.JobEventResponse;
import com.taskforge.dto.response.JobResponse;
import com.taskforge.engine.ExecutionEngine;
import com.taskforge.event.JobEventPublisher;
import com.taskforge.event.SseEventBroadcaster;
import com.taskforge.exception.EngineShuttingDownException;
import com.taskforge.exception.InvalidStateTransitionException;
import com.taskforge.exception.JobNotFoundException;
import com.taskforge.exception.QueueFullException;
import com.taskforge.repository.JobAttemptRepository;
import com.taskforge.repository.JobEventRepository;
import com.taskforge.repository.JobRepository;
import com.taskforge.security.SecretRedactor;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class JobService {
    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private final JobRepository jobRepository;
    private final JobAttemptRepository attemptRepository;
    private final JobEventRepository eventRepository;
    private final ExecutionEngine executionEngine;
    private final JobEventPublisher eventPublisher;
    private final SseEventBroadcaster sseBroadcaster;
    private final TransactionTemplate transactionTemplate;

    public JobService(
            JobRepository jobRepository,
            JobAttemptRepository attemptRepository,
            JobEventRepository eventRepository,
            ExecutionEngine executionEngine,
            JobEventPublisher eventPublisher,
            SseEventBroadcaster sseBroadcaster,
            PlatformTransactionManager transactionManager
    ) {
        this.jobRepository = jobRepository;
        this.attemptRepository = attemptRepository;
        this.eventRepository = eventRepository;
        this.executionEngine = executionEngine;
        this.eventPublisher = eventPublisher;
        this.sseBroadcaster = sseBroadcaster;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private record CreatedJobOutcome(JobResponse response, boolean shouldEnqueue) {}

    public JobResponse createJob(CreateJobRequest request) {
        String cleanKey = (request.idempotencyKey() != null && !request.idempotencyKey().isBlank())
                ? request.idempotencyKey().trim()
                : null;

        CreatedJobOutcome outcome;
        try {
            outcome = transactionTemplate.execute(status -> {
                if (cleanKey != null) {
                    java.util.Optional<Job> existing = jobRepository.findByIdempotencyKey(cleanKey);
                    if (existing.isPresent()) {
                        Job dup = existing.get();
                        log.info("Job creation deduplicated via idempotency key [{}], returning existing job [{}]", cleanKey, dup.getId());
                        eventPublisher.publishEvent(dup, "JOB_DEDUPLICATED", "Submission deduplicated via idempotency key: " + cleanKey);
                        return new CreatedJobOutcome(JobResponse.fromEntity(dup), false);
                    }
                }

                if (!executionEngine.isRunning()) {
                    throw new EngineShuttingDownException("Execution Engine is not running or shutting down");
                }

                boolean isDelayed = request.resolvedDelaySeconds() > 0;
                String sanitizedPayload = SecretRedactor.redactPayload(request.payload());
                String parentId = executionEngine.extractDependsOnJobId(sanitizedPayload);
                boolean hasParent = (parentId != null && !parentId.isBlank());
                if (!isDelayed && !hasParent && executionEngine.getQueue().isFull()) {
                    int cap = executionEngine.getQueue().getCapacity();
                    throw new QueueFullException(
                            "Execution queue capacity (" + cap + ") exceeded. Backpressure applied.", cap);
                }

                Job job = new Job(
                        request.name(),
                        request.jobType(),
                        request.resolvedPriority(),
                        sanitizedPayload,
                        request.resolvedMaxAttempts(),
                        cleanKey
                );

                if (isDelayed) {
                    job.setStatus(JobStatus.RETRY_WAIT);
                    job.setScheduledExecutionAt(Instant.now().plusSeconds(request.resolvedDelaySeconds()));
                }

                job = jobRepository.saveAndFlush(job);

                if (isDelayed) {
                    eventPublisher.publishEvent(job, "JOB_SCHEDULED",
                            String.format("Job scheduled for delayed execution in %ds", request.resolvedDelaySeconds()));
                    return new CreatedJobOutcome(JobResponse.fromEntity(job), false);
                } else {
                    eventPublisher.publishEvent(job, "JOB_SUBMITTED", "Job created and submitted to queue");
                    return new CreatedJobOutcome(JobResponse.fromEntity(job), true);
                }
            });
        } catch (DataIntegrityViolationException ex) {
            if (cleanKey == null) {
                throw ex;
            }
            JobResponse deduplicated = transactionTemplate.execute(status -> {
                Job existing = jobRepository.findByIdempotencyKey(cleanKey)
                        .orElseThrow(() -> ex);
                log.info("Concurrent idempotency collision resolved for key [{}], returning job [{}]", cleanKey, existing.getId());
                eventPublisher.publishEvent(existing, "JOB_DEDUPLICATED", "Concurrent submission deduplicated via idempotency key: " + cleanKey);
                return JobResponse.fromEntity(existing);
            });
            return deduplicated;
        }

        if (outcome != null && outcome.shouldEnqueue()) {
            final String jobId = outcome.response().id();
            final int priority = outcome.response().priority();
            Boolean ready = transactionTemplate.execute(status -> {
                Job persisted = jobRepository.findById(jobId).orElse(null);
                return persisted != null
                        && persisted.getStatus() == JobStatus.QUEUED
                        && executionEngine.isJobReadyToRun(persisted);
            });
            if (Boolean.TRUE.equals(ready)) {
                try {
                    executionEngine.enqueue(jobId, priority);
                } catch (QueueFullException qfe) {
                    log.warn("Job {} persisted but rejected from immediate queue buffer (queue full)", jobId);
                }
            }
        }

        return outcome != null ? outcome.response() : null;
    }

    @Transactional
    public BatchJobResponse createBatch(BatchJobRequest request) {
        if (!executionEngine.isRunning()) {
            throw new EngineShuttingDownException("Execution Engine is not running or shutting down");
        }

        int count = request.count();
        List<String> ids = new ArrayList<>(count);
        List<String> toEnqueue = new ArrayList<>(count);
        final int batchPriority = request.priority() != null ? request.priority() : 0;

        JobType[] sampleTypes = JobType.values();
        String previousJobId = null;

        for (int i = 1; i <= count; i++) {
            JobType type = request.jobType() != null ? request.jobType() : sampleTypes[i % sampleTypes.length];
            String name = request.resolvedIsSequential()
                    ? String.format(Locale.ROOT, "%s-step%02d [%s]", request.resolvedPrefix(), i, type)
                    : String.format(Locale.ROOT, "%s-%03d [%s]", request.resolvedPrefix(), i, type);

            String payload;
            if (request.resolvedIsSequential() && previousJobId != null) {
                payload = String.format(Locale.ROOT,
                        "{\"pipelineStep\":%d,\"dependsOnJobId\":\"%s\",\"durationMs\":%d,\"failureRate\":%.2f}",
                        i, previousJobId, request.resolvedDurationMs(), request.resolvedFailureRate());
            } else {
                payload = (request.payload() != null && !request.payload().isBlank())
                        ? SecretRedactor.redactPayload(request.payload())
                        : String.format(Locale.ROOT,
                                "{\"batchIndex\":%d,\"durationMs\":%d,\"failureRate\":%.2f}",
                                i, request.resolvedDurationMs(), request.resolvedFailureRate());
            }

            Job job = new Job(
                    name,
                    type,
                    batchPriority,
                    payload,
                    request.resolvedMaxAttempts()
            );
            job = jobRepository.save(job);
            ids.add(job.getId());

            // For sequential pipelines, only enqueue step 1 initially;
            // subsequent steps trigger automatically as prerequisites complete.
            if (!request.resolvedIsSequential() || i == 1) {
                toEnqueue.add(job.getId());
            }

            previousJobId = job.getId();
            eventPublisher.publishEvent(job, "JOB_SUBMITTED",
                    request.resolvedIsSequential()
                            ? "Workflow pipeline step #" + i + (i > 1 ? " queued awaiting parent step" : " queued ready for execution")
                            : "Batch job item #" + i + " submitted");
        }

        int remainingCap = Math.max(0, executionEngine.getQueue().remainingCapacity());
        int enqueuedImmediate = Math.min(toEnqueue.size(), remainingCap);
        int backpressuredCount = toEnqueue.size() - enqueuedImmediate;

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    for (String id : toEnqueue) {
                        try {
                            executionEngine.enqueue(id, batchPriority);
                        } catch (QueueFullException qfe) {
                            log.debug("Queue capacity reached during batch ingress; remaining tasks buffered for periodic drain.");
                            break;
                        }
                    }
                }
            });
        } else {
            backpressuredCount = 0;
            enqueuedImmediate = 0;
            for (int idx = 0; idx < toEnqueue.size(); idx++) {
                try {
                    executionEngine.enqueue(toEnqueue.get(idx), batchPriority);
                    enqueuedImmediate++;
                } catch (QueueFullException qfe) {
                    backpressuredCount = toEnqueue.size() - idx;
                    break;
                }
            }
        }

        String msg = request.resolvedIsSequential()
                ? String.format(Locale.ROOT, "Submitted sequential workflow pipeline with %d steps", count)
                : String.format(Locale.ROOT, "Submitted %d jobs (%d enqueued immediately, %d buffered/backpressured)",
                        count, enqueuedImmediate, backpressuredCount);
        return new BatchJobResponse(count, backpressuredCount, ids, msg);
    }

    private static final java.util.regex.Pattern PIPELINE_STEP_PATTERN =
            java.util.regex.Pattern.compile("\"pipelineStep\"\\s*:\\s*(\\d+)");

    private Integer extractPipelineStep(String payload) {
        if (payload == null || payload.isBlank()) return null;
        java.util.regex.Matcher m = PIPELINE_STEP_PATTERN.matcher(payload);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    @Transactional(readOnly = true)
    public JobDagResponse getJobDag(String id) {
        Job job = jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
        String parentId = executionEngine.extractDependsOnJobId(job.getPayload());
        Job parent = (parentId != null && !parentId.isBlank()) ? jobRepository.findById(parentId).orElse(null) : null;
        List<Job> dependents = jobRepository.findDependentJobs(id).stream()
                .filter(dep -> id.equals(executionEngine.extractDependsOnJobId(dep.getPayload())))
                .toList();
        Integer pipelineStep = extractPipelineStep(job.getPayload());

        return new JobDagResponse(
                JobResponse.fromEntity(job),
                parent != null ? JobResponse.fromEntity(parent) : null,
                dependents.stream().map(JobResponse::fromEntity).toList(),
                pipelineStep
        );
    }

    @Transactional(readOnly = true)
    public JobResponse getJob(String id) {
        Job job = jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
        return JobResponse.fromEntity(job);
    }

    @Transactional(readOnly = true)
    public Page<JobResponse> listJobs(JobStatus status, JobType jobType, String query, Pageable pageable) {
        Specification<Job> spec = (root, criteriaQuery, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (jobType != null) {
                predicates.add(cb.equal(root.get("jobType"), jobType));
            }
            if (query != null && !query.isBlank()) {
                String pattern = "%" + query.trim().toLowerCase(Locale.ROOT) + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("name")), pattern),
                        cb.like(cb.lower(root.get("id")), pattern)
                ));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
        return jobRepository.findAll(spec, pageable).map(JobResponse::fromEntity);
    }

    @Transactional(readOnly = true)
    public List<JobAttemptResponse> getAttempts(String jobId) {
        if (!jobRepository.existsById(jobId)) {
            throw new JobNotFoundException(jobId);
        }
        return attemptRepository.findByJobIdOrderByAttemptNumberAsc(jobId).stream()
                .map(JobAttemptResponse::fromEntity)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<JobEventResponse> getEvents(String jobId) {
        if (!jobRepository.existsById(jobId)) {
            throw new JobNotFoundException(jobId);
        }
        return eventRepository.findByJobIdOrderByCreatedAtDesc(jobId).stream()
                .map(JobEventResponse::fromEntity)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<JobEventResponse> getRecentEvents() {
        return eventRepository.findTop50ByOrderByCreatedAtDesc().stream()
                .map(JobEventResponse::fromEntity)
                .toList();
    }

    @Transactional
    public JobResponse cancelJob(String id) {
        Job job = jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
        if (job.getStatus().isTerminal()) {
            throw new InvalidStateTransitionException(
                    "Cannot cancel job " + id + " because it is already terminal: " + job.getStatus());
        }

        job.markCancelled();
        jobRepository.save(job);
        executionEngine.getQueue().remove(id);
        boolean interrupted = executionEngine.interruptJobIfRunning(id);

        eventPublisher.publishEvent(job, "JOB_CANCELLED",
                interrupted ? "Job cancelled by operator request; active worker thread interrupted"
                            : "Job cancelled by operator request");

        // Transitive DAG Cancellation: Abort all downstream dependent jobs recursively
        executionEngine.cascadeAbortDependents(id,
                "Pipeline aborted: Prerequisite step " + id + " was cancelled by operator",
                JobStatus.CANCELLED);

        return JobResponse.fromEntity(job);
    }

    @Transactional
    public JobResponse retryJob(String id) {
        Job job = jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
        if (job.getStatus() != JobStatus.FAILED && job.getStatus() != JobStatus.CANCELLED) {
            throw new InvalidStateTransitionException(
                    "Only FAILED or CANCELLED jobs can be manually retried. Current status: " + job.getStatus());
        }

        job.resetForManualRetry();
        jobRepository.save(job);

        eventPublisher.publishEvent(job, "JOB_MANUAL_RETRY", "Manual retry initiated by operator");

        final String jobId = job.getId();
        final int priority = job.getPriority();
        final boolean isReady = executionEngine.isJobReadyToRun(job);

        if (isReady) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            executionEngine.enqueue(jobId, priority);
                        } catch (QueueFullException qfe) {
                            log.warn("Job {} reset for retry but queue buffer full; drain will pick it up", jobId);
                        }
                    }
                });
            } else {
                try {
                    executionEngine.enqueue(jobId, priority);
                } catch (QueueFullException qfe) {
                    log.warn("Job {} reset for retry but queue buffer full; drain will pick it up", jobId);
                }
            }
        }

        return JobResponse.fromEntity(job);
    }

    @Transactional(readOnly = true)
    public Page<JobResponse> getDlq(Pageable pageable) {
        return jobRepository.findByStatus(JobStatus.FAILED, pageable).map(JobResponse::fromEntity);
    }

    @Transactional
    public int replayDlq() {
        List<Job> failedJobs = jobRepository.findByStatus(JobStatus.FAILED);
        if (failedJobs.isEmpty()) {
            return 0;
        }

        List<Job> toReplay = new ArrayList<>(failedJobs);
        List<Job> readyToEnqueue = new ArrayList<>();
        for (Job job : toReplay) {
            job.resetForManualRetry();
            jobRepository.save(job);
            eventPublisher.publishEvent(job, "JOB_REPLAYED_DLQ", "Job replayed from Dead Letter Queue");
            if (executionEngine.isJobReadyToRun(job)) {
                readyToEnqueue.add(job);
            }
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    for (Job job : readyToEnqueue) {
                        try {
                            executionEngine.enqueue(job.getId(), job.getPriority());
                        } catch (QueueFullException ignored) {}
                    }
                }
            });
        } else {
            for (Job job : readyToEnqueue) {
                try {
                    executionEngine.enqueue(job.getId(), job.getPriority());
                } catch (QueueFullException ignored) {}
            }
        }
        return toReplay.size();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> exportDiagnostics() {
        long totalMem = Runtime.getRuntime().totalMemory();
        long freeMem = Runtime.getRuntime().freeMemory();
        long maxMem = Runtime.getRuntime().maxMemory();

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("exportedAt", Instant.now().toString());
        report.put("system", Map.of(
                "availableProcessors", Runtime.getRuntime().availableProcessors(),
                "jvmUsedMemoryMb", (totalMem - freeMem) / (1024 * 1024),
                "jvmMaxMemoryMb", maxMem / (1024 * 1024),
                "ecoMode", executionEngine.isEcoMode()
        ));
        report.put("engine", Map.of(
                "isRunning", executionEngine.isRunning(),
                "isPaused", executionEngine.isPaused(),
                "queueSize", executionEngine.getQueue().size(),
                "queueCapacity", executionEngine.getQueue().getCapacity(),
                "activeWorkers", executionEngine.getActiveWorkerCount(),
                "connectedSseClients", sseBroadcaster.getConnectedClientsCount()
        ));
        report.put("statusCounts", Map.of(
                "total", jobRepository.count(),
                "queued", jobRepository.countByStatus(JobStatus.QUEUED),
                "running", jobRepository.countByStatus(JobStatus.RUNNING),
                "retryWait", jobRepository.countByStatus(JobStatus.RETRY_WAIT),
                "succeeded", jobRepository.countByStatus(JobStatus.SUCCEEDED),
                "failed", jobRepository.countByStatus(JobStatus.FAILED),
                "cancelled", jobRepository.countByStatus(JobStatus.CANCELLED)
        ));

        List<Job> allJobs = jobRepository.findAll();
        List<Map<String, Object>> exportedJobs = new ArrayList<>();
        for (Job job : allJobs) {
            Map<String, Object> jobData = new LinkedHashMap<>();
            jobData.put("job", JobResponse.fromEntity(job));
            jobData.put("attempts", attemptRepository.findByJobIdOrderByAttemptNumberAsc(job.getId()).stream()
                    .map(JobAttemptResponse::fromEntity)
                    .toList());
            jobData.put("events", eventRepository.findByJobIdOrderByCreatedAtAsc(job.getId()).stream()
                    .map(JobEventResponse::fromEntity)
                    .toList());
            exportedJobs.add(jobData);
        }
        report.put("jobs", exportedJobs);

        return report;
    }

    @Transactional
    public int cancelAllPending() {
        List<Job> pending = jobRepository.findByStatusIn(List.of(JobStatus.QUEUED, JobStatus.RETRY_WAIT));
        for (Job job : pending) {
            job.markCancelled();
            jobRepository.save(job);
            executionEngine.getQueue().remove(job.getId());
            eventPublisher.publishEvent(job, "JOB_CANCELLED", "Cancelled via operator bulk cancellation");
        }
        return pending.size();
    }

    @Transactional
    public int purgeTerminalJobs() {
        List<Job> terminal = jobRepository.findByStatusIn(List.of(JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED));
        if (terminal.isEmpty()) return 0;
        jobRepository.deleteAllInBatch(terminal);
        return terminal.size();
    }

    @Transactional
    public void clearAllData() {
        log.warn("Clearing all demo data from database and in-memory queue");
        executionEngine.getQueue().clear();
        executionEngine.resetWorkerContexts();
        attemptRepository.deleteAllInBatch();
        eventRepository.deleteAllInBatch();
        jobRepository.deleteAllInBatch();
    }
}
