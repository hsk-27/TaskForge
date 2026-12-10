package com.taskforge.engine;

import java.time.Duration;
import java.util.HashSet;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, bounded, priority-aware execution buffer.
 * Uses a single ReentrantLock + Condition to guarantee strict atomicity across
 * bounded capacity enforcement, O(1) deduplication, priority ordering, and FIFO tie-breaking.
 */
public class JobQueue {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final PriorityQueue<QueuedJobItem> queue;
    private final int capacity;
    private long seqCounter = 0L;
    private final Set<String> enqueuedJobIds = new HashSet<>();

    public JobQueue(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Queue capacity must be > 0, got " + capacity);
        }
        this.capacity = capacity;
        this.queue = new PriorityQueue<>(capacity);
    }

    public boolean offer(String jobId) {
        return offer(jobId, 0);
    }

    public boolean offer(String jobId, int priority) {
        Objects.requireNonNull(jobId, "jobId cannot be null");

        lock.lock();
        try {
            if (enqueuedJobIds.contains(jobId)) {
                return true;
            }
            if (queue.size() >= capacity) {
                return false;
            }
            QueuedJobItem item = new QueuedJobItem(jobId, priority, ++seqCounter);
            queue.offer(item);
            enqueuedJobIds.add(jobId);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    public String poll(Duration timeout) throws InterruptedException {
        QueuedJobItem item = pollItem(timeout);
        return item != null ? item.getJobId() : null;
    }

    public QueuedJobItem pollItem(Duration timeout) throws InterruptedException {
        long nanos = timeout != null ? Math.max(0L, timeout.toNanos()) : 0L;
        lock.lockInterruptibly();
        try {
            while (queue.isEmpty()) {
                if (nanos <= 0L) {
                    return null;
                }
                nanos = notEmpty.awaitNanos(nanos);
            }
            QueuedJobItem item = queue.poll();
            if (item != null) {
                enqueuedJobIds.remove(item.getJobId());
            }
            return item;
        } finally {
            lock.unlock();
        }
    }

    public String poll() {
        QueuedJobItem item = pollItem();
        return item != null ? item.getJobId() : null;
    }

    public QueuedJobItem pollItem() {
        lock.lock();
        try {
            QueuedJobItem item = queue.poll();
            if (item != null) {
                enqueuedJobIds.remove(item.getJobId());
            }
            return item;
        } finally {
            lock.unlock();
        }
    }

    public String peek() {
        lock.lock();
        try {
            QueuedJobItem item = queue.peek();
            return item != null ? item.getJobId() : null;
        } finally {
            lock.unlock();
        }
    }

    public boolean remove(String jobId) {
        if (jobId == null) return false;
        lock.lock();
        try {
            if (!enqueuedJobIds.remove(jobId)) {
                return false;
            }
            queue.removeIf(item -> item.getJobId().equals(jobId));
            return true;
        } finally {
            lock.unlock();
        }
    }

    public boolean contains(String jobId) {
        if (jobId == null) return false;
        lock.lock();
        try {
            return enqueuedJobIds.contains(jobId);
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    public int getCapacity() {
        return capacity;
    }

    public int remainingCapacity() {
        lock.lock();
        try {
            return Math.max(0, capacity - queue.size());
        } finally {
            lock.unlock();
        }
    }

    public boolean isEmpty() {
        lock.lock();
        try {
            return queue.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    public boolean isFull() {
        lock.lock();
        try {
            return queue.size() >= capacity;
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            queue.clear();
            enqueuedJobIds.clear();
        } finally {
            lock.unlock();
        }
    }
}
