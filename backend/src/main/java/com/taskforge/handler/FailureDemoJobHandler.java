package com.taskforge.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class FailureDemoJobHandler implements JobHandler {

    private final ObjectMapper objectMapper;

    public FailureDemoJobHandler() {
        this(new ObjectMapper());
    }

    @Autowired
    public FailureDemoJobHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    public JobType supportsType() {
        return JobType.FAILURE_DEMO;
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId) throws Exception {
        return execute(job, workerId, null);
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId, JobProgressListener progressListener) throws Exception {
        String payload = job.getPayload() != null ? job.getPayload() : "";
        JsonNode jsonNode = WorkloadPayloadHelper.parseJson(objectMapper, payload);
        int durationMs = WorkloadPayloadHelper.extractDurationMs(jsonNode, 60);

        if (progressListener != null) {
            progressListener.onProgress(25, "Evaluating failure injection rules");
        }

        WorkloadPayloadHelper.sleepInterruptibly(durationMs);

        // Scenario 1: Throw uncaught runtime exception
        if (payload.contains("THROW_UNCAUGHT")) {
            throw new RuntimeException("Simulated catastrophic uncaught exception in worker: " + workerId);
        }

        if (progressListener != null) {
            progressListener.onProgress(60, "Executing deterministic error simulation");
        }

        // Scenario 2: Fail until a specific attempt number is reached (e.g. fail attempts 1 & 2, succeed on 3)
        if (jsonNode != null && (jsonNode.has("failUntilAttempt") || jsonNode.has("failAttempts"))) {
            int targetAttempt = jsonNode.has("failUntilAttempt")
                    ? jsonNode.get("failUntilAttempt").asInt(2)
                    : jsonNode.get("failAttempts").asInt(2) + 1;

            if (job.getAttemptCount() < targetAttempt) {
                return JobExecutionResult.failure(
                        String.format("Deterministic failure on attempt %d (will succeed on attempt %d)",
                                job.getAttemptCount(), targetAttempt));
            } else {
                if (progressListener != null) {
                    progressListener.onProgress(100, "Self-healing retry succeeded");
                }
                return JobExecutionResult.success(
                        String.format("Recovered on attempt %d after transient failures", job.getAttemptCount()),
                        "Self-healing retry succeeded");
            }
        }

        // Scenario 3: Deterministic pseudo-random failure based on job ID hash and failure rate
        if (jsonNode != null && jsonNode.has("failureRate")) {
            double rate = WorkloadPayloadHelper.extractFailureRate(jsonNode);
            double roll = WorkloadPayloadHelper.computeDeterministicRoll(job);
            if (roll < rate) {
                return JobExecutionResult.failure(
                        String.format("Simulated rate failure (roll=%.2f < rate=%.2f): External API timeout", roll, rate));
            } else {
                if (progressListener != null) {
                    progressListener.onProgress(100, "Service responded within SLA");
                }
                return JobExecutionResult.success("Simulated rate check passed", "Service responded within SLA");
            }
        }

        // Default: deterministic simulated failure
        return JobExecutionResult.failure("Deterministic failure injected: Simulated DB connection lockup");
    }
}
