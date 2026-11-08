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
      <aside className="w-64 bg-[#1B1D1B] border-r border-[#343934] flex flex-col justify-between p-4 flex-shrink-0 select-none">
        <div className="space-y-6">
          {/* Logo / Brand Header */}
          <div className="flex items-center gap-3 px-2 py-2">
            <div className="w-9 h-9 rounded-xl bg-[#0C0D0C] border border-[#343934] flex items-center justify-center shadow-sm overflow-hidden p-1">
              <img src="/logo.png" alt="Nasend Emblem" className="w-full h-full object-contain" />
            </div>
            <div>
              <h1 className="font-display font-bold text-base leading-tight text-[#F2F3F0] tracking-tight">Nasend</h1>
              <p className="text-xs text-[#A3B899] font-mono">v0.1.0 • P2P NAS</p>
            </div>
          </div>

          {/* Navigation Links */}
          <nav className="space-y-1.5">
            <button
              onClick={() => setActiveTab("devices")}
              className={`w-full flex items-center gap-3 px-3 py-2.5 rounded-xl font-medium text-sm transition ${
                activeTab === "devices"
                  ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
                  : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
              }`}
            >
              <Laptop className="w-4 h-4" />
              <span>Devices</span>
            </button>

            <button
              onClick={() => setActiveTab("pool")}
              className={`w-full flex items-center gap-3 px-3 py-2.5 rounded-xl font-medium text-sm transition ${
                activeTab === "pool"
                  ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
                  : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
              }`}
            >
              <Layers className="w-4 h-4" />
              <span>Pool</span>
            </button>

            {selectedDevice && (
              <button
                onClick={() => setActiveTab("files")}
                className={`w-full flex items-center gap-3 px-3 py-2.5 rounded-xl font-medium text-sm transition ${
                  activeTab === "files"
                    ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
                    : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
                }`}
              >
                <Folder className="w-4 h-4" />
                <span className="truncate">Files ({selectedDevice.name})</span>
              </button>
            )}

            <button
              onClick={() => setActiveTab("share")}
              className={`w-full flex items-center gap-3 px-3 py-2.5 rounded-xl font-medium text-sm transition ${
                activeTab === "share"
                  ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
                  : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
              }`}
            >
              <Share2 className="w-4 h-4" />
              <span>Shared Folders</span>
            </button>

            <button
              onClick={() => setActiveTab("sync")}
              className={`w-full flex items-center gap-3 px-3 py-2.5 rounded-xl font-medium text-sm transition ${
                activeTab === "sync"
                  ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
                  : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
              }`}
            >
              <RefreshCw className="w-4 h-4" />
              <span>Sync & Backup</span>
            </button>

            <button
              onClick={() => setActiveTab("transfers")}
              className={`w-full flex items-center gap-3 px-3 py-2.5 rounded-xl font-medium text-sm transition ${
                activeTab === "transfers"
                  ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
                  : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
              }`}
            >
              <ArrowDownUp className="w-4 h-4" />
              <span>Transfers</span>
            </button>
          </nav>
        </div>

        {/* Local device status footer */}
        <div className="bg-[#0C0D0C] border border-[#343934] rounded-xl p-3 flex items-center justify-between">
          <div className="truncate mr-2">
            <p className="text-xs text-[#929690]">This Device</p>
            <p className="text-sm font-semibold text-[#F2F3F0] truncate">{localDeviceName}</p>
          </div>
          <span
            className="w-2.5 h-2.5 rounded-full bg-[#A3B899] shadow-[0_0_8px_rgba(163,184,153,0.5)] animate-pulse flex-shrink-0"
            title="P2P Service Active"
          />
        </div>
      </aside>

      {/* Main Content Area */}
      <main className="flex-1 overflow-y-auto bg-[#0C0D0C]">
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
