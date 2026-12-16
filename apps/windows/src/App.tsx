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

import StarBorder from "./reactbits/StarBorder/StarBorder";
import DotGrid from "./reactbits/DotGrid/DotGrid";
import Magnet from "./reactbits/Magnet/Magnet";
import ClickSpark from "./reactbits/ClickSpark/ClickSpark";
import RotatingText from "./reactbits/RotatingText/RotatingText";
import DecryptedText from "./reactbits/DecryptedText/DecryptedText";
import StatusMark from "./reactbits/StatusMark/StatusMark";
import CountUp from "./reactbits/CountUp/CountUp";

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

  const navItems = [
    { key: "devices" as Tab, label: "Devices", icon: Laptop },
    { key: "pool" as Tab, label: "Pool", icon: Layers },
    ...(selectedDevice
      ? [{ key: "files" as Tab, label: "Files", icon: Folder }]
      : []),
    { key: "share" as Tab, label: "Shared", icon: Share2 },
    { key: "sync" as Tab, label: "Sync", icon: RefreshCw },
    { key: "transfers" as Tab, label: "Transfers", icon: ArrowDownUp },
  ];

  return (
    <div className="relative flex h-screen overflow-hidden bg-[#0C0D0C] text-[#F2F3F0] font-sans antialiased">
      {/* Living dot field behind everything */}
      <div className="pointer-events-none absolute inset-0 z-0 opacity-50">
        <DotGrid
          dotSize={2}
          gap={26}
          baseColor="#343934"
          activeColor="#A3B899"
          proximity={150}
          shockRadius={90}
          shockStrength={3}
        />
      </div>

      {/* Icon rail */}
      <aside className="relative z-10 flex w-[84px] shrink-0 flex-col items-center justify-between border-r border-[#343934] bg-[#0C0D0C]/80 py-5 backdrop-blur">
        <div className="flex flex-col items-center gap-8">
          <div className="flex h-11 w-11 items-center justify-center overflow-hidden rounded-2xl border border-[#343934] bg-[#1B1D1B] p-1.5">
            <img src="/logo.png" alt="Nasend" className="h-full w-full object-contain" />
          </div>

          <nav className="flex flex-col items-center gap-2" aria-label="Main">
            {navItems.map((item) => (
              <Magnet key={item.key} magnetStrength={5} padding={4}>
                <button
                  onClick={() => setActiveTab(item.key)}
                  aria-label={item.label}
                  aria-current={activeTab === item.key ? "page" : undefined}
                  className={`flex h-11 w-11 items-center justify-center rounded-xl border transition ${
                    activeTab === item.key
                      ? "border-[#A3B899]/40 bg-[#A3B899]/12 text-[#A3B899]"
                      : "border-transparent text-[#929690] hover:bg-[#1B1D1B] hover:text-[#F2F3F0]"
                  }`}
                >
                  <item.icon className="h-5 w-5" />
                </button>
              </Magnet>
            ))}
          </nav>
        </div>

        <div className="flex flex-col items-center gap-2 text-[9px] font-mono uppercase tracking-wider text-[#676B66]">
          <StatusMark status="done" size={16} />
          <span>Live</span>
        </div>
      </aside>

      {/* Work area */}
      <div className="relative z-10 flex min-w-0 flex-1 flex-col">
        <header className="flex h-16 shrink-0 items-center justify-between border-b border-[#343934] bg-[#0C0D0C]/70 px-6 backdrop-blur">
          <div className="flex items-center gap-3 font-mono text-xs text-[#929690]">
            <span className="uppercase tracking-wider">Transport</span>
            <span className="h-3 w-px bg-[#343934]" />
            <RotatingText
              texts={["LAN direct", "WebRTC relay", "Pool host", "Zero cloud storage", "Ed25519 pinned"]}
              className="text-[#A3B899]"
            />
          </div>

          <div className="flex items-center gap-5">
            <span className="font-mono text-[11px] text-[#929690]">
              Port <CountUp to={8743} duration={1.8} className="text-[#F2F3F0]" />
            </span>
            <StarBorder
              onClick={() => setPairingOpen(true)}
              color="#A3B899"
              thickness={1}
              radius={12}
              className="px-4 py-2 text-xs font-mono !bg-transparent text-[#A3B899]"
            >
              Pair Device
            </StarBorder>
          </div>
        </header>

        <ClickSpark
          sparkColor="#A3B899"
          sparkSize={9}
          sparkRadius={28}
          sparkCount={10}
          duration={520}
          className="relative min-h-0 flex-1 overflow-y-auto"
        >
          {activeTab === "devices" && (
            <DevicesPage
              onSelectDevice={handleSelectDevice}
              onOpenPairing={() => setPairingOpen(true)}
            />
          )}

          {activeTab === "pool" && <PoolPage />}

          {activeTab === "files" && selectedDevice && (
            <FilesPage device={selectedDevice} onBack={() => setActiveTab("devices")} />
          )}

          {activeTab === "share" && <SharePage onOpenPairing={() => setPairingOpen(true)} />}

          {activeTab === "sync" && <SyncPage />}

          {activeTab === "transfers" && <TransfersPage />}
        </ClickSpark>

        <footer className="flex h-10 shrink-0 items-center justify-between border-t border-[#343934] bg-[#0C0D0C]/80 px-6 font-mono text-[10px] text-[#929690] backdrop-blur">
          <span className="flex items-center gap-2">
            <StatusMark status="done" size={12} />
            <DecryptedText text={localDeviceName} speed={40} maxIterations={6} />
          </span>
          <span className="flex items-center gap-3">
            <span>Nasend v0.1.0</span>
            <span className="h-3 w-px bg-[#343934]" />
            <span>P2P NAS</span>
          </span>
        </footer>
      </div>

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
