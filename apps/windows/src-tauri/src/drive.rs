//! Windows File Explorer integration.
//!
//! Turns a paired Nasend device into a mapped network drive (WebDAV), with an
//! automatically chosen drive letter and a human-readable label.

use base64::Engine;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::identity::DeviceIdentity;
use crate::protocol::FileProtoClient;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DriveCredentials {
    pub username: String,
    pub password: String,
    pub url: String,
    pub device_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DriveMapping {
    pub device_id: String,
    pub device_name: String,
    pub address: String,
    pub url: String,
    pub username: String,
    pub password: String,
    pub drive_letter: String,
    pub label: String,
}

fn data_file() -> PathBuf {
    dirs::data_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join("nas-share")
        .join("drives.json")
}

pub fn load_mappings() -> Vec<DriveMapping> {
    std::fs::read_to_string(data_file())
        .ok()
        .and_then(|text| serde_json::from_str::<Vec<DriveMapping>>(&text).ok())
        .unwrap_or_default()
}

pub fn save_mappings(mappings: &[DriveMapping]) -> Result<(), String> {
    let path = data_file();
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let json = serde_json::to_string_pretty(mappings).map_err(|e| e.to_string())?;
    std::fs::write(path, json).map_err(|e| e.to_string())
}

/// Reliable local LAN IP. The old UDP-to-8.8.8.8 trick fails on networks that
/// block outbound UDP, so ask Windows for the address of the active interface.
pub fn local_ip() -> Option<String> {
    if let Ok(output) = Command::new("powershell.exe")
        .args([
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            "(Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -ne '127.0.0.1' -and $_.IPAddress -notlike '169.254.*' -and $_.PrefixOrigin -ne 'WellKnown' } | Select-Object -First 1).IPAddress",
        ])
        .output()
    {
        let candidate = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if candidate.parse::<std::net::Ipv4Addr>().is_ok() {
            return Some(candidate);
        }
    }

    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("8.8.8.8:80").ok()?;
    match socket.local_addr().ok()?.ip() {
        std::net::IpAddr::V4(ip) if !ip.is_loopback() && !ip.is_link_local() => {
            Some(ip.to_string())
        }
        _ => None,
    }
}

fn dav_url(address: &str) -> String {
    let trimmed = address.trim();
    let host = match trimmed.rsplit_once(':') {
        Some((host, port)) if port.parse::<u16>().is_ok() => host,
        _ => trimmed,
    }
    .trim_matches(|c| c == '[' || c == ']');
    let host = if host.contains(':') {
        format!("[{}]", host)
    } else {
        host.to_string()
    };
    format!("http://{}:8743/dav/", host)
}

fn webdav_is_configured() -> bool {
    Command::new("reg")
        .args([
            "query",
            r"HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters",
            "/v",
            "BasicAuthLevel",
        ])
        .output()
        .ok()
        .map(|o| String::from_utf8_lossy(&o.stdout).contains("0x2"))
        .unwrap_or(false)
}

fn encoded_command(script: &str) -> String {
    let mut bytes = Vec::with_capacity(script.len() * 2);
    for unit in script.encode_utf16() {
        bytes.extend_from_slice(&unit.to_le_bytes());
    }
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

/// One-time Windows preparation. Raises a UAC prompt because WebClient settings
/// are machine-wide. Safe to call repeatedly.
pub fn prepare_webdav() -> Result<String, String> {
    crate::log_line("WebDAV setup requested");

    // If Windows is already configured, do not raise UAC again.
    if webdav_is_configured() {
        return Ok("Windows is ready for network drives".to_string());
    }

    let script = r#"
$ErrorActionPreference = 'Stop'
Set-Service -Name WebClient -StartupType Automatic -ErrorAction SilentlyContinue
Start-Service -Name WebClient -ErrorAction SilentlyContinue
$p = 'HKLM:\SYSTEM\CurrentControlSet\Services\WebClient\Parameters'
New-ItemProperty -Path $p -Name BasicAuthLevel -PropertyType DWord -Value 2 -Force | Out-Null
New-ItemProperty -Path $p -Name FileSizeLimitInBytes -PropertyType DWord -Value ([uint32]4294967295) -Force | Out-Null
'WEBDAV_READY'
"#;

    let encoded = encoded_command(script);
    let wrapper = format!(
        "Start-Process powershell.exe -Verb RunAs -Wait -WindowStyle Hidden -ArgumentList '-NoProfile','-EncodedCommand','{}'",
        encoded
    );
    let output = Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-Command", &wrapper])
        .output()
        .map_err(|e| e.to_string())?;

    // The elevated PowerShell runs in a hidden window, so its stdout never
    // reaches us. Verify the actual machine settings instead of trusting a
    // marker string that is not observable from this process.
    if webdav_is_configured() {
        Ok("Windows is ready for network drives".to_string())
    } else {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        Err(if stderr.is_empty() {
            "Windows setup did not complete. Approval may have been declined.".to_string()
        } else {
            stderr
        })
    }
}

pub fn next_free_letter() -> Option<char> {
    ('D'..='Z').rev().find(|letter| {
        let root = format!("{}:\\", letter);
        !Path::new(&root).exists()
    })
}

fn set_label(mapping: &DriveMapping) {
    let escaped_label = mapping.label.replace('\'', "''");

    // Windows stores display labels for mapped drives under MountPoints2.
    let resource_key = mapping
        .url
        .replace("http://", "")
        .replace("https://", "")
        .replace(['\\', '/'], "#")
        .trim_end_matches('#')
        .to_string();
    let mount_key = format!(
        "HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\MountPoints2\\##{}",
        resource_key
    );
    let script = format!(
        "New-Item -Path '{0}' -Force | Out-Null; New-ItemProperty -Path '{0}' -Name '_LabelFromReg' -PropertyType String -Value '{1}' -Force | Out-Null",
        mount_key, escaped_label
    );
    let _ = Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-Command", &script])
        .output();

    // Secondary hint used by some Windows versions for drive letters.
    let icon_key = format!(
        "HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\DriveIcons\\{}",
        mapping.drive_letter
    );
    let script2 = format!(
        "New-Item -Path '{0}' -Force | Out-Null; New-ItemProperty -Path '{0}' -Name 'DefaultLabel' -PropertyType String -Value '{1}' -Force | Out-Null",
        icon_key, escaped_label
    );
    let _ = Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-Command", &script2])
        .output();
}

pub fn map_drive(mapping: &DriveMapping) -> Result<String, String> {
    let letter = format!("{}:", mapping.drive_letter);
    let _ = Command::new("net")
        .args(["use", &letter, "/delete", "/y"])
        .output();

    let user = format!("/user:{}", mapping.username);
    let output = Command::new("net")
        .args([
            "use",
            &letter,
            &mapping.url,
            &user,
            &mapping.password,
            "/persistent:yes",
        ])
        .output()
        .map_err(|e| format!("Could not run net use: {}", e))?;

    if !output.status.success() {
        let detail = format!(
            "{}{}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        )
        .trim()
        .to_string();
        return Err(if detail.is_empty() {
            "Windows could not map this drive".to_string()
        } else {
            detail
        });
    }

    set_label(mapping);
    let _ = Command::new("explorer.exe")
        .arg(format!("{}:\\", mapping.drive_letter))
        .spawn();
    Ok(letter)
}

pub fn unmap_drive(letter: &str) -> Result<(), String> {
    let target = if letter.ends_with(':') {
        letter.to_string()
    } else {
        format!("{}:", letter)
    };
    let output = Command::new("net")
        .args(["use", &target, "/delete", "/y"])
        .output()
        .map_err(|e| e.to_string())?;
    if output.status.success() {
        Ok(())
    } else {
        Err(String::from_utf8_lossy(&output.stderr).trim().to_string())
    }
}

pub async fn fetch_credentials(
    address: &str,
    identity: &DeviceIdentity,
) -> Result<DriveCredentials, String> {
    let token = FileProtoClient::get_session_token(address, identity).await?;
    let url = format!("http://{}/api/drive/credentials", address);
    let response = reqwest::Client::new()
        .get(&url)
        .header("Authorization", format!("Bearer {}", token))
        .send()
        .await
        .map_err(|e| e.to_string())?;

    if !response.status().is_success() {
        return Err(format!(
            "Device refused drive access (HTTP {})",
            response.status()
        ));
    }
    response
        .json::<DriveCredentials>()
        .await
        .map_err(|e| e.to_string())
}

pub async fn map_device(
    address: &str,
    device_id: &str,
    device_name: &str,
    identity: &DeviceIdentity,
) -> Result<DriveMapping, String> {
    crate::log_line(&format!("Mapping drive for {} at {}", device_name, address));
    let credentials = fetch_credentials(address, identity).await?;

    map_device_with_password(
        address,
        device_id,
        device_name,
        &credentials.username,
        &credentials.password,
        &credentials.device_name,
    )
    .await
}

/// Maps a drive using the password the user copied from the device screen.
/// This avoids the pairing/signing round trip for users who already have
/// physical or visual access to the device.
pub async fn map_device_with_password(
    address: &str,
    device_id: &str,
    device_name: &str,
    username: &str,
    password: &str,
    display_name: &str,
) -> Result<DriveMapping, String> {
    let url = dav_url(address);
    let letter =
        next_free_letter().ok_or_else(|| "No free drive letter from D to Z".to_string())?;
    let mapping = DriveMapping {
        device_id: device_id.to_string(),
        device_name: device_name.to_string(),
        address: address.to_string(),
        url,
        username: username.to_string(),
        password: password.to_string(),
        drive_letter: letter.to_string(),
        label: format!("Nasend - {}", display_name),
    };

    crate::log_line(&format!(
        "Windows drive {} -> {} (label: {})",
        mapping.drive_letter, mapping.url, mapping.label
    ));
    map_drive(&mapping)?;

    let mut all = load_mappings();
    all.retain(|existing| existing.device_id != mapping.device_id);
    all.push(mapping.clone());
    save_mappings(&all)?;

    Ok(mapping)
}

pub fn remove_mapping(device_id: &str) -> Result<(), String> {
    let mut all = load_mappings();
    if let Some(mapping) = all.iter().find(|m| m.device_id == device_id).cloned() {
        let _ = unmap_drive(&mapping.drive_letter);
    }
    all.retain(|m| m.device_id != device_id);
    save_mappings(&all)
}
