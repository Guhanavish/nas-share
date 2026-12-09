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
          ? "border-[#DDD6C6] bg-[#FFFFFF] text-[#6A7078] hover:border-[#C4BBA6] hover:text-[#161A22]"
          : "border-[#1E4FD8] bg-[#E9E4D8] text-[#1E4FD8]"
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
          <Volume2 className="h-3.5 w-3.5 text-[#1E4FD8]" />
          <span className="hidden sm:inline">Soundscape [On]</span>
          <span className="flex h-1.5 w-1.5 rounded-full bg-[#1E4FD8]" />
        </>
      )}
    </button>
  );
}
