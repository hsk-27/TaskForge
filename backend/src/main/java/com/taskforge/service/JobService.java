package com.taskforge.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.taskforge.config.EngineProperties;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobAttempt;
import com.taskforge.domain.JobEvent;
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
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class JobService {
    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private static final int MAX_DIAGNOSTICS_EXPORT_JOBS = 1000;
    private static final int PURGE_CHUNK_SIZE = 200;
    private static final Pattern PIPELINE_STEP_PATTERN = Pattern.compile("\"pipelineStep\"\\s*:\\s*(\\d+)");

    private final JobRepository jobRepository;
    private final JobAttemptRepository attemptRepository;
    private final JobEventRepository eventRepository;
    private final ExecutionEngine executionEngine;
    private final JobEventPublisher eventPublisher;
    private final SseEventBroadcaster sseBroadcaster;
    private final EngineProperties engineProperties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final ReentrantReadWriteLock ingressLock = new ReentrantReadWriteLock(true);

    public JobService(
            JobRepository jobRepository,
            JobAttemptRepository attemptRepository,
            JobEventRepository eventRepository,
            ExecutionEngine executionEngine,
            JobEventPublisher eventPublisher,
            SseEventBroadcaster sseBroadcaster,
            EngineProperties engineProperties,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this.jobRepository = jobRepository;
        this.attemptRepository = attemptRepository;
        this.eventRepository = eventRepository;
        this.executionEngine = executionEngine;
        this.eventPublisher = eventPublisher;
        this.sseBroadcaster = sseBroadcaster;
        this.engineProperties = engineProperties;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private record CreatedJobOutcome(JobResponse response, boolean shouldEnqueue) {}

    private record ReadinessOutcome(JobResponse response, boolean ready) {}

    private record BatchPersistenceOutcome(List<String> ids, List<String> toEnqueue, int batchPriority) {}

    private record RetryOutcome(JobResponse response, boolean ready) {}

    private record EnqueueTarget(String id, int priority) {}

    private record ReplayOutcome(int replayedCount, List<EnqueueTarget> readyToEnqueue) {}

    public JobResponse createJob(CreateJobRequest request) {
        var lock = ingressLock.readLock();
        lock.lock();
        try {
            if (requiresQueueAdmissionLock(request)) {
                return executionEngine.withQueueAdmission(() -> createJobWithIngressLock(request));
            }
            return createJobWithIngressLock(request);
        } finally {
            lock.unlock();
        }
    }

    private boolean requiresQueueAdmissionLock(CreateJobRequest request) {
        return request.resolvedDelaySeconds() <= 0;
    }

    private JobResponse createJobWithIngressLock(CreateJobRequest request) {
        String cleanKey = (request.idempotencyKey() != null && !request.idempotencyKey().isBlank())
                ? request.idempotencyKey().trim()
                : null;

        CreatedJobOutcome outcome;
        try {
            outcome = transactionTemplate.execute(status -> {
                if (cleanKey != null) {
                    Optional<Job> existing = jobRepository.findByIdempotencyKey(cleanKey);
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
                boolean immediatelyReady = !hasParent;
                if (hasParent) {
                    Job parent = jobRepository.findById(parentId).orElse(null);
                    immediatelyReady = parent != null && parent.getStatus() == JobStatus.SUCCEEDED;
                }
                if (!isDelayed && immediatelyReady && executionEngine.getQueue().isFull()) {
                    int cap = executionEngine.getQueue().getCapacity();
                    throw new QueueFullException(
                            "Execution queue capacity (" + cap + ") exceeded. Backpressure applied.", cap);
                }

                Job job = new Job(
                        request.name(),
                        request.jobType(),
                        request.resolvedPriority(),
                        sanitizedPayload,
                        request.resolvedMaxAttempts(engineProperties.getMaxAttempts()),
                        cleanKey
                );

                if (hasParent) {
                    validateNoDagCycle(job.getId(), parentId);
                }

                if (isDelayed) {
                    job.setStatus(JobStatus.RETRY_WAIT);
                    job.setQueuedAt(null);
                    job.setScheduledExecutionAt(Instant.now().plusSeconds(request.resolvedDelaySeconds()));
                }

                job = jobRepository.saveAndFlush(job);

                if (isDelayed) {
                    if (hasParent) {
                        Job parent = jobRepository.findById(parentId).orElse(null);
                        if (parent == null) {
                            String reason = "Prerequisite job " + parentId + " not found";
                            job.markFailed(reason, Instant.now());
                            job = jobRepository.saveAndFlush(job);
                            eventPublisher.publishEvent(job, "JOB_FAILED", reason);
                            return new CreatedJobOutcome(JobResponse.fromEntity(job), false);
                        }
                        if (parent.getStatus() == JobStatus.FAILED || parent.getStatus() == JobStatus.CANCELLED) {
                            if (parent.getStatus() == JobStatus.CANCELLED) {
                                String reason = "Prerequisite step " + parentId + " was cancelled";
                                job.markCancelled(reason);
                                job = jobRepository.saveAndFlush(job);
                                eventPublisher.publishEvent(job, "JOB_CANCELLED", reason);
                            } else {
                                String reason = "Prerequisite step " + parentId + " failed";
                                job.markFailed(reason, Instant.now());
                                job = jobRepository.saveAndFlush(job);
                                eventPublisher.publishEvent(job, "JOB_FAILED", reason);
                            }
                            return new CreatedJobOutcome(JobResponse.fromEntity(job), false);
                        }
                    }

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
            return transactionTemplate.execute(status -> {
                Job existing = jobRepository.findByIdempotencyKey(cleanKey)
                        .orElseThrow(() -> ex);
                log.info("Concurrent idempotency collision resolved for key [{}], returning job [{}]", cleanKey, existing.getId());
                eventPublisher.publishEvent(existing, "JOB_DEDUPLICATED", "Concurrent submission deduplicated via idempotency key: " + cleanKey);
                return JobResponse.fromEntity(existing);
            });
        }

        if (outcome != null && outcome.shouldEnqueue()) {
            final String jobId = outcome.response().id();
            final int priority = outcome.response().priority();
            ReadinessOutcome readiness = transactionTemplate.execute(status -> {
                Job persisted = jobRepository.findById(jobId).orElse(null);
                if (persisted == null) {
                    return new ReadinessOutcome(null, false);
                }
                boolean ready = persisted.getStatus() == JobStatus.QUEUED
                        && executionEngine.isJobReadyToRun(persisted);
                return new ReadinessOutcome(JobResponse.fromEntity(persisted), ready);
            });
            if (readiness != null && readiness.ready()) {
                try {
                    executionEngine.enqueue(jobId, priority);
                } catch (QueueFullException qfe) {
                    log.warn("Job {} persisted but not added to the full queue after preflight; database draining will retry", jobId);
                }
            }
            if (readiness != null && readiness.response() != null) {
                return readiness.response();
            }
        }

        return outcome != null ? outcome.response() : null;
    }

    private void validateNoDagCycle(String newJobId, String parentId) {
        if (newJobId.equals(parentId)) {
            throw new IllegalArgumentException("Cyclic DAG dependency detected: job cannot depend on itself");
        }
        Set<String> visited = new HashSet<>();
        visited.add(newJobId);
        String cursor = parentId;
        int depth = 0;
        while (cursor != null && !cursor.isBlank() && depth < 500) {
            if (!visited.add(cursor)) {
                throw new IllegalArgumentException("Cyclic DAG dependency detected involving job " + cursor);
            }
            Job ancestor = jobRepository.findById(cursor).orElse(null);
            if (ancestor == null) {
                break;
            }
            cursor = executionEngine.extractDependsOnJobId(ancestor.getPayload());
            depth++;
        }
    }

    public BatchJobResponse createBatch(BatchJobRequest request) {
        var lock = ingressLock.readLock();
        lock.lock();
        try {
            return createBatchWithIngressLock(request);
        } finally {
            lock.unlock();
        }
    }

    private BatchJobResponse createBatchWithIngressLock(BatchJobRequest request) {
        BatchPersistenceOutcome persisted = transactionTemplate.execute(status -> {
            if (!executionEngine.isRunning()) {
                throw new EngineShuttingDownException("Execution Engine is not running or shutting down");
            }

            int count = request.count();
            List<String> ids = new ArrayList<>(count);
            List<String> toEnqueue = new ArrayList<>(count);
            final int batchPriority = request.priority() != null ? request.priority() : 0;
            final int effectiveMaxAttempts = request.resolvedMaxAttempts(engineProperties.getMaxAttempts());

            JobType[] sampleTypes = JobType.values();
            String previousJobId = null;

            for (int i = 1; i <= count; i++) {
                JobType type = request.jobType() != null ? request.jobType() : sampleTypes[i % sampleTypes.length];
                String name = request.resolvedIsSequential()
                        ? String.format(Locale.ROOT, "%s-step%02d [%s]", request.resolvedPrefix(), i, type)
                        : String.format(Locale.ROOT, "%s-%03d [%s]", request.resolvedPrefix(), i, type);

                String payload = buildBatchPayload(request, i, previousJobId);

                Job job = new Job(
                        name,
                        type,
                        batchPriority,
                        payload,
                        effectiveMaxAttempts
                );
                job = jobRepository.saveAndFlush(job);
                ids.add(job.getId());

                if (!request.resolvedIsSequential() || i == 1) {
                    toEnqueue.add(job.getId());
                }

                previousJobId = job.getId();
                eventPublisher.publishEvent(job, "JOB_SUBMITTED",
                        request.resolvedIsSequential()
                                ? "Workflow pipeline step #" + i + (i > 1 ? " queued awaiting parent step" : " queued ready for execution")
                                : "Batch job item #" + i + " submitted");
            }

            return new BatchPersistenceOutcome(ids, toEnqueue, batchPriority);
        });

        int count = request.count();
        List<String> ids = persisted != null ? persisted.ids() : List.of();
        List<String> toEnqueue = persisted != null ? persisted.toEnqueue() : List.of();
        int batchPriority = persisted != null ? persisted.batchPriority() : 0;

        int enqueuedImmediate = 0;
        int backpressuredCount = 0;
        for (int idx = 0; idx < toEnqueue.size(); idx++) {
            try {
                executionEngine.enqueue(toEnqueue.get(idx), batchPriority);
                enqueuedImmediate++;
            } catch (QueueFullException qfe) {
                backpressuredCount = toEnqueue.size() - idx;
                log.debug("Queue capacity reached during batch ingress; {} remaining tasks buffered for periodic drain.", backpressuredCount);
                break;
            }
        }

        String msg = request.resolvedIsSequential()
                ? String.format(Locale.ROOT, "Submitted sequential workflow pipeline with %d steps", count)
                : String.format(Locale.ROOT, "Submitted %d jobs (%d enqueued immediately, %d buffered/backpressured)",
                        count, enqueuedImmediate, backpressuredCount);
        return new BatchJobResponse(count, backpressuredCount, ids, msg);
    }

    private String buildBatchPayload(BatchJobRequest request, int stepIndex, String previousJobId) {
        ObjectNode obj = objectMapper.createObjectNode();
        boolean hasCustomPayload = request.payload() != null && !request.payload().isBlank();
        if (hasCustomPayload) {
            String redacted = SecretRedactor.redactPayload(request.payload());
            try {
                JsonNode parsed = objectMapper.readTree(redacted);
                if (parsed instanceof ObjectNode parsedObj) {
                    obj = parsedObj.deepCopy();
                } else {
                    obj.put("customPayload", redacted);
                }
            } catch (Exception ex) {
                obj.put("customPayload", redacted);
            }
        }

        if (request.resolvedIsSequential()) {
            obj.put("pipelineStep", stepIndex);
            if (previousJobId != null) {
                obj.put("dependsOnJobId", previousJobId);
            } else {
                obj.remove("dependsOnJobId");
            }
        } else if (!obj.has("batchIndex")) {
            obj.put("batchIndex", stepIndex);
        }

        if (!obj.has("durationMs") && !obj.has("simulatedDurationMs")) {
            if (!hasCustomPayload || request.simulatedDurationMs() != null) {
                obj.put("durationMs", request.resolvedDurationMs());
            }
        }
        if (!obj.has("failureRate")) {
            if (!hasCustomPayload || (request.failureRate() != null && request.failureRate() > 0.0)) {
                obj.put("failureRate", request.resolvedFailureRate());
            }
        }

        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            if (request.resolvedIsSequential() && previousJobId != null) {
                return String.format(Locale.ROOT,
                        "{\"pipelineStep\":%d,\"dependsOnJobId\":\"%s\",\"durationMs\":%d,\"failureRate\":%.2f}",
                        stepIndex, previousJobId, request.resolvedDurationMs(), request.resolvedFailureRate());
            }
            return String.format(Locale.ROOT,
                    "{\"batchIndex\":%d,\"durationMs\":%d,\"failureRate\":%.2f}",
                    stepIndex, request.resolvedDurationMs(), request.resolvedFailureRate());
        }
    }

    private Integer extractPipelineStep(String payload) {
        if (payload == null || payload.isBlank()) return null;
        Matcher m = PIPELINE_STEP_PATTERN.matcher(payload);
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

    public JobResponse cancelJob(String id) {
        JobResponse response = transactionTemplate.execute(status -> {
            Job job = jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
            if (job.getStatus().isTerminal()) {
                throw new InvalidStateTransitionException(
                        "Cannot cancel job " + id + " because it is already terminal: " + job.getStatus());
            }

            boolean wasRunning = job.getStatus() == JobStatus.RUNNING;
            job.markCancelled();
            job = jobRepository.saveAndFlush(job);

            eventPublisher.publishEvent(job, "JOB_CANCELLED",
                    wasRunning ? "Job cancelled by operator request; active worker thread interrupted"
                               : "Job cancelled by operator request");

            executionEngine.cascadeAbortDependents(id,
                    "Pipeline aborted: Prerequisite step " + id + " was cancelled by operator",
                    JobStatus.CANCELLED);

            return JobResponse.fromEntity(job);
        });

        executionEngine.removeFromQueue(id);
        executionEngine.interruptJobIfRunning(id);
        return response;
    }

    public JobResponse retryJob(String id) {
        var lock = ingressLock.readLock();
        lock.lock();
        try {
            return retryJobWithIngressLock(id);
        } finally {
            lock.unlock();
        }
    }

    private JobResponse retryJobWithIngressLock(String id) {
        RetryOutcome outcome = transactionTemplate.execute(status -> {
            Job job = jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
            if (job.getStatus() != JobStatus.FAILED && job.getStatus() != JobStatus.CANCELLED) {
                throw new InvalidStateTransitionException(
                        "Only FAILED or CANCELLED jobs can be manually retried. Current status: " + job.getStatus());
            }

            String parentId = executionEngine.extractDependsOnJobId(job.getPayload());
            if (parentId != null && !parentId.isBlank()) {
                Job parent = jobRepository.findById(parentId).orElse(null);
                if (parent == null) {
                    throw new InvalidStateTransitionException(
                            "Cannot retry job " + id + " because prerequisite job " + parentId + " does not exist.");
                }
                if (parent.getStatus() == JobStatus.FAILED || parent.getStatus() == JobStatus.CANCELLED) {
                    throw new InvalidStateTransitionException(
                            "Cannot retry job " + id + " while prerequisite job " + parentId + " is " + parent.getStatus()
                                    + ". Retry the prerequisite job first.");
                }
            }

            job.resetForManualRetry();
            job = jobRepository.saveAndFlush(job);

            eventPublisher.publishEvent(job, "JOB_MANUAL_RETRY", "Manual retry initiated by operator");

            boolean isReady = executionEngine.isJobReadyToRun(job);
            return new RetryOutcome(JobResponse.fromEntity(job), isReady);
        });

        if (outcome != null && outcome.ready()) {
            try {
                executionEngine.enqueue(outcome.response().id(), outcome.response().priority());
            } catch (QueueFullException qfe) {
                log.warn("Job {} reset for retry but queue buffer full; drain will pick it up", outcome.response().id());
            }
        }

        return outcome != null ? outcome.response() : null;
    }

    @Transactional(readOnly = true)
    public Page<JobResponse> getDlq(Pageable pageable) {
        return jobRepository.findByStatus(JobStatus.FAILED, pageable).map(JobResponse::fromEntity);
    }

    public int replayDlq() {
        var lock = ingressLock.readLock();
        lock.lock();
        try {
            return replayDlqWithIngressLock();
        } finally {
            lock.unlock();
        }
    }

    private int replayDlqWithIngressLock() {
        ReplayOutcome outcome = transactionTemplate.execute(status -> {
            List<Job> failedJobs = jobRepository.findByStatus(JobStatus.FAILED);
            if (failedJobs.isEmpty()) {
                return new ReplayOutcome(0, List.of());
            }

            List<Job> toReplay = new ArrayList<>(failedJobs);
            // Pass 1: Reset all FAILED jobs to QUEUED first so DAG readiness checks don't re-fail children
            // whose parents are also being replayed in the same batch.
            for (Job job : toReplay) {
                job.resetForManualRetry();
            }
            jobRepository.saveAll(toReplay);
            jobRepository.flush();

            for (Job job : toReplay) {
                eventPublisher.publishEvent(job, "JOB_REPLAYED_DLQ", "Job replayed from Dead Letter Queue");
            }

            // Pass 2: Evaluate readiness now that all DLQ jobs have been reset to QUEUED.
            List<EnqueueTarget> readyToEnqueue = new ArrayList<>();
            for (Job job : toReplay) {
                if (executionEngine.isJobReadyToRun(job)) {
                    readyToEnqueue.add(new EnqueueTarget(job.getId(), job.getPriority()));
                }
            }

            return new ReplayOutcome(toReplay.size(), readyToEnqueue);
        });

        if (outcome != null) {
            for (EnqueueTarget target : outcome.readyToEnqueue()) {
                try {
                    executionEngine.enqueue(target.id(), target.priority());
                } catch (QueueFullException ignored) {
                }
            }
            return outcome.replayedCount();
        }
        return 0;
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

        List<Job> recentJobs = jobRepository.findAll(
                PageRequest.of(0, MAX_DIAGNOSTICS_EXPORT_JOBS, Sort.by(Sort.Direction.DESC, "createdAt"))
        ).getContent();

        Map<String, List<JobAttemptResponse>> attemptsByJob = new HashMap<>();
        Map<String, List<JobEventResponse>> eventsByJob = new HashMap<>();

        if (!recentJobs.isEmpty()) {
            List<String> jobIds = recentJobs.stream().map(Job::getId).toList();
            for (JobAttempt att : attemptRepository.findByJobIdInOrderByAttemptNumberAsc(jobIds)) {
                attemptsByJob.computeIfAbsent(att.getJobId(), k -> new ArrayList<>())
                        .add(JobAttemptResponse.fromEntity(att));
            }
            for (JobEvent evt : eventRepository.findByJobIdInOrderByCreatedAtAsc(jobIds)) {
                eventsByJob.computeIfAbsent(evt.getJobId(), k -> new ArrayList<>())
                        .add(JobEventResponse.fromEntity(evt));
            }
        }

        List<Map<String, Object>> exportedJobs = new ArrayList<>(recentJobs.size());
        for (Job job : recentJobs) {
            Map<String, Object> jobData = new LinkedHashMap<>();
            jobData.put("job", JobResponse.fromEntity(job));
            jobData.put("attempts", attemptsByJob.getOrDefault(job.getId(), List.of()));
            jobData.put("events", eventsByJob.getOrDefault(job.getId(), List.of()));
            exportedJobs.add(jobData);
        }
        report.put("jobs", exportedJobs);

        return report;
    }

    public int cancelAllPending() {
        List<String> cancelledIds = transactionTemplate.execute(status -> {
            List<Job> pending = jobRepository.findByStatusIn(List.of(JobStatus.QUEUED, JobStatus.RETRY_WAIT));
            if (pending.isEmpty()) {
                return List.of();
            }
            List<String> ids = new ArrayList<>(pending.size());
            for (Job job : pending) {
                job.markCancelled();
                ids.add(job.getId());
            }
            jobRepository.saveAll(pending);
            jobRepository.flush();
            for (Job job : pending) {
                eventPublisher.publishEvent(job, "JOB_CANCELLED", "Cancelled via operator bulk cancellation");
            }
            return ids;
        });

        if (cancelledIds != null) {
            for (String id : cancelledIds) {
                executionEngine.removeFromQueue(id);
            }
            return cancelledIds.size();
        }
        return 0;
    }

    public int purgeTerminalJobs() {
        var lock = ingressLock.writeLock();
        lock.lock();
        try {
            Integer purgedCount = transactionTemplate.execute(status -> {
                List<JobStatus> terminalStatuses = List.of(JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED);
                Set<String> protectedParentIds = collectActiveDagPrerequisites();
                String cursorId = "";
                int count = 0;

                while (true) {
                    List<String> page = jobRepository.findIdsByStatusInAfterId(
                            terminalStatuses, cursorId, PageRequest.of(0, PURGE_CHUNK_SIZE));
                    if (page.isEmpty()) break;

                    cursorId = page.get(page.size() - 1);
                    List<String> purgeableIds = page.stream()
                            .filter(id -> !protectedParentIds.contains(id))
                            .toList();
                    if (!purgeableIds.isEmpty()) {
                        jobRepository.deleteAllByIdInBatch(purgeableIds);
                        count += purgeableIds.size();
                    }
                }
                return count;
            });
            return purgedCount != null ? purgedCount : 0;
        } finally {
            lock.unlock();
        }
    }

    private Set<String> collectActiveDagPrerequisites() {
        List<JobStatus> activeStatuses = List.of(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.RETRY_WAIT);
        Set<String> protectedIds = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();

        String cursorId = "";
        while (true) {
            List<Job> activeJobs = jobRepository.findJobsByStatusInAfterId(
                    activeStatuses, cursorId, PageRequest.of(0, PURGE_CHUNK_SIZE));
            if (activeJobs.isEmpty()) break;
            cursorId = activeJobs.get(activeJobs.size() - 1).getId();

            for (Job active : activeJobs) {
                String parentId = executionEngine.extractDependsOnJobId(active.getPayload());
                if (parentId != null && !parentId.isBlank() && protectedIds.add(parentId)) {
                    queue.add(parentId);
                }
            }
        }
        while (!queue.isEmpty()) {
            String currentId = queue.poll();
            jobRepository.findById(currentId).ifPresent(parent -> {
                String grandParentId = executionEngine.extractDependsOnJobId(parent.getPayload());
                if (grandParentId != null && !grandParentId.isBlank() && protectedIds.add(grandParentId)) {
                    queue.add(grandParentId);
                }
            });
        }
        return protectedIds;
    }

    public void clearAllData() {
        var lock = ingressLock.writeLock();
        lock.lock();
        boolean wasPaused = false;
        boolean maintenancePauseHeld = false;
        try {
            log.warn("Cancelling active work before clearing all demo data");
            wasPaused = executionEngine.pauseForMaintenance();
            maintenancePauseHeld = true;

            List<String> activeJobIds = transactionTemplate.execute(status -> {
                List<Job> activeJobs = jobRepository.findByStatusIn(
                        List.of(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.RETRY_WAIT));
                if (activeJobs.isEmpty()) {
                    return List.<String>of();
                }

                Instant now = Instant.now();
                List<String> ids = new ArrayList<>(activeJobs.size());
                for (Job job : activeJobs) {
                    job.markCancelled("Cancelled because TaskForge workspace data was cleared");
                    ids.add(job.getId());
                }
                jobRepository.saveAll(activeJobs);
                jobRepository.flush();
                for (Job job : activeJobs) {
                    eventPublisher.publishEvent(job, "JOB_CANCELLED",
                            "Cancelled because TaskForge workspace data was cleared at " + now);
                }
                return ids;
            });

            List<String> idsToStop = activeJobIds != null ? activeJobIds : List.of();
            executionEngine.clearQueue();
            for (String id : idsToStop) {
                executionEngine.removeFromQueue(id);
                executionEngine.interruptJobIfRunning(id);
            }

            long timeoutNanos = Duration.ofSeconds(Math.max(1, engineProperties.getDrainTimeoutSeconds())).toNanos();
            long deadline = System.nanoTime() + timeoutNanos;
            while (true) {
                List<JobAttempt> runningAttempts = attemptRepository.findByOutcome("RUNNING");
                for (JobAttempt attempt : runningAttempts) {
                    executionEngine.interruptJobIfRunning(attempt.getJobId());
                }

                if (executionEngine.getActiveWorkerCount() == 0 && runningAttempts.isEmpty()) {
                    break;
                }
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException(
                            "Timed out waiting for active job handlers to stop. Job and audit rows were retained.");
                }
                try {
                    Thread.sleep(10L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "Interrupted while waiting for active job handlers to stop. Job and audit rows were retained.", ex);
                }
            }

            executionEngine.clearQueue();
            transactionTemplate.executeWithoutResult(status -> {
                attemptRepository.deleteAllInBatch();
                eventRepository.deleteAllInBatch();
                jobRepository.deleteAllInBatch();
            });
            executionEngine.resetWorkerContexts();
        } finally {
            try {
                if (maintenancePauseHeld) {
                    executionEngine.resumeAfterMaintenance(wasPaused);
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
