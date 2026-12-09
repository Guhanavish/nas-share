import { Link } from "react-router-dom";
import { Breadcrumbs } from "../components/Breadcrumbs";
import { useMeta } from "../lib/meta";
import { NasendLogo } from "../components/brand/NasendLogo";
import { PhoneIcon, PcIcon, TvIcon } from "../components/brand/DeviceIcons";
import { Download } from "lucide-react";

export function Brand() {
  useMeta({
    title: "Brand Assets & System — NASend",
    description: "NASend brand assets, mark geometry, Midnight Han design tokens, and clear-space rules.",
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
  <circle cx="6" cy="12" r="3.5" stroke="#6E3BFF" stroke-width="1.5"/>
  <circle cx="18" cy="12" r="3.5" stroke="#6E3BFF" stroke-width="1.5"/>
  <line x1="9.5" y1="12" x2="14.5" y2="12" stroke="#6E3BFF" stroke-width="1.5" stroke-linecap="round"/>
</svg>`;

  return (
    <div className="mx-auto max-w-4xl px-6 py-16 space-y-12 bg-[#0D0B16] text-[#F1EDFF]">
      <Breadcrumbs trail={[{ label: "Brand System" }]} />

      <div className="space-y-4">
        <div className="font-mono text-[11px] uppercase tracking-wider text-[#9D94C7]">
          Brand Architecture
        </div>
        <h1 className="font-display text-3xl sm:text-4xl font-semibold tracking-tight text-[#F1EDFF]">
          Brand System — Graphite &amp; Sage
        </h1>
        <p className="text-base text-[#9D94C7] leading-relaxed max-w-2xl font-sans">
          Guidelines and downloadable assets for the NASend device-to-device ecosystem.
        </p>
      </div>

      {/* Brand Voice Guide */}
      <div className="p-5 rounded-xl border border-[#2E2450] bg-[#171226] space-y-1.5 text-xs">
        <span className="font-mono text-[10px] uppercase text-[#6E3BFF] tracking-wider block">
          One-Line Brand Voice Guide
        </span>
        <p className="font-display text-base font-medium text-[#F1EDFF]">
          Plain, precise, technical, calm.
        </p>
      </div>

      {/* Logo Mark & Wordmark */}
      <section className="space-y-6 border-t border-[#2E2450] pt-8">
        <h2 className="font-display text-xl font-semibold text-[#F1EDFF]">
          Logo Mark &amp; Wordmark
        </h2>
        <p className="text-xs text-[#9D94C7] leading-relaxed max-w-xl font-sans">
          The signature emblem is a continuous green ribbon curving into the &apos;N&apos; glyph, representing seamless, direct peer-to-peer data flow with emerald and mint gradients.
        </p>

        <div className="p-8 rounded-xl border border-[#2E2450] bg-[#171226] flex flex-col sm:flex-row items-center justify-between gap-6">
          <NasendLogo size={36} />

          <div className="flex items-center gap-3">
            <a
              href="/logo.png"
              download="nasend-emblem-512.png"
              className="flex items-center gap-2 px-4 py-2 rounded-xl border border-[#2E2450] text-xs font-mono text-[#F1EDFF] bg-[#241B42] hover:border-[#453873] transition cursor-pointer"
            >
              <Download className="w-3.5 h-3.5 text-[#6E3BFF]" />
              <span>Download High-Res PNG</span>
            </a>
            <button
              onClick={() => downloadSvg("nasend-mark.svg", markSvg)}
              className="flex items-center gap-2 px-4 py-2 rounded-xl border border-[#2E2450] text-xs font-mono text-[#F1EDFF] bg-[#241B42] hover:border-[#453873] transition cursor-pointer"
            >
              <Download className="w-3.5 h-3.5 text-[#6E3BFF]" />
              <span>Download SVG</span>
            </button>
          </div>
        </div>

        {/* Clear space rule */}
        <div className="p-5 rounded-xl border border-[#2E2450] bg-[#0D0B16] text-xs space-y-2">
          <span className="font-mono font-medium text-[#F1EDFF] block">
            Clear-space rule
          </span>
          <p className="text-[#9D94C7] leading-relaxed font-sans">
            Maintain a minimum clear margin equal to 1x the diameter of a single node circle around all four edges of the mark. Do not skew, add drop shadows, or apply gradients to the glyph.
          </p>
        </div>
      </section>

      {/* Color Palette */}
      <section className="space-y-6 border-t border-[#2E2450] pt-8">
        <h2 className="font-display text-xl font-semibold text-[#F1EDFF]">
          Midnight Han Palette (90% Night / 10% Han Purple)
        </h2>
        <div className="grid grid-cols-2 sm:grid-cols-5 gap-3 text-xs font-mono">
          <div className="p-3 rounded-lg border border-[#2E2450] bg-[#0D0B16] space-y-1">
            <span className="text-[#9D94C7] text-[10px] block">Primary Bg</span>
            <span className="text-[#F1EDFF] font-semibold">#0D0B16</span>
          </div>
          <div className="p-3 rounded-lg border border-[#2E2450] bg-[#171226] space-y-1">
            <span className="text-[#9D94C7] text-[10px] block">Secondary Surface</span>
            <span className="text-[#F1EDFF] font-semibold">#171226</span>
          </div>
          <div className="p-3 rounded-lg border border-[#2E2450] bg-[#241B42] space-y-1">
            <span className="text-[#9D94C7] text-[10px] block">Elevated</span>
            <span className="text-[#F1EDFF] font-semibold">#241B42</span>
          </div>
          <div className="p-3 rounded-lg border border-[#2E2450] bg-[#060410] space-y-1">
            <span className="text-[#9D94C7] text-[10px] block">Subtle Border</span>
            <span className="text-[#F1EDFF] font-semibold">#2E2450</span>
          </div>
          <div className="p-3 rounded-lg border border-[#6E3BFF]/40 bg-[#6E3BFF]/10 space-y-1">
            <span className="text-[#6E3BFF] text-[10px] block">Han Purple Accent</span>
            <span className="text-[#6E3BFF] font-semibold">#6E3BFF</span>
          </div>
        </div>
      </section>

      {/* Device Icons Set */}
      <section className="space-y-6 border-t border-[#2E2450] pt-8">
        <h2 className="font-display text-xl font-semibold text-[#F1EDFF]">
          Device Icon Set (1.5px Hairline)
        </h2>
        <div className="grid grid-cols-3 gap-4 text-center">
          <div className="p-5 rounded-xl border border-[#2E2450] bg-[#171226] flex flex-col items-center gap-2">
            <PhoneIcon size={24} className="text-[#F1EDFF]" />
            <span className="font-mono text-xs text-[#9D94C7]">Phone</span>
          </div>
          <div className="p-5 rounded-xl border border-[#2E2450] bg-[#171226] flex flex-col items-center gap-2">
            <PcIcon size={24} className="text-[#F1EDFF]" />
            <span className="font-mono text-xs text-[#9D94C7]">PC</span>
          </div>
          <div className="p-5 rounded-xl border border-[#2E2450] bg-[#171226] flex flex-col items-center gap-2">
            <TvIcon size={24} className="text-[#F1EDFF]" />
            <span className="font-mono text-xs text-[#9D94C7]">TV</span>
          </div>
        </div>
      </section>

      <div className="border-t border-[#2E2450] pt-6 flex items-center justify-between text-xs font-mono">
        <Link to="/" className="text-[#6E3BFF] hover:underline">
          ← Return to Home
        </Link>
        <Link to="/docs" className="text-[#6E3BFF] hover:underline">
          Documentation →
        </Link>
      </div>
    </div>
  );
}
