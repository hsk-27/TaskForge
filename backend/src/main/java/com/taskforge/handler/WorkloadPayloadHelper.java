package com.taskforge.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.domain.Job;

/**
 * Shared JSON payload parameter parsing and deterministic fault/latency helpers
 * for TaskForge workload handlers.
 */
public final class WorkloadPayloadHelper {

    private WorkloadPayloadHelper() {
    }

    public static JsonNode parseJson(ObjectMapper mapper, String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        String trimmed = payload.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        try {
            return mapper.readTree(trimmed);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static Integer extractOptionalDurationMs(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.has("durationMs") && node.get("durationMs").isNumber()) {
            return clampDuration(node.get("durationMs").asInt());
        }
        if (node.has("simulatedDurationMs") && node.get("simulatedDurationMs").isNumber()) {
            return clampDuration(node.get("simulatedDurationMs").asInt());
        }
        return null;
    }

    public static int extractDurationMs(JsonNode node, int defaultMs) {
        Integer explicit = extractOptionalDurationMs(node);
        return explicit != null ? explicit : defaultMs;
    }

    public static double extractFailureRate(JsonNode node) {
        if (node == null || !node.has("failureRate") || !node.get("failureRate").isNumber()) {
            return 0.0;
        }
        double raw = node.get("failureRate").asDouble(0.0);
        if (Double.isNaN(raw)) return 0.0;
        return Math.max(0.0, Math.min(1.0, raw));
    }

    public static double computeDeterministicRoll(Job job) {
        String key = (job.getId() != null ? job.getId() : "job") + "-" + job.getAttemptCount();
        long hash = Math.abs((long) key.hashCode());
        return (hash % 1000) / 1000.0;
    }

    public static String checkFailureRate(Job job, JsonNode node) {
        double rate = extractFailureRate(node);
        if (rate <= 0.0) {
            return null;
        }
        double roll = computeDeterministicRoll(job);
        if (roll < rate) {
            return String.format("Simulated rate failure (roll=%.2f < rate=%.2f): Transient workload fault", roll, rate);
        }
        return null;
    }

    public static void sleepInterruptibly(long durationMs) throws InterruptedException {
        if (durationMs <= 0) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Worker thread interrupted");
            }
            return;
        }
        long deadline = System.currentTimeMillis() + durationMs;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Worker thread interrupted during workload execution");
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            Thread.sleep(Math.min(50L, remaining));
        }
    }

    private static int clampDuration(int ms) {
        return Math.min(10000, Math.max(0, ms));
    }
}
