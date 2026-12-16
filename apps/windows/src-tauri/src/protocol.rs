use reqwest::header::RANGE;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::identity::DeviceIdentity;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileEntry {
    pub name: String,
    pub entry_type: String, // "file" or "dir"
    pub size: u64,
    pub mtime: i64,
    pub hash: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileMeta {
    pub name: String,
    pub entry_type: String,
    pub size: u64,
    pub mtime: i64,
    pub hash: Option<String>,
    pub mime_type: Option<String>,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct ListResponse {
    pub ok: bool,
    pub entries: Vec<FileEntry>,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct StatResponse {
    pub ok: bool,
    pub meta: FileMeta,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RemoteSyncManifestEntry {
    pub path: String,
    pub size: u64,
    pub mtime: i64,
    pub sha256: String,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct SyncManifestResponse {
    pub ok: bool,
    pub entries: Vec<RemoteSyncManifestEntry>,
}

#[derive(Serialize)]
struct ChallengeReq<'a> {
    pub device_id: &'a str,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct ChallengeResp {
    pub ok: bool,
    pub challenge: Option<String>,
    pub server_id: Option<String>,
    pub expires_at: Option<i64>,
}

#[derive(Serialize)]
struct VerifyReq<'a> {
    pub device_id: &'a str,
    pub timestamp: i64,
    pub signature: &'a str,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct VerifyResp {
    pub ok: bool,
    pub session_token: Option<String>,
    pub expires_at: Option<i64>,
}

fn session_cache() -> &'static Mutex<HashMap<String, (String, i64)>> {
    static CACHE: OnceLock<Mutex<HashMap<String, (String, i64)>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub struct FileProtoClient;

impl FileProtoClient {
    pub async fn get_session_token(
        address: &str,
        identity: &DeviceIdentity,
    ) -> Result<String, String> {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|e| e.to_string())?
            .as_millis() as i64;

        if let Ok(cache) = session_cache().lock() {
            if let Some((token, expires_at)) = cache.get(address) {
                if *expires_at > now + 30_000 {
                    return Ok(token.clone());
                }
            }
        }

        let client = reqwest::Client::new();
        let challenge_url = format!("http://{}/api/auth/challenge", address);
        let ch_resp = client
            .post(&challenge_url)
            .json(&ChallengeReq {
                device_id: &identity.device_id,
            })
            .send()
            .await
            .map_err(|e| format!("Challenge request to {} failed: {}", address, e))?;

        if !ch_resp.status().is_success() {
            return Err(format!("Challenge failed with HTTP {}", ch_resp.status()));
        }

        let ch_data = ch_resp
            .json::<ChallengeResp>()
            .await
            .map_err(|e| format!("Failed to parse challenge response: {}", e))?;

        let challenge_nonce = ch_data
            .challenge
            .ok_or_else(|| "Missing challenge nonce".to_string())?;
        let server_id = ch_data
            .server_id
            .ok_or_else(|| "Missing server_id".to_string())?;

        let timestamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|e| e.to_string())?
            .as_millis() as i64;

        let canonical = format!(
            "nasend-lan-auth-v1:{}:{}:{}:{}",
            server_id, identity.device_id, challenge_nonce, timestamp
        );

        let signature = identity
            .sign(canonical.as_bytes())
            .map_err(|e| format!("Failed to sign challenge: {}", e))?;

        let verify_url = format!("http://{}/api/auth/verify", address);
        let v_resp = client
            .post(&verify_url)
            .json(&VerifyReq {
                device_id: &identity.device_id,
                timestamp,
                signature: &signature,
            })
            .send()
            .await
            .map_err(|e| format!("Verify request to {} failed: {}", address, e))?;

        if !v_resp.status().is_success() {
            return Err(format!("Verify failed with HTTP {}", v_resp.status()));
        }

        let v_data = v_resp
            .json::<VerifyResp>()
            .await
            .map_err(|e| format!("Failed to parse verify response: {}", e))?;

        let token = v_data
            .session_token
            .ok_or_else(|| "Missing session token".to_string())?;
        let exp = v_data.expires_at.unwrap_or(now + 3_600_000);

        if let Ok(mut cache) = session_cache().lock() {
            cache.insert(address.to_string(), (token.clone(), exp));
        }

        Ok(token)
    }

    pub fn invalidate_session(address: &str) {
        if let Ok(mut cache) = session_cache().lock() {
            cache.remove(address);
        }
    }

    pub async fn get_sync_manifest(
        address: &str,
        path: &str,
        identity: &DeviceIdentity,
    ) -> Result<Vec<RemoteSyncManifestEntry>, String> {
        let client = reqwest::Client::new();
        let encoded_path = urlencoding::encode(path);
        let url = format!("http://{}/api/sync_manifest?path={}", address, encoded_path);

        let mut token = Self::get_session_token(address, identity).await?;

        let mut resp = client
            .get(&url)
            .bearer_auth(&token)
            .send()
            .await
            .map_err(|e| format!("Request failed: {}", e))?;

        if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            Self::invalidate_session(address);
            token = Self::get_session_token(address, identity).await?;
            resp = client
                .get(&url)
                .bearer_auth(&token)
                .send()
                .await
                .map_err(|e| format!("Retry request failed: {}", e))?;
        }

        if !resp.status().is_success() {
            return Err(format!("Server returned HTTP {}", resp.status()));
        }

        let body = resp
            .json::<SyncManifestResponse>()
            .await
            .map_err(|e| format!("Failed to parse JSON: {}", e))?;

        Ok(body.entries)
    }

    pub async fn list_files(
        address: &str,
        path: &str,
        identity: &DeviceIdentity,
    ) -> Result<Vec<FileEntry>, String> {
        let client = reqwest::Client::new();
        let encoded_path = urlencoding::encode(path);
        let url = format!("http://{}/api/list?path={}", address, encoded_path);

        let mut token = Self::get_session_token(address, identity).await?;

        let mut resp = client
            .get(&url)
            .bearer_auth(&token)
            .send()
            .await
            .map_err(|e| format!("Request failed: {}", e))?;

        if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            Self::invalidate_session(address);
            token = Self::get_session_token(address, identity).await?;
            resp = client
                .get(&url)
                .bearer_auth(&token)
                .send()
                .await
                .map_err(|e| format!("Retry request failed: {}", e))?;
        }

        if !resp.status().is_success() {
            return Err(format!("Server returned HTTP {}", resp.status()));
        }

        let body = resp
            .json::<ListResponse>()
            .await
            .map_err(|e| format!("Failed to parse JSON: {}", e))?;

        Ok(body.entries)
    }

    pub async fn stat_file(
        address: &str,
        path: &str,
        identity: &DeviceIdentity,
    ) -> Result<FileMeta, String> {
        let client = reqwest::Client::new();
        let encoded_path = urlencoding::encode(path);
        let url = format!("http://{}/api/stat?path={}", address, encoded_path);

        let mut token = Self::get_session_token(address, identity).await?;

        let mut resp = client
            .get(&url)
            .bearer_auth(&token)
            .send()
            .await
            .map_err(|e| format!("Request failed: {}", e))?;

        if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            Self::invalidate_session(address);
            token = Self::get_session_token(address, identity).await?;
            resp = client
                .get(&url)
                .bearer_auth(&token)
                .send()
                .await
                .map_err(|e| format!("Retry request failed: {}", e))?;
        }

        let body = resp
            .json::<StatResponse>()
            .await
            .map_err(|e| format!("Failed to parse JSON: {}", e))?;

        Ok(body.meta)
    }

    pub async fn download_file(
        address: &str,
        remote_path: &str,
        local_path: &Path,
        identity: &DeviceIdentity,
    ) -> Result<(), String> {
        let client = reqwest::Client::new();
        let encoded_path = urlencoding::encode(remote_path);

        if let Some(parent) = local_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }

        let part_path = local_path.with_extension(format!(
            "{}.nas-part",
            local_path
                .extension()
                .and_then(|e| e.to_str())
                .unwrap_or("dat")
        ));

        let initial_offset = if part_path.exists() {
            part_path.metadata().map(|m| m.len()).unwrap_or(0)
        } else {
            0
        };

        let url = format!(
            "http://{}/api/read?path={}&offset={}",
            address, encoded_path, initial_offset
        );

        let mut token = Self::get_session_token(address, identity).await?;

        let mut req = client.get(&url).bearer_auth(&token);
        if initial_offset > 0 {
            req = req.header(RANGE, format!("bytes={}-", initial_offset));
        }

        let mut resp = req
            .send()
            .await
            .map_err(|e| format!("Failed to download: {}", e))?;

        if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            Self::invalidate_session(address);
            token = Self::get_session_token(address, identity).await?;
            let mut retry_req = client.get(&url).bearer_auth(&token);
            if initial_offset > 0 {
                retry_req = retry_req.header(RANGE, format!("bytes={}-", initial_offset));
            }
            resp = retry_req
                .send()
                .await
                .map_err(|e| format!("Failed to download on retry: {}", e))?;
        }

        if !resp.status().is_success() && resp.status() != reqwest::StatusCode::PARTIAL_CONTENT {
            return Err(format!("Server error HTTP {}", resp.status()));
        }

        let is_partial = resp.status() == reqwest::StatusCode::PARTIAL_CONTENT;
        let mut file = if is_partial && initial_offset > 0 {
            let mut f = OpenOptions::new()
                .create(true)
                .write(true)
                .truncate(false)
                .open(&part_path)
                .map_err(|e| format!("Failed to open part file: {}", e))?;
            f.seek(SeekFrom::Start(initial_offset))
                .map_err(|e| format!("Failed to seek part file: {}", e))?;
            f
        } else {
            File::create(&part_path).map_err(|e| format!("Failed to create part file: {}", e))?
        };

        while let Some(chunk) = resp
            .chunk()
            .await
            .map_err(|e| format!("Chunk stream error: {}", e))?
        {
            file.write_all(&chunk)
                .map_err(|e| format!("Disk write error: {}", e))?;
        }
        file.flush()
            .map_err(|e| format!("Disk flush error: {}", e))?;
        drop(file);

        // Verification and atomic replace to local_path
        if local_path.exists() {
            let _ = std::fs::remove_file(local_path);
        }
        std::fs::rename(&part_path, local_path)
            .map_err(|e| format!("Failed to finalize downloaded file: {}", e))?;

        Ok(())
    }

    pub async fn upload_file(
        address: &str,
        local_path: &Path,
        remote_path: &str,
        identity: &DeviceIdentity,
    ) -> Result<(), String> {
        let client = reqwest::Client::new();
        let encoded_remote = urlencoding::encode(remote_path);

        let mut file = File::open(local_path).map_err(|e| format!("Failed to open file: {}", e))?;
        let total_size = file.metadata().map(|m| m.len()).unwrap_or(0);

        let sha256 =
            crate::transfer::TransferManager::calculate_sha256(local_path).unwrap_or_default();
        let transfer_id = format!("tx-{}", uuid::Uuid::new_v4());

        let mut token = Self::get_session_token(address, identity).await?;

        // Handle zero-byte file
        if total_size == 0 {
            let url = format!(
                "http://{}/api/write?path={}&offset=0&transfer_id={}&total_size=0&sha256={}",
                address, encoded_remote, transfer_id, sha256
            );
            let mut resp = client
                .post(&url)
                .bearer_auth(&token)
                .body(Vec::new())
                .send()
                .await
                .map_err(|e| format!("Upload zero-byte file failed: {}", e))?;

            if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
                Self::invalidate_session(address);
                token = Self::get_session_token(address, identity).await?;
                resp = client
                    .post(&url)
                    .bearer_auth(&token)
                    .body(Vec::new())
                    .send()
                    .await
                    .map_err(|e| format!("Upload retry failed: {}", e))?;
            }

            if !resp.status().is_success() {
                return Err(format!(
                    "Server error writing zero-byte file: HTTP {}",
                    resp.status()
                ));
            }

            return Ok(());
        }

        let chunk_size = 64 * 1024; // 64KB chunks
        let mut buffer = vec![0u8; chunk_size];
        let mut current_offset = 0u64;

        while current_offset < total_size {
            let to_read = std::cmp::min(chunk_size as u64, total_size - current_offset) as usize;
            let read_bytes = file
                .read(&mut buffer[..to_read])
                .map_err(|e| format!("Disk read error: {}", e))?;

            if read_bytes == 0 {
                break;
            }

            let url = format!(
                "http://{}/api/write?path={}&offset={}&transfer_id={}&total_size={}&sha256={}",
                address, encoded_remote, current_offset, transfer_id, total_size, sha256
            );

            let mut resp = client
                .post(&url)
                .bearer_auth(&token)
                .body(buffer[..read_bytes].to_vec())
                .send()
                .await
                .map_err(|e| format!("Upload chunk failed: {}", e))?;

            if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
                Self::invalidate_session(address);
                token = Self::get_session_token(address, identity).await?;
                resp = client
                    .post(&url)
                    .bearer_auth(&token)
                    .body(buffer[..read_bytes].to_vec())
                    .send()
                    .await
                    .map_err(|e| format!("Upload chunk retry failed: {}", e))?;
            }

            if !resp.status().is_success() {
                return Err(format!(
                    "Server error writing chunk: HTTP {}",
                    resp.status()
                ));
            }

            current_offset += read_bytes as u64;
        }

        Ok(())
    }
}

pub fn canonical_datachannel_auth_bytes(
    session_id: &str,
    challenger_device_id: &str,
    responder_device_id: &str,
    nonce: &str,
    timestamp: i64,
) -> Vec<u8> {
    format!(
        "nasend-datachannel-auth-v2:{}:{}:{}:{}:{}",
        session_id, challenger_device_id, responder_device_id, nonce, timestamp
    )
    .into_bytes()
}
