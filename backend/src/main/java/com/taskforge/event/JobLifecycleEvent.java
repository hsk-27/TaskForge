package com.taskforge.event;

import com.taskforge.domain.JobStatus;

import java.time.Instant;

public record JobLifecycleEvent(
        Long id,
        String jobId,
        String jobName,
        String eventType,
        JobStatus status,
        String message,
        String workerId,
        Instant createdAt
) {}
