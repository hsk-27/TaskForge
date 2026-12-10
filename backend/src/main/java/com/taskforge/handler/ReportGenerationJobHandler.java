package com.taskforge.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class ReportGenerationJobHandler implements JobHandler {

    private final ObjectMapper objectMapper;

    public ReportGenerationJobHandler() {
        this(new ObjectMapper());
    }

    @Autowired
    public ReportGenerationJobHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    public JobType supportsType() {
        return JobType.REPORT_GENERATION;
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId) throws Exception {
        return execute(job, workerId, null);
    }

    @Override
    public JobExecutionResult execute(Job job, String workerId, JobProgressListener progressListener) throws Exception {
        JsonNode node = WorkloadPayloadHelper.parseJson(objectMapper, job.getPayload());
        int durationMs = WorkloadPayloadHelper.extractDurationMs(node, 80);
        int halfDuration = durationMs / 2;

        if (progressListener != null) {
            progressListener.onProgress(20, "Querying telemetry history & aggregates");
        }
        WorkloadPayloadHelper.sleepInterruptibly(halfDuration);

        if (progressListener != null) {
            progressListener.onProgress(60, "Formatting markdown diagnostics tables");
        }
        WorkloadPayloadHelper.sleepInterruptibly(durationMs - halfDuration);

        String rateFailure = WorkloadPayloadHelper.checkFailureRate(job, node);
        if (rateFailure != null) {
            return JobExecutionResult.failure(rateFailure);
        }

        if (progressListener != null) {
            progressListener.onProgress(100, "Report synthesis finalized");
        }

        String report = String.format("""
            # TaskForge Operational Report
            - Generated At: %s
            - Worker: %s
            - Job Reference: %s
            - Status: Verified Clean
            - System Health: 99.98%% Uptime
            """, Instant.now(), workerId, job.getId());

        return JobExecutionResult.success("Report generated successfully", report.strip());
    }
}
