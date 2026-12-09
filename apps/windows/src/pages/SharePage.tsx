import React, { useEffect, useState } from "react";
import { Folder, Plus, Trash2, QrCode } from "lucide-react";
import { open } from "@tauri-apps/plugin-dialog";
import { SharedFolder } from "../lib/types";
import { SquishSwitch } from "../components/ui/surfaces";
import {
  getSharedFolders,
  addSharedFolder,
  removeSharedFolder,
  toggleSharedFolder,
} from "../lib/tauri";

interface SharePageProps {
  onOpenPairing: () => void;
}

export const SharePage: React.FC<SharePageProps> = ({ onOpenPairing }) => {
  const [folders, setFolders] = useState<SharedFolder[]>([]);

  const loadFolders = async () => {
    try {
      const list = await getSharedFolders();
      setFolders(list);
    } catch {
      // ignore
    }
  };

  useEffect(() => {
    loadFolders();
  }, []);

  const handleAddFolder = async () => {
    const selected = await open({
      directory: true,
      multiple: false,
    });
    if (!selected || typeof selected !== "string") return;

    const label = selected.split(/[\\/]/).pop() || "Share";
    await addSharedFolder(selected, label, "READWRITE");
    loadFolders();
  };

  const handleRemove = async (id: string) => {
    await removeSharedFolder(id);
    loadFolders();
  };

  const handleToggle = async (id: string, current: boolean) => {
    await toggleSharedFolder(id, !current);
    loadFolders();
  };

  return (
    <div className="p-8 max-w-5xl mx-auto space-y-8 text-[#F1EDFF]">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-display font-bold tracking-tight text-[#F1EDFF]">Shared Folders</h1>
          <p className="text-sm text-[#9D94C7] mt-0.5">
            Select local directories to expose to your trusted devices
          </p>
        </div>
        <div className="flex items-center gap-3">
          <button
            onClick={onOpenPairing}
            className="flex items-center gap-2 px-4 py-2.5 bg-[#171226] hover:bg-[#241B42] border border-[#2E2450] text-[#F1EDFF] font-medium rounded-xl transition text-sm"
          >
            <QrCode className="w-4 h-4 text-[#6E3BFF]" />
            Show Pairing Code
          </button>
          <button
            onClick={handleAddFolder}
            className="flex items-center gap-2 px-4 py-2.5 bg-[#6E3BFF] hover:bg-[#8A63FF] active:bg-[#4A1FD6] text-[#F1EDFF] font-semibold rounded-xl transition shadow-sm text-sm"
          >
            <Plus className="w-4 h-4" />
            Add Folder
          </button>
        </div>
      </div>

      {folders.length === 0 ? (
        <div className="bg-[#171226] border border-[#2E2450] rounded-2xl p-12 text-center space-y-4">
          <div className="w-16 h-16 rounded-2xl bg-[#6E3BFF]/10 text-[#6E3BFF] border border-[#6E3BFF]/20 flex items-center justify-center mx-auto">
            <Folder className="w-8 h-8" />
          </div>
          <div>
            <h3 className="text-lg font-display font-semibold text-[#F1EDFF]">No Folders Shared Yet</h3>
            <p className="text-sm text-[#9D94C7] max-w-md mx-auto mt-1">
              Add a folder from your PC to allow other phones or PCs on your network to
              browse, download, and stream media.
            </p>
          </div>
          <button
            onClick={handleAddFolder}
            className="px-6 py-2.5 bg-[#6E3BFF] hover:bg-[#8A63FF] active:bg-[#4A1FD6] text-[#F1EDFF] font-semibold rounded-xl transition text-sm"
          >
            Choose Folder to Share
          </button>
        </div>
      ) : (
        <div className="grid grid-cols-1 gap-4">
          {folders.map((folder) => (
            <div
              key={folder.id}
              className="bg-[#171226] border border-[#2E2450] rounded-2xl p-5 flex items-center justify-between"
            >
              <div className="flex items-center gap-4 truncate">
                <div className="w-12 h-12 rounded-xl bg-[#6E3BFF]/10 text-[#6E3BFF] border border-[#6E3BFF]/20 flex items-center justify-center flex-shrink-0">
                  <Folder className="w-6 h-6" />
                </div>
                <div className="truncate">
                  <div className="flex items-center gap-2">
                    <h3 className="font-semibold text-[#F1EDFF]">{folder.label}</h3>
                    <span className="px-2 py-0.5 text-xs font-mono font-semibold rounded bg-[#0D0B16] text-[#6E3BFF] border border-[#2E2450]">
                      {folder.acl}
                    </span>
                  </div>
                  <p className="text-xs text-[#9D94C7] font-mono mt-1 truncate">
                    {folder.path}
                  </p>
                </div>
              </div>

              <div className="flex items-center gap-4 flex-shrink-0">
                <SquishSwitch
                  checked={folder.enabled}
                  onChange={() => handleToggle(folder.id, folder.enabled)}
                  label={`Toggle sharing for ${folder.label}`}
                />

                <button
                  onClick={() => handleRemove(folder.id)}
                  className="p-2 text-[#9D94C7] hover:text-red-400 rounded-lg hover:bg-[#241B42] transition"
                  title="Stop sharing folder"
                >
                  <Trash2 className="w-4 h-4" />
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  );
};
