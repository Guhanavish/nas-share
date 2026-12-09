import React, { useRef } from "react";

/** Card lit by a spotlight that follows the pointer. */
export const SpotlightCard: React.FC<{
  children: React.ReactNode;
  className?: string;
  radius?: number;
}> = ({ children, className = "", radius = 360 }) => {
  const ref = useRef<HTMLDivElement>(null);
  return (
    <div
      ref={ref}
      onMouseMove={(event) => {
        const node = ref.current;
        if (!node) return;
        const rect = node.getBoundingClientRect();
        node.style.setProperty("--mx", `${event.clientX - rect.left}px`);
        node.style.setProperty("--my", `${event.clientY - rect.top}px`);
      }}
      className={`group relative overflow-hidden ${className}`}
    >
      <div
        aria-hidden
        className="pointer-events-none absolute inset-0 opacity-0 transition-opacity duration-300 group-hover:opacity-100"
        style={{
          background: `radial-gradient(${radius}px circle at var(--mx, 50%) var(--my, 50%), rgba(163, 184, 153,0.14), transparent 60%)`,
        }}
      />
      <div className="relative h-full">{children}</div>
    </div>
  );
};

/** Light streak that sweeps across on hover. */
export const GlareHover: React.FC<{ children: React.ReactNode; className?: string }> = ({
  children,
  className = "",
}) => (
  <span className={`nasend-glare relative inline-flex overflow-hidden ${className}`}>
    {children}
  </span>
);

/** Tooltip that appears after a short, consistent delay. */
export const WarmTooltip: React.FC<{
  label: string;
  children: React.ReactNode;
  side?: "top" | "bottom";
}> = ({ label, children, side = "top" }) => (
  <span className="relative inline-flex group/tip">
    {children}
    <span
      role="tooltip"
      className={`pointer-events-none absolute left-1/2 z-50 -translate-x-1/2 whitespace-nowrap rounded-lg border border-[#343934] bg-[#0C0D0C] px-2 py-1 text-[11px] text-[#F2F3F0] opacity-0 shadow-lg transition-opacity duration-150 delay-300 group-hover/tip:opacity-100 group-focus-within/tip:opacity-100 ${
        side === "top" ? "bottom-full mb-2" : "top-full mt-2"
      }`}
    >
      {label}
    </span>
  </span>
);

/** Switch whose thumb stretches with press and squashes at the end. */
export const SquishSwitch: React.FC<{
  checked: boolean;
  onChange: (checked: boolean) => void;
  disabled?: boolean;
  label: string;
}> = ({ checked, onChange, disabled = false, label }) => (
  <button
    type="button"
    role="switch"
    aria-checked={checked}
    aria-label={label}
    disabled={disabled}
    onClick={() => onChange(!checked)}
    className={`relative h-7 w-12 shrink-0 rounded-full border transition-colors disabled:opacity-50 ${
      checked ? "border-[#A3B899] bg-[#A3B899]/25" : "border-[#343934] bg-[#252825]"
    }`}
  >
    <span
      className={`absolute top-1/2 h-5 w-5 -translate-y-1/2 rounded-full transition-all duration-200 active:w-6 ${
        checked ? "left-6 bg-[#A3B899]" : "left-1 bg-[#929690]"
      }`}
    />
  </button>
);

/** Destructive action that requires holding to confirm. */
export const HoldButton: React.FC<{
  onConfirm: () => void;
  children: React.ReactNode;
  holdMs?: number;
  className?: string;
}> = ({ onConfirm, children, holdMs = 800, className = "" }) => {
  const timer = useRef<number | null>(null);
  const [holding, setHolding] = React.useState(false);

  const start = () => {
    setHolding(true);
    timer.current = window.setTimeout(() => {
      setHolding(false);
      onConfirm();
    }, holdMs);
  };
  const stop = () => {
    setHolding(false);
    if (timer.current) window.clearTimeout(timer.current);
    timer.current = null;
  };

  return (
    <button
      type="button"
      onMouseDown={start}
      onMouseUp={stop}
      onMouseLeave={stop}
      onTouchStart={start}
      onTouchEnd={stop}
      className={`relative overflow-hidden ${className}`}
    >
      <span
        aria-hidden
        className={`absolute inset-y-0 left-0 bg-[#EF4444]/30 transition-[width] ${holding ? "w-full duration-700" : "w-0 duration-150"}`}
      />
      <span className="relative z-10">{children}</span>
    </button>
  );
};
