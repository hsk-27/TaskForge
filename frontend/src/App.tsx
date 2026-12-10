import React, { useEffect, useState, useCallback } from 'react';
import { Header } from './components/layout/Header';
import { Sidebar, TabType } from './components/layout/Sidebar';
import { DashboardView } from './components/dashboard/DashboardView';
import { JobsExplorerView } from './components/jobs/JobsExplorerView';
import { LiveWorkerView } from './components/workers/LiveWorkerView';
import { FailureLabView } from './components/laboratory/FailureLabView';
import { BenchmarkView } from './components/benchmark/BenchmarkView';
import { CreateJobModal } from './components/jobs/CreateJobModal';
import { BatchSubmitModal } from './components/jobs/BatchSubmitModal';
import { CommandPaletteModal } from './components/common/CommandPaletteModal';
import { ChatbotDrawer } from './components/assistant/ChatbotDrawer';
import { ChatbotTrigger } from './components/assistant/ChatbotTrigger';
import { BatchJobResponse, EngineMetrics, EngineStatus, Job, JobEvent, PaginatedResponse } from './types';
import { api } from './api/client';
import { audioTelemetry } from './utils/audio';

export const App: React.FC = () => {
  const [activeTab, setActiveTab] = useState<TabType>('dashboard');
  const [status, setStatus] = useState<EngineStatus | null>(null);
  const [metrics, setMetrics] = useState<EngineMetrics | null>(null);
  const [events, setEvents] = useState<JobEvent[]>([]);
  const [jobsData, setJobsData] = useState<PaginatedResponse<Job>>({
    content: [],
    totalElements: 0,
    totalPages: 0,
    size: 15,
    number: 0,
  });
  const [sseConnected, setSseConnected] = useState(false);
  const [jobsLoading, setJobsLoading] = useState(false);
  const [toast, setToast] = useState<{ text: string; tone: 'info' | 'success' | 'error' } | null>(null);
  const toastTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);

  const notify = useCallback((text: string, tone: 'info' | 'success' | 'error' = 'info') => {
    setToast({ text, tone });
    if (toastTimerRef.current) {
      clearTimeout(toastTimerRef.current);
    }
    toastTimerRef.current = setTimeout(() => {
      toastTimerRef.current = null;
      setToast(null);
    }, 4500);
  }, []);

  // Filters for Jobs tab
  const [statusFilter, setStatusFilter] = useState<string | undefined>();
  const [typeFilter, setTypeFilter] = useState<string | undefined>();
  const [searchQuery, setSearchQuery] = useState('');
  const [currentPage, setCurrentPage] = useState(0);

  // Modals & Drawers
  const [isCreateOpen, setIsCreateOpen] = useState(false);
  const [isBatchOpen, setIsBatchOpen] = useState(false);
  const [isCommandPaletteOpen, setIsCommandPaletteOpen] = useState(false);
  const [isChatOpen, setIsChatOpen] = useState(false);

  // Fetch telemetry
  const refreshTelemetry = useCallback(async () => {
    try {
      const [statusRes, metricsRes] = await Promise.all([
        api.getEngineStatus(),
        api.getMetrics(),
      ]);
      setStatus(statusRes);
      setMetrics(metricsRes);
    } catch (err) {
      console.error('Failed to refresh telemetry:', err);
    }
  }, []);

  // Fetch jobs list
  const refreshJobs = useCallback(async () => {
    setJobsLoading(true);
    try {
      const res = (statusFilter === 'FAILED' && !typeFilter && !searchQuery)
        ? await api.getDlq(currentPage, 15)
        : await api.getJobs({
            status: statusFilter,
            jobType: typeFilter,
            search: searchQuery,
            page: currentPage,
            size: 15,
          });
      setJobsData(res);
    } catch (err) {
      console.error('Failed to load jobs list:', err);
    } finally {
      setJobsLoading(false);
    }
  }, [statusFilter, typeFilter, searchQuery, currentPage]);

  const refreshJobsRef = React.useRef(refreshJobs);
  useEffect(() => {
    refreshJobsRef.current = refreshJobs;
  }, [refreshJobs]);

  // Initial telemetry load + periodic polling (independent of job filter changes)
  useEffect(() => {
    refreshTelemetry();
    api.getRecentEvents().then(setEvents).catch(console.error);

    const interval = setInterval(refreshTelemetry, 3000);
    return () => clearInterval(interval);
  }, [refreshTelemetry]);

  // Refresh jobs whenever active filters/page change
  useEffect(() => {
    refreshJobs();
  }, [refreshJobs]);

  // Cleanup toast timer only on unmount
  useEffect(() => {
    return () => {
      if (toastTimerRef.current) {
        clearTimeout(toastTimerRef.current);
        toastTimerRef.current = null;
      }
    };
  }, []);

  // Global Keyboard Shortcuts (Ctrl+K: Command Palette, Ctrl+/: Assistant)
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setIsCommandPaletteOpen((prev) => !prev);
      } else if ((e.ctrlKey || e.metaKey) && e.key === '/') {
        e.preventDefault();
        setIsChatOpen((prev) => !prev);
      }
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, []);

  // Telemetry: Client-Side Event Throttling
  // When a burst of 100 jobs runs, SSE events arrive in rapid succession.
  // Throttling table refetches to at most once per 350ms prevents UI thread congestion and maintains 60 FPS.
  const refreshTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);

  const scheduleThrottledRefresh = useCallback(() => {
    if (refreshTimerRef.current) return;
    refreshTimerRef.current = setTimeout(() => {
      refreshTimerRef.current = null;
      refreshTelemetry();
      refreshJobsRef.current();
    }, 350);
  }, [refreshTelemetry]);

  // Subscribe to real-time SSE stream with live progress handler (remains stable across filter/page changes)
  useEffect(() => {
    const unsubscribe = api.subscribeToEvents(
      (newEvent) => {
        setSseConnected(true);
        // Prepend new event immediately to buffer, deduplicating by ID
        setEvents((prev) => {
          if (newEvent.id != null) {
            return [newEvent, ...prev.filter((e) => e.id !== newEvent.id)].slice(0, 50);
          }
          return [newEvent, ...prev.slice(0, 49)];
        });

        // Audio chime on milestone events
        if (newEvent.eventType === 'JOB_SUCCEEDED') {
          audioTelemetry.jobCompleted();
        } else if (newEvent.eventType === 'JOB_FAILED') {
          audioTelemetry.jobFailed();
        }

        // Schedule throttled HTTP refetch
        scheduleThrottledRefresh();
      },
      () => {
        setSseConnected(false);
      },
      () => {
        setSseConnected(true);
        api.getRecentEvents().then(setEvents).catch(() => {});
        refreshTelemetry();
        refreshJobsRef.current();
      },
      // Real-time progress updates handler
      (progress) => {
        setStatus((prev) => {
          if (!prev || !prev.workers) return prev;
          const updatedWorkers = prev.workers.map((w) => {
            if (w.workerId === progress.workerId || w.currentJobId === progress.jobId) {
              return {
                ...w,
                progressPercent: progress.progressPercent,
                currentStage: progress.stage,
              };
            }
            return w;
          });
          return { ...prev, workers: updatedWorkers };
        });
      },
      () => {
        setSseConnected(true);
      }
    );

    return () => {
      unsubscribe();
      if (refreshTimerRef.current) {
        clearTimeout(refreshTimerRef.current);
        refreshTimerRef.current = null;
      }
    };
  }, [scheduleThrottledRefresh, refreshTelemetry]);

  // Handlers
  const handleTogglePause = async () => {
    try {
      if (status?.isPaused) {
        const res = await api.resumeEngine();
        setStatus(res);
        notify('Execution engine resumed', 'success');
      } else {
        const res = await api.pauseEngine();
        setStatus(res);
        notify('Execution engine paused', 'info');
      }
    } catch (err: any) {
      notify(`Error toggling engine: ${err.message}`, 'error');
    }
  };

  const handleToggleEcoMode = async () => {
    try {
      const current = status?.ecoMode ?? true;
      const res = await api.toggleEcoMode(!current);
      setStatus(res);
      notify(`Eco-Mode ${res.ecoMode ? 'enabled' : 'disabled'}`, 'info');
    } catch (err: any) {
      notify(`Error toggling Eco-Mode: ${err.message}`, 'error');
    }
  };

  const handleCreateJob = async (jobData: any) => {
    await api.createJob(jobData);
    audioTelemetry.burstSubmitted();
    refreshJobs();
    refreshTelemetry();
    notify('Job submitted to execution queue', 'success');
  };

  const handleBatchSubmit = async (batchData: any): Promise<BatchJobResponse> => {
    const res = await api.createBatch(batchData);
    audioTelemetry.burstSubmitted();
    refreshJobs();
    refreshTelemetry();
    if (res.rejectedCount > 0) {
      notify(res.message, 'info');
    } else {
      notify(res.message, 'success');
    }
    return res;
  };

  const handleCancelJob = async (id: string) => {
    try {
      await api.cancelJob(id);
      refreshJobs();
      refreshTelemetry();
      notify('Job cancellation requested', 'info');
    } catch (err: any) {
      notify(`Failed to cancel job: ${err.message}`, 'error');
      throw err;
    }
  };

  const handleRetryJob = async (id: string) => {
    try {
      const retried = await api.retryJob(id);
      refreshJobs();
      refreshTelemetry();
      if (retried.status === 'FAILED' || retried.status === 'CANCELLED') {
        notify(`Job could not be queued (status: ${retried.status})`, 'error');
      } else {
        notify('Job re-queued for execution', 'success');
      }
    } catch (err: any) {
      notify(`Failed to retry job: ${err.message}`, 'error');
      throw err;
    }
  };

  const handleClearData = async () => {
    if (!window.confirm('Clear all jobs, execution attempts, and event logs? This action cannot be undone.')) {
      return;
    }
    try {
      await api.clearData();
      refreshJobs();
      refreshTelemetry();
      setEvents([]);
      notify('Workspace jobs and telemetry cleared', 'info');
    } catch (err: any) {
      notify(`Failed to clear data: ${err.message}`, 'error');
    }
  };

  const handleScaleWorkers = async (newCount: number) => {
    try {
      const res = await api.updateEngineSettings({ workerCount: newCount });
      setStatus(res);
      notify(`Worker pool adjusted to ${res.workerCount} thread(s)`, 'success');
    } catch (err: any) {
      notify(`Failed to scale workers: ${err.message}`, 'error');
    }
  };

  const handleUpdateSettings = async (settings: any) => {
    try {
      const res = await api.updateEngineSettings(settings);
      setStatus(res);
      notify('Engine settings updated', 'success');
    } catch (err: any) {
      notify(`Failed to update settings: ${err.message}`, 'error');
      throw err;
    }
  };

  const handleReplayDlq = async () => {
    try {
      const res = await api.replayDlq();
      audioTelemetry.burstSubmitted();
      notify(`DLQ Replay: ${res.replayedCount} jobs re-entered execution queue`, 'success');
      refreshJobs();
      refreshTelemetry();
    } catch (err: any) {
      notify(`Error replaying DLQ: ${err.message}`, 'error');
    }
  };

  const handleExportDiagnostics = async () => {
    try {
      const dump = await api.exportDiagnostics();
      const blob = new Blob([JSON.stringify(dump, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `taskforge-diagnostics-${new Date().toISOString().replace(/[:.]/g, '-')}.json`;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      URL.revokeObjectURL(url);
      notify('Diagnostic snapshot downloaded', 'success');
    } catch (err: any) {
      notify(`Export error: ${err.message}`, 'error');
    }
  };

  const handleFilterChange = (newStatus?: string, newType?: string, search?: string, page: number = 0) => {
    setStatusFilter(newStatus);
    setTypeFilter(newType);
    setSearchQuery(search || '');
    setCurrentPage(page);
  };

  return (
    <div className="min-h-screen flex flex-col bg-[#08090a] text-zinc-100 font-sans">
      <Header
        status={status}
        sseConnected={sseConnected}
        onTogglePause={handleTogglePause}
        onToggleEcoMode={handleToggleEcoMode}
        onClearData={handleClearData}
        onOpenCommandPalette={() => setIsCommandPaletteOpen(true)}
        onOpenChat={() => setIsChatOpen(true)}
      />

      {toast && (
        <div
          role="status"
          className={`fixed top-14 right-5 z-50 px-3.5 py-2 rounded-md border text-xs font-medium shadow-xl backdrop-blur-sm transition-all flex items-center gap-2 ${
            toast.tone === 'error'
              ? 'bg-rose-950/90 border-rose-500/40 text-rose-200'
              : toast.tone === 'success'
                ? 'bg-emerald-950/90 border-emerald-500/40 text-emerald-200'
                : 'bg-[#121316]/95 border-indigo-500/40 text-zinc-100'
          }`}
        >
          <span>{toast.text}</span>
          <button
            type="button"
            onClick={() => setToast(null)}
            className="text-zinc-400 hover:text-zinc-200 ml-1"
            aria-label="Dismiss notification"
          >
            &times;
          </button>
        </div>
      )}

      <div className="flex flex-1 flex-col md:flex-row overflow-hidden">
        <Sidebar activeTab={activeTab} onSelectTab={setActiveTab} />

        <main className="flex-1 overflow-y-auto p-5 bg-[#08090a]">
          <div className="max-w-7xl mx-auto">
            {activeTab === 'dashboard' && (
              <DashboardView
                metrics={metrics}
                status={status}
                events={events}
                sseConnected={sseConnected}
                onRefresh={() => {
                  refreshTelemetry();
                  refreshJobs();
                }}
                onOpenCreateModal={() => setIsCreateOpen(true)}
                onOpenBatchModal={() => setIsBatchOpen(true)}
                onBatchSubmit={handleBatchSubmit}
                onNotify={notify}
              />
            )}

            {activeTab === 'jobs' && (
              <JobsExplorerView
                jobsData={jobsData}
                loading={jobsLoading}
                statusFilter={statusFilter}
                typeFilter={typeFilter}
                searchQuery={searchQuery}
                currentPage={currentPage}
                defaultMaxAttempts={status?.maxAttempts}
                onFilterChange={handleFilterChange}
                onRefresh={() => {
                  refreshTelemetry();
                  refreshJobs();
                }}
                onNotify={notify}
                onCreateJob={handleCreateJob}
                onBatchSubmit={handleBatchSubmit}
                onCancelJob={handleCancelJob}
                onRetryJob={handleRetryJob}
              />
            )}

            {activeTab === 'workers' && (
              <LiveWorkerView
                status={status}
                onScaleWorkers={handleScaleWorkers}
              />
            )}

            {activeTab === 'laboratory' && (
              <FailureLabView
                status={status}
                onLaunchScenario={handleBatchSubmit}
                onUpdateSettings={handleUpdateSettings}
                onTogglePause={handleTogglePause}
                onClearData={handleClearData}
                onRefresh={() => {
                  refreshTelemetry();
                  refreshJobs();
                }}
              />
            )}

            {activeTab === 'benchmark' && <BenchmarkView />}
          </div>
        </main>
      </div>

      <CreateJobModal
        isOpen={isCreateOpen}
        defaultMaxAttempts={status?.maxAttempts}
        onClose={() => setIsCreateOpen(false)}
        onSubmit={handleCreateJob}
      />
      <BatchSubmitModal
        isOpen={isBatchOpen}
        defaultMaxAttempts={status?.maxAttempts}
        onClose={() => setIsBatchOpen(false)}
        onSubmit={async (batch) => {
          await handleBatchSubmit(batch);
        }}
      />
      <CommandPaletteModal
        isOpen={isCommandPaletteOpen}
        onClose={() => setIsCommandPaletteOpen(false)}
        onDispatchBatch={(count, isSequential) => {
          handleBatchSubmit({
            count,
            prefix: isSequential ? 'etl-pipeline' : 'batch-run',
            jobType: undefined,
            failureRate: 0.1,
            simulatedDurationMs: 80,
            maxAttempts: status?.maxAttempts,
            isSequential,
          }).catch((err: any) => notify(`Batch dispatch error: ${err.message}`, 'error'));
        }}
        onTogglePause={handleTogglePause}
        onToggleEco={handleToggleEcoMode}
        onScaleWorkers={handleScaleWorkers}
        onClearData={handleClearData}
        onReplayDlq={handleReplayDlq}
        onExport={handleExportDiagnostics}
        onNavigateTab={(tab) => setActiveTab(tab)}
        onFilterChange={(st) => handleFilterChange(st)}
        isPaused={status?.isPaused ?? false}
        isEco={status?.ecoMode ?? true}
      />
      <ChatbotDrawer
        isOpen={isChatOpen}
        onClose={() => setIsChatOpen(false)}
        onActionExecuted={() => {
          refreshTelemetry();
          refreshJobs();
        }}
      />
      <ChatbotTrigger
        isOpen={isChatOpen}
        onClick={() => setIsChatOpen(true)}
      />
    </div>
  );
};
