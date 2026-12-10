package com.taskforge.event;

import com.taskforge.domain.Job;
import com.taskforge.domain.JobEvent;
import com.taskforge.domain.JobStatus;
import com.taskforge.repository.JobEventRepository;
import com.taskforge.security.SecretRedactor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;

@Service
public class JobEventPublisher {

    private final JobEventRepository eventRepository;
    private final SseEventBroadcaster sseBroadcaster;

    public JobEventPublisher(JobEventRepository eventRepository, SseEventBroadcaster sseBroadcaster) {
        this.eventRepository = eventRepository;
        this.sseBroadcaster = sseBroadcaster;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void publishEvent(String jobId, String jobName, String eventType, JobStatus status, String message, String workerId) {
        persistAndBroadcastAfterCommit(jobId, jobName, eventType, status, message, workerId);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void publishEvent(Job job, String eventType, String message) {
        persistAndBroadcastAfterCommit(job.getId(), job.getName(), eventType, job.getStatus(), message, job.getWorkerId());
    }

    private void persistAndBroadcastAfterCommit(
            String jobId,
            String jobName,
            String eventType,
            JobStatus status,
            String message,
            String workerId
    ) {
        String sanitizedMessage = SecretRedactor.redactText(message);
        JobEvent event = new JobEvent(jobId, eventType, sanitizedMessage, workerId);
        JobEvent saved = eventRepository.save(event);
        JobEvent effective = saved != null ? saved : event;
        Instant createdAt = effective.getCreatedAt() != null ? effective.getCreatedAt() : Instant.now();

        JobLifecycleEvent lifecycleEvent = new JobLifecycleEvent(
                effective.getId(),
                jobId,
                jobName,
                eventType,
                status,
                sanitizedMessage,
                workerId,
                createdAt
        );

        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sseBroadcaster.broadcast(lifecycleEvent);
                }
            });
        } else {
            sseBroadcaster.broadcast(lifecycleEvent);
        }
    }

    public void publishProgress(String jobId, String workerId, int percent, String stage) {
        sseBroadcaster.broadcastProgress(jobId, workerId, percent, stage);
    }
}
