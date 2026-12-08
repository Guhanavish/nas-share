import { invoke } from "@tauri-apps/api/core";
import { DeviceInfo, DiscoveredDevice, TrustedDevice, SharedFolder, FileEntry, Settings, RemoteDevice } from "./types";

export async function getDeviceInfo(): Promise<DeviceInfo> {
  return await invoke("get_device_info");
}

export async function getDiscoveredDevices(): Promise<DiscoveredDevice[]> {
  return await invoke("get_discovered_devices");
}

export async function getTrustedDevices(): Promise<TrustedDevice[]> {
  return await invoke("get_trusted_devices");
}

export async function listFiles(address: string, path: string): Promise<FileEntry[]> {
  return await invoke("list_files", { address, path });
}

export async function downloadFile(address: string, remotePath: string, localPath: string): Promise<void> {
  return await invoke("download_file", { address, remotePath, localPath });
}

export async function uploadFile(address: string, localPath: string, remotePath: string): Promise<void> {
  return await invoke("upload_file", { address, localPath, remotePath });
}

export async function getSharedFolders(): Promise<SharedFolder[]> {
  return await invoke("get_shared_folders");
}

export async function addSharedFolder(path: string, label: string, acl: string): Promise<SharedFolder> {
  return await invoke("add_shared_folder", { path, label, acl });
}

export async function removeSharedFolder(id: string): Promise<void> {
  return await invoke("remove_shared_folder", { id });
}

export async function toggleSharedFolder(id: string, enabled: boolean): Promise<void> {
  return await invoke("toggle_shared_folder", { id, enabled });
}

export interface PoolNode {
  device_id: string;
  display_name: string;
  status: string;
}

export interface PoolEntry {
  name: string;
  entry_type: string;
  size: number;
  mtime: number;
  source_device_id: string;
  source_path: string;
  transport: string;
}

export async function getPoolNodes(hostAddress: string): Promise<PoolNode[]> {
  return await invoke("get_pool_nodes", { hostAddress });
}

export async function listPoolFiles(hostAddress: string, path: string): Promise<PoolEntry[]> {
  return await invoke("list_pool_files", { hostAddress, path });
}

export async function downloadPoolFile(
  hostAddress: string,
  path: string,
  destination: string
): Promise<void> {
  return await invoke("download_pool_file", { hostAddress, path, destination });
}

export interface DriveMapping {
  device_id: string;
  device_name: string;
  address: string;
  url: string;
  username: string;
  password: string;
  drive_letter: string;
  label: string;
}

export async function prepareWebDav(): Promise<string> {
  return await invoke("prepare_webdav");
}

export async function getLocalIp(): Promise<string | null> {
  return await invoke("get_local_ip");
}

export async function getDriveMappings(): Promise<DriveMapping[]> {
  return await invoke("get_drive_mappings");
}

export async function mapDeviceDrive(
  address: string,
  deviceId: string,
  deviceName: string
): Promise<DriveMapping> {
  return await invoke("map_device_drive", { address, deviceId, deviceName });
}

export async function mapDeviceDriveManual(
  address: string,
  deviceId: string,
  deviceName: string,
  password: string
): Promise<DriveMapping> {
  return await invoke("map_device_drive_manual", {
    address,
    deviceId,
    deviceName,
    password,
  });
}

export async function removeDeviceDrive(deviceId: string): Promise<void> {
  return await invoke("remove_device_drive", { deviceId });
}

export async function generatePairingCode(): Promise<string> {
  return await invoke("generate_pairing_code");
}

export async function startInitiatorPairing(code: string): Promise<string> {
  return await invoke("start_initiator_pairing", { code });
}

export async function joinPairing(code: string): Promise<string> {
  return await invoke("join_pairing", { code });
}

export async function revokeDevice(deviceId: string): Promise<void> {
  return await invoke("revoke_device", { deviceId });
}

export async function getSettings(): Promise<Settings> {
  return await invoke("get_settings");
}

export async function updateSettings(settings: Settings): Promise<void> {
  return await invoke("update_settings", { settings });
}

export async function getRemoteOnline(): Promise<RemoteDevice[]> {
  return await invoke("get_remote_online");
}

export async function listFilesRemote(deviceId: string): Promise<FileEntry[]> {
  return await invoke("list_files_remote", { deviceId });
}

export async function downloadFileRemote(
  deviceId: string,
  remotePath: string,
  localPath: string
): Promise<void> {
  return await invoke("download_file_remote", {
    deviceId,
    remotePath,
    localPath,
  });
}

export interface SyncStats {
  downloaded: number;
  uploaded: number;
  conflicts: number;
  bytes_transferred: number;
}

export async function syncFolder(peerAddress: string): Promise<SyncStats> {
  return await invoke("sync_folder", { peerAddress });
}

export interface ActiveTransferMeta {
  transfer_id: string;
  destination: string;
  source_device_id: string;
  expected_size: number;
  current_size: number;
  sha256?: string;
  created_at: number;
  updated_at: number;
}

export async function getActiveTransfers(): Promise<ActiveTransferMeta[]> {
  return await invoke("get_active_transfers");
}

export async function cancelTransfer(transferId: string): Promise<void> {
  return await invoke("cancel_transfer", { transferId });
}

export interface IncompleteTransfer {
  transfer_id: string;
  destination: string;
  filename: string;
  source_device_id: string;
  verified_bytes: number;
  total_bytes: number;
  last_error?: string;
  is_destination_safe: boolean;
  can_resume: boolean;
}

export async function getIncompleteTransfers(): Promise<IncompleteTransfer[]> {
  return await invoke("get_incomplete_transfers");
}

export async function discardIncompleteTransfer(
  destination: string,
  transferId: string
): Promise<void> {
  return await invoke("discard_incomplete_transfer", {
    destination,
    transferId,
  });
}

export interface SyncPreviewItem {
  virtual_path: string;
  action: "download" | "upload" | "delete" | "conflict" | "up_to_date" | "ignored";
  local_path?: string;
  local_size?: number;
  remote_size?: number;
  rationale: string;
}

export interface SyncPreview {
  items: SyncPreviewItem[];
  total_downloads: number;
  total_uploads: number;
  total_deletions: number;
  total_conflicts: number;
  total_ignored: number;
  manifest_hash: string;
  generated_at: number;
}

export async function previewSync(peerAddress: string): Promise<SyncPreview> {
  return await invoke("preview_sync", { peerAddress });
}

export interface ConnectionDiagnostics {
  device_id: string;
  presence_online: boolean;
  lan_reachable: boolean;
  lan_address?: string;
  signaling_connected: boolean;
  datachannel_state: string;
  selected_transport: string;
  last_error?: string;
  latency_ms?: number;
}

export async function diagnoseConnection(
  deviceId: string
): Promise<ConnectionDiagnostics> {
  return await invoke("diagnose_connection", { deviceId });
}
