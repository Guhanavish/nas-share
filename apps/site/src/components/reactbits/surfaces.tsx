import { useRef, type ReactNode } from "react";

/** Card lit by a spotlight that follows the pointer. */
export function SpotlightCard({
  children,
  className = "",
  radius = 380,
}: {
  children: ReactNode;
  className?: string;
  radius?: number;
}) {
  const ref = useRef<HTMLDivElement>(null);

  return (
    <div
      ref={ref}
      onMouseMove={(event) => {
        const rect = ref.current?.getBoundingClientRect();
        if (!rect) return;
        ref.current!.style.setProperty("--mx", `${event.clientX - rect.left}px`);
        ref.current!.style.setProperty("--my", `${event.clientY - rect.top}px`);
      }}
      className={`group relative overflow-hidden ${className}`}
    >
      <div
        aria-hidden
        className="pointer-events-none absolute inset-0 opacity-0 transition-opacity duration-300 group-hover:opacity-100"
        style={{
          background: `radial-gradient(${radius}px circle at var(--mx, 50%) var(--my, 50%), rgba(163,184,153,0.14), transparent 60%)`,
        }}
      />
      <div className="relative">{children}</div>
    </div>
  );
}

/** Glossy light streak that sweeps with the pointer. */
export function GlareHover({
  children,
  className = "",
}: {
  children: ReactNode;
  className?: string;
}) {
  return (
    <span className={`nasend-glare relative inline-flex overflow-hidden ${className}`}>
      {children}
    </span>
  );
}

/** Button whose edge carries a travelling star of light. */
export function StarBorder({
  children,
  onClick,
  className = "",
  type = "button",
}: {
  children: ReactNode;
  onClick?: () => void;
  className?: string;
  type?: "button" | "submit";
}) {
  return (
    <button
      type={type}
      onClick={onClick}
      className={`nasend-star relative inline-flex items-center gap-2 overflow-hidden rounded-xl px-5 py-3 font-mono text-xs font-medium cursor-pointer ${className}`}
    >
      <span aria-hidden className="nasend-star-beam pointer-events-none absolute inset-0 rounded-xl" />
      <span className="relative z-10 inline-flex items-center gap-2">{children}</span>
    </button>
  );
}

/** Quiet dot grid used behind the hero. */
export function DotGrid({
  className = "",
  spacing = 28,
}: {
  className?: string;
  spacing?: number;
}) {
  return (
    <svg
      aria-hidden
      className={`pointer-events-none absolute inset-0 h-full w-full ${className}`}
      style={{
        maskImage: "radial-gradient(ellipse 70% 60% at 50% 30%, black 30%, transparent 75%)",
        WebkitMaskImage: "radial-gradient(ellipse 70% 60% at 50% 30%, black 30%, transparent 75%)",
      }}
    >
      <defs>
        <pattern id="nasend-dot-grid" width={spacing} height={spacing} patternUnits="userSpaceOnUse">
          <circle cx="1" cy="1" r="1" fill="#343934" />
        </pattern>
      </defs>
      <rect width="100%" height="100%" fill="url(#nasend-dot-grid)" />
    </svg>
  );
}
