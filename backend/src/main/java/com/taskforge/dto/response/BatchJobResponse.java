package com.taskforge.dto.response;

import java.util.List;

public record BatchJobResponse(
        int submittedCount,
        /** Legacy field name: persisted jobs staged outside the in-memory queue due to backpressure. */
        int rejectedCount,
        List<String> jobIds,
        String message
) {}
