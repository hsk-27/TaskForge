package com.taskforge.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Random;

@Component
public class DataProcessingJobHandler implements JobHandler {

    private final ObjectMapper objectMapper;

    public DataProcessingJobHandler() {
        this(new ObjectMapper());
    }

    @Autowired
    public DataProcessingJobHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    public JobType supportsType() {
        return JobType.DATA_PROCESSING;
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId) throws Exception {
        return execute(job, workerId, null);
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId, JobProgressListener progressListener) throws Exception {
        JsonNode node = WorkloadPayloadHelper.parseJson(objectMapper, job.getPayload());
        int records = 2500;
        if (node != null && node.has("records")) {
            records = Math.min(50000, Math.max(100, node.get("records").asInt(2500)));
        }
        Integer targetDurationMs = WorkloadPayloadHelper.extractOptionalDurationMs(node);
        long startTime = System.currentTimeMillis();

        Random rng = new Random(job.getId().hashCode());

        if (progressListener != null) {
            progressListener.onProgress(10, "Ingesting dataset stream (" + records + " records)");
        }

        double sum = 0.0;
        double sumSq = 0.0;
        int anomalies = 0;
        int step = Math.max(1, records / 5);

        for (int i = 0; i < records; i++) {
            if (i % 250 == 0 && Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Worker thread interrupted during DATA_PROCESSING workload");
            }
            double val = rng.nextGaussian() * 10.0 + 50.0;
            sum += val;
            sumSq += val * val;
            if (val > 80.0 || val < 20.0) {
                anomalies++;
            }
            if (progressListener != null && (i % step == 0 || i == records - 1)) {
                int pct = Math.min(95, 20 + (int) (((long) i * 75) / records));
                progressListener.onProgress(pct, "Aggregating metrics (" + i + "/" + records + ")");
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

        double mean = sum / records;
        double variance = (sumSq / records) - (mean * mean);

        if (progressListener != null) {
            progressListener.onProgress(100, "Statistical distribution compiled");
        }

        String output = String.format("Processed %d records: mean=%.2f, variance=%.2f, anomalies=%d",
                records, mean, variance, anomalies);

        return JobExecutionResult.success("Data processing completed", output);
    }
}
