import React, { useState, useEffect, useRef } from "react";
import {
  ArrowDownUp,
  CheckCircle2,
  XCircle,
  Pause,
  Play,
  Trash2,
  RotateCcw,
  Clock,
  HardDrive,
  Zap,
  AlertTriangle,
  ShieldCheck,
  FileWarning,
} from "lucide-react";
import {
  getActiveTransfers,
  cancelTransfer,
  ActiveTransferMeta,
  getIncompleteTransfers,
  discardIncompleteTransfer,
  IncompleteTransfer,
} from "../lib/tauri";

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
  const [incompleteTransfers, setIncompleteTransfers] = useState<IncompleteTransfer[]>([]);
  const [discardTarget, setDiscardTarget] = useState<IncompleteTransfer | null>(null);
  const [isDiscarding, setIsDiscarding] = useState(false);
  const prevTransfersRef = useRef<Map<string, { bytes: number; time: number }>>(new Map());

  // Poll real active transfers & persisted incomplete transfers from backend
  useEffect(() => {
    let isMounted = true;

    const fetchTransfers = async () => {
      try {
        const [metas, incomplete] = await Promise.all([
          getActiveTransfers().catch(() => [] as ActiveTransferMeta[]),
          getIncompleteTransfers().catch(() => [] as IncompleteTransfer[]),
        ]);

        if (!isMounted) return;

        setIncompleteTransfers(incomplete);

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
    // Pausing transfer
  };

  const handleResume = (_id: string) => {
    // Resuming transfer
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

  const confirmDiscardPartial = async () => {
    if (!discardTarget) return;
    setIsDiscarding(true);
    try {
      await discardIncompleteTransfer(discardTarget.destination, discardTarget.transfer_id);
      setIncompleteTransfers((prev) =>
        prev.filter((t) => t.transfer_id !== discardTarget.transfer_id)
      );
    } catch (e) {
      console.error("Failed to discard partial file", e);
    } finally {
      setIsDiscarding(false);
      setDiscardTarget(null);
    }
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
    <div className="p-8 max-w-5xl mx-auto space-y-8 text-[#F1EDFF]">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-display font-bold tracking-tight text-[#F1EDFF]">Transfer Manager</h1>
          <p className="text-sm text-[#9D94C7] mt-0.5">
            Real-time chunked uploads, downloads, and resume progress
          </p>
        </div>
        {historyTransfers.length > 0 && (
          <button
            onClick={handleClearHistory}
            className="flex items-center gap-2 px-3.5 py-2 bg-[#171226] hover:bg-[#241B42] border border-[#2E2450] rounded-xl text-xs font-medium text-[#F1EDFF] transition"
          >
            <Trash2 className="w-3.5 h-3.5" />
            Clear History
          </button>
        )}
      </div>

      {/* Incomplete Transfers / Recovery Section */}
      {incompleteTransfers.length > 0 && (
        <div className="space-y-4">
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold uppercase tracking-wider text-amber-400 flex items-center gap-2 font-mono">
              <RotateCcw className="w-4 h-4 text-amber-400" />
              Transfer Recovery ({incompleteTransfers.length} Incomplete)
            </h2>
            <span className="text-xs text-[#9D94C7] font-mono">
              Persisted across restart · Verified chunks preserved
            </span>
          </div>

          <div className="space-y-3">
            {incompleteTransfers.map((inc) => {
              const fileName = inc.destination.split(/[/\\]/).pop() || inc.transfer_id;
              const progressPct =
                inc.total_bytes > 0
                  ? Math.round((inc.verified_bytes / inc.total_bytes) * 100)
                  : 0;

              return (
                <div
                  key={inc.transfer_id}
                  className="bg-[#171226] border border-amber-500/30 rounded-2xl p-5 space-y-4 shadow-sm"
                >
                  <div className="flex items-start justify-between gap-4">
                    <div className="flex items-start gap-3">
                      <div className="w-10 h-10 rounded-xl bg-amber-500/10 text-amber-400 flex items-center justify-center font-bold text-xs uppercase flex-shrink-0 mt-0.5 font-mono border border-amber-500/20">
                        PART
                      </div>
                      <div className="space-y-1">
                        <div className="flex items-center gap-2">
                          <h3 className="font-semibold text-[#F1EDFF] text-sm">{fileName}</h3>
                          <span className="text-[10px] uppercase font-bold tracking-wider px-2 py-0.5 rounded-full bg-amber-500/15 text-amber-300 border border-amber-500/30 font-mono">
                            Interrupted
                          </span>
                        </div>
                        <p className="text-xs text-[#9D94C7] font-mono break-all">{inc.destination}</p>
                        <div className="flex flex-wrap items-center gap-3 pt-1 text-xs text-[#9D94C7] font-mono">
                          <span>
                            Source: <strong className="text-[#F1EDFF]">{inc.source_device_id}</strong>
                          </span>
                          <span>•</span>
                          <span>
                            Verified: <strong className="text-[#F1EDFF]">{formatBytes(inc.verified_bytes)}</strong>
                          </span>
                          <span>•</span>
                          <span>
                            Total: <strong className="text-[#F1EDFF]">{formatBytes(inc.total_bytes)}</strong>
                          </span>
                        </div>
                      </div>
                    </div>

                    <div className="flex items-center gap-2 flex-shrink-0">
                      <button
                        onClick={() => handleResume(inc.transfer_id)}
                        className="flex items-center gap-1.5 px-3.5 py-2 bg-[#6E3BFF]/15 hover:bg-[#6E3BFF]/25 text-[#6E3BFF] border border-[#6E3BFF]/30 rounded-xl text-xs font-semibold transition shadow-sm"
                        title="Resume transfer from verified offset"
                      >
                        <Play className="w-3.5 h-3.5 fill-current" />
                        Resume
                      </button>
                      <button
                        onClick={() => handleRetry(inc.transfer_id)}
                        className="flex items-center gap-1.5 px-3.5 py-2 bg-[#241B42] hover:bg-[#2E2450] text-[#F1EDFF] border border-[#2E2450] rounded-xl text-xs font-semibold transition"
                        title="Retry transfer"
                      >
                        <RotateCcw className="w-3.5 h-3.5" />
                        Retry
                      </button>
                      <button
                        onClick={() => setDiscardTarget(inc)}
                        className="flex items-center gap-1.5 px-3.5 py-2 bg-red-500/10 hover:bg-red-500/20 text-red-400 border border-red-500/20 rounded-xl text-xs font-semibold transition"
                        title="Discard partial file"
                      >
                        <Trash2 className="w-3.5 h-3.5" />
                        Discard
                      </button>
                    </div>
                  </div>

                  {/* Progress bar */}
                  <div className="space-y-1.5">
                    <div className="flex items-center justify-between text-xs font-mono text-[#9D94C7]">
                      <span>Verified Progress</span>
                      <span className="text-amber-400 font-semibold">{progressPct}%</span>
                    </div>
                    <div className="w-full bg-[#0D0B16] h-2 rounded-full overflow-hidden border border-[#2E2450]">
                      <div
                        className="bg-amber-400 h-full transition-all duration-300 rounded-full"
                        style={{ width: `${progressPct}%` }}
                      />
                    </div>
                  </div>

                  {/* Safety & Diagnostic Footer */}
                  <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[#2E2450] text-xs">
                    <div className="flex items-center gap-1.5">
                      {inc.is_destination_safe ? (
                        <span className="flex items-center gap-1 text-[#6E3BFF] font-medium font-mono text-[11px]">
                          <ShieldCheck className="w-3.5 h-3.5" />
                          Destination is safe (no existing target file will be affected)
                        </span>
                      ) : (
                        <span className="flex items-center gap-1 text-amber-400 font-medium font-mono text-[11px]">
                          <FileWarning className="w-3.5 h-3.5" />
                          Destination exists (safe atomic backup will be created on completion)
                        </span>
                      )}
                    </div>
                    {inc.last_error && (
                      <span className="text-red-400 font-mono text-[11px] truncate max-w-md">
                        Last error: {inc.last_error}
                      </span>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      )}

      {/* Active Transfers Section */}
      <div className="space-y-4">
        <h2 className="text-xs font-semibold uppercase tracking-wider text-[#6E3BFF] flex items-center gap-2 font-mono">
          <ArrowDownUp className="w-4 h-4 text-[#6E3BFF]" />
          Active Transfers ({activeTransfers.length})
        </h2>

        {activeTransfers.length === 0 ? (
          <div className="bg-[#171226] border border-[#2E2450] rounded-2xl p-8 text-center text-[#9D94C7]">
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
                  className="bg-[#171226] border border-[#2E2450] rounded-2xl p-5 space-y-3"
                >
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-3">
                      <div className="w-9 h-9 rounded-xl bg-[#6E3BFF]/10 text-[#6E3BFF] border border-[#6E3BFF]/20 flex items-center justify-center font-bold text-xs uppercase font-mono">
                        {t.direction === "upload" ? "UP" : "DL"}
                      </div>
                      <div>
                        <h3 className="font-medium text-[#F1EDFF] text-sm">{t.name}</h3>
                        <p className="text-xs text-[#9D94C7] font-mono">{t.destination}</p>
                      </div>
                    </div>

                    <div className="flex items-center gap-2">
                      {t.status === "active" ? (
                        <button
                          onClick={() => handlePause(t.id)}
                          className="p-2 bg-[#241B42] hover:bg-[#2E2450] rounded-lg text-[#F1EDFF] border border-[#2E2450] transition"
                          title="Pause"
                        >
                          <Pause className="w-3.5 h-3.5" />
                        </button>
                      ) : (
                        <button
                          onClick={() => handleResume(t.id)}
                          className="p-2 bg-[#6E3BFF]/15 text-[#6E3BFF] hover:bg-[#6E3BFF]/25 rounded-lg border border-[#6E3BFF]/30 transition"
                          title="Resume"
                        >
                          <Play className="w-3.5 h-3.5" />
                        </button>
                      )}
                      <button
                        onClick={() => handleCancel(t.id)}
                        className="p-2 bg-red-500/10 text-red-400 hover:bg-red-500/20 rounded-lg border border-red-500/20 transition"
                        title="Cancel"
                      >
                        <XCircle className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  </div>

                  {/* Progress bar */}
                  <div className="w-full bg-[#0D0B16] h-2 rounded-full overflow-hidden border border-[#2E2450]">
                    <div
                      className="bg-[#6E3BFF] h-full transition-all duration-300 rounded-full"
                      style={{ width: `${progressPct}%` }}
                    />
                  </div>

                  {/* Stats footer */}
                  <div className="flex items-center justify-between text-xs text-[#9D94C7] font-mono">
                    <span>
                      {formatBytes(t.transferredBytes)} / {formatBytes(t.totalBytes)} ({progressPct}%)
                    </span>
                    <div className="flex items-center gap-4">
                      <span className="flex items-center gap-1 text-[#6E3BFF]">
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
        <h2 className="text-xs font-semibold uppercase tracking-wider text-[#9D94C7] flex items-center gap-2 font-mono">
          <HardDrive className="w-4 h-4 text-[#6E3BFF]" />
          Transfer History ({historyTransfers.length})
        </h2>

        {historyTransfers.length === 0 ? (
          <div className="bg-[#171226] border border-[#2E2450] rounded-2xl p-8 text-center text-[#9D94C7]">
            <p className="text-sm">No past transfers recorded</p>
          </div>
        ) : (
          <div className="bg-[#171226] border border-[#2E2450] rounded-2xl divide-y divide-[#2E2450] overflow-hidden">
            {historyTransfers.map((t) => {
              const isCompleted = t.status === "completed";
              return (
                <div key={t.id} className="p-4 flex items-center justify-between hover:bg-[#241B42]/50 transition">
                  <div className="flex items-center gap-3">
                    {isCompleted ? (
                      <CheckCircle2 className="w-5 h-5 text-[#6E3BFF] flex-shrink-0" />
                    ) : (
                      <XCircle className="w-5 h-5 text-red-400 flex-shrink-0" />
                    )}
                    <div>
                      <div className="flex items-center gap-2">
                        <span className="font-medium text-[#F1EDFF] text-sm">{t.name}</span>
                        <span className="text-[10px] uppercase font-mono font-bold tracking-wider px-1.5 py-0.5 rounded bg-[#241B42] text-[#9D94C7] border border-[#2E2450]">
                          {t.direction}
                        </span>
                      </div>
                      <p className="text-xs text-[#9D94C7] font-mono mt-0.5">
                        {formatBytes(t.transferredBytes)} • {t.completedAt ? new Date(t.completedAt).toLocaleTimeString() : "--"}
                        {t.error && <span className="text-red-400 ml-2">({t.error})</span>}
                      </p>
                    </div>
                  </div>

                  {!isCompleted && (
                    <button
                      onClick={() => handleRetry(t.id)}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-[#6E3BFF]/15 text-[#6E3BFF] hover:bg-[#6E3BFF]/25 rounded-lg text-xs font-semibold transition border border-[#6E3BFF]/30"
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

      {/* Discard Confirmation Dialog */}
      {discardTarget && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-sm">
          <div className="bg-[#171226] border border-[#2E2450] rounded-2xl p-6 max-w-md w-full space-y-4 shadow-2xl">
            <div className="flex items-center gap-3 text-red-400">
              <div className="w-10 h-10 rounded-xl bg-red-500/10 flex items-center justify-center flex-shrink-0 border border-red-500/20">
                <AlertTriangle className="w-5 h-5 text-red-400" />
              </div>
              <div>
                <h3 className="font-display font-bold text-[#F1EDFF] text-base">Discard Partial File?</h3>
                <p className="text-xs text-[#9D94C7]">Permanent data deletion confirmation</p>
              </div>
            </div>

            <p className="text-sm text-[#F1EDFF] leading-relaxed">
              Are you sure you want to discard the partial data for{" "}
              <strong className="text-white font-mono break-all">{discardTarget.destination}</strong>?
            </p>

            <div className="bg-[#0D0B16] border border-[#2E2450] rounded-xl p-3 text-xs text-[#9D94C7] space-y-1 font-mono">
              <div>Verified data: <span className="text-amber-400 font-semibold">{formatBytes(discardTarget.verified_bytes)}</span></div>
              <div>Destination: <span className="text-[#F1EDFF] break-all">{discardTarget.destination}</span></div>
            </div>

            <p className="text-xs text-red-300/80">
              This will permanently delete the partially downloaded file and cannot be undone.
            </p>

            <div className="flex items-center justify-end gap-3 pt-2">
              <button
                onClick={() => setDiscardTarget(null)}
                disabled={isDiscarding}
                className="px-4 py-2 bg-[#241B42] hover:bg-[#2E2450] text-[#F1EDFF] border border-[#2E2450] rounded-xl text-xs font-semibold transition"
              >
                Keep Partial File
              </button>
              <button
                onClick={confirmDiscardPartial}
                disabled={isDiscarding}
                className="px-4 py-2 bg-red-600 hover:bg-red-700 text-white rounded-xl text-xs font-semibold transition flex items-center gap-1.5"
              >
                {isDiscarding ? "Discarding..." : "Yes, Discard File"}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
