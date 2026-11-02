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
                    let _ = fs::remove_file(&local_path);
                    let _ = db.mark_tombstone(&path, now);
                }
                SyncAction::Conflict {
                    local_path,
                    remote_size,
                    remote_hash,
                } => {
                    conflicts += 1;
                    match make_conflict_path(&local_path, &identity.device_id) {
                        Ok(conflict_path) => {
                            let _ = fs::rename(&local_path, &conflict_path);
                            if let Err(e) = FileProtoClient::download_file(
                                peer_address,
                                &path,
                                &local_path,
                                identity,
                            )
                            .await
                            {
                                tracing::error!(
                                    "Sync conflict download failed for {}: {}",
                                    path,
                                    e
                                );
                                // Rollback: restore local file to original path so it remains accessible
                                let _ = fs::rename(&conflict_path, &local_path);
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
}
