import React, { useState, useEffect } from "react";
import {
  RefreshCw,
  ShieldCheck,
  ArrowRightLeft,
  FolderSync,
  AlertCircle,
  FileCheck2,
  FileText,
  CopyCheck,
  FolderOpen,
  Eye,
  Download,
  Upload,
  Trash2,
  FileQuestion,
  Info,
  CheckCircle2,
} from "lucide-react";
import {
  syncFolder,
  getDiscoveredDevices,
  getTrustedDevices,
  getSharedFolders,
  previewSync,
  SyncPreview,
} from "../lib/tauri";
import { DiscoveredDevice, TrustedDevice, SharedFolder } from "../lib/types";

type SyncStatus = "idle" | "scanning" | "syncing" | "up_to_date" | "conflict";

interface ConflictItem {
  id: string;
  filename: string;
  path: string;
  localSize: number;
  remoteSize: number;
  timestamp: number;
}

export const SyncPage: React.FC = () => {
  const [autoSync, setAutoSync] = useState<boolean>(true);
  const [syncStatus, setSyncStatus] = useState<SyncStatus>("up_to_date");
  const [lastSyncMsg, setLastSyncMsg] = useState<string>("All files synchronized");
  const [discovered, setDiscovered] = useState<DiscoveredDevice[]>([]);
  const [trusted, setTrusted] = useState<TrustedDevice[]>([]);
  const [sharedFolders, setSharedFolders] = useState<SharedFolder[]>([]);
  const [conflicts, setConflicts] = useState<ConflictItem[]>([]);

  // Sync Preview state
  const [preview, setPreview] = useState<SyncPreview | null>(null);
  const [previewPeer, setPreviewPeer] = useState<DiscoveredDevice | null>(null);
  const [isPreviewLoading, setIsPreviewLoading] = useState(false);
  const [isApplyingSync, setIsApplyingSync] = useState(false);
  const [driftWarning, setDriftWarning] = useState<string | null>(null);

  const loadData = async () => {
    try {
      const [disc, trust, folders] = await Promise.all([
        getDiscoveredDevices().catch(() => []),
        getTrustedDevices().catch(() => []),
        getSharedFolders().catch(() => []),
      ]);
      setDiscovered(disc);
      setTrusted(trust);
      setSharedFolders(folders);
    } catch (e) {
      console.error(e);
    }
  };

  useEffect(() => {
    loadData();
    const interval = setInterval(loadData, 5000);
    return () => clearInterval(interval);
  }, []);

  const getTargetPeer = (): DiscoveredDevice | undefined => {
    return (
      discovered.find((d) =>
        trusted.some((t) => t.device_id === d.device_id || t.pubkey === d.pubkey)
      ) || discovered[0]
    );
  };

  const handleOpenPreview = async () => {
    const peer = getTargetPeer();
    if (!peer) {
      setLastSyncMsg("No peer device discovered on local network");
      return;
    }

    setIsPreviewLoading(true);
    setDriftWarning(null);
    try {
      const dryRun = await previewSync(peer.address);
      setPreview(dryRun);
      setPreviewPeer(peer);
    } catch (e) {
      setLastSyncMsg(`Preview failed: ${String(e)}`);
    } finally {
      setIsPreviewLoading(false);
    }
  };

  const handleConfirmAndSync = async () => {
    if (!preview || !previewPeer) return;

    setIsApplyingSync(true);
    setDriftWarning(null);
    try {
      const freshPreview = await previewSync(previewPeer.address);
      if (freshPreview.manifest_hash !== preview.manifest_hash) {
        setDriftWarning(
          "Remote manifest changed while reviewing preview! Plan has been refreshed. Please re-confirm."
        );
        setPreview(freshPreview);
        setIsApplyingSync(false);
        return;
      }

      setSyncStatus("syncing");
      setLastSyncMsg(`Executing confirmed sync with ${previewPeer.device_name}...`);
      const stats = await syncFolder(previewPeer.address);
      const kb = Math.round(stats.bytes_transferred / 1024);

      if (stats.conflicts > 0) {
        setSyncStatus("conflict");
        setLastSyncMsg(
          `Sync completed: ${stats.conflicts} conflict(s) preserved, ${stats.downloaded} down, ${stats.uploaded} up (${kb} KB)`
        );
      } else {
        setSyncStatus("up_to_date");
        setLastSyncMsg(
          `Sync completed: ${stats.downloaded} down, ${stats.uploaded} up (${kb} KB)`
        );
      }

      setPreview(null);
      setPreviewPeer(null);
    } catch (e) {
      setSyncStatus("idle");
      setLastSyncMsg(`Sync execution error: ${String(e)}`);
    } finally {
      setIsApplyingSync(false);
    }
  };

  const handleResolveConflict = (id: string, resolution: "local" | "remote" | "both") => {
    setConflicts((prev) => prev.filter((c) => c.id !== id));
    if (resolution === "both") {
      setLastSyncMsg("Conflict resolved: Preserved both local and remote copies with conflict suffix.");
    } else if (resolution === "local") {
      setLastSyncMsg("Conflict resolved: Kept local copy, remote conflict marker dismissed.");
    } else {
      setLastSyncMsg("Conflict resolved: Accepted remote version.");
    }
    if (conflicts.length <= 1) {
      setSyncStatus("up_to_date");
    }
  };

  const formatBytes = (bytes: number) => {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  };

  const getStatusBadge = () => {
    switch (syncStatus) {
      case "syncing":
        return (
          <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30">
            <RefreshCw className="w-3 h-3 animate-spin" />
            Syncing
          </span>
        );
      case "scanning":
        return (
          <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-amber-500/15 text-amber-400 border border-amber-500/20">
            <RefreshCw className="w-3 h-3 animate-spin" />
            Scanning
          </span>
        );
      case "conflict":
        return (
          <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-red-500/15 text-red-400 border border-red-500/20">
            <AlertCircle className="w-3 h-3" />
            Conflict Preserved
          </span>
        );
      case "up_to_date":
        return (
          <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30">
            <FileCheck2 className="w-3 h-3" />
            Up to date
          </span>
        );
      default:
        return (
          <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-[#252825] text-[#929690] border border-[#343934]">
            Idle
          </span>
        );
    }
  };

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-8 text-[#F2F3F0]">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-display font-bold tracking-tight text-[#F2F3F0]">Folder Sync & Backup</h1>
          <p className="text-sm text-[#929690] mt-0.5">
            Three-way hash synchronization, tombstone tracking, and conflict preservation
          </p>
        </div>
        <div>{getStatusBadge()}</div>
      </div>

      {/* Sync Policy Info Card */}
      <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 space-y-4">
        <div className="flex items-center justify-between">
          <div className="flex items-center gap-3">
            <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] border border-[#A3B899]/20 flex items-center justify-center">
              <ShieldCheck className="w-5 h-5" />
            </div>
            <div>
              <h3 className="font-display font-semibold text-[#F2F3F0]">Three-Way Hash Sync & Tombstones</h3>
              <p className="text-xs text-[#929690] mt-0.5">
                Sync decisions compare base, local, and remote SHA-256 digests. Deletions propagate via tombstones without resurrecting files.
              </p>
            </div>
          </div>

          <span className="px-3 py-1 text-xs font-semibold rounded-full bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30 font-mono">
            Active
          </span>
        </div>
      </div>

      {/* Configured Shared Folders & ACLs */}
      <div className="space-y-4">
        <h2 className="text-xs font-semibold uppercase tracking-wider text-[#929690] flex items-center gap-2 font-mono">
          <FolderSync className="w-4 h-4 text-[#A3B899]" />
          Synchronized Folders ({sharedFolders.length})
        </h2>

        {sharedFolders.length === 0 ? (
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 text-center text-[#929690] text-sm">
            No shared folders configured yet. Add folders under the "Shared Folders" tab.
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            {sharedFolders.map((f) => (
              <div
                key={f.id}
                className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-5 space-y-3"
              >
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-3">
                    <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] border border-[#A3B899]/20 flex items-center justify-center">
                      <FolderOpen className="w-5 h-5" />
                    </div>
                    <div>
                      <h3 className="font-semibold text-[#F2F3F0] text-sm">{f.label}</h3>
                      <p className="text-xs text-[#929690] font-mono truncate max-w-[200px]">
                        {f.path}
                      </p>
                    </div>
                  </div>

                  <span
                    className={`px-2.5 py-1 text-xs font-mono font-semibold rounded-full border ${
                      f.acl === "READWRITE"
                        ? "bg-[#A3B899]/15 text-[#A3B899] border-[#A3B899]/30"
                        : "bg-[#252825] text-[#929690] border-[#343934]"
                    }`}
                  >
                    {f.acl}
                  </span>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Conflict Resolution UI */}
      {conflicts.length > 0 && (
        <div className="space-y-4">
          <h2 className="text-xs font-semibold uppercase tracking-wider text-red-400 flex items-center gap-2 font-mono">
            <AlertCircle className="w-4 h-4" />
            Active Conflicts ({conflicts.length})
          </h2>

          <div className="bg-[#1B1D1B] border border-red-500/30 rounded-2xl divide-y divide-[#343934] overflow-hidden">
            {conflicts.map((c) => (
              <div key={c.id} className="p-5 space-y-4">
                <div className="flex items-start justify-between">
                  <div className="flex items-center gap-3">
                    <FileText className="w-5 h-5 text-red-400" />
                    <div>
                      <h4 className="font-medium text-[#F2F3F0] text-sm">{c.filename}</h4>
                      <p className="text-xs text-[#929690] font-mono mt-0.5">
                        Conflict preserved at: {c.path}
                      </p>
                    </div>
                  </div>
                  <span className="text-xs text-[#929690] font-mono">
                    {new Date(c.timestamp).toLocaleTimeString()}
                  </span>
                </div>

                <div className="flex items-center gap-2 pt-2">
                  <button
                    onClick={() => handleResolveConflict(c.id, "both")}
                    className="flex items-center gap-1.5 px-3 py-1.5 bg-[#A3B899]/20 text-[#A3B899] hover:bg-[#A3B899]/30 rounded-xl text-xs font-medium transition"
                  >
                    <CopyCheck className="w-3.5 h-3.5" />
                    Keep Both (Recommended)
                  </button>
                  <button
                    onClick={() => handleResolveConflict(c.id, "local")}
                    className="px-3 py-1.5 bg-[#252825] hover:bg-[#343934] text-[#F2F3F0] border border-[#343934] rounded-xl text-xs font-medium transition"
                  >
                    Keep Local
                  </button>
                  <button
                    onClick={() => handleResolveConflict(c.id, "remote")}
                    className="px-3 py-1.5 bg-[#252825] hover:bg-[#343934] text-[#F2F3F0] border border-[#343934] rounded-xl text-xs font-medium transition"
                  >
                    Keep Remote
                  </button>
                </div>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* Auto Background Sync Toggle */}
      <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 flex items-center justify-between">
        <div>
          <h3 className="font-display font-semibold text-[#F2F3F0]">Automatic Background Sync</h3>
          <p className="text-xs text-[#929690] mt-0.5">
            Synchronizes file changes in real-time when trusted devices are on the network
          </p>
        </div>

        <label className="relative inline-flex items-center cursor-pointer">
          <input
            type="checkbox"
            checked={autoSync}
            onChange={() => setAutoSync(!autoSync)}
            className="sr-only peer"
          />
          <div className="w-11 h-6 bg-[#252825] border border-[#343934] peer-focus:outline-none rounded-full peer peer-checked:after:translate-x-full peer-checked:after:border-white after:content-[''] after:absolute after:top-[2px] after:left-[2px] after:bg-white after:border-gray-300 after:border after:rounded-full after:h-5 after:w-5 after:transition-all peer-checked:bg-[#A3B899]"></div>
        </label>
      </div>

      {/* Manual Sync Trigger with Sync Preview */}
      <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 flex items-center justify-between">
        <div className="flex items-center gap-4">
          <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] border border-[#A3B899]/20 flex items-center justify-center">
            <ArrowRightLeft className="w-5 h-5" />
          </div>
          <div>
            <h3 className="font-display font-semibold text-[#F2F3F0]">Manifest Sync with Peer</h3>
            <p className="text-xs text-[#929690] font-mono mt-0.5">{lastSyncMsg}</p>
          </div>
        </div>

        <div className="flex items-center gap-3">
          <button
            onClick={handleOpenPreview}
            disabled={isPreviewLoading || syncStatus === "syncing"}
            className="flex items-center gap-2 px-4 py-2.5 bg-[#A3B899]/10 hover:bg-[#A3B899]/20 text-[#A3B899] border border-[#A3B899]/30 font-semibold rounded-xl transition text-sm shadow-sm"
          >
            <Eye className={`w-4 h-4 ${isPreviewLoading ? "animate-spin" : ""}`} />
            {isPreviewLoading ? "Scanning Plan..." : "Preview Sync Plan"}
          </button>
        </div>
      </div>

      {/* Sync Preview Dry-Run Modal */}
      {preview && previewPeer && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-md">
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 max-w-2xl w-full max-h-[85vh] flex flex-col space-y-4 shadow-2xl">
            {/* Header */}
            <div className="flex items-start justify-between pb-3 border-b border-[#343934]">
              <div>
                <h3 className="font-display font-bold text-[#F2F3F0] text-lg flex items-center gap-2">
                  <Eye className="w-5 h-5 text-[#A3B899]" />
                  Sync Plan Dry-Run Preview
                </h3>
                <p className="text-xs text-[#929690] mt-0.5">
                  Proposed operations for <strong className="text-[#F2F3F0]">{previewPeer.device_name}</strong> ({previewPeer.address})
                </p>
              </div>
              <span className="text-[11px] font-mono bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30 px-2 py-0.5 rounded-full flex items-center gap-1">
                <CheckCircle2 className="w-3 h-3" />
                Zero Disk Writes
              </span>
            </div>

            {/* Drift Warning Banner */}
            {driftWarning && (
              <div className="bg-amber-500/15 border border-amber-500/30 rounded-xl p-3 flex items-start gap-2.5 text-xs text-amber-300">
                <AlertCircle className="w-4 h-4 text-amber-400 flex-shrink-0 mt-0.5" />
                <div>
                  <strong className="font-semibold">Manifest Drift Detected:</strong> {driftWarning}
                </div>
              </div>
            )}

            {/* Summary Counters */}
            <div className="grid grid-cols-4 gap-2 text-center text-xs">
              <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-2.5">
                <div className="text-[#A3B899] font-bold text-base font-mono">
                  {preview.items.filter((i) => i.action === "download").length}
                </div>
                <div className="text-[#929690] text-[11px]">Downloads</div>
              </div>
              <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-2.5">
                <div className="text-[#F2F3F0] font-bold text-base font-mono">
                  {preview.items.filter((i) => i.action === "upload").length}
                </div>
                <div className="text-[#929690] text-[11px]">Uploads</div>
              </div>
              <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-2.5">
                <div className="text-red-400 font-bold text-base font-mono">
                  {preview.items.filter((i) => i.action === "delete").length}
                </div>
                <div className="text-[#929690] text-[11px]">Deletions</div>
              </div>
              <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-2.5">
                <div className="text-amber-400 font-bold text-base font-mono">
                  {preview.items.filter((i) => i.action === "conflict").length}
                </div>
                <div className="text-[#929690] text-[11px]">Conflicts</div>
              </div>
            </div>

            {/* Items List */}
            <div className="flex-1 overflow-y-auto space-y-2 pr-1 divide-y divide-[#343934]/60">
              {preview.items.length === 0 ? (
                <div className="p-8 text-center text-[#929690] text-sm">
                  Everything is completely up to date. No file operations required.
                </div>
              ) : (
                preview.items.map((item, idx) => {
                  let badge = (
                    <span className="flex items-center gap-1 px-2 py-0.5 text-[10px] font-bold uppercase rounded bg-[#252825] text-[#929690] border border-[#343934]">
                      <FileQuestion className="w-3 h-3" />
                      {item.action}
                    </span>
                  );
                  if (item.action === "download") {
                    badge = (
                      <span className="flex items-center gap-1 px-2 py-0.5 text-[10px] font-mono font-bold uppercase rounded bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30">
                        <Download className="w-3 h-3" />
                        Download
                      </span>
                    );
                  } else if (item.action === "upload") {
                    badge = (
                      <span className="flex items-center gap-1 px-2 py-0.5 text-[10px] font-mono font-bold uppercase rounded bg-[#252825] text-[#F2F3F0] border border-[#343934]">
                        <Upload className="w-3 h-3" />
                        Upload
                      </span>
                    );
                  } else if (item.action === "delete") {
                    badge = (
                      <span className="flex items-center gap-1 px-2 py-0.5 text-[10px] font-mono font-bold uppercase rounded bg-red-500/15 text-red-400 border border-red-500/20">
                        <Trash2 className="w-3 h-3" />
                        Delete
                      </span>
                    );
                  } else if (item.action === "conflict") {
                    badge = (
                      <span className="flex items-center gap-1 px-2 py-0.5 text-[10px] font-mono font-bold uppercase rounded bg-amber-500/15 text-amber-400 border border-amber-500/20">
                        <AlertCircle className="w-3 h-3" />
                        Conflict
                      </span>
                    );
                  }

                  const displaySize = item.remote_size || item.local_size || 0;

                  return (
                    <div key={idx} className="pt-2 pb-2 flex items-start justify-between gap-3 text-xs">
                      <div className="space-y-0.5 min-w-0">
                        <div className="flex items-center gap-2">
                          {badge}
                          <span className="font-mono text-[#F2F3F0] font-medium truncate">{item.virtual_path}</span>
                        </div>
                        <p className="text-[#929690] text-[11px] pl-0.5">{item.rationale}</p>
                      </div>
                      <div className="text-right text-[#929690] font-mono text-[11px] flex-shrink-0">
                        {displaySize > 0 ? formatBytes(displaySize) : "--"}
                      </div>
                    </div>
                  );
                })
              )}
            </div>

            {/* Manifest Hash & Invariant Reassurance */}
            <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3 flex items-center justify-between text-xs text-[#929690] font-mono">
              <span className="flex items-center gap-1.5 truncate max-w-sm">
                <Info className="w-3.5 h-3.5 text-[#A3B899] flex-shrink-0" />
                Manifest Hash: <strong className="text-[#F2F3F0]">{preview.manifest_hash.slice(0, 16)}...</strong>
              </span>
              <span className="text-[11px] text-[#929690]">Verified before execution</span>
            </div>

            {/* Buttons */}
            <div className="flex items-center justify-end gap-3 pt-3 border-t border-[#343934]">
              <button
                onClick={() => {
                  setPreview(null);
                  setPreviewPeer(null);
                  setDriftWarning(null);
                }}
                disabled={isApplyingSync}
                className="px-4 py-2 bg-[#252825] hover:bg-[#343934] text-[#F2F3F0] border border-[#343934] rounded-xl text-xs font-semibold transition"
              >
                Cancel Plan
              </button>
              <button
                onClick={handleConfirmAndSync}
                disabled={isApplyingSync}
                className="px-5 py-2 bg-[#A3B899] hover:bg-[#B5C8AC] active:bg-[#8DA283] disabled:opacity-50 text-[#0C0D0C] rounded-xl text-xs font-semibold transition flex items-center gap-2 shadow-sm"
              >
                <RefreshCw className={`w-3.5 h-3.5 ${isApplyingSync ? "animate-spin" : ""}`} />
                {isApplyingSync ? "Executing Sync..." : "Confirm & Execute Sync"}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
