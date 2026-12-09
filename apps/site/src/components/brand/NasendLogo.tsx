import { motion } from "motion/react";
import { TOKENS } from "../../tokens";
import { hasIntroPlayed, markIntroPlayed } from "../../lib/intro";
import { usePrefersReducedMotion } from "../../lib/usePrefersReducedMotion";

interface NasendLogoProps {
  size?: number;
  className?: string;
  animateOnMount?: boolean;
}

/**
 * Brand System: Minimal Two-Node Linked Logo Mark
 * Built from pure geometry in signature Han purple accent (#6E3BFF).
 * Strokes the two device nodes (0-450ms), then establishes the direct connection link.
 */
export function NasendLogo({
  size = 22,
  className = "",
  animateOnMount = true,
}: NasendLogoProps) {
  const { ease } = TOKENS.motion;
  const reduced = usePrefersReducedMotion();
  const shouldAnimate = animateOnMount && !reduced && !hasIntroPlayed();

  return (
    <div className={`inline-flex items-center gap-2.5 select-none ${className}`}>
      {/* Green Abstract Nasend Ribbon Emblem */}
      <motion.img
        src="/logo.png"
        alt="Nasend Ribbon Emblem"
        width={size}
        height={size}
        className="shrink-0 object-contain rounded-md"
        initial={shouldAnimate ? { scale: 0.85, opacity: 0 } : false}
        animate={{ scale: 1, opacity: 1 }}
        transition={{ duration: 0.45, ease: ease.standard }}
        onAnimationComplete={() => {
          if (shouldAnimate) markIntroPlayed();
        }}
      />

      {/* Wordmark: "nasend" in Space Grotesk / lowercase with tight letter spacing */}
      <span className="font-display font-semibold text-[15px] tracking-tight text-[#F1EDFF] lowercase">
        nasend
      </span>
    </div>
  );
}
