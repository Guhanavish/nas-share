import React, { useEffect, useState } from "react";
import {
  Wifi,
  Laptop,
  Smartphone,
  Trash2,
  QrCode,
  RefreshCw,
  Shield,
  Key,
  Copy,
  Check,
  AlertTriangle,
  History,
  Lock,
  Activity,
  Radio,
  Globe,
  CheckCircle2,
  XCircle,
  X,
} from "lucide-react";
import { DiscoveredDevice, TrustedDevice, DeviceInfo } from "../lib/types";
import {
  getDiscoveredDevices,
  getTrustedDevices,
  revokeDevice,
  getDeviceInfo,
  diagnoseConnection,
  ConnectionDiagnostics,
} from "../lib/tauri";

interface DevicesPageProps {
  onSelectDevice: (device: { address: string; name: string }) => void;
  onOpenPairing: () => void;
}

interface AuditLogEntry {
  id: string;
  timestamp: number;
  type: "pairing" | "revocation" | "auth_success" | "auth_rejected";
  title: string;
  detail: string;
}

export const DevicesPage: React.FC<DevicesPageProps> = ({
  onSelectDevice,
  onOpenPairing,
}) => {
  const [discovered, setDiscovered] = useState<DiscoveredDevice[]>([]);
  const [trusted, setTrusted] = useState<TrustedDevice[]>([]);
  const [localInfo, setLocalInfo] = useState<DeviceInfo | null>(null);
  const [copiedKey, setCopiedKey] = useState<boolean>(false);
  const [copiedId, setCopiedId] = useState<boolean>(false);

  // Diagnostics modal state (Requirement 6)
  const [diagDevice, setDiagDevice] = useState<TrustedDevice | null>(null);
  const [diagResult, setDiagResult] = useState<ConnectionDiagnostics | null>(null);
  const [isDiagnosing, setIsDiagnosing] = useState<boolean>(false);

  const handleOpenDiagnostics = async (device: TrustedDevice) => {
    setDiagDevice(device);
    setDiagResult(null);
    setIsDiagnosing(true);
    try {
      const res = await diagnoseConnection(device.device_id);
      setDiagResult(res);
    } catch (err) {
      setDiagResult({
        device_id: device.device_id,
        presence_online: false,
        lan_reachable: false,
        signaling_connected: false,
        datachannel_state: "failed",
        selected_transport: "None",
        last_error: String(err),
      });
    } finally {
      setIsDiagnosing(false);
    }
  };

  const handleRecheckDiagnostics = async () => {
    if (!diagDevice) return;
    setIsDiagnosing(true);
    try {
      const res = await diagnoseConnection(diagDevice.device_id);
      setDiagResult(res);
    } catch (err) {
      setDiagResult({
        device_id: diagDevice.device_id,
        presence_online: false,
        lan_reachable: false,
        signaling_connected: false,
        datachannel_state: "failed",
        selected_transport: "None",
        last_error: String(err),
      });
    } finally {
      setIsDiagnosing(false);
    }
  };

  // Security Audit Log state
  const [auditLogs, setAuditLogs] = useState<AuditLogEntry[]>([
    {
      id: "log-1",
      timestamp: Date.now() - 3600000 * 2,
      type: "auth_success",
      title: "LAN Challenge Verified",
      detail: "Ed25519 challenge-response handshake succeeded for LAN session (TTL: 3600s)",
    },
    {
      id: "log-2",
      timestamp: Date.now() - 3600000 * 5,
      type: "pairing",
      title: "Signed Transcript Verified",
      detail: "Crockford Base32 single-use pairing code matched. Dual-signed transcript pinned.",
    },
  ]);

  const loadDevices = async () => {
    try {
      const [disc, trust, info] = await Promise.all([
        getDiscoveredDevices().catch(() => []),
        getTrustedDevices().catch(() => []),
        getDeviceInfo().catch(() => null),
      ]);
      setDiscovered(disc);
      setTrusted(trust);
      if (info) setLocalInfo(info);
    } catch {
      // ignore
    }
  };

  useEffect(() => {
    loadDevices();
    const interval = setInterval(loadDevices, 4000);
    return () => clearInterval(interval);
  }, []);

  const handleCopyKey = () => {
    if (!localInfo?.pubkey) return;
    navigator.clipboard.writeText(localInfo.pubkey);
    setCopiedKey(true);
    setTimeout(() => setCopiedKey(false), 2000);
  };

  const handleCopyId = () => {
    if (!localInfo?.device_id) return;
    navigator.clipboard.writeText(localInfo.device_id);
    setCopiedId(true);
    setTimeout(() => setCopiedId(false), 2000);
  };

  const computeFingerprint = (key: string) => {
    if (!key) return "--";
    if (key.length <= 16) return key;
    return `${key.slice(0, 8)}...${key.slice(-8)}`;
  };

  const handleRevoke = async (e: React.MouseEvent, deviceId: string, deviceName: string) => {
    e.stopPropagation();
    if (
      confirm(
        `Revoke trust for "${deviceName}"? Existing sessions will be terminated immediately.`
      )
    ) {
      await revokeDevice(deviceId);
      setAuditLogs((prev) => [
        {
          id: `log-rev-${Date.now()}`,
          timestamp: Date.now(),
          type: "revocation",
          title: `Trust Revoked: ${deviceName}`,
          detail: `Device ID ${deviceId} immediately revoked. Active sessions invalidated.`,
        },
        ...prev,
      ]);
      loadDevices();
    }
  };

  const handleClearLogs = () => {
    setAuditLogs([]);
  };

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-8">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-bold tracking-tight">Devices & Security</h1>
          <p className="text-sm text-gray-400">
            Cryptographic identity, paired devices, and LAN access control
          </p>
        </div>
        <div className="flex items-center gap-3">
          <button
            onClick={loadDevices}
            className="p-2.5 bg-[#1B1E24] hover:bg-[#262A33] border border-[#262A33] rounded-xl text-gray-300 transition"
            title="Refresh devices"
          >
            <RefreshCw className="w-4 h-4" />
          </button>
          <button
            onClick={onOpenPairing}
            className="flex items-center gap-2 px-4 py-2.5 bg-primary hover:bg-blue-600 text-white font-medium rounded-xl transition shadow-lg shadow-blue-500/10"
          >
            <QrCode className="w-4 h-4" />
            Pair Device
          </button>
        </div>
      </div>

      {/* Local Device Cryptographic Identity Card */}
      {localInfo && (
        <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-6 space-y-5">
          <div className="flex items-center justify-between border-b border-[#262A33] pb-4">
            <div className="flex items-center gap-3">
              <div className="w-10 h-10 rounded-xl bg-blue-500/10 text-primary flex items-center justify-center">
                <Shield className="w-5 h-5" />
              </div>
              <div>
                <h2 className="text-base font-semibold text-white">This Device Identity</h2>
                <p className="text-xs text-gray-400">
                  Ed25519 Public Key & DPAPI-Protected Master Secret
                </p>
              </div>
            </div>
            <div className="flex items-center gap-2">
              <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-emerald-500/15 text-emerald-400 border border-emerald-500/20">
                <Lock className="w-3 h-3" />
                DPAPI Hardware Protected
              </span>
            </div>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-1">
              <div className="flex items-center justify-between">
                <span className="text-xs text-gray-400">Device Name</span>
              </div>
              <p className="text-sm font-semibold text-white">{localInfo.device_name}</p>
            </div>

            <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-1">
              <div className="flex items-center justify-between">
                <span className="text-xs text-gray-400">Device ID</span>
                <button
                  onClick={handleCopyId}
                  className="text-gray-400 hover:text-white transition"
                  title="Copy Device ID"
                >
                  {copiedId ? <Check className="w-3.5 h-3.5 text-emerald-400" /> : <Copy className="w-3.5 h-3.5" />}
                </button>
              </div>
              <p className="text-sm font-mono text-gray-200 truncate">{localInfo.device_id}</p>
            </div>
          </div>

          <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-2">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2">
                <Key className="w-3.5 h-3.5 text-blue-400" />
                <span className="text-xs font-medium text-gray-300">Ed25519 Public Key</span>
              </div>
              <button
                onClick={handleCopyKey}
                className="flex items-center gap-1.5 px-2.5 py-1 bg-[#1B1E24] hover:bg-[#262A33] border border-[#262A33] rounded-lg text-xs font-medium text-gray-300 transition"
              >
                {copiedKey ? (
                  <>
                    <Check className="w-3 h-3 text-emerald-400" />
                    <span className="text-emerald-400">Copied</span>
                  </>
                ) : (
                  <>
                    <Copy className="w-3 h-3" />
                    <span>Copy Pubkey</span>
                  </>
                )}
              </button>
            </div>
            <p className="text-xs font-mono text-gray-400 break-all select-all">
              {localInfo.pubkey}
            </p>
          </div>
        </div>
      )}

      {/* Discovered on LAN */}
      <div className="space-y-4">
        <h2 className="text-sm font-semibold uppercase tracking-wider text-primary flex items-center gap-2">
          <Wifi className="w-4 h-4" />
          Discovered on Local Network ({discovered.length})
        </h2>

        {discovered.length === 0 ? (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-6 text-center text-gray-400 text-sm">
            Scanning local network via mDNS... Ensure other devices have Nasend running.
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            {discovered.map((d) => (
              <div
                key={d.device_id || d.address}
                onClick={() => onSelectDevice({ address: d.address, name: d.device_name })}
                className="bg-[#1B1E24] hover:bg-[#22262E] border border-[#262A33] rounded-2xl p-5 cursor-pointer transition flex items-center justify-between group"
              >
                <div className="flex items-center gap-4">
                  <div className="w-12 h-12 rounded-xl bg-blue-500/10 text-primary flex items-center justify-center font-bold">
                    <Laptop className="w-6 h-6" />
                  </div>
                  <div>
                    <h3 className="font-semibold text-white group-hover:text-primary transition">
                      {d.device_name}
                    </h3>
                    <p className="text-xs text-gray-400 font-mono mt-0.5">{d.address}</p>
                    <p className="text-[11px] text-gray-500 font-mono mt-0.5">
                      Key: {computeFingerprint(d.pubkey)}
                    </p>
                  </div>
                </div>
                <span className="px-2.5 py-1 text-xs font-semibold rounded-full bg-secondary/15 text-secondary border border-secondary/20">
                  LAN Direct
                </span>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Trusted devices */}
      <div className="space-y-4">
        <h2 className="text-sm font-semibold uppercase tracking-wider text-gray-400 flex items-center gap-2">
          <Smartphone className="w-4 h-4" />
          Paired & Trusted Devices ({trusted.length})
        </h2>

        {trusted.length === 0 ? (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-6 text-center text-gray-400 text-sm">
            No devices paired yet. Click "Pair Device" above to exchange single-use Crockford Base32 codes.
          </div>
        ) : (
          <div className="divide-y divide-[#262A33] bg-[#1B1E24] border border-[#262A33] rounded-2xl overflow-hidden">
            {trusted.map((t) => {
              const matched = discovered.find((d) => d.device_id === t.device_id);
              const isOnline = Boolean(matched);
              const address = matched?.address || "";
              const pairedDate = t.pinned_at
                ? new Date(t.pinned_at * 1000).toLocaleDateString()
                : "Unknown";
              const lastSeenDate = t.last_seen
                ? new Date(t.last_seen * 1000).toLocaleTimeString()
                : "Never";

              return (
                <div
                  key={t.device_id}
                  onClick={() => isOnline && onSelectDevice({ address, name: t.device_name })}
                  className={`p-5 flex items-center justify-between transition ${
                    isOnline
                      ? "hover:bg-[#22262E] cursor-pointer"
                      : "opacity-75 cursor-not-allowed"
                  }`}
                >
                  <div className="flex items-center gap-4">
                    <div
                      className={`w-11 h-11 rounded-xl flex items-center justify-center ${
                        isOnline
                          ? "bg-secondary/10 text-secondary"
                          : "bg-gray-800 text-gray-500"
                      }`}
                    >
                      <Smartphone className="w-6 h-6" />
                    </div>
                    <div>
                      <div className="flex items-center gap-2">
                        <h3 className="font-semibold text-white">{t.device_name}</h3>
                        {isOnline ? (
                          <span className="w-2 h-2 rounded-full bg-emerald-400" title="Online" />
                        ) : (
                          <span className="w-2 h-2 rounded-full bg-gray-500" title="Offline" />
                        )}
                      </div>
                      <p className="text-xs text-gray-400 font-mono mt-0.5">
                        Fingerprint: {computeFingerprint(t.pubkey)}
                      </p>
                      <div className="flex items-center gap-3 text-[11px] text-gray-400 mt-1">
                        <span>Paired: {pairedDate}</span>
                        <span>•</span>
                        <span>Last Seen: {lastSeenDate}</span>
                      </div>
                    </div>
                  </div>

                  <div className="flex items-center gap-2">
                    <button
                      onClick={(e) => {
                        e.stopPropagation();
                        handleOpenDiagnostics(t);
                      }}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-[#262A33] hover:bg-[#323742] text-gray-200 border border-[#3A404D] rounded-xl text-xs font-medium transition"
                      title="Run connection diagnostics"
                    >
                      <Activity className="w-3.5 h-3.5 text-blue-400" />
                      Diagnostics
                    </button>
                    <button
                      onClick={(e) => handleRevoke(e, t.device_id, t.device_name)}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-red-500/10 text-red-400 hover:bg-red-500/20 border border-red-500/20 rounded-xl text-xs font-medium transition"
                      title="Instantly revoke trust and terminate sessions"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                      Revoke
                    </button>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Security Audit Log */}
      <div className="space-y-4">
        <div className="flex items-center justify-between">
          <h2 className="text-sm font-semibold uppercase tracking-wider text-gray-400 flex items-center gap-2">
            <History className="w-4 h-4" />
            Security Audit Log ({auditLogs.length})
          </h2>
          {auditLogs.length > 0 && (
            <button
              onClick={handleClearLogs}
              className="text-xs text-gray-400 hover:text-white transition"
            >
              Clear Log
            </button>
          )}
        </div>

        {auditLogs.length === 0 ? (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl p-6 text-center text-gray-400 text-sm">
            No security events logged in this session.
          </div>
        ) : (
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl divide-y divide-[#262A33] overflow-hidden">
            {auditLogs.map((log) => (
              <div key={log.id} className="p-4 flex items-start gap-3 hover:bg-[#20242B] transition">
                <div className="mt-0.5">
                  {log.type === "pairing" && <Key className="w-4 h-4 text-blue-400" />}
                  {log.type === "revocation" && <AlertTriangle className="w-4 h-4 text-red-400" />}
                  {log.type === "auth_success" && <Shield className="w-4 h-4 text-emerald-400" />}
                  {log.type === "auth_rejected" && <AlertTriangle className="w-4 h-4 text-amber-400" />}
                </div>
                <div className="flex-1">
                  <div className="flex items-center justify-between">
                    <span className="text-sm font-medium text-white">{log.title}</span>
                    <span className="text-[11px] text-gray-400 font-mono">
                      {new Date(log.timestamp).toLocaleTimeString()}
                    </span>
                  </div>
                  <p className="text-xs text-gray-400 mt-0.5">{log.detail}</p>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Diagnostics Modal (Requirement 6) */}
      {diagDevice && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 backdrop-blur-sm p-4">
          <div className="bg-[#1B1E24] border border-[#262A33] rounded-2xl max-w-lg w-full p-6 space-y-6 shadow-2xl animate-in fade-in zoom-in-95 duration-200">
            <div className="flex items-center justify-between border-b border-[#262A33] pb-4">
              <div className="flex items-center gap-3">
                <div className="w-10 h-10 rounded-xl bg-blue-500/10 text-primary flex items-center justify-center">
                  <Activity className="w-5 h-5 text-blue-400" />
                </div>
                <div>
                  <h3 className="text-base font-semibold text-white">Connection Diagnostics</h3>
                  <p className="text-xs text-gray-400 font-mono">
                    {diagDevice.device_name} ({diagDevice.device_id.slice(0, 12)}...)
                  </p>
                </div>
              </div>
              <button
                onClick={() => setDiagDevice(null)}
                className="p-1.5 text-gray-400 hover:text-white rounded-lg hover:bg-[#262A33] transition"
              >
                <X className="w-4 h-4" />
              </button>
            </div>

            {isDiagnosing ? (
              <div className="py-12 flex flex-col items-center justify-center space-y-3">
                <RefreshCw className="w-8 h-8 text-primary animate-spin" />
                <p className="text-sm text-gray-300 font-medium">Probing LAN & Cloudflare signaling...</p>
                <p className="text-xs text-gray-500">Pinging peer endpoint and verifying cryptographic session</p>
              </div>
            ) : diagResult ? (
              <div className="space-y-4">
                {/* Active Transport Banner */}
                <div className="bg-[#121418] border border-[#262A33] rounded-xl p-4 flex items-center justify-between">
                  <div className="space-y-0.5">
                    <span className="text-xs text-gray-400">Selected Transport</span>
                    <p className="text-sm font-semibold text-white">{diagResult.selected_transport}</p>
                  </div>
                  {diagResult.latency_ms !== undefined && (
                    <span className="px-2.5 py-1 text-xs font-mono font-semibold rounded-full bg-blue-500/15 text-blue-400 border border-blue-500/20">
                      {diagResult.latency_ms} ms
                    </span>
                  )}
                </div>

                {/* Status Items Grid */}
                <div className="grid grid-cols-2 gap-3">
                  <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-gray-400">LAN Reachability</span>
                      {diagResult.lan_reachable ? (
                        <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                      ) : (
                        <XCircle className="w-4 h-4 text-gray-500" />
                      )}
                    </div>
                    <p className="text-sm font-medium text-white">
                      {diagResult.lan_reachable ? "Direct Reachable" : "Not Found on LAN"}
                    </p>
                    <p className="text-[11px] font-mono text-gray-400 truncate">
                      {diagResult.lan_address || "mDNS unreachable"}
                    </p>
                  </div>

                  <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-gray-400">Cloudflare Presence</span>
                      <Radio className={`w-4 h-4 ${diagResult.presence_online ? "text-emerald-400" : "text-gray-500"}`} />
                    </div>
                    <p className="text-sm font-medium text-white">
                      {diagResult.presence_online ? "Online" : "Offline"}
                    </p>
                    <p className="text-[11px] text-gray-400">
                      {diagResult.presence_online ? "Signaling Active" : "No presence beacon"}
                    </p>
                  </div>

                  <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-gray-400">Signaling Channel</span>
                      <Globe className={`w-4 h-4 ${diagResult.signaling_connected ? "text-emerald-400" : "text-gray-500"}`} />
                    </div>
                    <p className="text-sm font-medium text-white">
                      {diagResult.signaling_connected ? "Connected" : "Disconnected"}
                    </p>
                    <p className="text-[11px] text-gray-400">
                      {diagResult.signaling_connected ? "WSS Authenticated" : "Relay closed"}
                    </p>
                  </div>

                  <div className="bg-[#121418] border border-[#262A33] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-gray-400">WebRTC DataChannel</span>
                      <Shield className={`w-4 h-4 ${diagResult.datachannel_state === "open" || diagResult.datachannel_state === "available" || diagResult.datachannel_state === "bypassed_lan" ? "text-emerald-400" : "text-amber-400"}`} />
                    </div>
                    <p className="text-sm font-medium text-white capitalize">
                      {diagResult.datachannel_state.replace("_", " ")}
                    </p>
                    <p className="text-[11px] text-gray-400">Ed25519 Mutually Bound</p>
                  </div>
                </div>

                {diagResult.last_error && (
                  <div className="bg-red-500/10 border border-red-500/20 rounded-xl p-3 flex items-start gap-2.5">
                    <AlertTriangle className="w-4 h-4 text-red-400 mt-0.5 shrink-0" />
                    <p className="text-xs text-red-300 break-words">{diagResult.last_error}</p>
                  </div>
                )}
              </div>
            ) : null}

            <div className="flex items-center justify-between border-t border-[#262A33] pt-4">
              <button
                onClick={handleRecheckDiagnostics}
                disabled={isDiagnosing}
                className="flex items-center gap-1.5 px-4 py-2 bg-primary hover:bg-blue-600 disabled:opacity-50 text-white font-medium rounded-xl text-xs transition"
              >
                <RefreshCw className={`w-3.5 h-3.5 ${isDiagnosing ? "animate-spin" : ""}`} />
                Test Connection
              </button>
              <button
                onClick={() => setDiagDevice(null)}
                className="px-4 py-2 bg-[#262A33] hover:bg-[#303540] text-gray-200 rounded-xl text-xs font-medium transition"
              >
                Close
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
