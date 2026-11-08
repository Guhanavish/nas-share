/** @type {import('tailwindcss').Config} */
export default {
  content: ["./index.html", "./src/**/*.{js,ts,jsx,tsx}"],
  theme: {
    extend: {
      colors: {
        bg: {
          primary: "#0C0D0C",
          secondary: "#1B1D1B",
          elevated: "#252825",
          deep: "#080A08",
        },
        border: {
          subtle: "#343934",
          strong: "#414741",
        },
        text: {
          primary: "#F2F3F0",
          secondary: "#929690",
        },
        sage: {
          DEFAULT: "#A3B899",
          hover: "#B5C8AC",
          active: "#8DA283",
          subtle: "rgba(163, 184, 153, 0.12)",
          border: "rgba(163, 184, 153, 0.35)",
          glow: "rgba(163, 184, 153, 0.2)",
        },
        // Backward-compatible semantic aliases mapped to Graphite & Sage
        background: "#0C0D0C",
        surface: "#1B1D1B",
        "surface-variant": "#252825",
        "surface-elevated": "#252825",
        primary: "#A3B899",
        secondary: "#A3B899",
        warning: "#EAB308",
        danger: "#EF4444",
      },
      fontFamily: {
        sans: ['"Geist"', "-apple-system", "BlinkMacSystemFont", '"Segoe UI"', "Roboto", "sans-serif"],
        display: ['"Space Grotesk"', "-apple-system", "BlinkMacSystemFont", '"Segoe UI"', "sans-serif"],
        mono: ['ui-monospace', 'SFMono-Regular', '"Geist Mono"', 'Menlo', 'Consolas', 'monospace'],
      },
    },
  },
  plugins: [],
};
