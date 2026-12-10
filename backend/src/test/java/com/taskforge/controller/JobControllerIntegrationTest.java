package com.taskforge.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;
import com.taskforge.domain.JobStatus;
import com.taskforge.domain.JobType;
import com.taskforge.dto.request.BatchJobRequest;
import com.taskforge.dto.request.CreateJobRequest;
import com.taskforge.repository.JobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@SpringBootTest
@AutoConfigureMockMvc
class JobControllerIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private com.taskforge.service.JobService jobService;

    @Autowired
    private com.taskforge.engine.ExecutionEngine executionEngine;

    @Autowired
    private com.taskforge.config.EngineProperties engineProperties;

    @Autowired
    private com.taskforge.metrics.MetricsService metricsService;

    @BeforeEach
    void setUp() {
        executionEngine.setPaused(true);
        jobService.clearAllData();
        executionEngine.getQueue().clear();
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        executionEngine.getQueue().clear();
        executionEngine.setPaused(false);
    }

    @Test
    void testCreateJobSuccess() throws Exception {
        CreateJobRequest request = new CreateJobRequest("Test Prime Task", JobType.COMPUTE, 1, "{\"limit\": 1000}", 3);

        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.name").value("Test Prime Task"))
                .andExpect(jsonPath("$.jobType").value("COMPUTE"))
                .andExpect(jsonPath("$.priority").value(1));

        assertEquals(1, jobRepository.count());
    }

    @Test
    void testCreateJobValidationFailure() throws Exception {
        // Blank name should fail validation
        CreateJobRequest request = new CreateJobRequest("", JobType.COMPUTE, 0, null, 3);

        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.name").isNotEmpty());
    }

    @Test
    void testBatchSubmitAndExecution() throws Exception {
        BatchJobRequest request = new BatchJobRequest(10, "test-batch", JobType.SIMULATED_IO, 0, 0.0, 50, 3);

        mockMvc.perform(post("/api/v1/jobs/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.submittedCount").value(10))
                .andExpect(jsonPath("$.jobIds", hasSize(10)));

        assertEquals(10, jobRepository.count());
    }

    @Test
    void testListJobsWithFilters() throws Exception {
        Job job = new Job("Searchable Job", JobType.DATA_PROCESSING, 0, null, 3);
        jobRepository.save(job);

        mockMvc.perform(get("/api/v1/jobs")
                        .param("search", "Searchable")
                        .param("jobType", "DATA_PROCESSING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].name").value("Searchable Job"));
    }

    @Test
    void testEngineStatusEndpoint() throws Exception {
        mockMvc.perform(get("/api/v1/engine/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isRunning").value(true))
                .andExpect(jsonPath("$.workerCount").isNumber())
                .andExpect(jsonPath("$.queueCapacity").isNumber());
    }

    @Test
    void testMetricsEndpoint() throws Exception {
        mockMvc.perform(get("/api/v1/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").isNumber())
                .andExpect(jsonPath("$.successRatePercent").isNumber());
    }

    @Test
    void testCancelJob() throws Exception {
        Job job = new Job("To Cancel", JobType.SIMULATED_IO, 0, null, 3);
        jobRepository.save(job);

        mockMvc.perform(post("/api/v1/jobs/" + job.getId() + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void testDlqAndReplay() throws Exception {
        Job failedJob = new Job("Dead Letter Job", JobType.SIMULATED_IO, 0, null, 3);
        failedJob.markRunning("worker-test", java.time.Instant.now());
        failedJob.markFailed("Fatal database crash simulated", java.time.Instant.now());
        jobRepository.save(failedJob);

        // Verify DLQ list returns the failed job
        mockMvc.perform(get("/api/v1/jobs/dlq"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].name").value("Dead Letter Job"))
                .andExpect(jsonPath("$.content[0].status").value("FAILED"));

        // Verify Replay DLQ recovers the job
        mockMvc.perform(post("/api/v1/jobs/dlq/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayedCount").value(1));

        Job reloaded = jobRepository.findById(failedJob.getId()).orElseThrow();
        assertEquals(JobStatus.QUEUED, reloaded.getStatus());
    }

    @Test
    void testExportDiagnostics() throws Exception {
        mockMvc.perform(get("/api/v1/jobs/export"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exportedAt").isNotEmpty())
                .andExpect(jsonPath("$.system.availableProcessors").isNumber())
                .andExpect(jsonPath("$.engine.isRunning").value(true))
                .andExpect(jsonPath("$.engine.connectedSseClients").isNumber())
                .andExpect(jsonPath("$.statusCounts").isMap())
                .andExpect(jsonPath("$.jobs").isArray());
    }

    @Test
    void testEcoModeEndpoint() throws Exception {
        mockMvc.perform(post("/api/v1/engine/eco").param("enabled", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ecoMode").value(false));

        mockMvc.perform(post("/api/v1/engine/eco").param("enabled", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ecoMode").value(true));
    }

    @Test
    void testCreateDelayedJob() throws Exception {
        executionEngine.getQueue().clear();
        CreateJobRequest request = new CreateJobRequest("Delayed Backup", JobType.REPORT_GENERATION, 5, "{}", 3, 30);

        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("RETRY_WAIT"))
                .andExpect(jsonPath("$.scheduledExecutionAt").isNotEmpty());

        Job job = jobRepository.findAll().get(0);
        assertEquals(JobStatus.RETRY_WAIT, job.getStatus());
        // Verify not placed in in-memory queue until time elapses
        assertEquals(0, executionEngine.getQueue().size());
    }

    @Test
    void testBulkCancelAndPurge() throws Exception {
        Job queuedJob = new Job("Pending Task", JobType.COMPUTE, 0, null, 3);
        jobRepository.save(queuedJob);

        Job terminalJob = new Job("Done Task", JobType.COMPUTE, 0, null, 3);
        terminalJob.markRunning("w1", null);
        terminalJob.markSucceeded(null);
        jobRepository.save(terminalJob);

        // Cancel all pending
        mockMvc.perform(post("/api/v1/jobs/bulk/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledCount").value(1));

        Job reloadedPending = jobRepository.findById(queuedJob.getId()).orElseThrow();
        assertEquals(JobStatus.CANCELLED, reloadedPending.getStatus());

        // Purge terminal
        mockMvc.perform(delete("/api/v1/jobs/bulk/terminal"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purgedCount").value(2));

        assertEquals(0, jobRepository.count());
    }

    @Test
    void testCreateJobWithIdempotencyKeyDeduplication() throws Exception {
        CreateJobRequest request1 = new CreateJobRequest("Order Charge #441", JobType.COMPUTE, 2, "{\"amount\":100}", 3, 0, "idem-order-441");

        // First submission creates the job
        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request1)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.idempotencyKey").value("idem-order-441"));

        assertEquals(1, jobRepository.count());
        Job firstJob = jobRepository.findAll().get(0);

        // Second submission with same idempotencyKey returns the same job without creating duplicate
        CreateJobRequest request2 = new CreateJobRequest("Order Charge #441 (Retry)", JobType.COMPUTE, 2, "{\"amount\":100}", 3, 0, "idem-order-441");
        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request2)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(firstJob.getId()))
                .andExpect(jsonPath("$.idempotencyKey").value("idem-order-441"));

        assertEquals(1, jobRepository.count());
    }

    @Test
    void testGetJobDagHierarchy() throws Exception {
        Job step1 = new Job("Pipeline Root Step", JobType.DATA_PROCESSING, 1, "{\"pipelineStep\":1}", 3);
        jobRepository.save(step1);

        Job step2 = new Job("Pipeline Child Step", JobType.REPORT_GENERATION, 1,
                "{\"dependsOnJobId\":\"" + step1.getId() + "\",\"pipelineStep\":2}", 3);
        jobRepository.save(step2);

        mockMvc.perform(get("/api/v1/jobs/" + step2.getId() + "/dag"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentJob.id").value(step2.getId()))
                .andExpect(jsonPath("$.parentJob.id").value(step1.getId()))
                .andExpect(jsonPath("$.pipelineStep").value(2));

        mockMvc.perform(get("/api/v1/jobs/" + step1.getId() + "/dag"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentJob.id").value(step1.getId()))
                .andExpect(jsonPath("$.parentJob").doesNotExist())
                .andExpect(jsonPath("$.downstreamJobs", hasSize(1)))
                .andExpect(jsonPath("$.downstreamJobs[0].id").value(step2.getId()));
    }

    @Test
    void testConcurrentIdempotencyKeyRace() throws Exception {
        CreateJobRequest request = new CreateJobRequest(
                "Concurrent Race Task", JobType.COMPUTE, 1, "{\"amount\":250}", 3, 0, "idem-concurrent-999");
        String body = objectMapper.writeValueAsString(request);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<String> submitTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                String resp = mockMvc.perform(post("/api/v1/jobs")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString();
                JsonNode node = objectMapper.readTree(resp);
                return node.get("id").asText();
            };

            Future<String> f1 = executor.submit(submitTask);
            Future<String> f2 = executor.submit(submitTask);
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();

            String id1 = f1.get(10, TimeUnit.SECONDS);
            String id2 = f2.get(10, TimeUnit.SECONDS);
            assertNotNull(id1);
            assertEquals(id1, id2);
            assertEquals(1, jobRepository.count());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testCreateJobReturns429WhenQueueFull() throws Exception {
        int originalCap = executionEngine.getQueue().size() + executionEngine.getQueue().remainingCapacity();
        executionEngine.updateQueueCapacity(5);
        try {
            for (int i = 0; i < 5; i++) {
                CreateJobRequest req = new CreateJobRequest("CapFill-" + i, JobType.SIMULATED_IO, 0, "{}", 1);
                mockMvc.perform(post("/api/v1/jobs")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(req)))
                        .andExpect(status().isCreated());
            }

            CreateJobRequest overflow = new CreateJobRequest("OverflowTask", JobType.SIMULATED_IO, 0, "{}", 1);
            mockMvc.perform(post("/api/v1/jobs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(overflow)))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.status").value(429));
        } finally {
            executionEngine.getQueue().clear();
            executionEngine.updateQueueCapacity(originalCap);
        }
    }

    @Test
    void testBatchBackpressureCountsRejectedJobsAccurately() throws Exception {
        int originalCap = executionEngine.getQueue().size() + executionEngine.getQueue().remainingCapacity();
        executionEngine.updateQueueCapacity(5);
        try {
            BatchJobRequest batch = new BatchJobRequest(8, "bp-batch", JobType.SIMULATED_IO, 0, 0.0, 20, 1);
            mockMvc.perform(post("/api/v1/jobs/batch")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(batch)))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.submittedCount").value(8))
                    .andExpect(jsonPath("$.rejectedCount").value(3))
                    .andExpect(jsonPath("$.jobIds", hasSize(8)))
                    .andExpect(jsonPath("$.message", containsString("5 enqueued immediately")));

            assertEquals(8, jobRepository.count());
        } finally {
            executionEngine.getQueue().clear();
            executionEngine.updateQueueCapacity(originalCap);
        }
    }

    @Test
    void testUnknownJobSubresourcesReturn404() throws Exception {
        mockMvc.perform(get("/api/v1/jobs/missing-id-xyz/attempts"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/jobs/missing-id-xyz/events"))
                .andExpect(status().isNotFound());
    }

    @Test
    void testSensitivePayloadFieldsAreRedactedInResponsesAndExports() throws Exception {
        String rawPayload = "{\"limit\":2000,\"apiKey\":\"sk-secret1234567890abcdef\",\"dbUrl\":\"jdbc:postgresql://appuser:TopSecret99@db:5432/taskforge\"}";
        CreateJobRequest request = new CreateJobRequest("Secret Audit Task", JobType.COMPUTE, 1, rawPayload, 2);

        String createResp = mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertFalse(createResp.contains("sk-secret1234567890abcdef"));
        org.junit.jupiter.api.Assertions.assertFalse(createResp.contains("TopSecret99"));
        org.junit.jupiter.api.Assertions.assertTrue(createResp.contains("[REDACTED]"));
        org.junit.jupiter.api.Assertions.assertTrue(createResp.contains("2000"));

        String exportResp = mockMvc.perform(get("/api/v1/jobs/export"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertFalse(exportResp.contains("sk-secret1234567890abcdef"));
        org.junit.jupiter.api.Assertions.assertFalse(exportResp.contains("TopSecret99"));
        org.junit.jupiter.api.Assertions.assertTrue(exportResp.contains("[REDACTED]"));

        String escapedKvPayload = "{\"password\":123456,\"note\":\"token=\\\"quotedSecret99\\\" Authorization: ApiKey apiKey789\",\"durationMs\":30}";
        CreateJobRequest escapedRequest = new CreateJobRequest("Escaped Secret Audit Task", JobType.COMPUTE, 1, escapedKvPayload, 2);

        String escapedCreateResp = mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(escapedRequest)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        String createdPayloadText = objectMapper.readTree(escapedCreateResp).get("payload").asText();
        org.junit.jupiter.api.Assertions.assertFalse(createdPayloadText.contains("123456"));
        org.junit.jupiter.api.Assertions.assertFalse(escapedCreateResp.contains("quotedSecret99"));
        org.junit.jupiter.api.Assertions.assertFalse(escapedCreateResp.contains("apiKey789"));
        JsonNode createdPayloadNode = objectMapper.readTree(createdPayloadText);
        assertEquals("[REDACTED]", createdPayloadNode.get("password").asText());
        assertEquals("token=\"[REDACTED]\" Authorization: ApiKey [REDACTED]", createdPayloadNode.get("note").asText());
        assertEquals(30, createdPayloadNode.get("durationMs").asInt());

        String escapedExportResp = mockMvc.perform(get("/api/v1/jobs/export"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertFalse(escapedExportResp.contains("quotedSecret99"));
        org.junit.jupiter.api.Assertions.assertFalse(escapedExportResp.contains("apiKey789"));
    }

    @Test
    void testUnsupportedHttpMethodReturns405AndMalformedJsonIsSanitized() throws Exception {
        mockMvc.perform(put("/api/v1/engine/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workerCount\":2}"))
                .andExpect(status().isMethodNotAllowed());

        String badJsonResp = mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertFalse(badJsonResp.contains("com.fasterxml.jackson"));
        org.junit.jupiter.api.Assertions.assertTrue(badJsonResp.contains("Malformed request payload"));
    }

    @Test
    void testEnginePropertiesMaxAttemptsAppliedWhenOmittedInRequests() throws Exception {
        int originalMaxAttempts = engineProperties.getMaxAttempts();
        try {
            mockMvc.perform(post("/api/v1/engine/settings")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"maxAttempts\":7}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.maxAttempts").value(7));

            mockMvc.perform(post("/api/v1/jobs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"Default-MaxAttempts-Single\",\"jobType\":\"COMPUTE\"}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.maxAttempts").value(7));

            String batchResp = mockMvc.perform(post("/api/v1/jobs/batch")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"count\":2,\"prefix\":\"default-ma\",\"jobType\":\"COMPUTE\"}"))
                    .andExpect(status().isAccepted())
                    .andReturn().getResponse().getContentAsString();
            String firstBatchId = objectMapper.readTree(batchResp).get("jobIds").get(0).asText();
            assertEquals(7, jobRepository.findById(firstBatchId).orElseThrow().getMaxAttempts());
        } finally {
            engineProperties.setMaxAttempts(originalMaxAttempts);
        }
    }

    @Test
    void testDagSubmissionChecksReadinessAndCyclesAndGuardsRetry() throws Exception {
        // Missing parent returns FAILED directly (not stale QUEUED)
        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Missing-Parent-Immediate\",\"jobType\":\"COMPUTE\",\"payload\":\"{\\\"dependsOnJobId\\\":\\\"does-not-exist\\\"}\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("FAILED"));

        // Delayed job with FAILED parent also aborts immediately
        Job failedParent = new Job("Failed-Parent", JobType.FAILURE_DEMO, 0, "{}", 1);
        failedParent.markRunning("w1", null);
        failedParent.markFailed("Boom", null);
        jobRepository.save(failedParent);

        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Delayed-Child-Dead-Parent\",\"jobType\":\"COMPUTE\",\"delaySeconds\":30,\"payload\":\"{\\\"dependsOnJobId\\\":\\\"" + failedParent.getId() + "\\\"}\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("FAILED"));

        // Sequential batch preserves custom payload on steps 2..N
        String seqResp = mockMvc.perform(post("/api/v1/jobs/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":3,\"prefix\":\"custom-seq\",\"jobType\":\"FAILURE_DEMO\",\"isSequential\":true,\"payload\":\"{\\\"mode\\\":\\\"failUntilAttempt\\\",\\\"failUntilAttempt\\\":3}\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        JsonNode seqIds = objectMapper.readTree(seqResp).get("jobIds");
        Job step2 = jobRepository.findById(seqIds.get(1).asText()).orElseThrow();
        org.junit.jupiter.api.Assertions.assertTrue(step2.getPayload().contains("failUntilAttempt"));
        org.junit.jupiter.api.Assertions.assertTrue(step2.getPayload().contains(seqIds.get(0).asText()));

        // Retrying a child whose parent is FAILED returns 409 Conflict instead of fake 200
        Job failedChild = new Job("Failed-Child", JobType.COMPUTE, 0,
                "{\"dependsOnJobId\":\"" + failedParent.getId() + "\"}", 1);
        failedChild.markFailed("Prerequisite failed", null);
        jobRepository.save(failedChild);

        mockMvc.perform(post("/api/v1/jobs/" + failedChild.getId() + "/retry"))
                .andExpect(status().isConflict());

        // DLQ replay handles failed parent + child in a single pass without re-failing child
        // (4 total FAILED jobs exist from the checks above: Missing-Parent-Immediate, Delayed-Child-Dead-Parent, failedParent, failedChild)
        mockMvc.perform(post("/api/v1/jobs/dlq/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayedCount").value(4));
        assertEquals(JobStatus.QUEUED, jobRepository.findById(failedParent.getId()).orElseThrow().getStatus());
        assertEquals(JobStatus.QUEUED, jobRepository.findById(failedChild.getId()).orElseThrow().getStatus());
        assertEquals(JobStatus.FAILED, jobRepository.findById(
                jobRepository.findAll().stream()
                        .filter(j -> "Missing-Parent-Immediate".equals(j.getName()))
                        .findFirst().orElseThrow().getId()
        ).orElseThrow().getStatus());

        // Cyclic DAG reference detected -> 400 Bad Request
        Job nodeA = new Job("Node-A", JobType.COMPUTE, 0, "{\"dependsOnJobId\":\"cycle-b\"}", 1);
        nodeA.setId("cycle-a");
        Job nodeB = new Job("Node-B", JobType.COMPUTE, 0, "{\"dependsOnJobId\":\"cycle-a\"}", 1);
        nodeB.setId("cycle-b");
        jobRepository.saveAll(List.of(nodeA, nodeB));

        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Cycle-Child\",\"jobType\":\"COMPUTE\",\"payload\":\"{\\\"dependsOnJobId\\\":\\\"cycle-a\\\"}\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Cyclic DAG")));
    }

    @Test
    void testPurgeSkipsActiveDagParentAndMetricsAndTypeMismatchValidation() throws Exception {
        // Active QUEUED child protects SUCCEEDED parent during purgeTerminalJobs
        Job succeededParent = new Job("Succeeded-Parent", JobType.COMPUTE, 0, "{}", 1);
        succeededParent.markRunning("w1", null);
        succeededParent.markSucceeded(null);
        jobRepository.save(succeededParent);

        Job queuedChild = new Job("Queued-Child", JobType.COMPUTE, 0,
                "{\"dependsOnJobId\":\"" + succeededParent.getId() + "\"}", 1);
        jobRepository.save(queuedChild);

        Job unrelatedFailed = new Job("Unrelated-Failed", JobType.COMPUTE, 0, "{}", 1);
        unrelatedFailed.markRunning("w1", null);
        unrelatedFailed.markFailed("Err", null);
        jobRepository.save(unrelatedFailed);

        mockMvc.perform(delete("/api/v1/jobs/bulk/terminal"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purgedCount").value(1));

        org.junit.jupiter.api.Assertions.assertTrue(jobRepository.existsById(succeededParent.getId()));
        org.junit.jupiter.api.Assertions.assertFalse(jobRepository.existsById(unrelatedFailed.getId()));

        // Throughput excludes FAILED and CANCELLED jobs
        Job cancelledJob = new Job("Cancelled-Metric", JobType.COMPUTE, 0, "{}", 1);
        cancelledJob.markCancelled();
        jobRepository.save(cancelledJob);
        assertEquals(1.0, metricsService.getMetrics().throughputPerMinute());

        // Type mismatch query param returns 400 Bad Request instead of 500
        mockMvc.perform(get("/api/v1/jobs").param("status", "NOT_A_STATUS"))
                .andExpect(status().isBadRequest());

        // Manual retry clears stale workerId and queueWaitDurationMs
        Job retryable = new Job("Retry-Clear-Fields", JobType.COMPUTE, 0, "{}", 1);
        retryable.markRunning("worker-99", java.time.Instant.now());
        retryable.markFailed("Err", java.time.Instant.now());
        jobRepository.save(retryable);
        assertNotNull(retryable.getWorkerId());
        assertNotNull(retryable.getQueueWaitDurationMs());
        mockMvc.perform(post("/api/v1/jobs/" + retryable.getId() + "/retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workerId").doesNotExist())
                .andExpect(jsonPath("$.queueWaitDurationMs").doesNotExist());

        // BatchJobRequest enforces @Min/@Max priority and @Size on prefix
        mockMvc.perform(post("/api/v1/jobs/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":2,\"prefix\":\"ok\",\"priority\":99}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.priority").isNotEmpty());

        String longPrefix = "p".repeat(105);
        mockMvc.perform(post("/api/v1/jobs/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":2,\"prefix\":\"" + longPrefix + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.prefix").isNotEmpty());

        // Sequential batch step 1 ignores stray dependsOnJobId in custom payload
        String seqResp = mockMvc.perform(post("/api/v1/jobs/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":2,\"prefix\":\"clean-seq\",\"jobType\":\"COMPUTE\",\"isSequential\":true,\"payload\":\"{\\\"dependsOnJobId\\\":\\\"bogus-id\\\",\\\"limit\\\":1000}\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String step1Id = objectMapper.readTree(seqResp).get("jobIds").get(0).asText();
        Job step1 = jobRepository.findById(step1Id).orElseThrow();
        org.junit.jupiter.api.Assertions.assertFalse(step1.getPayload().contains("bogus-id"));
    }
}
