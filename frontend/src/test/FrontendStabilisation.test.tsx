import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { DashboardView } from '../components/dashboard/DashboardView';
import { RecentEventsFeed } from '../components/dashboard/RecentEventsFeed';
import { CreateJobModal } from '../components/jobs/CreateJobModal';
import { BatchSubmitModal } from '../components/jobs/BatchSubmitModal';
import { JobDetailsModal } from '../components/jobs/JobDetailsModal';
import { JobsExplorerView } from '../components/jobs/JobsExplorerView';
import { FailureLabView } from '../components/laboratory/FailureLabView';
import { BenchmarkView } from '../components/benchmark/BenchmarkView';
import { LiveWorkerView } from '../components/workers/LiveWorkerView';
import { App } from '../App';
import { api } from '../api/client';
import type { EngineMetrics, EngineStatus, Job } from '../types';

vi.mock('../api/client', () => ({
  api: {
    getJob: vi.fn(),
    getAttempts: vi.fn(),
    getEvents: vi.fn(),
    getJobDag: vi.fn(),
    getEngineStatus: vi.fn(),
    updateEngineSettings: vi.fn(),
    createBatch: vi.fn(),
    getJobs: vi.fn(),
    getDlq: vi.fn(),
    getMetrics: vi.fn(),
    getRecentEvents: vi.fn(),
    subscribeToEvents: vi.fn(() => vi.fn()),
  },
}));

globalThis.ResizeObserver = class ResizeObserver {
  observe() {}
  unobserve() {}
  disconnect() {}
};

const baseStatus: EngineStatus = {
  isRunning: true,
  isPaused: false,
  ecoMode: true,
  workerCount: 2,
  activeWorkers: 0,
  queueSize: 0,
  queueCapacity: 100,
  jvmUsedMemoryMb: 128,
  jvmMaxMemoryMb: 384,
  availableProcessors: 4,
  workers: [],
};

const baseMetrics: EngineMetrics = {
  totalJobs: 10,
  queuedJobs: 0,
  runningJobs: 0,
  retryWaitJobs: 0,
  succeededJobs: 10,
  failedJobs: 0,
  cancelledJobs: 0,
  successRatePercent: 100,
  failureRatePercent: 0,
  averageQueueWaitDurationMs: 5,
  averageExecutionDurationMs: 25,
  throughputPerMinute: 12,
  topFailureReasons: [],
};

describe('Frontend Stabilisation Regression Tests', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('DashboardView reflects SSE stream connectivity and SLA badges accurately', () => {
    const { rerender } = render(
      <DashboardView
        metrics={baseMetrics}
        status={baseStatus}
        events={[]}
        sseConnected={false}
        onRefresh={vi.fn()}
        onOpenCreateModal={vi.fn()}
        onOpenBatchModal={vi.fn()}
      />
    );
    expect(screen.getByText('SLA NORMAL')).toBeDefined();
    expect(screen.getByText('STREAM OFFLINE')).toBeDefined();

    rerender(
      <DashboardView
        metrics={{ ...baseMetrics, failedJobs: 3 }}
        status={baseStatus}
        events={[]}
        sseConnected={true}
        onRefresh={vi.fn()}
        onOpenCreateModal={vi.fn()}
        onOpenBatchModal={vi.fn()}
      />
    );
    expect(screen.getByText('DLQ ALERT (3)')).toBeDefined();
    expect(screen.getByText('STREAM LIVE')).toBeDefined();

    rerender(
      <DashboardView
        metrics={{ ...baseMetrics, failedJobs: 3 }}
        status={{ ...baseStatus, isPaused: true }}
        events={[]}
        sseConnected={true}
        onRefresh={vi.fn()}
        onOpenCreateModal={vi.fn()}
        onOpenBatchModal={vi.fn()}
      />
    );
    expect(screen.getByText('ENGINE PAUSED')).toBeDefined();
  });

  it('CreateJobModal validates JSON payload and resets state when reopened', async () => {
    const onSubmit = vi.fn().mockResolvedValue(undefined);
    const { rerender } = render(
      <CreateJobModal isOpen={true} onClose={vi.fn()} onSubmit={onSubmit} />
    );

    const nameInput = screen.getByPlaceholderText(/Daily Data Export/i) as HTMLInputElement;
    fireEvent.change(nameInput, { target: { value: 'Invalid-Json-Task' } });

    const payloadBox = screen.getByDisplayValue(/\{"limit": 5000\}/) as HTMLTextAreaElement;
    fireEvent.change(payloadBox, { target: { value: '{not-valid-json' } });

    fireEvent.click(screen.getByRole('button', { name: /Dispatch Job/i }));
    expect(await screen.findByText('Payload must be valid JSON')).toBeDefined();
    expect(onSubmit).not.toHaveBeenCalled();

    rerender(<CreateJobModal isOpen={false} onClose={vi.fn()} onSubmit={onSubmit} />);
    rerender(<CreateJobModal isOpen={true} onClose={vi.fn()} onSubmit={onSubmit} />);

    expect(screen.queryByText('Payload must be valid JSON')).toBeNull();
    expect((screen.getByPlaceholderText(/Daily Data Export/i) as HTMLInputElement).value).toBe('');
  });

  it('JobDetailsModal fetches live job telemetry via api.getJob', async () => {
    const initialJob: Job = {
      id: 'job-live-1',
      name: 'Live Trace Task',
      jobType: 'COMPUTE',
      status: 'QUEUED',
      priority: 1,
      payload: '{"limit":100}',
      attemptCount: 0,
      maxAttempts: 3,
      createdAt: new Date().toISOString(),
      version: 0,
    };

    vi.mocked(api.getJob).mockResolvedValue({
      ...initialJob,
      status: 'SUCCEEDED',
      attemptCount: 1,
      executionDurationMs: 42,
      version: 2,
    });
    vi.mocked(api.getAttempts).mockResolvedValue([]);
    vi.mocked(api.getEvents).mockResolvedValue([]);
    vi.mocked(api.getJobDag).mockResolvedValue({
      currentJob: initialJob,
      downstreamJobs: [],
      pipelineStep: 1,
    });

    render(
      <JobDetailsModal
        job={initialJob}
        onClose={vi.fn()}
        onRetry={vi.fn()}
        onCancel={vi.fn()}
      />
    );

    await waitFor(() => {
      expect(api.getJob).toHaveBeenCalledWith('job-live-1');
    });
    expect(await screen.findByText('Optimistic Version: 2')).toBeDefined();
  });

  it('BenchmarkView blocks execution safely when engine is paused', async () => {
    vi.mocked(api.getEngineStatus).mockResolvedValue({ ...baseStatus, isPaused: true });

    render(<BenchmarkView />);
    fireEvent.click(screen.getByRole('button', { name: /Run Scalability Suite/i }));

    expect(
      await screen.findByText('Engine is currently paused. Resume execution engine before running benchmarks.')
    ).toBeDefined();
    expect(api.createBatch).not.toHaveBeenCalled();
  });

  it('LiveWorkerView supports scaling up to 32 workers matching backend limits', () => {
    const onScale = vi.fn();
    const { rerender } = render(
      <LiveWorkerView
        status={{ ...baseStatus, workerCount: 16 }}
        onScaleWorkers={onScale}
      />
    );
    const scaleUpBtn = screen.getByTitle('Scale up 1 worker') as HTMLButtonElement;
    expect(scaleUpBtn.disabled).toBe(false);
    fireEvent.click(scaleUpBtn);
    expect(onScale).toHaveBeenCalledWith(17);

    rerender(
      <LiveWorkerView
        status={{ ...baseStatus, workerCount: 32 }}
        onScaleWorkers={onScale}
      />
    );
    expect((screen.getByTitle('Scale up 1 worker') as HTMLButtonElement).disabled).toBe(true);
  });

  it('LiveWorkerView displays 0 ms instead of Measuring when elapsedMs is 0', () => {
    render(
      <LiveWorkerView
        status={{
          ...baseStatus,
          activeWorkers: 1,
          workers: [
            {
              workerId: 'taskforge-worker-0',
              state: 'BUSY',
              currentJobId: 'job-0ms',
              currentJobName: 'Fast Task',
              attemptNumber: 1,
              elapsedMs: 0,
              progressPercent: 10,
              currentStage: 'Running',
              totalProcessed: 0,
              totalFailed: 0,
              avgDurationMs: 0,
            },
          ],
        }}
        onScaleWorkers={vi.fn()}
      />
    );
    expect(screen.getByText('0 ms')).toBeInTheDocument();
    expect(screen.queryByText('Measuring...')).toBeNull();
  });

  it('RecentEventsFeed renders valid times and never shows Invalid Date', () => {
    render(
      <RecentEventsFeed
        sseConnected={true}
        events={[
          {
            id: 101,
            jobId: 'job-abcdef12',
            eventType: 'JOB_SUCCEEDED',
            message: 'Completed cleanly',
            workerId: 'taskforge-worker-0',
            createdAt: '2026-12-07T12:00:00Z',
          },
        ]}
      />
    );
    expect(screen.queryByText('Invalid Date')).toBeNull();
    expect(screen.getByText('Completed cleanly')).toBeInTheDocument();
  });

  it('BatchSubmitModal aligns slider step with default count=20 and adapts for sequential DAG', () => {
    render(<BatchSubmitModal isOpen={true} onClose={vi.fn()} onSubmit={vi.fn()} />);
    const sliders = screen.getAllByRole('slider') as HTMLInputElement[];
    const countSlider = sliders[0];
    expect(countSlider.min).toBe('10');
    expect(countSlider.step).toBe('10');
    expect(countSlider.value).toBe('20');

    const seqToggle = screen.getByLabelText(/Execute as Sequential Workflow/i);
    fireEvent.click(seqToggle);
    expect(countSlider.min).toBe('2');
    expect(countSlider.step).toBe('1');
  });

  it('FailureLabView syncs maxAttempts/baseBackoffMs from status and allows up to 60000ms', async () => {
    const onLaunchScenario = vi.fn().mockResolvedValue({ submittedCount: 40, rejectedCount: 0, jobIds: [], message: 'ok' });
    render(
      <FailureLabView
        status={{ ...baseStatus, maxAttempts: 6, baseBackoffMs: 45000 }}
        onLaunchScenario={onLaunchScenario}
        onUpdateSettings={vi.fn().mockResolvedValue(undefined)}
        onTogglePause={vi.fn()}
        onClearData={vi.fn().mockResolvedValue(undefined)}
      />
    );

    const spinbuttons = screen.getAllByRole('spinbutton') as HTMLInputElement[];
    const backoffInput = spinbuttons.find((el) => el.max === '60000');
    expect(backoffInput).toBeDefined();
    expect(backoffInput!.value).toBe('45000');

    fireEvent.click(screen.getByRole('button', { name: /Dispatch 40 Tasks/i }));
    await waitFor(() => {
      expect(onLaunchScenario).toHaveBeenCalledWith(expect.objectContaining({ maxAttempts: 6 }));
    });
  });

  it('JobsExplorerView handles rejected inline cancel/retry without unhandled rejection', async () => {
    const sampleJob: Job = {
      id: 'job-fail-inline',
      name: 'Inline Reject Task',
      jobType: 'COMPUTE',
      status: 'FAILED',
      priority: 1,
      attemptCount: 1,
      maxAttempts: 3,
      createdAt: '2026-12-07T12:00:00Z',
      version: 1,
    };
    const onRetryJob = vi.fn().mockRejectedValue(new Error('Prerequisite failed'));
    render(
      <JobsExplorerView
        jobsData={{ content: [sampleJob], totalElements: 1, totalPages: 1, size: 15, number: 0 }}
        loading={false}
        searchQuery=""
        currentPage={0}
        onFilterChange={vi.fn()}
        onCreateJob={vi.fn()}
        onBatchSubmit={vi.fn()}
        onCancelJob={vi.fn()}
        onRetryJob={onRetryJob}
      />
    );

    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await waitFor(() => {
      expect(onRetryJob).toHaveBeenCalledWith('job-fail-inline');
    });
  });

  it('App does not reconnect SSE or reset telemetry polling when job filters change', async () => {
    vi.mocked(api.getEngineStatus).mockResolvedValue(baseStatus);
    vi.mocked(api.getMetrics).mockResolvedValue(baseMetrics);
    vi.mocked(api.getRecentEvents).mockResolvedValue([]);
    vi.mocked(api.getJobs).mockResolvedValue({ content: [], totalElements: 0, totalPages: 0, size: 15, number: 0 });
    vi.mocked(api.getDlq).mockResolvedValue({ content: [], totalElements: 0, totalPages: 0, size: 15, number: 0 });

    render(<App />);
    await waitFor(() => {
      expect(api.subscribeToEvents).toHaveBeenCalledTimes(1);
    });

    fireEvent.click(screen.getAllByRole('button', { name: /Job Queues & DLQ/i })[0]);
    const dlqBtn = await screen.findByRole('button', { name: /Dead Letter Queue/i });
    fireEvent.click(dlqBtn);

    await waitFor(() => {
      expect(api.getDlq).toHaveBeenCalled();
    });
    expect(api.subscribeToEvents).toHaveBeenCalledTimes(1);
  });

  it('api.subscribeToEvents coalesces onopen and CONNECTED into a single onConnect call per connection', async () => {
    const actual = await vi.importActual<typeof import('../api/client')>('../api/client');
    const listeners: Record<string, ((e?: any) => void)[]> = {};
    const mockInstance = {
      onopen: null as null | (() => void),
      onerror: null as null | ((e: any) => void),
      addEventListener: vi.fn((name: string, cb: (e?: any) => void) => {
        listeners[name] = listeners[name] || [];
        listeners[name].push(cb);
      }),
      close: vi.fn(),
    };
    const origEventSource = globalThis.EventSource;
    (globalThis as any).EventSource = vi.fn(() => mockInstance);

    try {
      const onConnect = vi.fn();
      const onError = vi.fn();
      const unsubscribe = actual.api.subscribeToEvents(vi.fn(), onError, onConnect);

      mockInstance.onopen?.();
      listeners['CONNECTED']?.forEach((cb) => cb());
      listeners['HEARTBEAT']?.forEach((cb) => cb());
      expect(onConnect).toHaveBeenCalledTimes(1);

      // Simulate disconnect + reconnect
      mockInstance.onerror?.(new Event('error'));
      expect(onError).toHaveBeenCalledTimes(1);
      mockInstance.onopen?.();
      listeners['CONNECTED']?.forEach((cb) => cb());
      expect(onConnect).toHaveBeenCalledTimes(2);

      unsubscribe();
      expect(mockInstance.close).toHaveBeenCalledTimes(1);
    } finally {
      (globalThis as any).EventSource = origEventSource;
    }
  });

  it('DashboardView quick dispatch respects status.maxAttempts', async () => {
    const onBatchSubmit = vi.fn().mockResolvedValue({ submittedCount: 10, rejectedCount: 0, jobIds: [], message: 'ok' });
    render(
      <DashboardView
        metrics={baseMetrics}
        status={{ ...baseStatus, maxAttempts: 6 }}
        events={[]}
        sseConnected={true}
        onRefresh={vi.fn()}
        onOpenCreateModal={vi.fn()}
        onOpenBatchModal={vi.fn()}
        onBatchSubmit={onBatchSubmit}
      />
    );

    fireEvent.click(screen.getByRole('button', { name: /10 Smoke Jobs/i }));
    await waitFor(() => {
      expect(onBatchSubmit).toHaveBeenCalledWith(expect.objectContaining({ maxAttempts: 6 }));
    });
  });

  it('JobsExplorerView handles rejected inline cancel without unhandled rejection', async () => {
    const queuedJob: Job = {
      id: 'job-cancel-inline',
      name: 'Inline Cancel Task',
      jobType: 'COMPUTE',
      status: 'QUEUED',
      priority: 1,
      attemptCount: 0,
      maxAttempts: 3,
      createdAt: '2026-12-07T12:00:00Z',
      version: 0,
    };
    const onCancelJob = vi.fn().mockRejectedValue(new Error('Already completed'));
    render(
      <JobsExplorerView
        jobsData={{ content: [queuedJob], totalElements: 1, totalPages: 1, size: 15, number: 0 }}
        loading={false}
        searchQuery=""
        currentPage={0}
        onFilterChange={vi.fn()}
        onCreateJob={vi.fn()}
        onBatchSubmit={vi.fn()}
        onCancelJob={onCancelJob}
        onRetryJob={vi.fn()}
      />
    );

    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    await waitFor(() => {
      expect(onCancelJob).toHaveBeenCalledWith('job-cancel-inline');
    });
  });
});
