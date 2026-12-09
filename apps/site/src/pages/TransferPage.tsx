import { TransferApp } from "../components/transfer/TransferApp";
import { useMeta } from "../lib/meta";

export function TransferPage() {
  useMeta({
    title: "NASend Transfer — Interactive Transfer Demo",
    description: "Simulate sending and receiving files directly between devices in your browser.",
    path: "/transfer",
  });

  return (
    <div className="py-24 px-6 bg-[#0D0B16] min-h-[calc(100vh-14rem)] flex flex-col items-center justify-center space-y-8">
      <div className="text-center space-y-2 max-w-lg mx-auto">
        <div className="inline-flex items-center gap-2 px-3 py-1 rounded-full border border-[#2E2450] bg-[#171226] text-[11px] font-mono text-[#9D94C7] uppercase tracking-wider">
          <span className="w-1.5 h-1.5 rounded-full bg-[#6E3BFF]" />
          <span>Interactive Demo</span>
        </div>
        <h1 className="font-display text-3xl sm:text-4xl font-semibold tracking-tight text-[#F1EDFF]">
          Try the transfer flow
        </h1>
        <p className="text-xs sm:text-sm text-[#9D94C7] font-sans">
          This workspace simulates a transfer in your browser. No files leave your device. Use the Android or Windows app to transfer real files.
        </p>
      </div>

      <TransferApp className="max-w-2xl" />
    </div>
  );
}
