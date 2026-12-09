import { Link } from "react-router-dom";
import { Breadcrumbs } from "../components/Breadcrumbs";
import { useMeta } from "../lib/meta";
import { Stepper } from "../components/reactbits/flows";
import { GITHUB_REPO } from "../lib/site";

const guides = [
  {
    title: "1. Pair Phone ↔ Windows PC",
    steps: [
      "Ensure both devices are on the same Wi-Fi network (or connected to the internet for WebRTC WAN relay).",
      "On Windows, open Shared Folders → Pair Device. An 8-character Crockford code (e.g. K7M2-Q9XD) appears.",
      "On your Android phone, tap Enter Code or scan the camera QR code → Connect.",
      "Both devices exchange mutual signed transcripts binding the code, device IDs, roles, nonces, and timestamps, and pin each other's Ed25519 public keys.",
    ],
  },
  {
    title: "2. Android TV Living Room Setup",
    steps: [
      "Install the universal APK on your Android TV or Google TV device via USB drive or ADB install.",
      "Launch NASend from your Leanback TV launcher.",
      "Generate an 8-character pairing code on the TV screen; enter it on your phone or PC.",
      "Navigate shared remote PC video libraries using your TV remote D-Pad.",
    ],
  },
  {
    title: "3. Windows First Run & Firewall",
    steps: [
      "Launch nas-share-desktop.exe (portable standalone) or run NAS-Share-setup.exe.",
      "Allow the Windows Firewall prompt for port 8743 to permit local TCP and mDNS traffic.",
      "Add directories to the Shared Folders table in the settings window.",
      "Closing the window keeps the server running silently in the background system tray.",
    ],
  },
  {
    title: "4. Three-Way Sync & Chunked Streaming",
    steps: [
      "Enable 'Automatic Background Sync' in the Sync screen on mobile to automatically mirror camera photos to your PC.",
      "Transfers stream in 16 KB to 64 KB HTTP/1.1 Range chunks with SHA-256 integrity checks.",
      "Sync engine compares base, local, and remote SHA-256 digests. Deletions propagate via tombstones without file resurrection.",
      "File collisions use a keep-both strategy preserving both copies (<stem>.conflict-<device-id>-<timestamp>.<ext>).",
    ],
  },
  {
    title: "5. Transfer Management & Security Controls",
    steps: [
      "Monitor active transfers in real-time with live speed (MB/s) and ETA countdowns.",
      "Pause, resume, or cancel chunked transfers; retry failed items from history.",
      "Inspect hardware-protected cryptographic identities (Windows DPAPI, Android Keystore) and copy Ed25519 public keys.",
      "Instantly revoke trusted devices with immediate session invalidation.",
    ],
  },
  {
    title: "6. Nasend Drive in Windows File Explorer",
    steps: [
      "On the phone, open Share and find the Storage Server card. It shows the Explorer address, a QR code, and a drive password.",
      "Pair the phone with the PC using the 8-character code. Without pairing, the drive password is never handed out.",
      "In the desktop app, open Devices and choose Open as drive on the paired device. Approve the one-time Windows WebDAV setup prompt.",
      "Nasend picks a free drive letter, labels it with the device name, and opens it in File Explorer. It stays mapped after a restart.",
      "Both devices must be on the same Wi-Fi or Ethernet network. Reload the password in the app if you change it.",
      "This works with any phone, tablet or Android TV running Nasend. Each device shows its own address and password. If a device is not discovered, type its address directly in the desktop app's Network Drives section.",
    ],
  },
  {
    title: "7. Phone-Hosted Pool",
    steps: [
      "On the phone, open Pool and then node management. Pair a Windows PC, another phone, or a TV first; pairing alone does not add it to the Pool.",
      "Add the paired device as a Pool node. Remove it at any time without deleting its files or its pairing.",
      "The Pool shows one namespace: Pool/Device name/Shared folder/... Files stay on their original devices; the host never copies them into itself.",
      "Browse folders and download files from the Pool screen on Android, or select the phone as the host in the Windows Pool page.",
      "The host uses authenticated LAN first and falls back to authenticated WebRTC. Offline nodes are labeled and cannot be opened. Cloudflare carries presence and signaling only, never file paths or contents.",
    ],
  },
];

export function Docs() {
  useMeta({
    title: "Documentation — NASend",
    description: "Setup guides, architecture, and protocol documentation for NASend.",
    path: "/docs",
  });

  return (
    <div className="mx-auto max-w-4xl px-6 py-16 space-y-12 bg-[#0C0D0C] text-[#F2F3F0]">
      <Breadcrumbs trail={[{ label: "Docs" }]} />

      <div className="space-y-4">
        <div className="font-mono text-[11px] uppercase tracking-wider text-[#929690]">
          Documentation &amp; Guides
        </div>
        <h1 className="font-display text-3xl sm:text-4xl font-semibold tracking-tight text-[#F2F3F0]">
          NASend Documentation
        </h1>
        <p className="text-base text-[#929690] leading-relaxed max-w-2xl font-sans">
          Instructions for setting up, pairing, and configuring sovereign peer-to-peer storage across Windows, Android, Android TV, and web browsers.
        </p>
      </div>

      {/* Repository documentation references */}
      <div className="p-5 rounded-xl border border-[#343934] bg-[#1B1D1B] space-y-2.5 text-xs font-mono">
        <span className="text-[#F2F3F0] font-medium block">
          Repository Specifications &amp; Docs:
        </span>
        <ul className="space-y-2 text-[#929690]">
          <li>
            •{" "}
            <a
              href={`https://github.com/${GITHUB_REPO}/blob/master/packages/protocol/protocol.md`}
              target="_blank"
              rel="noopener noreferrer"
              className="text-[#A3B899] hover:underline"
            >
              packages/protocol/protocol.md
            </a>{" "}
            — Complete FileProto wire specification and message schema
          </li>
          <li>
            •{" "}
            <a
              href={`https://github.com/${GITHUB_REPO}/blob/master/docs/test-checklist.md`}
              target="_blank"
              rel="noopener noreferrer"
              className="text-[#A3B899] hover:underline"
            >
              docs/test-checklist.md
            </a>{" "}
            — Verification checklist for mDNS, Range streaming, and pairing
          </li>
          <li>
            •{" "}
            <a
              href={`https://github.com/${GITHUB_REPO}/tree/master/apps/windows`}
              target="_blank"
              rel="noopener noreferrer"
              className="text-[#A3B899] hover:underline"
            >
              apps/windows/
            </a>{" "}
            — Tauri v2 desktop host daemon written in Rust (Axum)
          </li>
          <li>
            •{" "}
            <a
              href={`https://github.com/${GITHUB_REPO}/tree/master/apps/android`}
              target="_blank"
              rel="noopener noreferrer"
              className="text-[#A3B899] hover:underline"
            >
              apps/android/
            </a>{" "}
            — Jetpack Compose &amp; Ktor client for Android 8.0+ and TV
          </li>
        </ul>
      </div>

      {/* Step by step guides: one flow, gliding indicator, keyboard friendly */}
      <div className="space-y-4 border-t border-[#343934] pt-8">
        <h2 className="font-display text-lg font-semibold text-[#F2F3F0]">Setup guides</h2>
        <Stepper
          steps={guides.map((guide) => ({
            title: guide.title,
            content: (
              <ol className="list-decimal space-y-1.5 pl-5 text-xs leading-relaxed text-[#929690]">
                {guide.steps.map((step, index) => (
                  <li key={index}>{step}</li>
                ))}
              </ol>
            ),
          }))}
        />
      </div>

      <div className="border-t border-[#343934] pt-6 flex items-center justify-between text-xs font-mono">
        <Link to="/" className="text-[#A3B899] hover:underline">
          ← Return to Home
        </Link>
        <Link to="/security" className="text-[#A3B899] hover:underline">
          Review security model →
        </Link>
      </div>
    </div>
  );
}
