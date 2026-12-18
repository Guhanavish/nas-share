import React, { useEffect, useRef, useState } from "react";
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
  ArrowLeft,
  AlertTriangle,
} from "lucide-react";
import { save } from "@tauri-apps/plugin-dialog";
import {
  DiscoveredDevice,
} from "../lib/types";
import {
  getDiscoveredDevices,
  getPoolNodes,
  listPoolFiles,
  downloadPoolFile,
  PoolNode,
  PoolEntry,
} from "../lib/tauri";
import { SpotlightCard } from "../components/ui/surfaces";
import { LatticeLoader, StatusMark } from "../components/ui/feedback";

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
  return `${(mb / 1024).toFixed(2)} GB`;
}

export const PoolPage: React.FC = () => {
  const [hosts, setHosts] = useState<DiscoveredDevice[]>([]);
  const [host, setHost] = useState<string>("");
  const [manualHost, setManualHost] = useState<string>(
    () => localStorage.getItem("nasend-pool-manual-host") ?? ""
  );
  const [manualInput, setManualInput] = useState<string>(
    () => localStorage.getItem("nasend-pool-manual-host") ?? ""
  );
  const [nodes, setNodes] = useState<PoolNode[]>([]);
  const [entries, setEntries] = useState<PoolEntry[]>([]);
  const [path, setPath] = useState("");
  const [query, setQuery] = useState("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [transferring, setTransferring] = useState<string | null>(null);
  const searchTimer = useRef<number | null>(null);
  const searchSeq = useRef(0);
  // Search results come from many folders; remember where each one lives.
  const searchPaths = useRef<Map<string, string>>(new Map());

  const entryKey = (entry: PoolEntry) => `${entry.source_device_id}/${entry.source_path}`;
  const virtualPathOf = (entry: PoolEntry) =>
    searchPaths.current.get(entryKey(entry)) ??
    (path ? `${path}/${entry.name}` : entry.name);

  useEffect(() => {
    getDiscoveredDevices()
      .then((found) => {
        setHosts(found);
        const saved = localStorage.getItem("nasend-pool-host");
        const manual = localStorage.getItem("nasend-pool-manual-host");
        const valid = saved && (found.some((d) => d.address === saved) || saved === manual);
        setHost(valid ? saved : found.find((d) => d.address !== "")?.address ?? manual ?? "");
      })
      .catch(() => setHosts([]));
  }, []);

  const load = async (targetHost = host, targetPath = path) => {
    if (!targetHost) {
      setLoading(false);
      setError("No phone host discovered. Open Nasend on the phone and wait for it to appear in Devices.");
      return;
    }
    setLoading(true);
    setError(null);
    localStorage.setItem("nasend-pool-host", targetHost);
    try {
      const [nodeList, files] = await Promise.all([
        getPoolNodes(targetHost).catch((e) => {
          setError(`Node status unavailable: ${String(e)}`);
          return [] as PoolNode[];
        }),
        listPoolFiles(targetHost, targetPath),
      ]);
      setNodes(nodeList);
      setEntries(files);
    } catch (e) {
      setEntries([]);
      setError(`Could not browse the Pool: ${String(e)}`);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    if (host) load(host, path);
  }, [host, path]);

  const search = async (text: string) => {
    if (!text.trim()) return load(host, path);
    const seq = ++searchSeq.current;
    searchPaths.current.clear();
    setLoading(true);
    const found: PoolEntry[] = [];
    const failures: string[] = [];
    const queue: Array<[string, number]> = [["", 0]];
    while (queue.length && found.length < 200) {
      const [current, depth] = queue.shift()!;
      if (depth > 3) continue;
      try {
        const files = await listPoolFiles(host, current);
        files.forEach((entry) => {
          const virtual = current ? `${current}/${entry.name}` : entry.name;
          if (entry.name.toLowerCase().includes(text.toLowerCase())) {
            found.push(entry);
            searchPaths.current.set(entryKey(entry), virtual);
          }
          if (entry.entry_type === "dir" && entry.transport !== "offline") {
            queue.push([virtual, depth + 1]);
          }
        });
      } catch (e) {
        failures.push(String(e));
      }
    }
    // Ignore results from a slower, older search.
    if (seq !== searchSeq.current) return;
    setEntries(found);
    setError(failures.length ? `Partial results: ${failures[0]}` : null);
    setLoading(false);
  };

  const scheduleSearch = (text: string) => {
    if (searchTimer.current) window.clearTimeout(searchTimer.current);
    searchTimer.current = window.setTimeout(() => search(text), 300);
  };

  const download = async (entry: PoolEntry) => {
    setTransferring(entry.name);
    try {
      const target = await save({ defaultPath: entry.name });
      if (!target) return;
      await downloadPoolFile(host, virtualPathOf(entry), target);
      setError(null);
    } catch (e) {
      setError(`Download failed. Your existing file was kept. ${String(e)}`);
    } finally {
      setTransferring(null);
    }
  };

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-6 text-[#F2F3F0]">
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-display font-bold tracking-tight">Pool</h1>
          <p className="text-sm text-[#929690]">
            One file view hosted by your phone. Files stay on their own devices.
          </p>
        </div>
        <button
          onClick={() => load()}
          className="p-2.5 bg-[#1B1D1B] hover:bg-[#252825] border border-[#343934] rounded-xl transition"
          title="Refresh Pool"
        >
          <RefreshCw className="w-4 h-4" />
        </button>
      </div>

      <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-5 space-y-3">
        <label className="text-xs font-semibold uppercase tracking-wider text-[#A3B899]">
          Phone host
        </label>
        <select
          value={host}
          onChange={(e) => {
            setHost(e.target.value);
            setPath("");
          }}
          className="w-full bg-[#0C0D0C] border border-[#343934] rounded-xl px-3 py-2 text-sm text-[#F2F3F0]"
        >
          <option value="">Select a discovered phone...</option>
          {hosts.map((device) => (
            <option key={device.address} value={device.address}>
              {device.device_name} ({device.address})
            </option>
          ))}
          {manualHost && (
            <option value={manualHost}>Manual host ({manualHost})</option>
          )}
        </select>

        <div className="flex gap-2">
          <input
            value={manualInput}
            onChange={(e) => setManualInput(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && manualInput.trim()) {
                setManualHost(manualInput.trim());
                setHost(manualInput.trim());
                localStorage.setItem("nasend-pool-manual-host", manualInput.trim());
                setPath("");
              }
            }}
            placeholder="Phone address, e.g. 192.168.1.25:8743 or 127.0.0.1:8899"
            className="flex-1 bg-[#0C0D0C] border border-[#343934] rounded-xl px-3 py-2 text-sm font-mono text-[#F2F3F0] placeholder:text-[#676B66] outline-none focus:border-[#A3B899]"
          />
          <button
            onClick={() => {
              const value = manualInput.trim();
              if (!value) return;
              setManualHost(value);
              setHost(value);
              localStorage.setItem("nasend-pool-manual-host", value);
              setPath("");
            }}
            className="px-4 py-2 rounded-xl bg-[#A3B899] text-[#0C0D0C] text-xs font-semibold hover:bg-[#B5C8AC] transition"
          >
            Connect
          </button>
        </div>
        <div className="flex flex-wrap gap-2">
          {nodes.length === 0 ? (
            <span className="text-sm text-[#929690]">No Pool nodes yet. Add trusted devices in the phone app.</span>
          ) : (
            nodes.map((node) => (
              <span
                key={node.device_id}
                className={`inline-flex items-center gap-1.5 px-3 py-1 text-xs rounded-full border ${
                  node.status.startsWith("online")
                    ? "bg-[#A3B899]/15 text-[#A3B899] border-[#A3B899]/30"
                    : "bg-[#EF4444]/10 text-[#EF4444] border-[#EF4444]/30"
                }`}
              >
                <StatusMark
                  size={12}
                  status={node.status.startsWith("online") ? "done" : node.status === "revoked" ? "error" : "idle"}
                />
                {node.display_name}: {node.status.replace("online-", "")}
              </span>
            ))
          )}
        </div>
      </div>

      <div className="flex items-center gap-2">
        {path && (
          <button
            onClick={() => setPath(path.split("/").slice(0, -1).join("/"))}
            className="p-2 rounded-lg border border-[#343934] hover:bg-[#252825]"
            title="Up"
          >
            <ArrowLeft className="w-4 h-4" />
          </button>
        )}
        <div className="relative flex-1">
          <Search className="w-4 h-4 absolute left-3 top-3 text-[#929690]" />
          <input
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
              scheduleSearch(e.target.value);
            }}
            placeholder="Search reachable Pool devices"
            className="w-full bg-[#1B1D1B] border border-[#343934] rounded-xl pl-9 pr-3 py-2 text-sm outline-none focus:border-[#A3B899]"
          />
        </div>
      </div>

      {error && (
        <div className="flex items-start gap-2 bg-[#EF4444]/10 border border-[#EF4444]/30 rounded-xl p-3 text-sm text-[#F2F3F0]">
          <AlertTriangle className="w-4 h-4 mt-0.5 text-[#EF4444]" />
          <span>{error}</span>
        </div>
      )}

      {loading ? (
        <div className="flex items-center justify-center py-16">
          <LatticeLoader label="Loading Pool" />
        </div>
      ) : entries.length === 0 ? (
        <div className="text-center py-16 text-[#929690] border border-dashed border-[#343934] rounded-2xl">
          <Layers className="w-6 h-6 mx-auto mb-2" />
          {query ? "No matching files." : "This Pool folder is empty."}
        </div>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
          {entries.map((entry) => (
            <SpotlightCard
              key={`${entry.source_device_id}/${entry.source_path}`}
              className={`rounded-xl border border-[#343934] bg-[#1B1D1B] transition ${
                entry.transport === "offline" ? "opacity-40" : "hover:bg-[#252825]"
              }`}
            >
            <button
              onClick={() => {
                if (entry.entry_type === "dir") {
                  setPath(virtualPathOf(entry));
                  setQuery("");
                  setEntries([]);
                } else {
                  download(entry);
                }
              }}
              disabled={entry.transport === "offline"}
              className="w-full flex items-center gap-3 p-4 text-left disabled:cursor-not-allowed"
            >
              {iconFor(entry.name, entry.entry_type === "dir")}
              <div className="flex-1 min-w-0">
                <p className="text-sm font-medium truncate">{entry.name}</p>
                <p className="text-xs text-[#929690] truncate">
                  {entry.source_device_id} · {entry.entry_type === "dir" ? "folder" : formatBytes(entry.size)}
                </p>
              </div>
              {entry.transport === "offline" ? (
                <CloudOff className="w-4 h-4 text-[#EF4444]" />
              ) : entry.entry_type === "file" ? (
                <Download className="w-4 h-4 text-[#A3B899]" />
              ) : null}
              {transferring === entry.name && <Loader2 className="w-4 h-4 animate-spin" />}
            </button>
            </SpotlightCard>
          ))}
        </div>
      )}
    </div>
  );
};
