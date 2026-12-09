import { Volume2, VolumeX } from "lucide-react";
import { useZenAudio } from "./ZenAudioEngine";

export function ZenAudioToggle() {
  const { muted, toggle } = useZenAudio();

  return (
    <button
      type="button"
      onClick={toggle}
      className={`relative flex h-9 items-center gap-2 rounded-full border px-3 text-xs font-mono transition-colors duration-200 cursor-pointer ${
        muted
          ? "border-[#2E2450] bg-[#171226] text-[#9D94C7] hover:border-[#453873] hover:text-[#F1EDFF]"
          : "border-[#6E3BFF] bg-[#241B42] text-[#6E3BFF]"
      }`}
      aria-label={muted ? "Unmute soundscape" : "Mute soundscape"}
      title={muted ? "Enable ambient soundscape" : "Mute soundscape"}
    >
      {muted ? (
        <>
          <VolumeX className="h-3.5 w-3.5" />
          <span className="hidden sm:inline">Ambience [Off]</span>
        </>
      ) : (
        <>
          <Volume2 className="h-3.5 w-3.5 text-[#6E3BFF]" />
          <span className="hidden sm:inline">Soundscape [On]</span>
          <span className="flex h-1.5 w-1.5 rounded-full bg-[#6E3BFF]" />
        </>
      )}
    </button>
  );
}
