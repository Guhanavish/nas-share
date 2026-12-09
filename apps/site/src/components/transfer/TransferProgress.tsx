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
    <div className="w-full p-6 rounded-xl border border-[#2E2450] bg-[#171226] space-y-6">
      {/* Transfer Header */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pb-4 border-b border-[#2E2450]">
        <div className="space-y-1">
          <div className="flex items-center gap-2">
            <span className="relative flex h-2 w-2">
              <span className="motion-safe:animate-ping absolute inline-flex h-full w-full rounded-full bg-[#6E3BFF] opacity-75" />
              <span className="relative inline-flex rounded-full h-2 w-2 bg-[#6E3BFF]" />
            </span>
            <span className="font-mono text-xs text-[#6E3BFF] uppercase tracking-wider">
              Simulated transfer
            </span>
            <span className="text-[11px] font-mono text-[#9D94C7]">
              ({currentFileIndex + 1} of {totalFiles})
            </span>
          </div>
          <p className="text-sm font-medium text-[#F1EDFF] truncate max-w-md" title={currentFileName}>
            {currentFileName}
          </p>
        </div>

        <button
          type="button"
          onClick={onCancel}
          className="self-start sm:self-auto flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-[#2E2450] text-xs font-mono text-[#9D94C7] hover:text-[#F1EDFF] hover:border-rose-400 hover:bg-rose-400/10 active:translate-y-px transition cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6E3BFF]"
        >
          <XCircle className="w-3.5 h-3.5" />
          <span>Cancel</span>
        </button>
      </div>

      {/* Segmented Chunk Progress Bar */}
      <div className="space-y-2">
        <div className="flex items-center justify-between text-xs font-mono">
          <span className="text-[#9D94C7]">
            {formatBytes(transferredBytes)} / {formatBytes(totalBytes)} • {currentChunks} / {totalChunks} chunks
          </span>
          <span className="text-[#6E3BFF] font-semibold">{clampedPercent.toFixed(0)}%</span>
        </div>

        {/* 24 Segmented Cells */}
        <div
          role="progressbar"
          aria-label="Transfer progress"
          aria-valuenow={Math.round(clampedPercent)}
          aria-valuemin={0}
          aria-valuemax={100}
          className="grid grid-cols-24 gap-1 w-full bg-[#0D0B16] p-1 rounded-lg border border-[#2E2450]"
        >
          {Array.from({ length: CELL_COUNT }).map((_, i) => {
            const cellFill = Math.min(Math.max(normalizedProgress * CELL_COUNT - i, 0), 1);

            return (
              <div
                key={i}
                className="h-3 bg-[#171226] rounded-[2px] overflow-hidden"
              >
                <div
                  className="h-full bg-[#6E3BFF] origin-left"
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
        <div className="p-3 rounded-lg bg-[#241B42] border border-[#2E2450] space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] font-mono text-[#9D94C7] uppercase">
            <HardDrive className="w-3.5 h-3.5 text-[#6E3BFF]" />
            <span>Transferred</span>
          </div>
          <p className="text-sm font-mono font-medium text-[#F1EDFF]">
            {formatBytes(transferredBytes)}
          </p>
          <span className="text-[11px] font-mono text-[#9D94C7]">Total: {formatBytes(totalBytes)}</span>
        </div>

        <div className="p-3 rounded-lg bg-[#241B42] border border-[#2E2450] space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] font-mono text-[#9D94C7] uppercase">
            <CheckCircle2 className="w-3.5 h-3.5 text-[#6E3BFF]" />
            <span>Status</span>
          </div>
          <p className="text-sm font-mono font-medium text-[#F1EDFF]">
            Simulated
          </p>
          <span className="text-[11px] font-mono text-[#9D94C7]">No network packets</span>
        </div>

        <div className="p-3 rounded-lg bg-[#241B42] border border-[#2E2450] space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] font-mono text-[#9D94C7] uppercase">
            <Activity className="w-3.5 h-3.5 text-[#6E3BFF]" />
            <span>Channel</span>
          </div>
          <p className="text-xs font-mono font-medium text-[#F1EDFF] truncate">
            In-Browser Demo
          </p>
          <span className="text-[11px] font-mono text-[#9D94C7]">Zero server storage</span>
        </div>
      </div>
    </div>
  );
}
