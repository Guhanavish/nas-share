import React, { useEffect, useRef, useState } from "react";

/** Idle ring -> progress arc -> check / error. */
export const StatusMark: React.FC<{
  status: "idle" | "running" | "done" | "error";
  size?: number;
  className?: string;
}> = ({ status, size = 18, className = "" }) => {
  const stroke = 2;
  const radius = (size - stroke) / 2;
  const color = status === "error" ? "#EF4444" : status === "done" ? "#6E3BFF" : "#453873";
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
          stroke="#6E3BFF"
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
          stroke="#6E3BFF"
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
    <div className={`flex items-center gap-3 text-xs font-mono text-[#9D94C7] ${className}`} role="status">
      <div className="grid grid-cols-5 gap-[3px]">
        {Array.from({ length: 15 }).map((_, index) => (
          <span
            key={index}
            className="h-1.5 w-1.5 rounded-[1px] bg-[#6E3BFF] animate-pulse"
            style={{
              animationDelay: `${((index % 5) + Math.floor(index / 5)) * 90}ms`,
              animationDuration: "1.3s",
            }}
          />
        ))}
      </div>
      <span>{label}</span>
      <span className="tabular-nums text-[#F1EDFF]">{(elapsed / 1000).toFixed(1)}s</span>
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
                  ? "scale-100 border-[#6E3BFF]/60 bg-[#6E3BFF]/10 text-[#F1EDFF]"
                  : active
                    ? "border-[#6E3BFF] text-[#9D94C7]"
                    : "scale-95 border-[#2E2450] text-[#453873]"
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
              ? "bg-[#241B42] text-[#6E3BFF] border border-[#2E2450] shadow-sm"
              : "text-[#9D94C7] hover:text-[#F1EDFF] hover:bg-[#241B42]/50 border border-transparent"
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
