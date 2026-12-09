import { useEffect, useState, useCallback } from "react";
import { useLocation } from "react-router-dom";
import { motion, AnimatePresence } from "motion/react";
import { getLenis } from "../../lib/lenis";
import { TOKENS } from "../../tokens";
import { usePrefersReducedMotion } from "../../lib/usePrefersReducedMotion";

interface SectionItem {
  id: string;
  num: string;
  label: string;
}

const SECTIONS: SectionItem[] = [
  { id: "top", num: "01", label: "Overview" },
  { id: "transfer", num: "02", label: "Transfer" },
  { id: "how-it-works", num: "03", label: "How it works" },
  { id: "product", num: "04", label: "Product" },
  { id: "security", num: "05", label: "Security" },
  { id: "download", num: "06", label: "Download" },
  { id: "faq", num: "07", label: "FAQ" },
];

export function SectionRail() {
  const [activeId, setActiveId] = useState<string>("top");
  const location = useLocation();
  const reduced = usePrefersReducedMotion();
  const { duration, ease } = TOKENS.motion;

  // Only visible on home page
  const isHome = location.pathname === "/";

  const calculateActiveSection = useCallback(() => {
    if (!isHome) return;

    // Check if bottom of the page reached
    const scrollY = window.scrollY || window.pageYOffset;
    const windowHeight = window.innerHeight;
    const docHeight = document.documentElement.scrollHeight;
    if (scrollY + windowHeight >= docHeight - 100) {
      setActiveId("faq");
      return;
    }

    // Measure bounding boxes
    const focusY = windowHeight * 0.4;
    let currentId = "top";

    for (const sec of SECTIONS) {
      const el = document.getElementById(sec.id);
      if (el) {
        const rect = el.getBoundingClientRect();
        if (rect.top <= focusY) {
          currentId = sec.id;
        }
      }
    }

    setActiveId(currentId);
  }, [isHome]);

  useEffect(() => {
    if (!isHome) return;

    const frameId = window.requestAnimationFrame(() => {
      calculateActiveSection();
    });

    let ticking = false;
    const onScroll = () => {
      if (!ticking) {
        window.requestAnimationFrame(() => {
          calculateActiveSection();
          ticking = false;
        });
        ticking = true;
      }
    };

    window.addEventListener("scroll", onScroll, { passive: true });
    window.addEventListener("resize", onScroll, { passive: true });

    // Also observe DOM additions (for lazy-loaded sections)
    const observer = new MutationObserver(() => {
      calculateActiveSection();
    });
    observer.observe(document.body, { childList: true, subtree: true });

    return () => {
      window.cancelAnimationFrame(frameId);
      window.removeEventListener("scroll", onScroll);
      window.removeEventListener("resize", onScroll);
      observer.disconnect();
    };
  }, [isHome, calculateActiveSection]);

  if (!isHome) return null;

  const handleScrollTo = (id: string) => {
    const el = document.getElementById(id);
    if (!el) return;

    const lenis = getLenis();
    if (lenis) {
      lenis.scrollTo(el, { offset: -72 });
    } else {
      el.scrollIntoView({ behavior: reduced ? "auto" : "smooth" });
    }
  };

  return (
    <nav
      aria-label="Page sections"
      className="hidden min-[1440px]:flex fixed left-6 2xl:left-10 top-1/2 -translate-y-1/2 z-40 flex-col gap-3 font-mono text-[10px] select-none"
    >
      {SECTIONS.map((sec) => {
        const isActive = activeId === sec.id;

        return (
          <button
            key={sec.id}
            type="button"
            onClick={() => handleScrollTo(sec.id)}
            aria-current={isActive ? "true" : undefined}
            className="group flex items-center gap-2.5 py-1 text-left cursor-pointer outline-none focus-visible:ring-1 focus-visible:ring-[#6E3BFF] rounded"
          >
            {/* Tick line */}
            <motion.span
              animate={{
                width: isActive ? 24 : 10,
                backgroundColor: isActive ? "#6E3BFF" : "#2E2450",
              }}
              transition={{ duration: duration.fast, ease: ease.standard }}
              className="h-[1.5px] block rounded-full"
            />

            {/* Number + Label */}
            <span
              className={`transition-colors duration-200 ${
                isActive ? "text-[#F1EDFF] font-semibold" : "text-[#9D94C7] group-hover:text-[#F1EDFF]"
              }`}
            >
              {sec.num}
            </span>

            {/* Expandable Label on Active */}
            <AnimatePresence>
              {isActive && (
                <motion.span
                  initial={{ opacity: 0, x: -4 }}
                  animate={{ opacity: 1, x: 0 }}
                  exit={{ opacity: 0, x: -4 }}
                  transition={{ duration: duration.fast, ease: ease.standard }}
                  className="text-[#6E3BFF] font-medium tracking-wider whitespace-nowrap"
                >
                  {sec.label}
                </motion.span>
              )}
            </AnimatePresence>
          </button>
        );
      })}
    </nav>
  );
}
