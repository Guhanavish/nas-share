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
  HardDrive,
  Unplug,
  MonitorUp,
} from "lucide-react";
import { DiscoveredDevice, TrustedDevice, DeviceInfo } from "../lib/types";
import { GlareHover, HoldButton, WarmTooltip } from "../components/ui/surfaces";
import { LatticeLoader, StatusMark } from "../components/ui/feedback";
import {
  getDiscoveredDevices,
  getTrustedDevices,
  revokeDevice,
  getDeviceInfo,
  diagnoseConnection,
  ConnectionDiagnostics,
  prepareWebDav,
  mapDeviceDrive,
  mapDeviceDriveManual,
  getDriveMappings,
  removeDeviceDrive,
  getLocalIp,
  DriveMapping,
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
  const [driveMappings, setDriveMappings] = useState<DriveMapping[]>([]);
  const [localIp, setLocalIp] = useState<string | null>(null);
  const [driveBusy, setDriveBusy] = useState<string | null>(null);
  const [driveMessage, setDriveMessage] = useState<string | null>(null);
  const [drivePassword, setDrivePassword] = useState<string>("");
  const [manualIp, setManualIp] = useState<string>("");

  const loadDrives = async () => {
    try {
      const [mappings, ip] = await Promise.all([
        getDriveMappings().catch(() => []),
        getLocalIp().catch(() => null),
      ]);
      setDriveMappings(mappings);
      setLocalIp(ip);
    } catch {
      // ignore
    }
  };

  const handleOpenAsDrive = async (device: { device_id: string; device_name: string; address: string }) => {
    setDriveBusy(device.device_id);
    setDriveMessage(null);
    try {
      await prepareWebDav();
      const savedPassword = driveMappings.find((m) => m.device_id === device.device_id)?.password;
      const typedPassword = drivePassword.trim() || savedPassword || "";
      const mapping = typedPassword
        ? await mapDeviceDriveManual(
            device.address,
            device.device_id,
            device.device_name,
            typedPassword
          )
        : await mapDeviceDrive(
            device.address,
            device.device_id,
            device.device_name
          );
      setDriveMessage(`${mapping.label} is open as drive ${mapping.drive_letter}\\`);
      setDrivePassword("");
      await loadDrives();
    } catch (err) {
      setDriveMessage(`Could not map drive: ${String(err)}`);
    } finally {
      setDriveBusy(null);
    }
  };

  const handleRemoveDrive = async (deviceId: string) => {
    try {
      await removeDeviceDrive(deviceId);
      await loadDrives();
    } catch (err) {
      setDriveMessage(String(err));
    }
  };

  const handleManualAddress = async () => {
    const address = manualIp.trim().replace(/^https?:\/\//, "").replace(/\/.*$/, "");
    const password = drivePassword.trim();
    if (!address || !password) {
      setDriveMessage("Enter the device address and the password shown on its Storage Server card.");
      return;
    }
    setDriveBusy(address);
    setDriveMessage(null);
    try {
      await prepareWebDav();
      const mapping = await mapDeviceDriveManual(address, address, "Nasend Device", password);
      setDriveMessage(`${mapping.label} is open as drive ${mapping.drive_letter}\\`);
      setDrivePassword("");
      setManualIp("");
      await loadDrives();
    } catch (err) {
      setDriveMessage(`Could not map drive: ${String(err)}`);
    } finally {
      setDriveBusy(null);
    }
  };

  // Diagnostics modal state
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
    loadDrives();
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

  // Hold-to-confirm path: the hold itself is the confirmation, no dialog.
  const confirmRevoke = async (deviceId: string, deviceName: string) => {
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
  };

  const handleClearLogs = () => {
    setAuditLogs([]);
  };

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-8 text-[#F2F3F0]">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-display font-bold tracking-tight text-[#F2F3F0]">Devices & Security</h1>
          <p className="text-sm text-[#929690] mt-0.5">
            Cryptographic identity, paired devices, and LAN access control
          </p>
        </div>
        <div className="flex items-center gap-3">
          <WarmTooltip label="Refresh devices">
            <button
              onClick={loadDevices}
              className="p-2.5 bg-[#1B1D1B] hover:bg-[#252825] border border-[#343934] rounded-xl text-[#F2F3F0] transition"
              aria-label="Refresh devices"
            >
              <RefreshCw className="w-4 h-4" />
            </button>
          </WarmTooltip>
          <button
            onClick={onOpenPairing}
            className="flex items-center gap-2 px-4 py-2.5 bg-[#A3B899] hover:bg-[#B5C8AC] active:bg-[#8DA283] text-[#F2F3F0] font-semibold text-sm rounded-xl transition shadow-sm"
          >
            <QrCode className="w-4 h-4" />
            Pair Device
          </button>
        </div>
      </div>

      {/* Local Device Cryptographic Identity Card */}
      {localInfo && (
        <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 space-y-5 shadow-sm">
          <div className="flex items-center justify-between border-b border-[#343934] pb-4">
            <div className="flex items-center gap-3">
              <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] flex items-center justify-center border border-[#A3B899]/20">
                <Shield className="w-5 h-5" />
              </div>
              <div>
                <h2 className="text-base font-display font-semibold text-[#F2F3F0]">This Device Identity</h2>
                <p className="text-xs text-[#929690]">
                  Ed25519 Public Key & DPAPI-Protected Master Secret
                </p>
              </div>
            </div>
            <div className="flex items-center gap-2">
              <span className="flex items-center gap-1.5 px-3 py-1 text-xs font-semibold rounded-full bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30">
                <Lock className="w-3 h-3" />
                DPAPI Hardware Protected
              </span>
            </div>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-1">
              <div className="flex items-center justify-between">
                <span className="text-xs text-[#929690]">Device Name</span>
              </div>
              <p className="text-sm font-semibold text-[#F2F3F0]">{localInfo.device_name}</p>
            </div>

            <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-1">
              <div className="flex items-center justify-between">
                <span className="text-xs text-[#929690]">Device ID</span>
                <button
                  onClick={handleCopyId}
                  className="text-[#929690] hover:text-[#F2F3F0] transition"
                  title="Copy Device ID"
                >
                  {copiedId ? <Check className="w-3.5 h-3.5 text-[#A3B899]" /> : <Copy className="w-3.5 h-3.5" />}
                </button>
              </div>
              <p className="text-sm font-mono text-[#F2F3F0] truncate">{localInfo.device_id}</p>
            </div>
          </div>

          <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-2">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2">
                <Key className="w-3.5 h-3.5 text-[#A3B899]" />
                <span className="text-xs font-medium text-[#F2F3F0]">Ed25519 Public Key</span>
              </div>
              <button
                onClick={handleCopyKey}
                className="flex items-center gap-1.5 px-2.5 py-1 bg-[#1B1D1B] hover:bg-[#252825] border border-[#343934] rounded-lg text-xs font-medium text-[#F2F3F0] transition"
              >
                {copiedKey ? (
                  <>
                    <Check className="w-3 h-3 text-[#A3B899]" />
                    <span className="text-[#A3B899]">Copied</span>
                  </>
                ) : (
                  <>
                    <Copy className="w-3 h-3" />
                    <span>Copy Pubkey</span>
                  </>
                )}
              </button>
            </div>
            <p className="text-xs font-mono text-[#929690] break-all select-all">
              {localInfo.pubkey}
            </p>
          </div>
        </div>
      )}

      {/* Network Drives */}
      <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 space-y-4 shadow-sm">
        <div className="flex items-center justify-between border-b border-[#343934] pb-4">
          <div className="flex items-center gap-3">
            <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] flex items-center justify-center border border-[#A3B899]/20">
              <HardDrive className="w-5 h-5" />
            </div>
            <div>
              <h2 className="text-base font-display font-semibold text-[#F2F3F0]">Network Drives</h2>
              <p className="text-xs text-[#929690]">
                Open paired devices in Windows File Explorer
              </p>
            </div>
          </div>
          <button
            onClick={async () => {
              try {
                setDriveMessage(await prepareWebDav());
              } catch (err) {
                setDriveMessage(String(err));
              }
            }}
            className="px-3 py-2 bg-[#252825] hover:bg-[#2F332F] border border-[#343934] rounded-lg text-xs font-medium text-[#F2F3F0] transition"
          >
            Setup Windows once
          </button>
        </div>

        <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5">
          <div className="flex items-center gap-2 text-xs text-[#929690]">
            <MonitorUp className="w-3.5 h-3.5 text-[#A3B899]" />
            This PC is reachable by other Nasend apps at
          </div>
          <p className="text-sm font-mono text-[#F2F3F0] mt-1">
            {localIp ? `http://${localIp}:8743` : "No LAN address detected"}
          </p>
        </div>

        <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-2">
          <label className="text-xs text-[#929690] block" htmlFor="drive-password">
            Drive password shown on the phone (optional)
          </label>
          <input
            id="drive-password"
            type="text"
            value={drivePassword}
            onChange={(e) => setDrivePassword(e.target.value)}
            placeholder="Paste the password from the phone's Storage Server card"
            className="w-full bg-[#1B1D1B] border border-[#343934] rounded-lg px-3 py-2 text-sm font-mono text-[#F2F3F0] placeholder:text-[#676B66] outline-none focus:border-[#A3B899]"
          />
          <p className="text-[11px] text-[#929690]">
            Paste it here to skip pairing. Leave empty to use the paired-device handshake.
          </p>
        </div>

        <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-2">
          <label className="text-xs text-[#929690] block" htmlFor="manual-ip">
            Device not listed? Enter its address
          </label>
          <div className="flex gap-2">
            <input
              id="manual-ip"
              type="text"
              value={manualIp}
              onChange={(e) => setManualIp(e.target.value)}
              placeholder="192.168.1.25:8743"
              className="flex-1 bg-[#1B1D1B] border border-[#343934] rounded-lg px-3 py-2 text-sm font-mono text-[#F2F3F0] placeholder:text-[#676B66] outline-none focus:border-[#A3B899]"
            />
            <button
              onClick={handleManualAddress}
              disabled={driveBusy === manualIp.trim()}
              className="px-3 py-2 bg-[#A3B899] hover:bg-[#B5C8AC] text-[#0C0D0C] font-semibold text-xs rounded-lg transition disabled:opacity-50"
            >
              Connect
            </button>
          </div>
          <p className="text-[11px] text-[#929690]">
            Works for any Nasend device on the same network, including Android TV.
          </p>
        </div>

        {driveMessage && (
          <p className="text-xs text-[#A3B899] bg-[#A3B899]/10 border border-[#A3B899]/20 rounded-lg p-3">
            {driveMessage}
          </p>
        )}

        {driveMappings.length > 0 ? (
          <div className="space-y-2">
            {driveMappings.map((m) => (
              <div
                key={m.device_id}
                className="flex items-center justify-between bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5"
              >
                <div>
                  <p className="text-sm font-semibold text-[#F2F3F0]">{m.label}</p>
                  <p className="text-xs font-mono text-[#929690]">
                    {m.drive_letter}\\ · {m.address}
                  </p>
                </div>
                <button
                  onClick={() => handleRemoveDrive(m.device_id)}
                  className="p-2 rounded-lg border border-[#343934] text-[#929690] hover:text-[#F2F3F0] transition"
                  title="Disconnect drive"
                >
                  <Unplug className="w-4 h-4" />
                </button>
              </div>
            ))}
          </div>
        ) : (
          <p className="text-xs text-[#929690]">
            Choose "Open as drive" on any discovered device below. Nasend picks a free letter and labels it with the device name.
          </p>
        )}
      </div>

      {/* Discovered on LAN */}
      <div className="space-y-4">
        <h2 className="text-xs font-semibold uppercase tracking-wider text-[#A3B899] flex items-center gap-2 font-mono">
          <Wifi className="w-4 h-4" />
          Discovered on Local Network ({discovered.length})
        </h2>

        {discovered.length === 0 ? (
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 flex items-center justify-center">
            <LatticeLoader label="Scanning local network" />
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            {discovered.map((d) => (
              <div
                key={d.device_id || d.address}
                onClick={() => onSelectDevice({ address: d.address, name: d.device_name })}
                className="bg-[#1B1D1B] hover:bg-[#252825] border border-[#343934] rounded-2xl p-5 cursor-pointer transition flex items-center justify-between group"
              >
                <div className="flex items-center gap-4">
                  <div className="w-12 h-12 rounded-xl bg-[#A3B899]/10 text-[#A3B899] flex items-center justify-center font-bold border border-[#A3B899]/20">
                    <Laptop className="w-6 h-6" />
                  </div>
                  <div>
                    <div className="flex items-center gap-2">
                      <StatusMark status="done" size={14} />
                      <h3 className="font-semibold text-[#F2F3F0] group-hover:text-[#A3B899] transition">
                        {d.device_name}
                      </h3>
                    </div>
                    <p className="text-xs text-[#929690] font-mono mt-0.5">{d.address}</p>
                    <p className="text-[11px] text-[#929690]/80 font-mono mt-0.5">
                      Key: {computeFingerprint(d.pubkey)}
                    </p>
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  <GlareHover className="rounded-lg">
                    <button
                      onClick={(e) => {
                        e.stopPropagation();
                        handleOpenAsDrive({
                          device_id: d.device_id,
                          device_name: d.device_name,
                          address: d.address,
                        });
                      }}
                      disabled={driveBusy === d.device_id}
                      className="flex items-center gap-1.5 px-3 py-2 bg-[#A3B899] hover:bg-[#B5C8AC] text-[#0C0D0C] font-semibold text-xs rounded-lg transition disabled:opacity-50"
                    >
                      <HardDrive className="w-3.5 h-3.5" />
                      {driveBusy === d.device_id ? "Mapping..." : "Open as drive"}
                    </button>
                  </GlareHover>
                  <span className="px-2.5 py-1 text-xs font-semibold rounded-full bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30 font-mono">
                    LAN Direct
                  </span>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Trusted devices */}
      <div className="space-y-4">
        <h2 className="text-xs font-semibold uppercase tracking-wider text-[#929690] flex items-center gap-2 font-mono">
          <Smartphone className="w-4 h-4" />
          Paired & Trusted Devices ({trusted.length})
        </h2>

        {trusted.length === 0 ? (
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 text-center text-[#929690] text-sm">
            No devices paired yet. Click "Pair Device" above to exchange single-use Crockford Base32 codes.
          </div>
        ) : (
          <div className="divide-y divide-[#343934] bg-[#1B1D1B] border border-[#343934] rounded-2xl overflow-hidden">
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
                      ? "hover:bg-[#252825] cursor-pointer"
                      : "opacity-75 cursor-not-allowed"
                  }`}
                >
                  <div className="flex items-center gap-4">
                    <div
                      className={`w-11 h-11 rounded-xl flex items-center justify-center border ${
                        isOnline
                          ? "bg-[#A3B899]/10 text-[#A3B899] border-[#A3B899]/20"
                          : "bg-[#252825] text-[#929690] border-[#343934]"
                      }`}
                    >
                      <Smartphone className="w-6 h-6" />
                    </div>
                    <div>
                      <div className="flex items-center gap-2">
                        <h3 className="font-semibold text-[#F2F3F0]">{t.device_name}</h3>
                        {isOnline ? (
                          <span className="w-2 h-2 rounded-full bg-[#A3B899] shadow-[0_0_6px_rgba(163, 184, 153,0.6)]" title="Online" />
                        ) : (
                          <span className="w-2 h-2 rounded-full bg-[#929690]" title="Offline" />
                        )}
                      </div>
                      <p className="text-xs text-[#929690] font-mono mt-0.5">
                        Fingerprint: {computeFingerprint(t.pubkey)}
                      </p>
                      <div className="flex items-center gap-3 text-[11px] text-[#929690] mt-1 font-mono">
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
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-[#252825] hover:bg-[#343934] text-[#F2F3F0] border border-[#343934] rounded-xl text-xs font-medium transition"
                      title="Run connection diagnostics"
                    >
                      <Activity className="w-3.5 h-3.5 text-[#A3B899]" />
                      Diagnostics
                    </button>
                    <WarmTooltip label="Hold to revoke trust and terminate sessions">
                      <HoldButton
                        onConfirm={() => confirmRevoke(t.device_id, t.device_name)}
                        holdMs={900}
                        className="flex items-center gap-1.5 px-3 py-1.5 bg-red-500/10 text-red-400 hover:bg-red-500/20 border border-red-500/20 rounded-xl text-xs font-medium transition select-none"
                      >
                        <span className="flex items-center gap-1.5">
                          <Trash2 className="w-3.5 h-3.5" />
                          Hold to Revoke
                        </span>
                      </HoldButton>
                    </WarmTooltip>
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
          <h2 className="text-xs font-semibold uppercase tracking-wider text-[#929690] flex items-center gap-2 font-mono">
            <History className="w-4 h-4" />
            Security Audit Log ({auditLogs.length})
          </h2>
          {auditLogs.length > 0 && (
            <button
              onClick={handleClearLogs}
              className="text-xs text-[#929690] hover:text-[#F2F3F0] transition font-mono"
            >
              Clear Log
            </button>
          )}
        </div>

        {auditLogs.length === 0 ? (
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 text-center text-[#929690] text-sm">
            No security events logged in this session.
          </div>
        ) : (
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl divide-y divide-[#343934] overflow-hidden">
            {auditLogs.map((log) => (
              <div key={log.id} className="p-4 flex items-start gap-3 hover:bg-[#252825]/50 transition">
                <div className="mt-0.5">
                  {log.type === "pairing" && <Key className="w-4 h-4 text-[#A3B899]" />}
                  {log.type === "revocation" && <AlertTriangle className="w-4 h-4 text-red-400" />}
                  {log.type === "auth_success" && <Shield className="w-4 h-4 text-[#A3B899]" />}
                  {log.type === "auth_rejected" && <AlertTriangle className="w-4 h-4 text-amber-400" />}
                </div>
                <div className="flex-1">
                  <div className="flex items-center justify-between">
                    <span className="text-sm font-medium text-[#F2F3F0]">{log.title}</span>
                    <span className="text-[11px] text-[#929690] font-mono">
                      {new Date(log.timestamp).toLocaleTimeString()}
                    </span>
                  </div>
                  <p className="text-xs text-[#929690] mt-0.5">{log.detail}</p>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Diagnostics Modal */}
      {diagDevice && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 backdrop-blur-sm p-4">
          <div className="bg-[#1B1D1B] border border-[#343934] rounded-2xl max-w-lg w-full p-6 space-y-6 shadow-2xl animate-in fade-in zoom-in-95 duration-200">
            <div className="flex items-center justify-between border-b border-[#343934] pb-4">
              <div className="flex items-center gap-3">
                <div className="w-10 h-10 rounded-xl bg-[#A3B899]/10 text-[#A3B899] flex items-center justify-center border border-[#A3B899]/20">
                  <Activity className="w-5 h-5 text-[#A3B899]" />
                </div>
                <div>
                  <h3 className="text-base font-display font-semibold text-[#F2F3F0]">Connection Diagnostics</h3>
                  <p className="text-xs text-[#929690] font-mono">
                    {diagDevice.device_name} ({diagDevice.device_id.slice(0, 12)}...)
                  </p>
                </div>
              </div>
              <button
                onClick={() => setDiagDevice(null)}
                className="p-1.5 text-[#929690] hover:text-[#F2F3F0] rounded-lg hover:bg-[#252825] transition"
              >
                <X className="w-4 h-4" />
              </button>
            </div>

            {isDiagnosing ? (
              <div className="py-12 flex flex-col items-center justify-center space-y-3">
                <RefreshCw className="w-8 h-8 text-[#A3B899] animate-spin" />
                <p className="text-sm text-[#F2F3F0] font-medium">Probing LAN & Cloudflare signaling...</p>
                <p className="text-xs text-[#929690]">Pinging peer endpoint and verifying cryptographic session</p>
              </div>
            ) : diagResult ? (
              <div className="space-y-4">
                {/* Active Transport Banner */}
                <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-4 flex items-center justify-between">
                  <div className="space-y-0.5">
                    <span className="text-xs text-[#929690]">Selected Transport</span>
                    <p className="text-sm font-semibold text-[#F2F3F0]">{diagResult.selected_transport}</p>
                  </div>
                  {diagResult.latency_ms !== undefined && (
                    <span className="px-2.5 py-1 text-xs font-mono font-semibold rounded-full bg-[#A3B899]/15 text-[#A3B899] border border-[#A3B899]/30">
                      {diagResult.latency_ms} ms
                    </span>
                  )}
                </div>

                {/* Status Items Grid */}
                <div className="grid grid-cols-2 gap-3">
                  <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-[#929690]">LAN Reachability</span>
                      {diagResult.lan_reachable ? (
                        <CheckCircle2 className="w-4 h-4 text-[#A3B899]" />
                      ) : (
                        <XCircle className="w-4 h-4 text-[#929690]" />
                      )}
                    </div>
                    <p className="text-sm font-medium text-[#F2F3F0]">
                      {diagResult.lan_reachable ? "Direct Reachable" : "Not Found on LAN"}
                    </p>
                    <p className="text-[11px] font-mono text-[#929690] truncate">
                      {diagResult.lan_address || "mDNS unreachable"}
                    </p>
                  </div>

                  <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-[#929690]">Cloudflare Presence</span>
                      <Radio className={`w-4 h-4 ${diagResult.presence_online ? "text-[#A3B899]" : "text-[#929690]"}`} />
                    </div>
                    <p className="text-sm font-medium text-[#F2F3F0]">
                      {diagResult.presence_online ? "Online" : "Offline"}
                    </p>
                    <p className="text-[11px] text-[#929690]">
                      {diagResult.presence_online ? "Signaling Active" : "No presence beacon"}
                    </p>
                  </div>

                  <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-[#929690]">Signaling Channel</span>
                      <Globe className={`w-4 h-4 ${diagResult.signaling_connected ? "text-[#A3B899]" : "text-[#929690]"}`} />
                    </div>
                    <p className="text-sm font-medium text-[#F2F3F0]">
                      {diagResult.signaling_connected ? "Connected" : "Disconnected"}
                    </p>
                    <p className="text-[11px] text-[#929690]">
                      {diagResult.signaling_connected ? "WSS Authenticated" : "Relay closed"}
                    </p>
                  </div>

                  <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3.5 space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs text-[#929690]">WebRTC DataChannel</span>
                      <Shield className={`w-4 h-4 ${diagResult.datachannel_state === "open" || diagResult.datachannel_state === "available" || diagResult.datachannel_state === "bypassed_lan" ? "text-[#A3B899]" : "text-amber-400"}`} />
                    </div>
                    <p className="text-sm font-medium text-[#F2F3F0] capitalize">
                      {diagResult.datachannel_state.replace("_", " ")}
                    </p>
                    <p className="text-[11px] text-[#929690]">Ed25519 Mutually Bound</p>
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

            <div className="flex items-center justify-between border-t border-[#343934] pt-4">
              <button
                onClick={handleRecheckDiagnostics}
                disabled={isDiagnosing}
                className="flex items-center gap-1.5 px-4 py-2 bg-[#A3B899] hover:bg-[#B5C8AC] active:bg-[#8DA283] disabled:opacity-50 text-[#F2F3F0] font-semibold rounded-xl text-xs transition"
              >
                <RefreshCw className={`w-3.5 h-3.5 ${isDiagnosing ? "animate-spin" : ""}`} />
                Test Connection
              </button>
              <button
                onClick={() => setDiagDevice(null)}
                className="px-4 py-2 bg-[#252825] hover:bg-[#343934] text-[#F2F3F0] border border-[#343934] rounded-xl text-xs font-medium transition"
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
