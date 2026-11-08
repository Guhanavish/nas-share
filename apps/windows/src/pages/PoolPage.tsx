import React, { useEffect, useState } from "react";
import {
  Folder,
  File,
  FileVideo,
  FileAudio,
  FileImage,
  Download,
  RefreshCw,
  Loader2,
  Search,
  CloudOff,
  Layers,
} from "lucide-react";
import { save } from "@tauri-apps/plugin-dialog";
import { FileEntry, PoolTransport } from "../lib/types";
import {
  getDiscoveredDevices,
  getRemoteOnline,
  getTrustedDevices,
  listFiles,
  listFilesRemote,
  downloadFile,
  downloadFileRemote,
} from "../lib/tauri";

interface PooledEntry extends FileEntry {
  deviceId: string;
  deviceName: string;
  address: string;
  remotePath: string;
  transport: PoolTransport;
}

interface PoolSection {
  deviceId: string;
  deviceName: string;
  online: boolean;
  address: string;
  entries: PooledEntry[];
  error?: string;
  transport: PoolTransport;
}

function iconFor(name: string, isDir: boolean) {
  if (isDir) return <Folder className="w-5 h-5 text-[#A3B899]" />;
  const ext = name.split(".").pop()?.toLowerCase() ?? "";
  if (["mp4", "mkv", "mov"].includes(ext))
    return <FileVideo className="w-5 h-5 text-[#A3B899]" />;
  if (["mp3", "flac", "wav"].includes(ext))
    return <FileAudio className="w-5 h-5 text-[#A3B899]" />;
  if (["jpg", "jpeg", "png"].includes(ext))
    return <FileImage className="w-5 h-5 text-[#A3B899]" />;
  return <File className="w-5 h-5 text-[#929690]" />;
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const kb = bytes / 1024;
  if (kb < 1024) return `${kb.toFixed(1)} KB`;
  const mb = kb / 1024;
  if (mb < 1024) return `${mb.toFixed(1)} MB`;
  const gb = mb / 1024;
  return `${gb.toFixed(2)} GB`;
}

export const PoolPage: React.FC = () => {
  const [sections, setSections] = useState<PoolSection[]>([]);
  const [loading, setLoading] = useState(true);
  const [query, setQuery] = useState("");
  const [transferring, setTransferring] = useState<string | null>(null);

  const loadPool = async () => {
    setLoading(true);
    try {
      const [trusted, discovered, remoteOnline] = await Promise.all([
        getTrustedDevices().catch(() => []),
        getDiscoveredDevices().catch(() => []),
        getRemoteOnline().catch(() => []),
      ]);
      const discMap = new Map(discovered.map((d) => [d.device_id, d]));
      const remoteIds = new Set(remoteOnline.map((r) => r.device_id));

      const results: PoolSection[] = await Promise.all(
        trusted.map(async (device) => {
          const found = discMap.get(device.device_id);
          if (found) {
            try {
              const files = await listFiles(found.address, "/");
              return {
                deviceId: device.device_id,
                deviceName: device.device_name,
                online: true,
                address: found.address,
                transport: "lan",
                entries: files.map((e) => ({
                  ...e,
                  deviceId: device.device_id,
                  deviceName: device.device_name,
                  address: found.address,
                  remotePath: `/${e.name}`,
                  transport: "lan" as PoolTransport,
                })),
              };
            } catch (e) {
              return {
                deviceId: device.device_id,
                deviceName: device.device_name,
                online: false,
                address: found.address,
                transport: "lan",
                entries: [],
                error: String(e),
              };
            }
          }
          if (remoteIds.has(device.device_id)) {
            try {
              const files = await listFilesRemote(device.device_id);
              return {
                deviceId: device.device_id,
                deviceName: device.device_name,
                online: true,
                address: "relay",
                transport: "relay",
                entries: files.map((e) => ({
                  ...e,
                  deviceId: device.device_id,
                  deviceName: device.device_name,
                  address: "relay",
                  remotePath: `/${e.name}`,
                  transport: "relay" as PoolTransport,
                })),
              };
            } catch (e) {
              return {
                deviceId: device.device_id,
                deviceName: device.device_name,
                online: false,
                address: "",
                transport: "relay",
                entries: [],
                error: String(e),
              };
            }
          }
          return {
            deviceId: device.device_id,
            deviceName: device.device_name,
            online: false,
            address: "",
            transport: "lan",
            entries: [],
          };
        })
      );
      setSections(results);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadPool();
  }, []);

  const handleDownload = async (entry: PooledEntry) => {
    if (entry.entry_type === "dir") return;
    try {
      const targetPath = await save({ defaultPath: entry.name });
      if (!targetPath) return;
      const via = entry.transport === "relay" ? "via WebRTC" : "via LAN";
      setTransferring(`Downloading ${entry.name} from ${entry.deviceName} (${via})...`);
      if (entry.transport === "relay") {
        await downloadFileRemote(entry.deviceId, entry.remotePath, targetPath);
      } else {
        await downloadFile(entry.address, entry.remotePath, targetPath);
      }
      alert(`Downloaded ${entry.name} successfully!`);
    } catch (e) {
      alert(`Download failed: ${e}`);
    } finally {
      setTransferring(null);
    }
  };

  const visible = sections.map((s) => ({
    ...s,
    entries: query.trim()
      ? s.entries.filter((e) =>
          e.name.toLowerCase().includes(query.trim().toLowerCase())
        )
      : s.entries,
  }));

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-6 text-[#F2F3F0]">
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-3">
          <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] flex items-center justify-center border border-[#A3B899]/20">
            <Layers className="w-5 h-5" />
          </div>
          <div>
            <h1 className="text-2xl font-display font-bold tracking-tight text-[#F2F3F0]">Unified Storage Pool</h1>
            <p className="text-xs text-[#929690] mt-0.5">Aggregated filesystem across all authorized peers</p>
          </div>
        </div>
        <button
          onClick={loadPool}
          className="flex items-center gap-2 px-3.5 py-2 rounded-xl text-sm bg-[#1B1D1B] hover:bg-[#252825] border border-[#343934] text-[#F2F3F0] transition"
        >
          <RefreshCw className="w-4 h-4" />
          Refresh
        </button>
      </div>

      <div className="relative">
        <Search className="w-4 h-4 absolute left-3.5 top-3.5 text-[#929690]" />
        <input
          value={query}
          onChange={(e) => setQuery(e.target.value)}
          placeholder="Search all pooled files..."
          className="w-full bg-[#1B1D1B] border border-[#343934] rounded-xl pl-10 pr-4 py-2.5 text-sm text-[#F2F3F0] placeholder-[#929690] outline-none focus:border-[#A3B899] transition"
        />
      </div>

      {transferring && (
        <div className="bg-[#A3B899]/10 border border-[#A3B899]/25 text-[#A3B899] rounded-xl px-4 py-3 text-sm font-medium flex items-center gap-2.5 animate-pulse font-mono">
          <Loader2 className="w-4 h-4 animate-spin" />
          {transferring}
        </div>
      )}

      {loading && sections.length === 0 ? (
        <div className="flex items-center justify-center py-20 text-[#929690]">
          <Loader2 className="w-6 h-6 animate-spin text-[#A3B899]" />
        </div>
      ) : sections.length === 0 ? (
        <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-8 text-center text-[#929690] text-sm">
          No paired devices with active storage found. Pair a device to aggregate storage.
        </div>
      ) : (
        visible.map((section) => (
          <div key={section.deviceId} className="space-y-3">
            <div className="flex items-center justify-between">
              <h3
                className={`font-display font-semibold text-base ${
                  section.online ? "text-[#F2F3F0]" : "text-[#929690]"
                }`}
              >
                {section.deviceName}
              </h3>
              <span
                className={`text-xs px-2.5 py-1 rounded-full font-mono ${
                  section.online
                    ? "bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30"
                    : "bg-[#252825] text-[#929690] border border-[#343934]"
                }`}
              >
                {section.online
                  ? `${section.entries.length} files • ${section.transport === "relay" ? "WebRTC" : "LAN"}`
                  : "Offline"}
              </span>
            </div>

            {!section.online ? (
              <div className="flex items-center gap-2 text-[#929690] text-sm py-2 opacity-75">
                <CloudOff className="w-4 h-4" />
                <span>Device offline — files unavailable</span>
              </div>
            ) : section.entries.length === 0 ? (
              <p className="text-[#929690] text-sm italic">No files currently shared</p>
            ) : (
              <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl divide-y divide-[#343934] overflow-hidden">
                {section.entries.map((entry) => (
                  <button
                    key={`${entry.deviceId}:${entry.remotePath}`}
                    onClick={() => handleDownload(entry)}
                    disabled={entry.entry_type === "dir"}
                    className="w-full flex items-center gap-3 px-5 py-3 hover:bg-[#252825] text-left disabled:opacity-60 transition group"
                  >
                    {iconFor(entry.name, entry.entry_type === "dir")}
                    <div className="flex-1 min-w-0">
                      <p className="text-sm font-medium text-[#F2F3F0] group-hover:text-[#A3B899] transition truncate">
                        {entry.name}
                      </p>
                      <p className="text-xs text-[#929690] font-mono mt-0.5">
                        {entry.entry_type === "file"
                          ? `${formatBytes(entry.size)} • `
                          : ""}
                        {entry.deviceName}
                      </p>
                    </div>
                    {entry.entry_type === "file" && (
                      <Download className="w-4 h-4 text-[#929690] group-hover:text-[#A3B899] transition" />
                    )}
                  </button>
                ))}
              </div>
            )}
          </div>
        ))
      )}
    </div>
  );
};
