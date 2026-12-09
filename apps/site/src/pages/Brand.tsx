import { Link } from "react-router-dom";
import { Breadcrumbs } from "../components/Breadcrumbs";
import { useMeta } from "../lib/meta";
import { NasendLogo } from "../components/brand/NasendLogo";
import { PhoneIcon, PcIcon, TvIcon } from "../components/brand/DeviceIcons";
import { Download } from "lucide-react";

export function Brand() {
  useMeta({
    title: "Brand Assets & System — NASend",
    description: "NASend brand assets, mark geometry, Porcelain & Cobalt design tokens, and clear-space rules.",
    path: "/brand",
  });

  const downloadSvg = (name: string, content: string) => {
    const dataUrl = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(content)}`;
    const a = document.createElement("a");
    a.href = dataUrl;
    a.download = name;
    a.click();
  };

  const markSvg = `<svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
  <circle cx="6" cy="12" r="3.5" stroke="#1E4FD8" stroke-width="1.5"/>
  <circle cx="18" cy="12" r="3.5" stroke="#1E4FD8" stroke-width="1.5"/>
  <line x1="9.5" y1="12" x2="14.5" y2="12" stroke="#1E4FD8" stroke-width="1.5" stroke-linecap="round"/>
</svg>`;

  return (
    <div className="mx-auto max-w-4xl px-6 py-16 space-y-12 bg-[#F4F1EA] text-[#161A22]">
      <Breadcrumbs trail={[{ label: "Brand System" }]} />

      <div className="space-y-4">
        <div className="font-mono text-[11px] uppercase tracking-wider text-[#6A7078]">
          Brand Architecture
        </div>
        <h1 className="font-display text-3xl sm:text-4xl font-semibold tracking-tight text-[#161A22]">
          Brand System — Graphite &amp; Sage
        </h1>
        <p className="text-base text-[#6A7078] leading-relaxed max-w-2xl font-sans">
          Guidelines and downloadable assets for the NASend device-to-device ecosystem.
        </p>
      </div>

      {/* Brand Voice Guide */}
      <div className="p-5 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] space-y-1.5 text-xs">
        <span className="font-mono text-[10px] uppercase text-[#1E4FD8] tracking-wider block">
          One-Line Brand Voice Guide
        </span>
        <p className="font-display text-base font-medium text-[#161A22]">
          Plain, precise, technical, calm.
        </p>
      </div>

      {/* Logo Mark & Wordmark */}
      <section className="space-y-6 border-t border-[#DDD6C6] pt-8">
        <h2 className="font-display text-xl font-semibold text-[#161A22]">
          Logo Mark &amp; Wordmark
        </h2>
        <p className="text-xs text-[#6A7078] leading-relaxed max-w-xl font-sans">
          The signature emblem is a continuous green ribbon curving into the &apos;N&apos; glyph, representing seamless, direct peer-to-peer data flow with emerald and mint gradients.
        </p>

        <div className="p-8 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] flex flex-col sm:flex-row items-center justify-between gap-6">
          <NasendLogo size={36} />

          <div className="flex items-center gap-3">
            <a
              href="/logo.png"
              download="nasend-emblem-512.png"
              className="flex items-center gap-2 px-4 py-2 rounded-xl border border-[#DDD6C6] text-xs font-mono text-[#161A22] bg-[#E9E4D8] hover:border-[#C4BBA6] transition cursor-pointer"
            >
              <Download className="w-3.5 h-3.5 text-[#1E4FD8]" />
              <span>Download High-Res PNG</span>
            </a>
            <button
              onClick={() => downloadSvg("nasend-mark.svg", markSvg)}
              className="flex items-center gap-2 px-4 py-2 rounded-xl border border-[#DDD6C6] text-xs font-mono text-[#161A22] bg-[#E9E4D8] hover:border-[#C4BBA6] transition cursor-pointer"
            >
              <Download className="w-3.5 h-3.5 text-[#1E4FD8]" />
              <span>Download SVG</span>
            </button>
          </div>
        </div>

        {/* Clear space rule */}
        <div className="p-5 rounded-xl border border-[#DDD6C6] bg-[#F4F1EA] text-xs space-y-2">
          <span className="font-mono font-medium text-[#161A22] block">
            Clear-space rule
          </span>
          <p className="text-[#6A7078] leading-relaxed font-sans">
            Maintain a minimum clear margin equal to 1x the diameter of a single node circle around all four edges of the mark. Do not skew, add drop shadows, or apply gradients to the glyph.
          </p>
        </div>
      </section>

      {/* Color Palette */}
      <section className="space-y-6 border-t border-[#DDD6C6] pt-8">
        <h2 className="font-display text-xl font-semibold text-[#161A22]">
          Porcelain &amp; Cobalt Palette (90% Paper / 10% Cobalt)
        </h2>
        <div className="grid grid-cols-2 sm:grid-cols-5 gap-3 text-xs font-mono">
          <div className="p-3 rounded-lg border border-[#DDD6C6] bg-[#F4F1EA] space-y-1">
            <span className="text-[#6A7078] text-[10px] block">Primary Bg</span>
            <span className="text-[#161A22] font-semibold">#F4F1EA</span>
          </div>
          <div className="p-3 rounded-lg border border-[#DDD6C6] bg-[#FFFFFF] space-y-1">
            <span className="text-[#6A7078] text-[10px] block">Secondary Surface</span>
            <span className="text-[#161A22] font-semibold">#FFFFFF</span>
          </div>
          <div className="p-3 rounded-lg border border-[#DDD6C6] bg-[#E9E4D8] space-y-1">
            <span className="text-[#6A7078] text-[10px] block">Elevated</span>
            <span className="text-[#161A22] font-semibold">#E9E4D8</span>
          </div>
          <div className="p-3 rounded-lg border border-[#DDD6C6] bg-[#14181F] space-y-1">
            <span className="text-[#6A7078] text-[10px] block">Subtle Border</span>
            <span className="text-[#161A22] font-semibold">#DDD6C6</span>
          </div>
          <div className="p-3 rounded-lg border border-[#1E4FD8]/40 bg-[#1E4FD8]/10 space-y-1">
            <span className="text-[#1E4FD8] text-[10px] block">Cobalt Accent</span>
            <span className="text-[#1E4FD8] font-semibold">#1E4FD8</span>
          </div>
        </div>
      </section>

      {/* Device Icons Set */}
      <section className="space-y-6 border-t border-[#DDD6C6] pt-8">
        <h2 className="font-display text-xl font-semibold text-[#161A22]">
          Device Icon Set (1.5px Hairline)
        </h2>
        <div className="grid grid-cols-3 gap-4 text-center">
          <div className="p-5 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] flex flex-col items-center gap-2">
            <PhoneIcon size={24} className="text-[#161A22]" />
            <span className="font-mono text-xs text-[#6A7078]">Phone</span>
          </div>
          <div className="p-5 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] flex flex-col items-center gap-2">
            <PcIcon size={24} className="text-[#161A22]" />
            <span className="font-mono text-xs text-[#6A7078]">PC</span>
          </div>
          <div className="p-5 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] flex flex-col items-center gap-2">
            <TvIcon size={24} className="text-[#161A22]" />
            <span className="font-mono text-xs text-[#6A7078]">TV</span>
          </div>
        </div>
      </section>

      <div className="border-t border-[#DDD6C6] pt-6 flex items-center justify-between text-xs font-mono">
        <Link to="/" className="text-[#1E4FD8] hover:underline">
          ← Return to Home
        </Link>
        <Link to="/docs" className="text-[#1E4FD8] hover:underline">
          Documentation →
        </Link>
      </div>
    </div>
  );
}
