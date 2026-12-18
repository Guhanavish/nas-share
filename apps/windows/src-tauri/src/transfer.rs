use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransferMeta {
    pub transfer_id: String,
    pub destination: PathBuf,
    pub source_device_id: String,
    pub expected_size: u64,
    pub current_size: u64,
    pub sha256: Option<String>,
    pub created_at: u64,
    pub updated_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IncompleteTransfer {
    pub transfer_id: String,
    pub destination: String,
    pub filename: String,
    pub source_device_id: String,
    pub verified_bytes: u64,
    pub total_bytes: u64,
    pub last_error: Option<String>,
    pub is_destination_safe: bool,
    pub can_resume: bool,
}

#[derive(Debug, PartialEq, Eq)]
pub enum WriteChunkResult {
    InProgress {
        current_size: u64,
        bytes_written: usize,
    },
    Completed {
        current_size: u64,
        bytes_written: usize,
    },
    Duplicate {
        current_size: u64,
    },
}

#[derive(Debug)]
pub enum TransferError {
    DestinationLocked,
    NotFound,
    DeviceMismatch,
    OffsetGap {
        expected: u64,
        got: u64,
    },
    InvalidOverlap {
        current: u64,
        offset: u64,
        len: usize,
    },
    ChecksumMismatch {
        expected: String,
        calculated: String,
    },
    Io(std::io::Error),
    Internal(String),
}

impl std::fmt::Display for TransferError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::DestinationLocked => write!(f, "Destination locked by concurrent transfer"),
            Self::NotFound => write!(f, "Transfer not found"),
            Self::DeviceMismatch => write!(f, "Device mismatch: transfer owned by another device"),
            Self::OffsetGap { expected, got } => {
                write!(f, "Offset gap detected: expected {}, got {}", expected, got)
            }
            Self::InvalidOverlap {
                current,
                offset,
                len,
            } => write!(
                f,
                "Invalid chunk overlap: current size {}, chunk at {} with length {}",
                current, offset, len
            ),
            Self::ChecksumMismatch {
                expected,
                calculated,
            } => write!(
                f,
                "SHA-256 checksum mismatch: expected {}, calculated {}",
                expected, calculated
            ),
            Self::Io(e) => write!(f, "IO error: {}", e),
            Self::Internal(s) => write!(f, "Internal error: {}", s),
        }
    }
}

impl std::error::Error for TransferError {}

impl From<std::io::Error> for TransferError {
    fn from(err: std::io::Error) -> Self {
        Self::Io(err)
    }
}

pub struct TransferManager {
    transfers: Mutex<HashMap<String, TransferMeta>>,
    active_destinations: Mutex<HashMap<PathBuf, String>>, // canonical destination -> transfer_id
}

impl Default for TransferManager {
    fn default() -> Self {
        Self::new()
    }
}

impl TransferManager {
    pub fn new() -> Self {
        Self {
            transfers: Mutex::new(HashMap::new()),
            active_destinations: Mutex::new(HashMap::new()),
        }
    }

    /// Derives the .part and .meta.json paths in the same directory as the destination
    pub fn get_temp_paths(destination: &Path, transfer_id: &str) -> (PathBuf, PathBuf) {
        let parent = destination.parent().unwrap_or_else(|| Path::new("."));
        let filename = destination
            .file_name()
            .map(|f| f.to_string_lossy().to_string())
            .unwrap_or_else(|| "unnamed".to_string());

        let part_name = format!(".{}.nas-{}.part", filename, transfer_id);
        let meta_name = format!(".{}.nas-{}.meta.json", filename, transfer_id);

        (parent.join(part_name), parent.join(meta_name))
    }

    /// Initializes a new transfer or resumes an existing one
    pub fn init_or_resume(
        &self,
        transfer_id: &str,
        destination: &Path,
        source_device_id: &str,
        expected_size: u64,
        sha256: Option<String>,
    ) -> Result<TransferMeta, TransferError> {
        // The id becomes part of a file name: reject separators and traversal.
        if transfer_id.is_empty()
            || transfer_id.len() > 64
            || !transfer_id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(TransferError::Internal("Invalid transfer id".to_string()));
        }
        let (part_path, meta_path) = Self::get_temp_paths(destination, transfer_id);

        // Lock order is transfers -> destinations everywhere; the reverse
        // order here would deadlock against write_chunk.
        let mut transfers = self.transfers.lock().unwrap();
        let mut dests = self.active_destinations.lock().unwrap();
        if let Some(existing_tid) = dests.get(destination) {
            if existing_tid != transfer_id {
                return Err(TransferError::DestinationLocked);
            }
        }

        // 1. Check if meta file exists on disk
        if meta_path.exists() {
            if let Ok(content) = fs::read_to_string(&meta_path) {
                if let Ok(mut meta) = serde_json::from_str::<TransferMeta>(&content) {
                    // Metadata is attacker-writable file content: never trust
                    // its destination. It must equal the server-resolved path.
                    if Path::new(&meta.destination) != destination {
                        return Err(TransferError::Internal(
                            "Destination mismatch in transfer metadata".to_string(),
                        ));
                    }
                    if meta.source_device_id != source_device_id {
                        return Err(TransferError::DeviceMismatch);
                    }
                    if meta.expected_size != expected_size {
                        return Err(TransferError::Internal(
                            "Expected size mismatch with existing transfer".to_string(),
                        ));
                    }

                    // Verify disk .part length matches current_size
                    if let Ok(part_meta) = fs::metadata(&part_path) {
                        meta.current_size = part_meta.len();
                    }

                    dests.insert(destination.to_path_buf(), transfer_id.to_string());
                    transfers.insert(transfer_id.to_string(), meta.clone());
                    return Ok(meta);
                }
            }
        }

        // 2. Fresh transfer initialization
        if let Some(parent) = destination.parent() {
            let _ = fs::create_dir_all(parent);
        }

        // Create or truncate empty .part file
        let _ = File::create(&part_path)?;

        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();

        let meta = TransferMeta {
            transfer_id: transfer_id.to_string(),
            destination: destination.to_path_buf(),
            source_device_id: source_device_id.to_string(),
            expected_size,
            current_size: 0,
            sha256,
            created_at: now,
            updated_at: now,
        };

        Self::write_meta_atomic(&meta_path, &meta)?;

        dests.insert(destination.to_path_buf(), transfer_id.to_string());
        transfers.insert(transfer_id.to_string(), meta.clone());

        Ok(meta)
    }

    /// Writes a chunk of data, verifying offset and idempotency
    pub fn write_chunk(
        &self,
        transfer_id: &str,
        offset: u64,
        data: &[u8],
        source_device_id: &str,
    ) -> Result<WriteChunkResult, TransferError> {
        let mut transfers = self.transfers.lock().unwrap();
        let meta = transfers
            .get_mut(transfer_id)
            .ok_or(TransferError::NotFound)?;

        if meta.source_device_id != source_device_id {
            return Err(TransferError::DeviceMismatch);
        }

        let (part_path, meta_path) = Self::get_temp_paths(&meta.destination, transfer_id);

        // Arithmetic overflow check on offset + data.len()
        let chunk_end = offset.checked_add(data.len() as u64).ok_or_else(|| {
            TransferError::Internal("Arithmetic overflow on chunk offset and length".to_string())
        })?;

        // Reject chunks beyond expected size
        if chunk_end > meta.expected_size {
            return Err(TransferError::Internal(format!(
                "Chunk boundary {} exceeds expected size {}",
                chunk_end, meta.expected_size
            )));
        }

        // Gap check
        if offset > meta.current_size {
            return Err(TransferError::OffsetGap {
                expected: meta.current_size,
                got: offset,
            });
        }

        // Idempotent duplicate chunk check
        if chunk_end <= meta.current_size {
            return Ok(WriteChunkResult::Duplicate {
                current_size: meta.current_size,
            });
        }

        // Unintended overlap check
        if offset < meta.current_size && chunk_end > meta.current_size {
            return Err(TransferError::InvalidOverlap {
                current: meta.current_size,
                offset,
                len: data.len(),
            });
        }

        // Append chunk
        {
            let mut file = OpenOptions::new()
                .create(true)
                .write(true)
                .truncate(false)
                .open(&part_path)?;

            file.seek(SeekFrom::Start(offset))?;
            file.write_all(data)?;
            file.flush()?;
        }

        meta.current_size = chunk_end;
        meta.updated_at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();

        // Update .meta.json atomically
        let _ = Self::write_meta_atomic(&meta_path, meta);

        // Check if upload is complete
        if meta.current_size >= meta.expected_size {
            // Truncate to exact expected size
            let file = OpenOptions::new().write(true).open(&part_path)?;
            file.set_len(meta.expected_size)?;
            drop(file);

            // Verify final SHA-256 digest if expected hash was provided
            if let Some(ref expected_hash) = meta.sha256 {
                let calculated = Self::calculate_sha256(&part_path)?;
                if !calculated.eq_ignore_ascii_case(expected_hash) {
                    // Preserve original destination! Do not overwrite destination.
                    // Drop the corrupt part and release the locks so the
                    // uploader can retry instead of being wedged forever.
                    let expected = expected_hash.clone();
                    let destination = meta.destination.clone();
                    let _ = fs::remove_file(&part_path);
                    let _ = fs::remove_file(&meta_path);
                    transfers.remove(transfer_id);
                    if let Ok(mut dests) = self.active_destinations.lock() {
                        dests.remove(&destination);
                    }
                    return Err(TransferError::ChecksumMismatch {
                        expected,
                        calculated,
                    });
                }
            }

            // Verification succeeded -> Atomically replace destination
            Self::atomic_replace(&part_path, &meta.destination)?;

            // Clean up metadata
            let _ = fs::remove_file(&meta_path);

            // Release lock
            let mut dests = self.active_destinations.lock().unwrap();
            dests.remove(&meta.destination);

            let final_size = meta.current_size;
            let bytes_written = data.len();
            let destination = meta.destination.clone();
            transfers.remove(transfer_id);

            // Also ensure destination lock is freed
            dests.remove(&destination);

            return Ok(WriteChunkResult::Completed {
                current_size: final_size,
                bytes_written,
            });
        }

        Ok(WriteChunkResult::InProgress {
            current_size: meta.current_size,
            bytes_written: data.len(),
        })
    }

    /// Handles zero-byte file transfers
    pub fn complete_zero_byte(
        &self,
        transfer_id: &str,
        source_device_id: &str,
    ) -> Result<WriteChunkResult, TransferError> {
        let mut transfers = self.transfers.lock().unwrap();
        let meta = transfers
            .get(transfer_id)
            .ok_or(TransferError::NotFound)?
            .clone();

        if meta.source_device_id != source_device_id {
            return Err(TransferError::DeviceMismatch);
        }

        let (part_path, meta_path) = Self::get_temp_paths(&meta.destination, transfer_id);

        // Create zero byte part file
        File::create(&part_path)?;

        // Verify SHA-256 if provided (empty string sha256)
        if let Some(ref expected_hash) = meta.sha256 {
            let empty_sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
            if !empty_sha256.eq_ignore_ascii_case(expected_hash) {
                return Err(TransferError::ChecksumMismatch {
                    expected: expected_hash.clone(),
                    calculated: empty_sha256.to_string(),
                });
            }
        }

        Self::atomic_replace(&part_path, &meta.destination)?;
        let _ = fs::remove_file(&meta_path);

        let mut dests = self.active_destinations.lock().unwrap();
        dests.remove(&meta.destination);
        transfers.remove(transfer_id);

        Ok(WriteChunkResult::Completed {
            current_size: 0,
            bytes_written: 0,
        })
    }

    /// Writes transfer metadata atomically via temporary file and atomic rename
    fn write_meta_atomic(meta_path: &Path, meta: &TransferMeta) -> Result<(), std::io::Error> {
        let json = serde_json::to_string_pretty(meta).map_err(std::io::Error::other)?;
        let tmp_path = meta_path.with_extension(format!("tmp-{}", uuid::Uuid::new_v4()));
        fs::write(&tmp_path, json)?;
        fs::rename(&tmp_path, meta_path)?;
        Ok(())
    }

    /// Safely replaces target file with verified temp file
    fn atomic_replace(src: &Path, dst: &Path) -> std::io::Result<()> {
        if dst.exists() {
            // On Windows, fs::rename fails if dst exists.
            // Rename dst to a temporary backup first, then rename src to dst, then remove backup.
            let backup = dst.with_extension(format!("bak-{}", uuid::Uuid::new_v4()));
            fs::rename(dst, &backup)?;
            if let Err(e) = fs::rename(src, dst) {
                // Restore backup if rename failed
                let _ = fs::rename(&backup, dst);
                return Err(e);
            }
            let _ = fs::remove_file(&backup);
            Ok(())
        } else {
            fs::rename(src, dst)
        }
    }

    /// Computes SHA-256 hex digest of a file
    pub fn calculate_sha256(path: &Path) -> std::io::Result<String> {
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

    /// Cleans abandoned partial files older than retention policy (e.g. 24h)
    pub fn clean_abandoned(dir: &Path, max_age: Duration) {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();

        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_dir() {
                    Self::clean_abandoned(&path, max_age);
                } else if path.is_file() {
                    let name = path.file_name().unwrap_or_default().to_string_lossy();
                    if name.ends_with(".meta.json") && name.contains(".nas-") {
                        if let Ok(content) = fs::read_to_string(&path) {
                            if let Ok(meta) = serde_json::from_str::<TransferMeta>(&content) {
                                if now.saturating_sub(meta.updated_at) > max_age.as_secs() {
                                    let (part_path, _) =
                                        Self::get_temp_paths(&meta.destination, &meta.transfer_id);
                                    let _ = fs::remove_file(&part_path);
                                    let _ = fs::remove_file(&path);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /// Scans directories for persisted incomplete .meta.json transfers across app restarts
    pub fn discover_incomplete_transfers(search_dirs: &[PathBuf]) -> Vec<IncompleteTransfer> {
        let mut results = Vec::new();
        for dir in search_dirs {
            Self::scan_incomplete_in_dir(dir, &mut results);
        }
        results
    }

    fn scan_incomplete_in_dir(dir: &Path, results: &mut Vec<IncompleteTransfer>) {
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_dir() {
                    let name = entry.file_name().to_string_lossy().to_string();
                    if !name.starts_with('.') {
                        Self::scan_incomplete_in_dir(&path, results);
                    }
                } else if path.is_file() {
                    let name = entry.file_name().to_string_lossy().to_string();
                    if name.ends_with(".meta.json") && name.contains(".nas-") {
                        if let Ok(content) = fs::read_to_string(&path) {
                            if let Ok(meta) = serde_json::from_str::<TransferMeta>(&content) {
                                let (part_path, _) =
                                    Self::get_temp_paths(&meta.destination, &meta.transfer_id);
                                let verified_bytes = if part_path.exists() {
                                    fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0)
                                } else {
                                    0
                                };
                                let filename = meta
                                    .destination
                                    .file_name()
                                    .map(|f| f.to_string_lossy().to_string())
                                    .unwrap_or_else(|| "unnamed".to_string());

                                let is_safe = meta.destination.exists();

                                results.push(IncompleteTransfer {
                                    transfer_id: meta.transfer_id,
                                    destination: meta.destination.to_string_lossy().to_string(),
                                    filename,
                                    source_device_id: meta.source_device_id,
                                    verified_bytes,
                                    total_bytes: meta.expected_size,
                                    last_error: None,
                                    is_destination_safe: is_safe,
                                    can_resume: part_path.exists()
                                        && verified_bytes <= meta.expected_size,
                                });
                            }
                        }
                    }
                }
            }
        }
    }

    /// Discards partial file and removes its metadata permanently
    pub fn discard_partial_file(
        &self,
        destination: &Path,
        transfer_id: &str,
    ) -> Result<(), String> {
        let (part_path, meta_path) = Self::get_temp_paths(destination, transfer_id);
        let _ = fs::remove_file(&part_path);
        let _ = fs::remove_file(&meta_path);
        let mut dests = self.active_destinations.lock().unwrap();
        dests.remove(destination);
        let mut transfers = self.transfers.lock().unwrap();
        transfers.remove(transfer_id);
        Ok(())
    }

    /// Returns a list of currently active or paused transfers
    pub fn get_active_transfers(&self) -> Vec<TransferMeta> {
        self.transfers.lock().unwrap().values().cloned().collect()
    }

    /// Cancels an active transfer and cleans up temporary .part and .meta.json files
    pub fn cancel_transfer(&self, transfer_id: &str) -> Result<(), TransferError> {
        let mut transfers = self.transfers.lock().unwrap();
        if let Some(meta) = transfers.remove(transfer_id) {
            let mut dests = self.active_destinations.lock().unwrap();
            dests.remove(&meta.destination);

            let (part_path, meta_path) = Self::get_temp_paths(&meta.destination, transfer_id);
            let _ = fs::remove_file(&part_path);
            let _ = fs::remove_file(&meta_path);
            Ok(())
        } else {
            Err(TransferError::NotFound)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_transfer_lifecycle_and_verification() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_transfer_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let mgr = TransferManager::new();
        let dest = temp_dir.join("test_upload.dat");
        let tid = "test-transfer-123";
        let device_a = "device-a";

        let sample_data = b"Hello, resilient world! 1234567890";
        let total_size = sample_data.len() as u64;

        let mut hasher = Sha256::new();
        hasher.update(sample_data);
        let expected_hash = format!("{:x}", hasher.finalize());

        // 1. Init transfer
        let meta = mgr
            .init_or_resume(
                tid,
                &dest,
                device_a,
                total_size,
                Some(expected_hash.clone()),
            )
            .unwrap();
        assert_eq!(meta.expected_size, total_size);

        // 2. Concurrent transfer to same destination by different device blocked (HTTP 409)
        let concurrent_res =
            mgr.init_or_resume("transfer-456", &dest, "device-b", total_size, None);
        assert!(matches!(
            concurrent_res,
            Err(TransferError::DestinationLocked)
        ));

        // 3. Offset gap blocked
        let gap_res = mgr.write_chunk(tid, 10, &sample_data[10..], device_a);
        assert!(matches!(gap_res, Err(TransferError::OffsetGap { .. })));

        // 4. First chunk write (0..10)
        let chunk1_res = mgr
            .write_chunk(tid, 0, &sample_data[0..10], device_a)
            .unwrap();
        assert_eq!(
            chunk1_res,
            WriteChunkResult::InProgress {
                current_size: 10,
                bytes_written: 10
            }
        );

        // 5. Idempotent duplicate retry
        let dup_res = mgr
            .write_chunk(tid, 0, &sample_data[0..10], device_a)
            .unwrap();
        assert_eq!(dup_res, WriteChunkResult::Duplicate { current_size: 10 });

        // 6. Invalid overlap blocked (offset 5, length 10 -> ends at 15)
        let overlap_res = mgr.write_chunk(tid, 5, &sample_data[5..15], device_a);
        assert!(matches!(
            overlap_res,
            Err(TransferError::InvalidOverlap { .. })
        ));

        // 7. Complete transfer with chunk2 (10..end)
        let chunk2_res = mgr
            .write_chunk(tid, 10, &sample_data[10..], device_a)
            .unwrap();
        assert_eq!(
            chunk2_res,
            WriteChunkResult::Completed {
                current_size: total_size,
                bytes_written: sample_data.len() - 10
            }
        );

        // 8. Verify final destination file exists and matches sample data
        assert!(dest.exists());
        let read_back = fs::read(&dest).unwrap();
        assert_eq!(read_back, sample_data);

        // 9. Destination unlocked after completion
        let next_transfer = mgr.init_or_resume("transfer-new", &dest, device_a, 10, None);
        assert!(next_transfer.is_ok());

        // Cleanup
        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_zero_byte_transfer() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_zero_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&temp_dir).unwrap();

        let mgr = TransferManager::new();
        let dest = temp_dir.join("empty.txt");
        let tid = "zero-byte-transfer";
        let device_a = "device-a";

        let empty_hash =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855".to_string();

        mgr.init_or_resume(tid, &dest, device_a, 0, Some(empty_hash))
            .unwrap();
        let res = mgr.complete_zero_byte(tid, device_a).unwrap();

        assert_eq!(
            res,
            WriteChunkResult::Completed {
                current_size: 0,
                bytes_written: 0
            }
        );
        assert!(dest.exists());
        assert_eq!(fs::metadata(&dest).unwrap().len(), 0);

        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn test_transfer_id_cannot_escape_share() {
        let manager = TransferManager::new();
        let destination = std::env::temp_dir().join("nasend-note.txt");
        for bad in ["../escape", "..\\escape", "a/b", "a\\b", ""] {
            assert!(
                manager
                    .init_or_resume(bad, &destination, "dev-1", 5, None)
                    .is_err(),
                "accepted transfer id: {bad}"
            );
        }
    }

    #[test]
    fn test_forged_metadata_destination_is_ignored() {
        let dir = std::env::temp_dir().join(format!("nasend_meta_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        let destination = dir.join("note.txt");
        let manager = TransferManager::new();

        manager
            .init_or_resume("abc123", &destination, "dev-1", 5, None)
            .unwrap();
        let meta_path = dir.join(".note.txt.nas-abc123.meta.json");
        let victim = dir.join("victim.txt");
        let forged = fs::read_to_string(&meta_path).unwrap().replace(
            &destination.to_string_lossy().to_string(),
            &victim.to_string_lossy().to_string(),
        );
        fs::write(&meta_path, forged).unwrap();

        let resumed = manager
            .init_or_resume("abc123", &destination, "dev-1", 5, None)
            .unwrap();
        assert_eq!(Path::new(&resumed.destination), destination);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_checksum_mismatch_releases_destination_for_retry() {
        let dir = std::env::temp_dir().join(format!("nasend_chk_{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        let destination = dir.join("note.txt");
        let manager = TransferManager::new();

        manager
            .init_or_resume("tx1", &destination, "dev-1", 4, Some("00".repeat(32)))
            .unwrap();
        let err = manager.write_chunk("tx1", 0, b"abcd", "dev-1").unwrap_err();
        assert!(matches!(err, TransferError::ChecksumMismatch { .. }));

        // The failed transfer must not wedge the destination forever.
        manager
            .init_or_resume("tx2", &destination, "dev-1", 4, None)
            .unwrap();
        let _ = fs::remove_dir_all(&dir);
    }
}
