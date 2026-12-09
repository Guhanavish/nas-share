import React, { useEffect, useRef, useState } from "react";

/** Idle ring -> progress arc -> check / error. */
export const StatusMark: React.FC<{
  status: "idle" | "running" | "done" | "error";
  size?: number;
  className?: string;
}> = ({ status, size = 18, className = "" }) => {
  const stroke = 2;
  const radius = (size - stroke) / 2;
  const color = status === "error" ? "#EF4444" : status === "done" ? "#A3B899" : "#414741";
  return (
    <svg
      width={size}
      height={size}
      viewBox={`0 0 ${size} ${size}`}
      role="img"
      aria-label={status}
      className={className}
    >
      <circle cx={size / 2} cy={size / 2} r={radius} fill="none" stroke={color} strokeWidth={stroke} opacity={0.5} />
      {status === "running" && (
        <circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          fill="none"
          stroke="#A3B899"
          strokeWidth={stroke}
          strokeLinecap="round"
          strokeDasharray={`${radius * 2.2} ${radius * 4}`}
          className="origin-center animate-spin"
        />
      )}
      {status === "done" && (
        <path
          d={`M ${size * 0.28} ${size * 0.52} L ${size * 0.44} ${size * 0.68} L ${size * 0.74} ${size * 0.34}`}
          fill="none"
          stroke="#A3B899"
          strokeWidth={stroke}
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      )}
      {status === "error" && (
        <path
          d={`M ${size * 0.34} ${size * 0.34} L ${size * 0.66} ${size * 0.66} M ${size * 0.66} ${size * 0.34} L ${size * 0.34} ${size * 0.66}`}
          stroke="#EF4444"
          strokeWidth={stroke}
          strokeLinecap="round"
        />
      )}
    </svg>
  );
};

/** Lattice wave plus a live elapsed timer. */
export const LatticeLoader: React.FC<{ label?: string; className?: string }> = ({
  label = "Working",
  className = "",
}) => {
  const [elapsed, setElapsed] = useState(0);
  useEffect(() => {
    const started = Date.now();
    const timer = window.setInterval(() => setElapsed(Date.now() - started), 100);
    return () => window.clearInterval(timer);
  }, []);
  return (
    <div className={`flex items-center gap-3 text-xs font-mono text-[#929690] ${className}`} role="status">
      <div className="grid grid-cols-5 gap-[3px]">
        {Array.from({ length: 15 }).map((_, index) => (
          <span
            key={index}
            className="h-1.5 w-1.5 rounded-[1px] bg-[#A3B899] animate-pulse"
            style={{
              animationDelay: `${((index % 5) + Math.floor(index / 5)) * 90}ms`,
              animationDuration: "1.3s",
            }}
          />
        ))}
      </div>
      <span>{label}</span>
      <span className="tabular-nums text-[#F2F3F0]">{(elapsed / 1000).toFixed(1)}s</span>
    </div>
  );
};

/** One-time code entry with slots that fill in order. */
export const CodeSlots: React.FC<{
  length?: number;
  value: string;
  onChange: (value: string) => void;
  className?: string;
}> = ({ length = 8, value, onChange, className = "" }) => {
  const inputRef = useRef<HTMLInputElement>(null);
  const clean = value.replace(/[^A-Za-z0-9]/g, "").toUpperCase().slice(0, length);

  return (
    <div className={`relative ${className}`}>
      <input
        ref={inputRef}
        value={clean}
        onChange={(event) => onChange(event.target.value)}
        onPaste={(event) => {
          event.preventDefault();
          onChange(event.clipboardData.getData("text"));
        }}
        autoComplete="one-time-code"
        aria-label="Pairing code"
        className="absolute inset-0 z-10 h-full w-full cursor-text opacity-0"
      />
      <div className="flex gap-1.5" onClick={() => inputRef.current?.focus()}>
        {Array.from({ length }).map((_, index) => {
          const char = clean[index] ?? "";
          const active = index === clean.length;
          return (
            <span
              key={index}
              className={`flex h-11 w-8 items-center justify-center rounded-lg border font-mono text-sm font-semibold transition-transform ${
                char
                  ? "scale-100 border-[#A3B899]/60 bg-[#A3B899]/10 text-[#F2F3F0]"
                  : active
                    ? "border-[#A3B899] text-[#929690]"
                    : "scale-95 border-[#343934] text-[#414741]"
              }`}
            >
              {char || "•"}
            </span>
          );
        })}
      </div>
    </div>
  );
};

export interface LineSidebarItem {
  key: string;
  label: string;
  icon: React.ReactNode;
  active: boolean;
  onClick: () => void;
}

/** Sidebar whose items shift toward the cursor. */
export const LineSidebar: React.FC<{ items: LineSidebarItem[]; className?: string }> = ({
  items,
  className = "",
}) => {
  const [pointerY, setPointerY] = useState<number | null>(null);

  return (
    <nav
      className={`space-y-1.5 ${className}`}
      onMouseMove={(event) => setPointerY(event.clientY)}
      onMouseLeave={() => setPointerY(null)}
    >
      {items.map((item) => (
        <button
          key={item.key}
          onClick={item.onClick}
          onMouseMove={(event) => {
            const rect = event.currentTarget.getBoundingClientRect();
            const distance = Math.abs(event.clientY - (rect.top + rect.height / 2));
            const shift = Math.max(0, 4 - distance / 10);
            event.currentTarget.style.transform = `translateX(${shift}px)`;
          }}
          onMouseLeave={(event) => {
            event.currentTarget.style.transform = "translateX(0)";
          }}
          className={`w-full flex items-center gap-3 px-4 py-2.5 rounded-full font-medium text-sm transition-all duration-200 ${
            item.active
              ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm"
              : "text-[#929690] hover:text-[#F2F3F0] hover:bg-[#252825]/50 border border-transparent"
          }`}
          style={{ transitionProperty: "transform, background-color, color, border-color" }}
          data-pointer={pointerY ?? undefined}
        >
          {item.icon}
          <span className="truncate">{item.label}</span>
        </button>
      ))}
    </nav>
  );
};

/** Text with a sheen sweeping across it. */
export const ShinyText: React.FC<{ text: string; className?: string }> = ({ text, className = "" }) => (
  <span className={`nasend-shiny inline-block ${className}`}>{text}</span>
);

/** Cycles phrases with a vertical flip. */
export const RotatingText: React.FC<{ items: string[]; className?: string; intervalMs?: number }> = ({
  items,
  className = "",
  intervalMs = 2600,
}) => {
  const [index, setIndex] = React.useState(0);
  React.useEffect(() => {
    if (items.length < 2) return;
    const timer = window.setInterval(() => setIndex((i) => (i + 1) % items.length), intervalMs);
    return () => window.clearInterval(timer);
  }, [items.length, intervalMs]);
  return (
    <span className={`relative inline-flex overflow-hidden align-bottom ${className}`}>
      <span key={items[index]} className="nasend-flip-in inline-block">
        {items[index]}
      </span>
    </span>
  );
};

const GLYPHS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

/** Glyphs scramble into the real text. Re-runs whenever text changes. */
export const DecryptedText: React.FC<{ text: string; className?: string; duration?: number }> = ({
  text,
  className = "",
  duration = 800,
}) => {
  const [display, setDisplay] = React.useState(text);
  React.useEffect(() => {
    const started = performance.now();
    let frame = 0;
    const tick = (now: number) => {
      const progress = Math.min(1, (now - started) / duration);
      const revealed = Math.floor(text.length * progress);
      setDisplay(
        text
          .split("")
          .map((char, i) =>
            i < revealed || char === " " || char === "-"
              ? char
              : GLYPHS[Math.floor(Math.random() * GLYPHS.length)]
          )
          .join("")
      );
      if (progress < 1) frame = requestAnimationFrame(tick);
      else setDisplay(text);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [text, duration]);
  return <span className={className}>{display}</span>;
};

/** Quiet dot grid for dark panels. */
export const DotGrid: React.FC<{ className?: string }> = ({ className = "" }) => (
  <svg aria-hidden className={`pointer-events-none absolute inset-0 h-full w-full ${className}`}>
    <defs>
      <pattern id="nasend-dot-grid" width="26" height="26" patternUnits="userSpaceOnUse">
        <circle cx="1" cy="1" r="1" fill="#343934" />
      </pattern>
    </defs>
    <rect width="100%" height="100%" fill="url(#nasend-dot-grid)" />
  </svg>
);
