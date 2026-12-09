import { formatBytes } from "../../lib/site";
import { Activity, XCircle, HardDrive, CheckCircle2 } from "lucide-react";
import { usePrefersReducedMotion } from "../../lib/usePrefersReducedMotion";

interface TransferProgressProps {
  currentFileName: string;
  currentFileIndex: number;
  totalFiles: number;
  transferredBytes: number;
  totalBytes: number;
  percent: number;
  onCancel: () => void;
}

export function TransferProgress({
  currentFileName,
  currentFileIndex,
  totalFiles,
  transferredBytes,
  totalBytes,
  percent,
  onCancel,
}: TransferProgressProps) {
  const clampedPercent = Math.min(Math.max(percent, 0), 100);
  const normalizedProgress = clampedPercent / 100;
  const reduced = usePrefersReducedMotion();

  // 24 segmented cells
  const CELL_COUNT = 24;
  const totalChunks = Math.max(1, Math.round(totalBytes / (64 * 1024)));
  const currentChunks = Math.min(totalChunks, Math.round(normalizedProgress * totalChunks));

  return (
    <div className="w-full p-6 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] space-y-6">
      {/* Transfer Header */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pb-4 border-b border-[#DDD6C6]">
        <div className="space-y-1">
          <div className="flex items-center gap-2">
            <span className="relative flex h-2 w-2">
              <span className="motion-safe:animate-ping absolute inline-flex h-full w-full rounded-full bg-[#1E4FD8] opacity-75" />
              <span className="relative inline-flex rounded-full h-2 w-2 bg-[#1E4FD8]" />
            </span>
            <span className="font-mono text-xs text-[#1E4FD8] uppercase tracking-wider">
              Simulated transfer
            </span>
            <span className="text-[11px] font-mono text-[#6A7078]">
              ({currentFileIndex + 1} of {totalFiles})
            </span>
          </div>
          <p className="text-sm font-medium text-[#161A22] truncate max-w-md" title={currentFileName}>
            {currentFileName}
          </p>
        </div>

        <button
          type="button"
          onClick={onCancel}
          className="self-start sm:self-auto flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-[#DDD6C6] text-xs font-mono text-[#6A7078] hover:text-[#161A22] hover:border-rose-400 hover:bg-rose-400/10 active:translate-y-px transition cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#1E4FD8]"
        >
          <XCircle className="w-3.5 h-3.5" />
          <span>Cancel</span>
        </button>
      </div>

      {/* Segmented Chunk Progress Bar */}
      <div className="space-y-2">
        <div className="flex items-center justify-between text-xs font-mono">
          <span className="text-[#6A7078]">
            {formatBytes(transferredBytes)} / {formatBytes(totalBytes)} • {currentChunks} / {totalChunks} chunks
          </span>
          <span className="text-[#1E4FD8] font-semibold">{clampedPercent.toFixed(0)}%</span>
        </div>

        {/* 24 Segmented Cells */}
        <div
          role="progressbar"
          aria-label="Transfer progress"
          aria-valuenow={Math.round(clampedPercent)}
          aria-valuemin={0}
          aria-valuemax={100}
          className="grid grid-cols-24 gap-1 w-full bg-[#F4F1EA] p-1 rounded-lg border border-[#DDD6C6]"
        >
          {Array.from({ length: CELL_COUNT }).map((_, i) => {
            const cellFill = Math.min(Math.max(normalizedProgress * CELL_COUNT - i, 0), 1);

            return (
              <div
                key={i}
                className="h-3 bg-[#FFFFFF] rounded-[2px] overflow-hidden"
              >
                <div
                  className="h-full bg-[#1E4FD8] origin-left"
                  style={{
                    transform: `scaleX(${cellFill})`,
                    transition: reduced ? "none" : "transform 120ms linear",
                  }}
                />
              </div>
            );
          })}
        </div>
      </div>

      {/* Honest Transfer Metrics */}
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-3 pt-2">
        <div className="p-3 rounded-lg bg-[#E9E4D8] border border-[#DDD6C6] space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] font-mono text-[#6A7078] uppercase">
            <HardDrive className="w-3.5 h-3.5 text-[#1E4FD8]" />
            <span>Transferred</span>
          </div>
          <p className="text-sm font-mono font-medium text-[#161A22]">
            {formatBytes(transferredBytes)}
          </p>
          <span className="text-[11px] font-mono text-[#6A7078]">Total: {formatBytes(totalBytes)}</span>
        </div>

        <div className="p-3 rounded-lg bg-[#E9E4D8] border border-[#DDD6C6] space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] font-mono text-[#6A7078] uppercase">
            <CheckCircle2 className="w-3.5 h-3.5 text-[#1E4FD8]" />
            <span>Status</span>
          </div>
          <p className="text-sm font-mono font-medium text-[#161A22]">
            Simulated
          </p>
          <span className="text-[11px] font-mono text-[#6A7078]">No network packets</span>
        </div>

        <div className="p-3 rounded-lg bg-[#E9E4D8] border border-[#DDD6C6] space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] font-mono text-[#6A7078] uppercase">
            <Activity className="w-3.5 h-3.5 text-[#1E4FD8]" />
            <span>Channel</span>
          </div>
          <p className="text-xs font-mono font-medium text-[#161A22] truncate">
            In-Browser Demo
          </p>
          <span className="text-[11px] font-mono text-[#6A7078]">Zero server storage</span>
        </div>
      </div>
    </div>
  );
}
