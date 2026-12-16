use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::db::Database;
use crate::protocol::FileProtoClient;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncStats {
    pub downloaded: usize,
    pub uploaded: usize,
    pub conflicts: usize,
    pub bytes_transferred: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncPreviewItem {
    pub virtual_path: String,
    pub action: String, // "download" | "upload" | "delete" | "conflict" | "up_to_date" | "ignored"
    pub local_path: Option<String>,
    pub local_size: Option<u64>,
    pub remote_size: Option<u64>,
    pub rationale: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncPreview {
    pub items: Vec<SyncPreviewItem>,
    pub total_downloads: usize,
    pub total_uploads: usize,
    pub total_deletions: usize,
    pub total_conflicts: usize,
    pub total_ignored: usize,
    pub manifest_hash: String,
    pub generated_at: i64,
}

#[derive(Debug, PartialEq, Eq)]
pub enum ConflictRecoveryError {
    RenameLocalFailed(String),
    InstallRemoteFailed {
        install_error: String,
        rollback_succeeded: bool,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum SyncAction {
    Download {
        remote_size: u64,
        remote_hash: String,
    },
    Upload {
        local_path: PathBuf,
        local_size: u64,
        local_hash: String,
    },
    UpToDate {
        hash: String,
    },
    TombstoneSkip,
    DeleteLocal {
        local_path: PathBuf,
    },
    Conflict {
        local_path: PathBuf,
        remote_size: u64,
        remote_hash: String,
    },
    Skip,
}

pub fn evaluate_sync_action(
    local: Option<(&Path, u64, &str, bool)>, // (path, size, hash, is_writable)
    remote: Option<(u64, &str)>,             // (size, hash)
    history: Option<&crate::db::SyncRecord>,
) -> SyncAction {
    match (local, remote) {
        (None, Some((r_size, r_hash))) => {
            // Remote only
            if let Some(h) = history {
                if h.is_tombstone || h.last_sha256.eq_ignore_ascii_case(r_hash) {
                    // File was deleted locally! Do not resurrect.
                    return SyncAction::TombstoneSkip;
                }
            }
            SyncAction::Download {
                remote_size: r_size,
                remote_hash: r_hash.to_string(),
            }
        }
        (Some((l_path, l_size, l_hash, is_writable)), None) => {
            // Local only
            if let Some(h) = history {
                if !h.is_tombstone && h.last_sha256.eq_ignore_ascii_case(l_hash) {
                    // File was deleted on remote!
                    if is_writable {
                        return SyncAction::DeleteLocal {
                            local_path: l_path.to_path_buf(),
                        };
                    } else {
                        return SyncAction::Skip;
                    }
                }
            }
            SyncAction::Upload {
                local_path: l_path.to_path_buf(),
                local_size: l_size,
                local_hash: l_hash.to_string(),
            }
        }
        (Some((l_path, l_size, l_hash, is_writable)), Some((r_size, r_hash))) => {
            // Both exist
            if l_hash.eq_ignore_ascii_case(r_hash) {
                return SyncAction::UpToDate {
                    hash: l_hash.to_string(),
                };
            }

            // Hashes differ! Check history to determine divergence
            if let Some(h) = history {
                if h.last_sha256.eq_ignore_ascii_case(l_hash) {
                    // Only remote changed since last sync -> Download
                    if is_writable {
                        return SyncAction::Download {
                            remote_size: r_size,
                            remote_hash: r_hash.to_string(),
                        };
                    } else {
                        return SyncAction::Skip;
                    }
                } else if h.last_sha256.eq_ignore_ascii_case(r_hash) {
                    // Only local changed since last sync -> Upload
                    return SyncAction::Upload {
                        local_path: l_path.to_path_buf(),
                        local_size: l_size,
                        local_hash: l_hash.to_string(),
                    };
                }
            }

            // True conflict! Both sides changed or no sync history
            if is_writable {
                SyncAction::Conflict {
                    local_path: l_path.to_path_buf(),
                    remote_size: r_size,
                    remote_hash: r_hash.to_string(),
                }
            } else {
                SyncAction::Skip
            }
        }
        (None, None) => SyncAction::Skip,
    }
}

pub struct SyncEngine;

impl SyncEngine {
    pub fn plan_sync(
        local_manifest: &HashMap<String, (PathBuf, u64, i64, String, bool)>,
        remote_manifest: &HashMap<String, (u64, i64, String)>,
        history: &HashMap<String, crate::db::SyncRecord>,
    ) -> HashMap<String, SyncAction> {
        let mut all_keys: Vec<String> = local_manifest.keys().cloned().collect();
        for k in remote_manifest.keys() {
            if !local_manifest.contains_key(k) {
                all_keys.push(k.clone());
            }
        }
        let mut plan = HashMap::new();
        for path in all_keys {
            let local = local_manifest
                .get(&path)
                .map(|(p, sz, _mtime, h, w)| (p.as_path(), *sz, h.as_str(), *w));
            let remote = remote_manifest
                .get(&path)
                .map(|(sz, _mtime, h)| (*sz, h.as_str()));
            let hist = history.get(&path);
            let action = evaluate_sync_action(local, remote, hist);
            plan.insert(path, action);
        }
        plan
    }

    pub async fn sync_with_peer(
        peer_address: &str,
        db: &Database,
        identity: &crate::identity::DeviceIdentity,
    ) -> Result<SyncStats, String> {
        let folders = db
            .get_shared_folders()
            .map_err(|e| format!("Failed to read shared folders: {}", e))?;
        let enabled_folders: Vec<_> = folders.into_iter().filter(|f| f.enabled).collect();
        if enabled_folders.is_empty() {
            return Err("No active shared folders configured".to_string());
        }

        // 1. Scan local files
        let mut local_manifest: HashMap<String, (PathBuf, u64, i64, String, bool)> = HashMap::new();
        for folder in &enabled_folders {
            let base = PathBuf::from(&folder.path);
            if !base.is_dir() {
                continue;
            }
            let is_writable = folder.acl == "READWRITE";
            scan_dir(
                &folder.label,
                &base,
                &base,
                is_writable,
                &mut local_manifest,
            );
        }

        // 2. Fetch remote manifest
        let remote_entries =
            FileProtoClient::get_sync_manifest(peer_address, "/", identity).await?;
        let remote_manifest: HashMap<String, (u64, i64, String)> = remote_entries
            .into_iter()
            .map(|e| (e.path, (e.size, e.mtime, e.sha256)))
            .collect();

        let history = db.get_all_sync_records().unwrap_or_default();
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as i64;

        let mut downloaded = 0;
        let mut uploaded = 0;
        let mut conflicts = 0;
        let mut bytes_transferred = 0u64;

        let plan = Self::plan_sync(&local_manifest, &remote_manifest, &history);

        for (path, action) in plan {
            match action {
                SyncAction::TombstoneSkip | SyncAction::Skip => {}
                SyncAction::UpToDate { hash } => {
                    let _ = db.save_sync_record(&crate::db::SyncRecord {
                        path: path.clone(),
                        last_sha256: hash,
                        last_synced_at: now,
                        is_tombstone: false,
                    });
                }
                SyncAction::Download {
                    remote_size,
                    remote_hash,
                } => match resolve_local_dest(&path, &enabled_folders) {
                    Ok(dest) => {
                        if let Err(e) =
                            FileProtoClient::download_file(peer_address, &path, &dest, identity)
                                .await
                        {
                            tracing::error!("Sync download failed for {}: {}", path, e);
                        } else {
                            downloaded += 1;
                            bytes_transferred += remote_size;
                            let _ = db.save_sync_record(&crate::db::SyncRecord {
                                path: path.clone(),
                                last_sha256: remote_hash,
                                last_synced_at: now,
                                is_tombstone: false,
                            });
                        }
                    }
                    Err(e) => {
                        tracing::warn!(
                            "Skipping download for {} (folder read-only or invalid): {}",
                            path,
                            e
                        );
                    }
                },
                SyncAction::Upload {
                    local_path,
                    local_size,
                    local_hash,
                } => {
                    if let Err(e) =
                        FileProtoClient::upload_file(peer_address, &local_path, &path, identity)
                            .await
                    {
                        tracing::error!("Sync upload failed for {}: {}", path, e);
                    } else {
                        uploaded += 1;
                        bytes_transferred += local_size;
                        let _ = db.save_sync_record(&crate::db::SyncRecord {
                            path: path.clone(),
                            last_sha256: local_hash,
                            last_synced_at: now,
                            is_tombstone: false,
                        });
                    }
                }
                SyncAction::DeleteLocal { local_path } => {
                    if let Err(e) = execute_sync_deletion(&local_path, &path, now, db) {
                        tracing::error!("Sync deletion failed for {}: {}", path, e);
                    }
                }
                SyncAction::Conflict {
                    local_path,
                    remote_size,
                    remote_hash,
                } => {
                    conflicts += 1;
                    match make_conflict_path(&local_path, &identity.device_id) {
                        Ok(conflict_path) => {
                            // Preserve local file until remote version is completely downloaded and verified!
                            let temp_dest = local_path
                                .with_extension(format!("part-sync-{}", uuid::Uuid::new_v4()));
                            if let Err(e) = FileProtoClient::download_file(
                                peer_address,
                                &path,
                                &temp_dest,
                                identity,
                            )
                            .await
                            {
                                tracing::error!(
                                    "Sync conflict download failed for {}: {}",
                                    path,
                                    e
                                );
                                let _ = fs::remove_file(&temp_dest);
                                continue;
                            }

                            if let Err(v_err) =
                                verify_downloaded_sync_file(&temp_dest, remote_size, &remote_hash)
                            {
                                tracing::error!(
                                    "Sync conflict verification failed for {}: {}",
                                    path,
                                    v_err
                                );
                                let _ = fs::remove_file(&temp_dest);
                                continue;
                            }

                            match resolve_conflict_atomic(&local_path, &conflict_path, &temp_dest) {
                                Ok(()) => {
                                    downloaded += 1;
                                    bytes_transferred += remote_size;
                                    if let Err(e) = db.save_sync_record(&crate::db::SyncRecord {
                                        path: path.clone(),
                                        last_sha256: remote_hash,
                                        last_synced_at: now,
                                        is_tombstone: false,
                                    }) {
                                        tracing::error!(
                                            "Failed to update sync record for {}: {}",
                                            path,
                                            e
                                        );
                                    }
                                }
                                Err(ConflictRecoveryError::RenameLocalFailed(e)) => {
                                    tracing::error!(
                                        "Failed to rename local file to conflict path for {}: {}",
                                        path,
                                        e
                                    );
                                    let _ = fs::remove_file(&temp_dest);
                                }
                                Err(ConflictRecoveryError::InstallRemoteFailed {
                                    install_error,
                                    rollback_succeeded,
                                }) => {
                                    tracing::error!(
                                        "Failed to install verified remote file for {}: {} (rollback: {})",
                                        path, install_error, rollback_succeeded
                                    );
                                    let _ = fs::remove_file(&temp_dest);
                                }
                            }
                        }
                        Err(e) => {
                            tracing::error!("Failed to create conflict path for {}: {}", path, e);
                        }
                    }
                }
            }
        }

        Ok(SyncStats {
            downloaded,
            uploaded,
            conflicts,
            bytes_transferred,
        })
    }

    /// Read-only sync preview. Scans manifests and plans actions without writing to disk or database.
    pub async fn preview_sync(
        peer_address: &str,
        db: &Database,
        identity: &crate::identity::DeviceIdentity,
    ) -> Result<SyncPreview, String> {
        let folders = db
            .get_shared_folders()
            .map_err(|e| format!("Failed to read shared folders: {}", e))?;
        let enabled_folders: Vec<_> = folders.into_iter().filter(|f| f.enabled).collect();
        if enabled_folders.is_empty() {
            return Err("No active shared folders configured".to_string());
        }

        // 1. Scan local files (read-only)
        let mut local_manifest: HashMap<String, (PathBuf, u64, i64, String, bool)> = HashMap::new();
        for folder in &enabled_folders {
            let base = PathBuf::from(&folder.path);
            if !base.is_dir() {
                continue;
            }
            let is_writable = folder.acl == "READWRITE";
            scan_dir(
                &folder.label,
                &base,
                &base,
                is_writable,
                &mut local_manifest,
            );
        }

        // 2. Fetch remote manifest (read-only)
        let remote_entries =
            FileProtoClient::get_sync_manifest(peer_address, "/", identity).await?;
        let remote_manifest: HashMap<String, (u64, i64, String)> = remote_entries
            .into_iter()
            .map(|e| (e.path, (e.size, e.mtime, e.sha256)))
            .collect();

        let history = db.get_all_sync_records().unwrap_or_default();
        let plan = Self::plan_sync(&local_manifest, &remote_manifest, &history);

        let mut items = Vec::new();
        let mut total_downloads = 0;
        let mut total_uploads = 0;
        let mut total_deletions = 0;
        let mut total_conflicts = 0;
        let mut total_ignored = 0;

        for (path, action) in plan {
            match action {
                SyncAction::Download { remote_size, .. } => {
                    total_downloads += 1;
                    items.push(SyncPreviewItem {
                        virtual_path: path,
                        action: "download".to_string(),
                        local_path: None,
                        local_size: None,
                        remote_size: Some(remote_size),
                        rationale: "Remote file is new or updated since last synchronization"
                            .to_string(),
                    });
                }
                SyncAction::Upload {
                    local_path,
                    local_size,
                    ..
                } => {
                    total_uploads += 1;
                    items.push(SyncPreviewItem {
                        virtual_path: path,
                        action: "upload".to_string(),
                        local_path: Some(local_path.to_string_lossy().to_string()),
                        local_size: Some(local_size),
                        remote_size: None,
                        rationale: "Local file is new or modified since last synchronization"
                            .to_string(),
                    });
                }
                SyncAction::DeleteLocal { local_path } => {
                    total_deletions += 1;
                    items.push(SyncPreviewItem {
                        virtual_path: path,
                        action: "delete".to_string(),
                        local_path: Some(local_path.to_string_lossy().to_string()),
                        local_size: None,
                        remote_size: None,
                        rationale:
                            "File was previously synchronized and has been deleted on remote device"
                                .to_string(),
                    });
                }
                SyncAction::Conflict {
                    local_path,
                    remote_size,
                    ..
                } => {
                    total_conflicts += 1;
                    let l_size = local_manifest.get(&path).map(|m| m.1);
                    items.push(SyncPreviewItem {
                        virtual_path: path,
                        action: "conflict".to_string(),
                        local_path: Some(local_path.to_string_lossy().to_string()),
                        local_size: l_size,
                        remote_size: Some(remote_size),
                        rationale: "Divergent edits detected on both local and remote devices. Both copies will be preserved safely.".to_string(),
                    });
                }
                SyncAction::UpToDate { .. } => {
                    let l_size = local_manifest.get(&path).map(|m| m.1);
                    items.push(SyncPreviewItem {
                        virtual_path: path,
                        action: "up_to_date".to_string(),
                        local_path: None,
                        local_size: l_size,
                        remote_size: l_size,
                        rationale: "Identical content hashes on both peers".to_string(),
                    });
                }
                SyncAction::TombstoneSkip | SyncAction::Skip => {
                    total_ignored += 1;
                }
            }
        }

        // Sort items deterministically by path
        items.sort_by(|a, b| a.virtual_path.cmp(&b.virtual_path));

        // Compute manifest hash so caller can detect drift between preview and execution
        let mut hasher = Sha256::new();
        for item in &items {
            hasher.update(item.virtual_path.as_bytes());
            hasher.update(item.action.as_bytes());
        }
        let manifest_hash = format!("{:x}", hasher.finalize());

        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as i64;

        Ok(SyncPreview {
            items,
            total_downloads,
            total_uploads,
            total_deletions,
            total_conflicts,
            total_ignored,
            manifest_hash,
            generated_at: now,
        })
    }
}

pub fn execute_sync_deletion(
    local_path: &Path,
    virtual_path: &str,
    now_ms: i64,
    db: &Database,
) -> Result<bool, String> {
    if !local_path.exists() {
        db.mark_tombstone(virtual_path, now_ms)?;
        return Ok(true);
    }
    fs::remove_file(local_path).map_err(|e| format!("Filesystem deletion failed: {e}"))?;
    db.mark_tombstone(virtual_path, now_ms)?;
    Ok(true)
}

pub fn resolve_conflict_atomic(
    local_path: &Path,
    conflict_path: &Path,
    verified_temp_path: &Path,
) -> Result<(), ConflictRecoveryError> {
    // 1. Rename local file to conflict path
    if let Err(e) = fs::rename(local_path, conflict_path) {
        return Err(ConflictRecoveryError::RenameLocalFailed(e.to_string()));
    }

    // 2. Rename verified remote temp file to original local path
    if let Err(install_err) = fs::rename(verified_temp_path, local_path) {
        // Rollback: try to restore original local file from conflict path
        let rollback_succeeded = fs::rename(conflict_path, local_path).is_ok();
        return Err(ConflictRecoveryError::InstallRemoteFailed {
            install_error: install_err.to_string(),
            rollback_succeeded,
        });
    }

    Ok(())
}

pub fn verify_downloaded_sync_file(
    temp_path: &Path,
    expected_size: u64,
    expected_hash: &str,
) -> Result<(), String> {
    let meta = fs::metadata(temp_path).map_err(|e| format!("Temp file metadata error: {e}"))?;
    if meta.len() != expected_size {
        return Err(format!(
            "Downloaded file size mismatch: expected {}, got {}",
            expected_size,
            meta.len()
        ));
    }
    let calculated = calculate_sha256(temp_path).map_err(|e| format!("Checksum error: {e}"))?;
    if !calculated.eq_ignore_ascii_case(expected_hash) {
        return Err(format!(
            "Downloaded file checksum mismatch: expected {}, got {}",
            expected_hash, calculated
        ));
    }
    Ok(())
}

const IGNORED_DIRS: &[&str] = &[
    ".git",
    "node_modules",
    "build",
    "target",
    ".gradle",
    ".idea",
    ".vscode",
    "dist",
    "__pycache__",
    ".cache",
    ".thumbnails",
    ".Trash",
    "$RECYCLE.BIN",
    ".vercel",
];

const IGNORED_FILES: &[&str] = &[".DS_Store", "Thumbs.db", "desktop.ini"];

fn is_ignored_dir(name: &str) -> bool {
    IGNORED_DIRS.iter().any(|d| d.eq_ignore_ascii_case(name))
}

fn is_ignored_file(name: &str) -> bool {
    if IGNORED_FILES.iter().any(|f| f.eq_ignore_ascii_case(name)) {
        return true;
    }
    name.ends_with(".tmp") || name.ends_with(".part")
}

fn scan_dir(
    prefix: &str,
    base: &Path,
    dir: &Path,
    is_writable: bool,
    manifest: &mut HashMap<String, (PathBuf, u64, i64, String, bool)>,
) {
    if let Ok(read_dir) = fs::read_dir(dir) {
        for entry in read_dir.flatten() {
            let path = entry.path();
            let file_name = entry.file_name().to_string_lossy().to_string();
            if path.is_dir() {
                if is_ignored_dir(&file_name) {
                    continue;
                }
                scan_dir(prefix, base, &path, is_writable, manifest);
            } else if path.is_file() {
                if is_ignored_file(&file_name) {
                    continue;
                }
                if let Ok(meta) = path.metadata() {
                    let size = meta.len();
                    let mtime = meta
                        .modified()
                        .ok()
                        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                        .map(|d| d.as_millis() as i64)
                        .unwrap_or(0);

                    if let Ok(hash) = calculate_sha256(&path) {
                        if let Ok(rel) = path.strip_prefix(base) {
                            let rel_str = rel.to_string_lossy().replace('\\', "/");
                            let virtual_path = format!("{}/{}", prefix, rel_str);
                            manifest.insert(
                                virtual_path,
                                (path.clone(), size, mtime, hash, is_writable),
                            );
                        }
                    }
                }
            }
        }
    }
}

fn resolve_local_dest(
    virtual_path: &str,
    folders: &[crate::db::SharedFolder],
) -> Result<PathBuf, String> {
    let cleaned = virtual_path.trim_matches(|c| c == '/' || c == '\\');
    let (top, sub) = match cleaned.find(['/', '\\']) {
        Some(idx) => (&cleaned[..idx], &cleaned[idx + 1..]),
        None => (cleaned, cleaned),
    };

    let matched = folders
        .iter()
        .find(|f| f.label.eq_ignore_ascii_case(top))
        .or_else(|| folders.iter().find(|f| f.acl == "READWRITE"))
        .ok_or_else(|| "No shared folders available for download target".to_string())?;

    if matched.acl != "READWRITE" {
        return Err(format!("Shared folder '{}' is read-only", matched.label));
    }

    let base = PathBuf::from(&matched.path);
    let target = crate::security::Security::sanitize_path(&base, sub)?;
    if let Some(parent) = target.parent() {
        let _ = fs::create_dir_all(parent);
    }
    Ok(target)
}

fn make_conflict_path(path: &Path, device_id: &str) -> Result<PathBuf, String> {
    let stem = path
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "file".to_string());
    let ext = path
        .extension()
        .map(|e| format!(".{}", e.to_string_lossy()))
        .unwrap_or_default();
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let conflict_filename = format!("{}.conflict-{}-{}{}", stem, device_id, now, ext);
    let parent = path
        .parent()
        .ok_or_else(|| "Invalid parent path".to_string())?;
    crate::security::Security::sanitize_path(parent, &conflict_filename)
}

fn calculate_sha256(path: &Path) -> Result<String, std::io::Error> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 65536];
    loop {
        let n = file.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        hasher.update(&buffer[..n]);
    }
    Ok(format!("{:x}", hasher.finalize()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sync_action_matrix() {
        let test_path = Path::new("dummy/file.txt");
        let hash_a = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        let hash_b = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        let hash_c = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

        // 1. Remote only, fresh -> Download
        let act = evaluate_sync_action(None, Some((1024, hash_a)), None);
        assert_eq!(
            act,
            SyncAction::Download {
                remote_size: 1024,
                remote_hash: hash_a.to_string(),
            }
        );

        // 2. Remote only, tombstone in history -> TombstoneSkip
        let hist_tombstone = crate::db::SyncRecord {
            path: "dummy/file.txt".to_string(),
            last_sha256: hash_a.to_string(),
            last_synced_at: 1000,
            is_tombstone: true,
        };
        let act = evaluate_sync_action(None, Some((1024, hash_a)), Some(&hist_tombstone));
        assert_eq!(act, SyncAction::TombstoneSkip);

        // 3. Local only, fresh -> Upload
        let act = evaluate_sync_action(Some((test_path, 2048, hash_a, true)), None, None);
        assert_eq!(
            act,
            SyncAction::Upload {
                local_path: test_path.to_path_buf(),
                local_size: 2048,
                local_hash: hash_a.to_string(),
            }
        );

        // 4. Local only, previously synced, now gone from remote -> DeleteLocal
        let hist_synced = crate::db::SyncRecord {
            path: "dummy/file.txt".to_string(),
            last_sha256: hash_a.to_string(),
            last_synced_at: 1000,
            is_tombstone: false,
        };
        let act = evaluate_sync_action(
            Some((test_path, 2048, hash_a, true)),
            None,
            Some(&hist_synced),
        );
        assert_eq!(
            act,
            SyncAction::DeleteLocal {
                local_path: test_path.to_path_buf(),
            }
        );

        // 5. Both exist, identical hash -> UpToDate
        let act = evaluate_sync_action(
            Some((test_path, 500, hash_a, true)),
            Some((500, hash_a)),
            None,
        );
        assert_eq!(
            act,
            SyncAction::UpToDate {
                hash: hash_a.to_string(),
            }
        );

        // 6. Both exist, only remote changed since last sync -> Download
        let hist_sync_a = crate::db::SyncRecord {
            path: "dummy/file.txt".to_string(),
            last_sha256: hash_a.to_string(),
            last_synced_at: 1000,
            is_tombstone: false,
        };
        let act = evaluate_sync_action(
            Some((test_path, 500, hash_a, true)),
            Some((600, hash_b)),
            Some(&hist_sync_a),
        );
        assert_eq!(
            act,
            SyncAction::Download {
                remote_size: 600,
                remote_hash: hash_b.to_string(),
            }
        );

        // 7. Both exist, only local changed since last sync -> Upload
        let hist_sync_b = crate::db::SyncRecord {
            path: "dummy/file.txt".to_string(),
            last_sha256: hash_b.to_string(),
            last_synced_at: 1000,
            is_tombstone: false,
        };
        let act = evaluate_sync_action(
            Some((test_path, 700, hash_a, true)),
            Some((600, hash_b)),
            Some(&hist_sync_b),
        );
        assert_eq!(
            act,
            SyncAction::Upload {
                local_path: test_path.to_path_buf(),
                local_size: 700,
                local_hash: hash_a.to_string(),
            }
        );

        // 8. Both exist, both changed diverged (true conflict) -> Conflict
        let act = evaluate_sync_action(
            Some((test_path, 700, hash_a, true)),
            Some((800, hash_c)),
            Some(&hist_sync_b),
        );
        assert_eq!(
            act,
            SyncAction::Conflict {
                local_path: test_path.to_path_buf(),
                remote_size: 800,
                remote_hash: hash_c.to_string(),
            }
        );
    }

    #[test]
    fn test_ignored_predicates() {
        assert!(is_ignored_dir(".git"));
        assert!(is_ignored_dir("node_modules"));
        assert!(is_ignored_dir("target"));
        assert!(!is_ignored_dir("src"));
        assert!(!is_ignored_dir("Documents"));

        assert!(is_ignored_file(".DS_Store"));
        assert!(is_ignored_file("Thumbs.db"));
        assert!(is_ignored_file("temp.part"));
        assert!(is_ignored_file("download.tmp"));
        assert!(!is_ignored_file("photo.jpg"));
        assert!(!is_ignored_file("report.pdf"));
    }

    #[test]
    fn test_make_conflict_path_formatting() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_conflict_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();
        let original = temp_dir.join("document.pdf");
        fs::write(&original, "content").unwrap();

        let conflict = make_conflict_path(&original, "client-node-1").unwrap();
        let conflict_name = conflict.file_name().unwrap().to_string_lossy();
        assert!(conflict_name.starts_with("document.conflict-client-node-1-"));
        assert!(conflict_name.ends_with(".pdf"));

        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_true_conflict_both_versions_survive() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_both_survive_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let local_file = temp_dir.join("project.txt");
        fs::write(&local_file, "LOCAL_VERSION_V1").unwrap();

        let conflict_file = temp_dir.join("project.conflict-peer-123.txt");

        let remote_temp = temp_dir.join("project.txt.part-sync-temp");
        fs::write(&remote_temp, "REMOTE_VERSION_V2").unwrap();

        let res = resolve_conflict_atomic(&local_file, &conflict_file, &remote_temp);
        assert!(res.is_ok(), "Conflict atomic resolution failed: {:?}", res);

        // BOTH files MUST survive!
        assert!(
            local_file.exists(),
            "Original path must exist with remote content"
        );
        assert!(
            conflict_file.exists(),
            "Conflict path must exist with local content"
        );

        assert_eq!(
            fs::read_to_string(&local_file).unwrap(),
            "REMOTE_VERSION_V2"
        );
        assert_eq!(
            fs::read_to_string(&conflict_file).unwrap(),
            "LOCAL_VERSION_V1"
        );

        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_failed_download_verification() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_fail_dl_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let corrupted_temp = temp_dir.join("corrupted.tmp");
        fs::write(&corrupted_temp, "CORRUPTED_BYTES").unwrap();

        // 1. Wrong size
        let res_size = verify_downloaded_sync_file(&corrupted_temp, 9999, "badhash");
        assert!(res_size.is_err());
        assert!(res_size.unwrap_err().contains("size mismatch"));

        // 2. Correct size, wrong checksum
        let actual_len = corrupted_temp.metadata().unwrap().len();
        let res_hash =
            verify_downloaded_sync_file(&corrupted_temp, actual_len, "00".repeat(32).as_str());
        assert!(res_hash.is_err());
        assert!(res_hash.unwrap_err().contains("checksum mismatch"));

        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_failed_rename_preserves_local_file() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_fail_rename_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let nonexistent_local = temp_dir.join("missing_local.txt");
        let conflict_path = temp_dir.join("conflict.txt");
        let remote_temp = temp_dir.join("remote.tmp");
        fs::write(&remote_temp, "remote data").unwrap();

        let res = resolve_conflict_atomic(&nonexistent_local, &conflict_path, &remote_temp);
        assert!(matches!(
            res,
            Err(ConflictRecoveryError::RenameLocalFailed(_))
        ));

        // Remote temp was untouched
        assert!(remote_temp.exists());

        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_failed_rollback_handling_restores_state() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_rollback_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let local_file = temp_dir.join("important.doc");
        fs::write(&local_file, "ORIGINAL_LOCAL_CONTENT").unwrap();

        let conflict_file = temp_dir.join("important.conflict.doc");
        let missing_remote_temp = temp_dir.join("nonexistent_temp.part");

        // Attempt resolution with nonexistent temp file -> install fails, rollback succeeds
        let res = resolve_conflict_atomic(&local_file, &conflict_file, &missing_remote_temp);
        assert!(matches!(
            res,
            Err(ConflictRecoveryError::InstallRemoteFailed {
                rollback_succeeded: true,
                ..
            })
        ));

        // Original local file was successfully restored via rollback!
        assert!(local_file.exists());
        assert_eq!(
            fs::read_to_string(&local_file).unwrap(),
            "ORIGINAL_LOCAL_CONTENT"
        );
        assert!(!conflict_file.exists());

        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_failed_deletion_does_not_write_tombstone() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_fail_del_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let db = Database::ephemeral().unwrap();

        // If local path is a non-empty directory when remove_file is called, remove_file will fail!
        let locked_dir = temp_dir.join("cannot_remove_with_remove_file");
        fs::create_dir_all(&locked_dir).unwrap();
        fs::write(locked_dir.join("child.txt"), "hello").unwrap();

        let res = execute_sync_deletion(&locked_dir, "cannot_remove_with_remove_file", 1000, &db);
        assert!(
            res.is_err(),
            "Filesystem removal on directory with remove_file must fail"
        );

        // Tombstone MUST NOT be recorded!
        let records = db.get_all_sync_records().unwrap();
        assert!(
            records.is_empty(),
            "Tombstone must never be written when deletion failed"
        );

        let _ = fs::remove_dir_all(&temp_dir);
    }
}
