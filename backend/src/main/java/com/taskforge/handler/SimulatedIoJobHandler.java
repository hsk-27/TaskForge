package com.taskforge.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SimulatedIoJobHandler implements JobHandler {

    private final ObjectMapper objectMapper;

    public SimulatedIoJobHandler() {
        this(new ObjectMapper());
    }

    @Autowired
    public SimulatedIoJobHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    public JobType supportsType() {
        return JobType.SIMULATED_IO;
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId) throws Exception {
        return execute(job, workerId, null);
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId, JobProgressListener progressListener) throws Exception {
        JsonNode node = WorkloadPayloadHelper.parseJson(objectMapper, job.getPayload());
        int durationMs = WorkloadPayloadHelper.extractDurationMs(node, 120);

        if (progressListener != null) {
            progressListener.onProgress(10, "Establishing socket / HTTP channel");
        }

        long startTime = System.currentTimeMillis();
        long deadline = startTime + durationMs;
        while (System.currentTimeMillis() < deadline) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Worker thread interrupted during SIMULATED_IO");
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining > 0) {
                Thread.sleep(Math.min(50L, remaining));
            }

            if (progressListener != null) {
                long elapsed = System.currentTimeMillis() - startTime;
                int pct = Math.min(95, (int) ((elapsed * 100) / Math.max(1, durationMs)));
                progressListener.onProgress(pct, "Transferring payloads (" + elapsed + "ms / " + durationMs + "ms)");
            }
        }

        String rateFailure = WorkloadPayloadHelper.checkFailureRate(job, node);
        if (rateFailure != null) {
            return JobExecutionResult.failure(rateFailure);
        }

        if (progressListener != null) {
            progressListener.onProgress(100, "HTTP 200 OK received & connection closed");
        }

        String output = String.format("Simulated external I/O completed in %d ms (simulated HTTP 200 OK)", durationMs);
        return JobExecutionResult.success("I/O simulation succeeded", output);
    }
}
