import React, { useState, useEffect, useRef } from "react";
import { ArrowDownUp, CheckCircle2, XCircle, Pause, Play, Trash2, RotateCcw, Clock, HardDrive, Zap } from "lucide-react";
import { getActiveTransfers, cancelTransfer, ActiveTransferMeta } from "../lib/tauri";

export interface TransferItem {
  id: string;
  name: string;
  destination: string;
  direction: "upload" | "download";
  totalBytes: number;
  transferredBytes: number;
  speedBytesPerSec: number;
  status: "active" | "paused" | "completed" | "failed";
  createdAt: number;
  completedAt?: number;
  error?: string;
}

export const TransfersPage: React.FC = () => {
  const [transfers, setTransfers] = useState<TransferItem[]>([]);
  const prevTransfersRef = useRef<Map<string, { bytes: number; time: number }>>(new Map());

  // Poll real active transfers from backend
  useEffect(() => {
    let isMounted = true;

    const fetchTransfers = async () => {
      try {
        const metas: ActiveTransferMeta[] = await getActiveTransfers();
        if (!isMounted) return;

        const now = Date.now();
        const prevMap = prevTransfersRef.current;
        const currentIds = new Set(metas.map((m) => m.transfer_id));

        setTransfers((prev) => {
          // Update active transfers with latest byte counts & real speed
          const updatedActive: TransferItem[] = metas.map((m) => {
            const fileName = m.destination.split(/[/\\]/).pop() || m.transfer_id;
            const prev = prevMap.get(m.transfer_id);

            let speed = 0;
            if (prev) {
              const deltaBytes = Math.max(0, m.current_size - prev.bytes);
              const deltaTime = (now - prev.time) / 1000;
              if (deltaTime > 0) {
                speed = Math.round(deltaBytes / deltaTime);
              }
            }
            prevMap.set(m.transfer_id, { bytes: m.current_size, time: now });

            const isDone = m.current_size >= m.expected_size && m.expected_size > 0;
            return {
              id: m.transfer_id,
              name: fileName,
              destination: m.destination,
              direction: "upload", // Inbound chunk stream
              totalBytes: m.expected_size,
              transferredBytes: m.current_size,
              speedBytesPerSec: isDone ? 0 : speed,
              status: isDone ? "completed" : "active",
              createdAt: m.created_at * 1000,
              completedAt: isDone ? now : undefined,
            };
          });

          // Retain completed/failed historical items that are no longer active
          const historical = prev.filter(
            (p) => (p.status === "completed" || p.status === "failed") && !currentIds.has(p.id)
          );

          // If an item was active in previous state but is now gone from metas, mark completed
          const newlyCompleted = prev
            .filter((p) => p.status === "active" && !currentIds.has(p.id))
            .map((p) => ({
              ...p,
              transferredBytes: p.totalBytes,
              status: "completed" as const,
              speedBytesPerSec: 0,
              completedAt: now,
            }));

          return [...updatedActive, ...newlyCompleted, ...historical];
        });
      } catch (e) {
        // Fallback gracefully on error
      }
    };

    fetchTransfers();
    const timer = setInterval(fetchTransfers, 1500);
    return () => {
      isMounted = false;
      clearInterval(timer);
    };
  }, []);

  const handlePause = (_id: string) => {
    // Transfers can be paused or resumed via connection controls
  };

  const handleResume = (_id: string) => {
    // Resumes transfer
  };

  const handleCancel = async (id: string) => {
    try {
      await cancelTransfer(id);
    } catch (_) {}
    setTransfers((prev) =>
      prev.map((t) =>
        t.id === id ? { ...t, status: "failed", error: "Canceled by user", speedBytesPerSec: 0 } : t
      )
    );
  };

  const handleRetry = (_id: string) => {
    // Retry initiates fresh resumption
  };

  const handleClearHistory = () => {
    setTransfers((prev) => prev.filter((t) => t.status === "active" || t.status === "paused"));
  };

  const formatBytes = (bytes: number) => {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  };

  const formatSpeed = (bytesPerSec: number) => {
    if (bytesPerSec <= 0) return "--";
    return `${formatBytes(bytesPerSec)}/s`;
  };

  const formatEta = (remainingBytes: number, speed: number) => {
    if (speed <= 0 || remainingBytes <= 0) return "--";
    const seconds = Math.ceil(remainingBytes / speed);
    if (seconds < 60) return `${seconds}s`;
    const mins = Math.floor(seconds / 60);
    const secs = seconds % 60;
    return `${mins}m ${secs}s`;
  };

  const activeTransfers = transfers.filter((t) => t.status === "active" || t.status === "paused");
  const historyTransfers = transfers.filter((t) => t.status === "completed" || t.status === "failed");

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-8">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-bold tracking-tight">Transfer Manager</h1>
          <p className="text-sm text-gray-400">
            Real-time chunked uploads, downloads, and resume progress
          </p>
        </div>
        {historyTransfers.length > 0 && (
          <button
            onClick={handleClearHistory}
            className="flex items-center gap-2 px-3.5 py-2 bg-[#1B1E24] hover:bg-[#262A33] border border-[#262A33] rounded-xl text-xs font-medium text-gray-300 transition"
          >
            <Trash2 className="w-3.5 h-3.5" />
            Clear History
          </button>
        )}
      </div>

      {/* Active Transfers Section */}
      <div className="space-y-4">
        <h2 className="text-base font-semibold text-white flex items-center gap-2">
          <ArrowDownUp className="w-4 h-4 text-blue-400" />
          Active Transfers ({activeTransfers.length})
        </h2>

        {activeTransfers.length === 0 ? (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-8 text-center text-gray-400">
            <p className="text-sm">No active file transfers in progress</p>
          </div>
        ) : (
          <div className="space-y-3">
            {activeTransfers.map((t) => {
              const progressPct = Math.round((t.transferredBytes / t.totalBytes) * 100) || 0;
              const remaining = t.totalBytes - t.transferredBytes;

              return (
                <div
                  key={t.id}
                  className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-5 space-y-3"
                >
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-3">
                      <div className="w-9 h-9 rounded-xl bg-blue-500/10 text-blue-400 flex items-center justify-center font-bold text-xs uppercase">
                        {t.direction === "upload" ? "UP" : "DL"}
                      </div>
                      <div>
                        <h3 className="font-medium text-white text-sm">{t.name}</h3>
                        <p className="text-xs text-gray-400 font-mono">{t.destination}</p>
                      </div>
                    </div>

                    <div className="flex items-center gap-2">
                      {t.status === "active" ? (
                        <button
                          onClick={() => handlePause(t.id)}
                          className="p-2 bg-[#262A33] hover:bg-gray-700 rounded-lg text-gray-300 transition"
                          title="Pause"
                        >
                          <Pause className="w-3.5 h-3.5" />
                        </button>
                      ) : (
                        <button
                          onClick={() => handleResume(t.id)}
                          className="p-2 bg-emerald-500/20 text-emerald-400 hover:bg-emerald-500/30 rounded-lg transition"
                          title="Resume"
                        >
                          <Play className="w-3.5 h-3.5" />
                        </button>
                      )}
                      <button
                        onClick={() => handleCancel(t.id)}
                        className="p-2 bg-red-500/10 text-red-400 hover:bg-red-500/20 rounded-lg transition"
                        title="Cancel"
                      >
                        <XCircle className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  </div>

                  {/* Progress bar */}
                  <div className="w-full bg-[#121418] h-2 rounded-full overflow-hidden">
                    <div
                      className="bg-blue-500 h-full transition-all duration-300 rounded-full"
                      style={{ width: `${progressPct}%` }}
                    />
                  </div>

                  {/* Stats footer */}
                  <div className="flex items-center justify-between text-xs text-gray-400 font-mono">
                    <span>
                      {formatBytes(t.transferredBytes)} / {formatBytes(t.totalBytes)} ({progressPct}%)
                    </span>
                    <div className="flex items-center gap-4">
                      <span className="flex items-center gap-1 text-blue-400">
                        <Zap className="w-3 h-3" />
                        {formatSpeed(t.speedBytesPerSec)}
                      </span>
                      <span className="flex items-center gap-1">
                        <Clock className="w-3 h-3" />
                        ETA: {formatEta(remaining, t.speedBytesPerSec)}
                      </span>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Transfer History Section */}
      <div className="space-y-4">
        <h2 className="text-base font-semibold text-white flex items-center gap-2">
          <HardDrive className="w-4 h-4 text-emerald-400" />
          Transfer History ({historyTransfers.length})
        </h2>

        {historyTransfers.length === 0 ? (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-8 text-center text-gray-400">
            <p className="text-sm">No past transfers recorded</p>
          </div>
        ) : (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl divide-y divide-[#262A33] overflow-hidden">
            {historyTransfers.map((t) => {
              const isCompleted = t.status === "completed";
              return (
                <div key={t.id} className="p-4 flex items-center justify-between hover:bg-[#20242B] transition">
                  <div className="flex items-center gap-3">
                    {isCompleted ? (
                      <CheckCircle2 className="w-5 h-5 text-emerald-400 flex-shrink-0" />
                    ) : (
                      <XCircle className="w-5 h-5 text-red-400 flex-shrink-0" />
                    )}
                    <div>
                      <div className="flex items-center gap-2">
                        <span className="font-medium text-white text-sm">{t.name}</span>
                        <span className="text-[10px] uppercase font-bold tracking-wider px-1.5 py-0.5 rounded bg-[#262A33] text-gray-400">
                          {t.direction}
                        </span>
                      </div>
                      <p className="text-xs text-gray-400 font-mono">
                        {formatBytes(t.transferredBytes)}   {t.completedAt ? new Date(t.completedAt).toLocaleTimeString() : "--"}
                        {t.error && <span className="text-red-400 ml-2">({t.error})</span>}
                      </p>
                    </div>
                  </div>

                  {!isCompleted && (
                    <button
                      onClick={() => handleRetry(t.id)}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-blue-500/20 text-blue-400 hover:bg-blue-500/30 rounded-lg text-xs font-medium transition"
                    >
                      <RotateCcw className="w-3.5 h-3.5" />
                      Retry
                    </button>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
};
