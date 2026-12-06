import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { DashboardView } from '../components/dashboard/DashboardView';
import { CreateJobModal } from '../components/jobs/CreateJobModal';
import { JobDetailsModal } from '../components/jobs/JobDetailsModal';
import { BenchmarkView } from '../components/benchmark/BenchmarkView';
import { LiveWorkerView } from '../components/workers/LiveWorkerView';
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
});
