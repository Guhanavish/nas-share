import { useEffect, useId, useRef, useState, type ReactNode } from "react";
import { AnimatePresence, motion, useReducedMotion } from "motion/react";

/** Multi-step flow with a gliding indicator. */
export function Stepper({
  steps,
  className = "",
}: {
  steps: { title: string; content: ReactNode }[];
  className?: string;
}) {
  const [active, setActive] = useState(0);
  return (
    <div className={`space-y-2 ${className}`}>
      {steps.map((step, index) => {
        const open = index === active;
        return (
          <div key={step.title} className="rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] overflow-hidden">
            <button
              type="button"
              onClick={() => setActive(open ? -1 : index)}
              aria-expanded={open}
              className="relative flex w-full items-center gap-3 px-4 py-3 text-left"
            >
              {open && (
                <motion.span
                  layoutId="nasend-stepper-glow"
                  className="absolute inset-0 bg-[#1E4FD8]/8"
                  transition={{ type: "spring", stiffness: 320, damping: 32 }}
                />
              )}
              <span
                className={`relative z-10 flex h-6 w-6 shrink-0 items-center justify-center rounded-full border font-mono text-[11px] ${
                  open
                    ? "border-[#1E4FD8] bg-[#1E4FD8] text-[#F4F1EA]"
                    : "border-[#C4BBA6] text-[#6A7078]"
                }`}
              >
                {index + 1}
              </span>
              <span className="relative z-10 text-sm font-medium text-[#161A22]">{step.title}</span>
            </button>
            <AnimatePresence initial={false}>
              {open && (
                <motion.div
                  initial={{ height: 0, opacity: 0 }}
                  animate={{ height: "auto", opacity: 1 }}
                  exit={{ height: 0, opacity: 0 }}
                  transition={{ duration: 0.25, ease: [0.16, 1, 0.3, 1] }}
                  className="overflow-hidden"
                >
                  <div className="px-4 pb-4 pl-13 text-sm text-[#6A7078]">{step.content}</div>
                </motion.div>
              )}
            </AnimatePresence>
          </div>
        );
      })}
    </div>
  );
}

/** One-time code input whose slots spring as they fill. */
export function CodeSlots({
  length = 8,
  onComplete,
  className = "",
}: {
  length?: number;
  onComplete?: (value: string) => void;
  className?: string;
}) {
  const [value, setValue] = useState("");
  const inputRef = useRef<HTMLInputElement>(null);
  const id = useId();

  const update = (raw: string) => {
    const clean = raw.toUpperCase().replace(/[^A-Z0-9]/g, "").slice(0, length);
    setValue(clean);
    if (clean.length === length) onComplete?.(clean);
  };

  return (
    <div className={`relative ${className}`}>
      <label htmlFor={id} className="sr-only">
        Pairing code
      </label>
      <input
        id={id}
        ref={inputRef}
        value={value}
        onChange={(event) => update(event.target.value)}
        onPaste={(event) => {
          event.preventDefault();
          update(event.clipboardData.getData("text"));
        }}
        autoComplete="one-time-code"
        inputMode="text"
        className="absolute inset-0 z-10 h-full w-full cursor-text opacity-0"
      />
      <div className="flex gap-1.5" onClick={() => inputRef.current?.focus()}>
        {Array.from({ length }).map((_, index) => {
          const char = value[index] ?? "";
          const activeSlot = index === value.length;
          return (
            <motion.span
              key={index}
              animate={{ scale: char ? 1 : 0.96 }}
              transition={{ type: "spring", stiffness: 500, damping: 24 }}
              className={`flex h-11 w-8 items-center justify-center rounded-lg border font-mono text-sm font-semibold ${
                char
                  ? "border-[#1E4FD8]/60 bg-[#1E4FD8]/10 text-[#161A22]"
                  : activeSlot
                    ? "border-[#1E4FD8] text-[#6A7078]"
                    : "border-[#DDD6C6] text-[#C4BBA6]"
              }`}
            >
              {char || "•"}
            </motion.span>
          );
        })}
      </div>
    </div>
  );
}

/** Idle ring -> progress arc -> check. */
export function StatusMark({
  status,
  size = 20,
  className = "",
}: {
  status: "idle" | "running" | "done" | "error";
  size?: number;
  className?: string;
}) {
  const reduced = useReducedMotion();
  const stroke = 2;
  const radius = (size - stroke) / 2;

  return (
    <svg
      width={size}
      height={size}
      viewBox={`0 0 ${size} ${size}`}
      role="img"
      aria-label={status}
      className={className}
    >
      <circle
        cx={size / 2}
        cy={size / 2}
        r={radius}
        fill="none"
        stroke={status === "error" ? "#EF4444" : status === "done" ? "#1E4FD8" : "#C4BBA6"}
        strokeWidth={stroke}
        opacity={status === "idle" ? 0.6 : 0.35}
      />
      {status === "running" && (
        <motion.circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          fill="none"
          stroke="#1E4FD8"
          strokeWidth={stroke}
          strokeLinecap="round"
          strokeDasharray={`${radius * 2.2} ${radius * 4}`}
          animate={reduced ? undefined : { rotate: 360 }}
          transition={{ repeat: Infinity, duration: 1.1, ease: "linear" }}
          style={{ originX: "50%", originY: "50%" }}
        />
      )}
      {status === "done" && (
        <motion.path
          d={`M ${size * 0.28} ${size * 0.52} L ${size * 0.44} ${size * 0.68} L ${size * 0.74} ${size * 0.34}`}
          fill="none"
          stroke="#1E4FD8"
          strokeWidth={stroke}
          strokeLinecap="round"
          strokeLinejoin="round"
          initial={reduced ? false : { pathLength: 0 }}
          animate={{ pathLength: 1 }}
          transition={{ duration: 0.35 }}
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
}

/** Agent-style loading row: a lattice wave plus a live timer. */
export function LatticeLoader({
  label = "Working",
  className = "",
}: {
  label?: string;
  className?: string;
}) {
  const [elapsed, setElapsed] = useState(0);
  const reduced = useReducedMotion();

  useEffect(() => {
    const started = Date.now();
    const timer = window.setInterval(() => setElapsed(Date.now() - started), 100);
    return () => window.clearInterval(timer);
  }, []);

  return (
    <div className={`flex items-center gap-3 text-xs font-mono text-[#6A7078] ${className}`} role="status">
      <div className="grid grid-cols-5 gap-[3px]">
        {Array.from({ length: 15 }).map((_, index) => (
          <motion.span
            key={index}
            className="h-1.5 w-1.5 rounded-[1px] bg-[#1E4FD8]"
            animate={reduced ? { opacity: 0.5 } : { opacity: [0.15, 0.9, 0.15] }}
            transition={{
              duration: 1.3,
              repeat: Infinity,
              delay: ((index % 5) + Math.floor(index / 5)) * 0.09,
            }}
          />
        ))}
      </div>
      <span>{label}</span>
      <span className="tabular-nums text-[#161A22]">{(elapsed / 1000).toFixed(1)}s</span>
    </div>
  );
}

/** List whose rows spring in and whose selection glides. */
export function AnimatedList<T>({
  items,
  render,
  keyOf,
  onSelect,
  className = "",
}: {
  items: T[];
  render: (item: T, selected: boolean) => ReactNode;
  keyOf: (item: T) => string;
  onSelect?: (item: T) => void;
  className?: string;
}) {
  const [selected, setSelected] = useState(0);
  const reduced = useReducedMotion();

  return (
    <div
      className={`space-y-1 outline-none ${className}`}
      tabIndex={0}
      onKeyDown={(event) => {
        if (event.key === "ArrowDown") {
          event.preventDefault();
          setSelected((index) => Math.min(items.length - 1, index + 1));
        }
        if (event.key === "ArrowUp") {
          event.preventDefault();
          setSelected((index) => Math.max(0, index - 1));
        }
        if (event.key === "Enter" && items[selected]) onSelect?.(items[selected]);
      }}
    >
      {items.map((item, index) => (
        <motion.div
          key={keyOf(item)}
          layout
          initial={reduced ? false : { opacity: 0, y: 8 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.25, delay: reduced ? 0 : index * 0.03 }}
          onClick={() => {
            setSelected(index);
            onSelect?.(item);
          }}
          className={`relative cursor-pointer rounded-lg px-3 py-2 ${
            index === selected ? "text-[#161A22]" : "text-[#6A7078]"
          }`}
        >
          {index === selected && (
            <motion.span
              layoutId="nasend-list-selection"
              className="absolute inset-0 rounded-lg border border-[#1E4FD8]/30 bg-[#1E4FD8]/8"
              transition={{ type: "spring", stiffness: 380, damping: 32 }}
            />
          )}
          <div className="relative">{render(item, index === selected)}</div>
        </motion.div>
      ))}
    </div>
  );
}
