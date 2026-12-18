import React, { useState, useEffect } from "react";
import { QRCodeSVG } from "qrcode.react";
import { X, Copy, Check, Loader2, RefreshCw } from "lucide-react";
import { generatePairingCode, joinPairing, startInitiatorPairing } from "../lib/tauri";
import { CodeSlots, DecryptedText, LatticeLoader, StatusMark } from "../components/ui/feedback";

interface PairingDialogProps {
  initialCode?: string | null;
  onClose: () => void;
  onSuccess: (deviceName: string) => void;
}

export const PairingDialog: React.FC<PairingDialogProps> = ({
  initialCode,
  onClose,
  onSuccess,
}) => {
  const [mode, setMode] = useState<"show" | "enter">(initialCode ? "show" : "enter");
  const [code, setCode] = useState<string>(initialCode || "");
  const [inputCode, setInputCode] = useState<string>("");
  const [copied, setCopied] = useState<boolean>(false);
  const [timeLeft, setTimeLeft] = useState<number>(300); // 5 min
  const [loading, setLoading] = useState<boolean>(false);
  const [statusMessage, setStatusMessage] = useState<string>("");
  const [error, setError] = useState<string | null>(null);

  const initShowMode = async () => {
    try {
      setMode("show");
      setError(null);
      setStatusMessage("Listening for peer...");
      const freshCode = await generatePairingCode();
      setCode(freshCode);
      setTimeLeft(300);
      startInitiatorPairing(freshCode)
        .then((peerName) => {
          setStatusMessage(`Verified and paired with ${peerName}!`);
          setTimeout(() => {
            onSuccess(peerName);
            onClose();
          }, 1500);
        })
        .catch((e) => {
          console.warn("Initiator pairing session:", e);
        });
    } catch (e) {
      setError(String(e));
    }
  };

  useEffect(() => {
    if (!initialCode) return;
    // Use the code we were given instead of generating a different one.
    setMode("show");
    setCode(initialCode);
    setTimeLeft(300);
    setStatusMessage("Listening for peer...");
    startInitiatorPairing(initialCode)
      .then((peerName) => {
        setStatusMessage(`Verified and paired with ${peerName}!`);
        setTimeout(() => {
          onSuccess(peerName);
          onClose();
        }, 1500);
      })
      .catch((e) => {
        setError(String(e));
        setStatusMessage("");
      });
  }, [initialCode]);

  useEffect(() => {
    if (mode === "show" && timeLeft > 0) {
      const timer = setInterval(() => setTimeLeft((t) => t - 1), 1000);
      return () => clearInterval(timer);
    }
  }, [mode, timeLeft]);

  const handleCopy = () => {
    navigator.clipboard.writeText(code);
    setCopied(true);
    setTimeout(() => setCopied(false), 2000);
  };

  const handleInputChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const raw = e.target.value
      .toUpperCase()
      .replace(/[^ABCDEFGHJKMNPQRSTVWXYZ23456789]/g, "");
    if (raw.length <= 4) {
      setInputCode(raw);
    } else {
      setInputCode(`${raw.slice(0, 4)}-${raw.slice(4, 8)}`);
    }
  };

  const handleJoin = async () => {
    if (inputCode.replace("-", "").length !== 8) return;
    setLoading(true);
    setStatusMessage("Connecting to signaling server...");
    setError(null);
    try {
      const peerName = await joinPairing(inputCode);
      setStatusMessage(`Verified and paired with ${peerName}!`);
      setTimeout(() => {
        onSuccess(peerName);
        onClose();
      }, 1500);
    } catch (e) {
      setError(String(e));
      setStatusMessage("");
    } finally {
      setLoading(false);
    }
  };

  const qrValue = `nas://join?room=${code.replace("-", "")}&v=1`;

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 backdrop-blur-sm p-4">
      <div className="w-full max-w-md bg-[#1B1D1B] border border-[#343934] rounded-2xl p-6 shadow-2xl relative text-[#F2F3F0]">
        <button
          onClick={onClose}
          className="absolute top-4 right-4 text-[#929690] hover:text-[#F2F3F0] rounded-lg p-1 hover:bg-[#252825] transition"
        >
          <X className="w-5 h-5" />
        </button>

        <h2 className="text-xl font-display font-bold mb-4 text-[#F2F3F0]">
          {mode === "show" ? "Share This Device" : "Pair With Device"}
        </h2>

        {/* Tab switch */}
        <div className="flex bg-[#0C0D0C] border border-[#343934] p-1 rounded-xl mb-6">
          <button
            onClick={() => setMode("enter")}
            className={`flex-1 py-2 text-sm font-medium rounded-lg transition ${
              mode === "enter"
                ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm font-semibold"
                : "text-[#929690] hover:text-[#F2F3F0]"
            }`}
          >
            Enter Code
          </button>
          <button
            onClick={() => initShowMode()}
            className={`flex-1 py-2 text-sm font-medium rounded-lg transition ${
              mode === "show"
                ? "bg-[#252825] text-[#A3B899] border border-[#343934] shadow-sm font-semibold"
                : "text-[#929690] hover:text-[#F2F3F0]"
            }`}
          >
            Show Code / QR
          </button>
        </div>

        {mode === "show" ? (
          <div className="flex flex-col items-center">
            <div className="bg-white p-3.5 rounded-xl mb-4 shadow-sm border border-[#343934]">
              <QRCodeSVG value={qrValue} size={180} fgColor="#080A08" />
            </div>

            <div className="flex items-center gap-3 bg-[#0C0D0C] px-5 py-2.5 rounded-xl mb-2 border border-[#343934]">
              <span className="font-mono text-2xl font-bold tracking-widest text-[#A3B899]">
                <DecryptedText text={code || "••••-••••"} />
              </span>
              <button
                onClick={handleCopy}
                className="text-[#929690] hover:text-[#F2F3F0] transition p-1 hover:bg-[#252825] rounded-lg"
                title="Copy code"
              >
                {copied ? <Check className="w-4 h-4 text-[#A3B899]" /> : <Copy className="w-4 h-4" />}
              </button>
              <button
                onClick={initShowMode}
                className="text-[#929690] hover:text-[#F2F3F0] transition p-1 hover:bg-[#252825] rounded-lg"
                title="Generate new unique code"
              >
                <RefreshCw className="w-4 h-4" />
              </button>
            </div>

            <p className="text-xs text-[#929690] font-mono mt-1">
              Expires in {Math.floor(timeLeft / 60)}:
              {String(timeLeft % 60).padStart(2, "0")}
            </p>
          </div>
        ) : (
          <div className="flex flex-col">
            <label className="text-xs font-semibold text-[#929690] mb-2 uppercase tracking-wider font-mono">
              Enter 8-Character Pairing Code
            </label>
            <div className="mb-4 flex justify-center">
              <CodeSlots
                value={inputCode}
                onChange={(raw) => handleInputChange({ target: { value: raw } } as React.ChangeEvent<HTMLInputElement>)}
              />
            </div>
            <button
              onClick={handleJoin}
              disabled={loading || inputCode.replace("-", "").length !== 8}
              className="w-full py-3 bg-[#A3B899] hover:bg-[#B5C8AC] active:bg-[#8DA283] disabled:opacity-40 text-[#F2F3F0] font-semibold rounded-xl flex items-center justify-center gap-2 transition text-sm shadow-sm"
            >
              {loading && <Loader2 className="w-4 h-4 animate-spin" />}
              Connect & Verify
            </button>
          </div>
        )}

        {statusMessage && (
          <div className="mt-4 flex items-center justify-center gap-2 text-sm font-medium text-[#A3B899] font-mono">
            {loading ? (
              <LatticeLoader label={statusMessage} />
            ) : (
              <>
                <StatusMark status="done" size={14} />
                <span>{statusMessage}</span>
              </>
            )}
          </div>
        )}

        {error && (
          <div className="mt-4 flex items-center justify-center gap-2 text-sm font-medium text-red-400 font-mono">
            <StatusMark status="error" size={14} />
            <span>{error}</span>
          </div>
        )}
      </div>
    </div>
  );
};
