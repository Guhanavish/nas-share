//! Client for the phone-hosted Pool. Authenticates with the existing LAN
//! Ed25519 session and only performs bounded, authorized file operations.

use serde::{Deserialize, Serialize};
use std::cmp::min;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};

use crate::identity::DeviceIdentity;
use crate::protocol::FileProtoClient;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PoolNode {
    pub device_id: String,
    pub display_name: String,
    pub status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PoolEntry {
    pub name: String,
    pub entry_type: String,
    pub size: u64,
    pub mtime: i64,
    pub source_device_id: String,
    pub source_path: String,
    pub transport: String,
}

#[derive(Debug, Deserialize)]
struct NodesResponse {
    ok: bool,
    nodes: Vec<PoolNode>,
}

#[derive(Debug, Deserialize)]
struct ListResponse {
    ok: bool,
    entries: Vec<PoolEntry>,
    #[serde(default)]
    error_code: Option<String>,
    #[serde(default)]
    error_message: Option<String>,
}

#[derive(Debug, Deserialize)]
struct StatResponse {
    ok: bool,
    entry_type: String,
    size: u64,
    #[serde(default)]
    error_code: Option<String>,
}

const MAX_LIST: usize = 500;
const MAX_CHUNK: usize = 64 * 1024;

#[cfg(test)]
fn url(address: &str, path: &str) -> String {
    let encoded = urlencoding::encode(path);
    format!("http://{}/api/pool/list?path={}", address, encoded)
}

async fn client() -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(60))
        .build()
        .map_err(|e| e.to_string())
}

async fn get_text(
    http: &reqwest::Client,
    address: &str,
    path: &str,
    token: &str,
) -> Result<String, String> {
    let full = format!("http://{}{}", address, path);
    let response = http
        .get(&full)
        .header("Authorization", format!("Bearer {}", token))
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let status = response.status();
    let body = response.text().await.map_err(|e| e.to_string())?;
    if !status.is_success() {
        return Err(format!("Pool host returned HTTP {}: {}", status, body));
    }
    Ok(body)
}

fn part_path(destination: &Path) -> PathBuf {
    let name = destination
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "download".to_string());
    destination.with_file_name(format!(".{}.pool-part", name))
}

fn finalize(destination: &Path, part: &Path) -> Result<(), String> {
    let backup = destination.with_file_name(format!(
        ".{}.pool-bak",
        destination
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_else(|| "download".to_string())
    ));
    if destination.exists() {
        let _ = fs::remove_file(&backup);
        fs::rename(destination, &backup).map_err(|e| e.to_string())?;
    }
    if let Err(e) = fs::rename(part, destination) {
        if backup.exists() {
            let _ = fs::rename(&backup, destination);
        }
        return Err(e.to_string());
    }
    let _ = fs::remove_file(&backup);
    Ok(())
}

pub async fn get_nodes(address: &str, identity: &DeviceIdentity) -> Result<Vec<PoolNode>, String> {
    let mut token = FileProtoClient::get_session_token(address, identity).await?;
    let http = client().await?;
    let body = match get_text(&http, address, "/api/pool/nodes", &token).await {
        Ok(body) => body,
        Err(_) => {
            FileProtoClient::invalidate_session(address);
            token = FileProtoClient::get_session_token(address, identity).await?;
            get_text(&http, address, "/api/pool/nodes", &token).await?
        }
    };
    let parsed: NodesResponse = serde_json::from_str(&body).map_err(|e| e.to_string())?;
    if !parsed.ok {
        return Err("Pool host rejected the request".to_string());
    }
    Ok(parsed.nodes)
}

pub async fn list(
    address: &str,
    path: &str,
    identity: &DeviceIdentity,
) -> Result<Vec<PoolEntry>, String> {
    let mut token = FileProtoClient::get_session_token(address, identity).await?;
    let http = client().await?;
    let query = format!("/api/pool/list?path={}", urlencoding::encode(path));
    let body = match get_text(&http, address, &query, &token).await {
        Ok(body) => body,
        Err(_) => {
            FileProtoClient::invalidate_session(address);
            token = FileProtoClient::get_session_token(address, identity).await?;
            get_text(&http, address, &query, &token).await?
        }
    };
    let parsed: ListResponse = serde_json::from_str(&body).map_err(|e| e.to_string())?;
    if !parsed.ok {
        return Err(parsed.error_message.unwrap_or_else(|| {
            parsed
                .error_code
                .unwrap_or_else(|| "Pool list failed".to_string())
        }));
    }
    let mut entries = parsed.entries;
    if entries.len() > MAX_LIST {
        entries.truncate(MAX_LIST);
    }
    Ok(entries)
}

pub async fn stat(
    address: &str,
    path: &str,
    identity: &DeviceIdentity,
) -> Result<PoolEntry, String> {
    let token = FileProtoClient::get_session_token(address, identity).await?;
    let http = client().await?;
    let query = format!("/api/pool/stat?path={}", urlencoding::encode(path));
    let body = get_text(&http, address, &query, &token).await?;
    let parsed: StatResponse = serde_json::from_str(&body).map_err(|e| e.to_string())?;
    if !parsed.ok {
        return Err(parsed
            .error_code
            .unwrap_or_else(|| "Pool stat failed".to_string()));
    }
    Ok(PoolEntry {
        name: path.rsplit('/').next().unwrap_or(path).to_string(),
        entry_type: parsed.entry_type,
        size: parsed.size,
        mtime: 0,
        source_device_id: String::new(),
        source_path: path.to_string(),
        transport: "pool".to_string(),
    })
}

/// Streams a Pool file through the host into a part file. The destination is
/// only replaced after the expected number of bytes is received.
pub async fn download(
    address: &str,
    path: &str,
    destination: &Path,
    identity: &DeviceIdentity,
) -> Result<(), String> {
    let expected = stat(address, path, identity).await?.size;
    let mut token = FileProtoClient::get_session_token(address, identity).await?;
    let http = client().await?;
    let part = part_path(destination);
    let query = urlencoding::encode(path);

    {
        let mut file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&part)
            .map_err(|e| e.to_string())?;
        let mut offset = 0u64;
        let mut auth_retries = 0u32;
        while offset < expected {
            let len = min(MAX_CHUNK as u64, expected - offset) as usize;
            let full = format!(
                "http://{}/api/pool/read?path={}&offset={}&len={}",
                address, query, offset, len
            );
            let mut response = http
                .get(&full)
                .header("Authorization", format!("Bearer {}", token))
                .send()
                .await
                .map_err(|e| e.to_string())?;
            if response.status() == reqwest::StatusCode::UNAUTHORIZED {
                // One re-auth per request: retrying forever would hang.
                if auth_retries >= 1 {
                    let _ = fs::remove_file(&part);
                    return Err("Pool host kept rejecting the session".to_string());
                }
                auth_retries += 1;
                FileProtoClient::invalidate_session(address);
                token = FileProtoClient::get_session_token(address, identity).await?;
                continue;
            }
            auth_retries = 0;
            if !response.status().is_success() {
                let _ = fs::remove_file(&part);
                return Err(format!("Pool read failed: HTTP {}", response.status()));
            }
            // Bounded read: never buffer more than the requested chunk.
            let mut received = 0usize;
            while received < len {
                match response.chunk().await.map_err(|e| e.to_string())? {
                    Some(chunk) => {
                        let take = min(chunk.len(), len - received);
                        file.write_all(&chunk[..take]).map_err(|e| e.to_string())?;
                        received += take;
                        if chunk.len() > take {
                            let _ = fs::remove_file(&part);
                            return Err("Pool host sent more bytes than requested".to_string());
                        }
                    }
                    None => break,
                }
            }
            offset += received as u64;
            if received == 0 {
                break;
            }
        }
        file.flush().map_err(|e| e.to_string())?;
    }

    let received = fs::metadata(&part).map_err(|e| e.to_string())?.len();
    if received != expected {
        let _ = fs::remove_file(&part);
        return Err(format!(
            "Incomplete download: {} of {} bytes",
            received, expected
        ));
    }
    finalize(destination, &part)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pool_paths_are_encoded_and_bounded() {
        let encoded = url("10.0.0.2:8743", "Phone/Downloads/a b.txt");
        assert!(encoded.contains("path=Phone%2FDownloads%2Fa%20b.txt"));
        assert_eq!(MAX_CHUNK, 64 * 1024);
    }

    #[test]
    fn part_path_is_separate_from_destination() {
        let destination = Path::new("C:\\downloads\\report.pdf");
        let part = part_path(destination);
        assert!(part.to_string_lossy().contains(".report.pdf.pool-part"));
        assert_ne!(destination, part);
    }

    #[test]
    fn finalize_preserves_destination_when_part_is_missing() {
        let dir = std::env::temp_dir().join(format!("nasend-pool-test-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        let destination = dir.join("report.pdf");
        fs::write(&destination, b"original").unwrap();

        let result = finalize(&destination, &dir.join(".report.pdf.pool-part"));
        assert!(result.is_err());
        assert_eq!(fs::read(&destination).unwrap(), b"original");

        fs::write(dir.join(".report.pdf.pool-part"), b"downloaded").unwrap();
        finalize(&destination, &dir.join(".report.pdf.pool-part")).unwrap();
        assert_eq!(fs::read(&destination).unwrap(), b"downloaded");
        fs::remove_dir_all(&dir).unwrap();
    }
}
