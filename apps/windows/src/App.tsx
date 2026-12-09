import { useState, useEffect } from "react";
import { Laptop, Folder, Layers, Share2, RefreshCw, ArrowDownUp } from "lucide-react";
import { DevicesPage } from "./pages/DevicesPage";
import { FilesPage } from "./pages/FilesPage";
import { PoolPage } from "./pages/PoolPage";
import { SharePage } from "./pages/SharePage";
import { SyncPage } from "./pages/SyncPage";
import { TransfersPage } from "./pages/TransfersPage";
import { PairingDialog } from "./pages/PairingDialog";
import { getDeviceInfo } from "./lib/tauri";
import {
  DotGrid,
  LineSidebar,
  RotatingText,
  ShinyText,
  type LineSidebarItem,
} from "./components/ui/feedback";

type Tab = "devices" | "pool" | "files" | "share" | "sync" | "transfers";

export default function App() {
  const [activeTab, setActiveTab] = useState<Tab>("devices");
  const [selectedDevice, setSelectedDevice] = useState<{
    address: string;
    name: string;
  } | null>(null);
  const [pairingOpen, setPairingOpen] = useState<boolean>(false);
  const [localDeviceName, setLocalDeviceName] = useState<string>("Windows PC");

  useEffect(() => {
    getDeviceInfo()
      .then((info) => setLocalDeviceName(info.device_name))
      .catch(() => {});
  }, []);

  const handleSelectDevice = (device: { address: string; name: string }) => {
    setSelectedDevice(device);
    setActiveTab("files");
  };

  return (
    <div className="flex h-screen bg-[#0C0D0C] text-[#F2F3F0] font-sans antialiased">
      {/* Sidebar navigation */}
      <aside className="w-72 bg-[#1B1D1B] border-r border-[#343934] flex flex-col justify-between p-4 flex-shrink-0 select-none shadow-[1px_0_0_0_rgba(20,24,31,0.04)]">
        <div className="space-y-6">
          {/* Logo / Brand Header */}
          <div className="flex items-center gap-3 px-2 py-2">
            <div className="w-9 h-9 rounded-xl bg-[#0C0D0C] border border-[#343934] flex items-center justify-center shadow-sm overflow-hidden p-1">
              <img src="/logo.png" alt="Nasend Emblem" className="w-full h-full object-contain" />
            </div>
            <div>
              <h1 className="font-display font-bold text-base leading-tight tracking-tight">
                <ShinyText text="Nasend" />
              </h1>
              <RotatingText
                items={["v0.1.0 • P2P NAS", "Your devices are the cloud", "LAN first • relay fallback"]}
                className="text-xs text-[#A3B899] font-mono"
              />
            </div>
          </div>

          {/* Navigation Links: cursor-proximity sidebar */}
          <LineSidebar
            items={[
              { key: "devices", label: "Devices", icon: <Laptop className="w-4 h-4" />, active: activeTab === "devices", onClick: () => setActiveTab("devices") },
              { key: "pool", label: "Pool", icon: <Layers className="w-4 h-4" />, active: activeTab === "pool", onClick: () => setActiveTab("pool") },
              ...(selectedDevice
                ? [{ key: "files", label: `Files (${selectedDevice.name})`, icon: <Folder className="w-4 h-4" />, active: activeTab === "files", onClick: () => setActiveTab("files") } as LineSidebarItem]
                : []),
              { key: "share", label: "Shared Folders", icon: <Share2 className="w-4 h-4" />, active: activeTab === "share", onClick: () => setActiveTab("share") },
              { key: "sync", label: "Sync & Backup", icon: <RefreshCw className="w-4 h-4" />, active: activeTab === "sync", onClick: () => setActiveTab("sync") },
              { key: "transfers", label: "Transfers", icon: <ArrowDownUp className="w-4 h-4" />, active: activeTab === "transfers", onClick: () => setActiveTab("transfers") },
            ]}
          />
        </div>

        {/* Local device status footer */}
        <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3 flex items-center justify-between">
          <div className="truncate mr-2">
            <p className="text-xs text-[#929690]">This Device</p>
            <p className="text-sm font-semibold text-[#F2F3F0] truncate">{localDeviceName}</p>
          </div>
          <span
            className="w-2.5 h-2.5 rounded-full bg-[#A3B899] shadow-[0_0_8px_rgba(163, 184, 153,0.5)] animate-pulse flex-shrink-0"
            title="P2P Service Active"
          />
        </div>
      </aside>

      {/* Main Content Area */}
      <main className="relative flex-1 overflow-y-auto bg-[#0C0D0C]">
        <DotGrid className="fixed opacity-70" />
        <div className="relative z-10">
        {activeTab === "devices" && (
          <DevicesPage
            onSelectDevice={handleSelectDevice}
            onOpenPairing={() => setPairingOpen(true)}
          />
        )}

        {activeTab === "pool" && <PoolPage />}

        {activeTab === "files" && selectedDevice && (
          <FilesPage
            device={selectedDevice}
            onBack={() => setActiveTab("devices")}
          />
        )}

        {activeTab === "share" && (
          <SharePage onOpenPairing={() => setPairingOpen(true)} />
        )}

        {activeTab === "sync" && <SyncPage />}

        {activeTab === "transfers" && <TransfersPage />}
        </div>
      </main>

      {/* Pairing Dialog Modal */}
      {pairingOpen && (
        <PairingDialog
          onClose={() => setPairingOpen(false)}
          onSuccess={(name) => {
            alert(`Pairing successful with ${name}!`);
          }}
        />
      )}
    </div>
  );
}
