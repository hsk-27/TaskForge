package com.taskforge.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class ComputeJobHandler implements JobHandler {

    private final ObjectMapper objectMapper;

    public ComputeJobHandler() {
        this(new ObjectMapper());
    }

    @Autowired
    public ComputeJobHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    public JobType supportsType() {
        return JobType.COMPUTE;
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId) throws Exception {
        return execute(job, workerId, null);
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId, JobProgressListener progressListener) throws Exception {
        int limit = 15000;
        JsonNode node = WorkloadPayloadHelper.parseJson(objectMapper, job.getPayload());
        if (node != null && node.has("limit")) {
            limit = Math.min(50000, Math.max(1000, node.get("limit").asInt(15000)));
        }
        Integer targetDurationMs = WorkloadPayloadHelper.extractOptionalDurationMs(node);
        long startTime = System.currentTimeMillis();

        if (progressListener != null) {
            progressListener.onProgress(5, "Initializing calculation range [2, " + limit + "]");
        }

        int primeCount = 0;
        int progressStep = Math.max(1, limit / 10);
        for (int i = 2; i <= limit; i++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Worker thread interrupted during COMPUTE workload");
            }
            if (i % 400 == 0) {
                Thread.sleep(1);
            }
            if (isPrime(i)) {
                primeCount++;
            }
            if (progressListener != null && (i % progressStep == 0 || i == limit)) {
                int pct = Math.min(95, (int) (((long) i * 100) / limit));
                progressListener.onProgress(pct, "Sieving primes (" + i + "/" + limit + ")");
            }
        }

        if (targetDurationMs != null) {
            long elapsed = System.currentTimeMillis() - startTime;
            long remaining = targetDurationMs - elapsed;
            if (remaining > 0) {
                WorkloadPayloadHelper.sleepInterruptibly(remaining);
            }
        }

        String rateFailure = WorkloadPayloadHelper.checkFailureRate(job, node);
        if (rateFailure != null) {
            return JobExecutionResult.failure(rateFailure);
        }

        if (progressListener != null) {
            progressListener.onProgress(100, "Prime calculation finalized");
        }

        String output = String.format("Found %d primes in range [2, %d]", primeCount, limit);
        return JobExecutionResult.success("Compute task completed successfully", output);
    }

    private boolean isPrime(int n) {
        if (n <= 1) return false;
        if (n <= 3) return true;
        if (n % 2 == 0 || n % 3 == 0) return false;
        for (int i = 5; i * i <= n; i += 6) {
            if (n % i == 0 || n % (i + 2) == 0) return false;
        }
        return true;
    }
}
