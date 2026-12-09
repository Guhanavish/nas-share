/**
 * NASend Brand & Motion Tokens — GRAPHITE & SAGE
 * Canonical Design System tokens across Web, Windows, Android, and TV.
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
      primary: "#0D0B16",
      secondary: "#171226",
      elevated: "#241B42",
      deep: "#060410",
    },
    border: {
      subtle: "#2E2450",
      strong: "#453873",
    },
    text: {
      primary: "#F1EDFF",
      secondary: "#9D94C7",
    },
    // Signature Sage Accent (approx 10% visual distribution)
    accent: {
      primary: "#6E3BFF",
      hover: "#8A63FF",
      active: "#4A1FD6",
      subtle: "rgba(110, 59, 255, 0.12)",
      border: "rgba(110, 59, 255, 0.35)",
      glow: "rgba(110, 59, 255, 0.2)",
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
      intro: 0.7,       // Intro sequence duration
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

export type DesignTokens = typeof TOKENS;
