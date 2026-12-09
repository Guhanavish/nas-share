/**
 * NASend Brand & Motion Tokens — PORCELAIN & COBALT
 *
 * Palette:
 * Primary background:   #F4F1EA (warm porcelain)
 * Secondary surface:    #FFFFFF
 * Elevated surface:     #E9E4D8
 * Deep contrast:        #14181F (ink, dark bands only)
 * Subtle borders:       #DDD6C6
 * Strong borders:       #C4BBA6
 * Primary text:         #161A22
 * Secondary text:       #6A7078
 * Signature cobalt:     #1E4FD8
 *
 * Typography:
 * Primary UI:           Geist
 * Display:              Space Grotesk
 * Monospace:            ui-monospace, SFMono-Regular, "Geist Mono", monospace
 */

export const TOKENS = {
  brand: {
    name: "nasend",
    voice: "Plain, precise, technical, calm.",
    crockfordAlphabet: "ABCDEFGHJKMNPQRSTVWXYZ23456789",
    sampleCode: "K7M2-Q9XD",
  },
  colors: {
    bg: {
      primary: "#F4F1EA",
      secondary: "#FFFFFF",
      elevated: "#E9E4D8",
      deep: "#14181F",
    },
    border: {
      subtle: "#DDD6C6",
      strong: "#C4BBA6",
    },
    text: {
      primary: "#161A22",
      secondary: "#6A7078",
    },
    // Signature Cobalt Accent (approx 10% visual distribution)
    accent: {
      primary: "#1E4FD8",
      hover: "#2B5CFF",
      active: "#1638A8",
      subtle: "rgba(30, 79, 216, 0.12)",
      border: "rgba(30, 79, 216, 0.35)",
      glow: "rgba(30, 79, 216, 0.2)",
    },
  },
  typography: {
    fontSans: '"Geist", -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif',
    fontDisplay: '"Space Grotesk", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
    fontMono: 'ui-monospace, SFMono-Regular, "Geist Mono", Menlo, Consolas, monospace',
  },
  spacing: {
    scale: [0, 4, 8, 12, 16, 24, 32, 48, 64, 80, 96],
    maxContent: "max-w-5xl mx-auto px-6",
  },
  motion: {
    duration: {
      fast: 0.18,       // 150–220ms: hover, micro-interactions
      button: 0.22,     // 180–250ms: buttons, focus states
      normal: 0.28,     // 200–350ms: card transitions, drawers
      page: 0.35,       // 250–450ms: page transitions
      reveal: 0.55,     // 450–650ms: section scroll reveals
      intro: 0.7,       // Intro sequence duration (spec item 1)
    },
    distance: {
      reveal: 12,
      micro: 4,
    },
    stagger: {
      tight: 0.04,
      base: 0.08,
    },
    ease: {
      standard: [0.16, 1, 0.3, 1] as const,
      decelerate: [0.05, 0.7, 0.1, 1] as const,
      spring: { type: "spring", stiffness: 380, damping: 28 },
    },
  },
} as const;
