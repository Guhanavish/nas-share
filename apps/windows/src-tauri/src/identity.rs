use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use rand::rngs::OsRng;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceIdentity {
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String, // 64-character lowercase hex string of Ed25519 public key
    #[serde(default)]
    pub requires_repair: bool,
}

impl DeviceIdentity {
    pub fn get_or_create() -> Result<Self, String> {
        let app_dir = get_app_data_dir()?;
        Self::get_or_create_in_dir(&app_dir)
    }

    pub fn get_or_create_in_dir(app_dir: &std::path::Path) -> Result<Self, String> {
        fs::create_dir_all(app_dir).map_err(|e| e.to_string())?;

        let identity_file = app_dir.join("identity.json");
        let key_file = app_dir.join("identity.key.enc");

        if identity_file.exists() {
            if let Ok(data) = fs::read_to_string(&identity_file) {
                if let Ok(mut identity) = serde_json::from_str::<DeviceIdentity>(&data) {
                    // Check if a platform-protected private key exists and is valid
                    if key_file.exists() {
                        if let Ok(enc_bytes) = fs::read(&key_file) {
                            if let Ok(seed) = dpapi_unprotect(&enc_bytes) {
                                if seed.len() == 32 {
                                    let mut seed_arr = [0u8; 32];
                                    seed_arr.copy_from_slice(&seed);
                                    let signing_key = SigningKey::from_bytes(&seed_arr);
                                    let expected_pubkey =
                                        hex::encode(signing_key.verifying_key().to_bytes());

                                    if identity.pubkey.to_lowercase()
                                        == expected_pubkey.to_lowercase()
                                    {
                                        return Ok(identity);
                                    }
                                }
                            }
                        }
                    }

                    // Legacy or corrupted identity detected: previously generated random 32 bytes or corrupted private key.
                    // Invalidate legacy trust records so old devices cannot authenticate with incompatible key material.
                    invalidate_legacy_trust(Some(app_dir));

                    // Generate a real Ed25519 keypair, protect private key with DPAPI, and flag requires_repair = true
                    let signing_key = SigningKey::generate(&mut OsRng);
                    let priv_seed = signing_key.to_bytes();
                    let enc_seed = dpapi_protect(&priv_seed)?;
                    fs::write(&key_file, enc_seed).map_err(|e| e.to_string())?;

                    identity.pubkey = hex::encode(signing_key.verifying_key().to_bytes());
                    identity.requires_repair = true;

                    let json =
                        serde_json::to_string_pretty(&identity).map_err(|e| e.to_string())?;
                    fs::write(&identity_file, json).map_err(|e| e.to_string())?;
                    return Ok(identity);
                }
            }
        }

        // Fresh installation: generate new Ed25519 keypair
        let device_id = Uuid::new_v4().to_string();
        let device_name = match hostname::get() {
            Ok(h) => h.to_string_lossy().to_string(),
            Err(_) => "Windows-NAS".to_string(),
        };

        let signing_key = SigningKey::generate(&mut OsRng);
        let priv_seed = signing_key.to_bytes();
        let enc_seed = dpapi_protect(&priv_seed)?;
        fs::write(&key_file, enc_seed).map_err(|e| e.to_string())?;

        let pubkey = hex::encode(signing_key.verifying_key().to_bytes());

        let identity = DeviceIdentity {
            device_id,
            device_name,
            pubkey,
            requires_repair: false,
        };

        let json = serde_json::to_string_pretty(&identity).map_err(|e| e.to_string())?;
        fs::write(&identity_file, json).map_err(|e| e.to_string())?;

        Ok(identity)
    }

    /// Signs an arbitrary message using the DPAPI-protected Ed25519 private key.
    /// Returns a 128-character lowercase hex string signature.
    pub fn sign_in_dir(&self, app_dir: &std::path::Path, message: &[u8]) -> Result<String, String> {
        let key_file = app_dir.join("identity.key.enc");
        if !key_file.exists() {
            return Err(
                "Private key store not found. Device requires re-initialization.".to_string(),
            );
        }

        let enc_bytes = fs::read(&key_file).map_err(|e| e.to_string())?;
        let seed = dpapi_unprotect(&enc_bytes)?;
        if seed.len() != 32 {
            return Err("Corrupted private key length".to_string());
        }

        let mut seed_arr = [0u8; 32];
        seed_arr.copy_from_slice(&seed);
        let signing_key = SigningKey::from_bytes(&seed_arr);
        let signature = signing_key.sign(message);
        Ok(hex::encode(signature.to_bytes()))
    }

    pub fn sign(&self, message: &[u8]) -> Result<String, String> {
        let app_dir = get_app_data_dir()?;
        self.sign_in_dir(&app_dir, message)
    }

    /// Verifies an Ed25519 signature against an expected public key.
    pub fn verify_signature(
        pubkey_hex: &str,
        message: &[u8],
        signature_hex: &str,
    ) -> Result<bool, String> {
        let pubkey_bytes = validate_public_key(pubkey_hex)?;
        let verifying_key = VerifyingKey::from_bytes(&pubkey_bytes)
            .map_err(|e| format!("Invalid Ed25519 public key point: {e}"))?;

        if signature_hex.trim().len() != 128 {
            return Err(format!(
                "Invalid signature length: expected 128 hex chars, got {}",
                signature_hex.len()
            ));
        }

        let sig_vec = hex::decode(signature_hex.trim())
            .map_err(|e| format!("Invalid signature hex encoding: {e}"))?;
        let mut sig_arr = [0u8; 64];
        sig_arr.copy_from_slice(&sig_vec);
        let signature = Signature::from_bytes(&sig_arr);

        verifying_key
            .verify(message, &signature)
            .map(|_| true)
            .map_err(|e| format!("Ed25519 signature verification failed: {e}"))
    }
}

/// Strict validation of public key encoding and exact length (32 bytes / 64 hex characters).
pub fn validate_public_key(pubkey_hex: &str) -> Result<[u8; 32], String> {
    let clean = pubkey_hex.trim();
    if clean.len() != 64 {
        return Err(format!(
            "Invalid public key length: expected 64 hex characters, got {}",
            clean.len()
        ));
    }
    let bytes =
        hex::decode(clean).map_err(|e| format!("Malformed hex encoding in public key: {e}"))?;
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&bytes);
    // Ensure the key represents a valid Ed25519 point
    VerifyingKey::from_bytes(&arr).map_err(|e| format!("Invalid Ed25519 public key bytes: {e}"))?;
    Ok(arr)
}

fn get_app_data_dir() -> Result<PathBuf, String> {
    dirs::data_dir()
        .ok_or_else(|| "Failed to get data directory".to_string())
        .map(|d| d.join("nas-share"))
}

// Windows DPAPI implementations
fn dpapi_protect(plaintext: &[u8]) -> Result<Vec<u8>, String> {
    if plaintext.is_empty() {
        return Ok(Vec::new());
    }
    // SAFETY: We construct an in_blob referencing `plaintext` which is valid and pinned
    // for the duration of the CryptProtectData call. `out_blob` is zero-initialized and
    // populated by Windows. We check `ok != 0` and non-null before copying memory to a safe
    // `Vec<u8>`, and immediately free the buffer using `LocalFree`.
    unsafe {
        let in_blob = windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB {
            cbData: plaintext.len() as u32,
            pbData: plaintext.as_ptr() as *mut u8,
        };
        let mut out_blob = windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB {
            cbData: 0,
            pbData: std::ptr::null_mut(),
        };

        let ok = windows_sys::Win32::Security::Cryptography::CryptProtectData(
            &in_blob,
            std::ptr::null(),
            std::ptr::null(),
            std::ptr::null(),
            std::ptr::null(),
            windows_sys::Win32::Security::Cryptography::CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        );

        if ok == 0 || out_blob.pbData.is_null() {
            return Err("Windows DPAPI CryptProtectData failed".to_string());
        }

        let slice = std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
        let result = slice.to_vec();
        windows_sys::Win32::Foundation::LocalFree(out_blob.pbData as _);
        Ok(result)
    }
}

fn dpapi_unprotect(ciphertext: &[u8]) -> Result<Vec<u8>, String> {
    if ciphertext.is_empty() {
        return Ok(Vec::new());
    }
    // SAFETY: We construct an in_blob referencing `ciphertext` which is valid and pinned
    // for the duration of the CryptUnprotectData call. `out_blob` is zero-initialized and
    // populated by Windows. We check `ok != 0` and non-null before copying memory to a safe
    // `Vec<u8>`, and immediately free the buffer using `LocalFree`.
    unsafe {
        let in_blob = windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB {
            cbData: ciphertext.len() as u32,
            pbData: ciphertext.as_ptr() as *mut u8,
        };
        let mut out_blob = windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB {
            cbData: 0,
            pbData: std::ptr::null_mut(),
        };

        let ok = windows_sys::Win32::Security::Cryptography::CryptUnprotectData(
            &in_blob,
            std::ptr::null_mut(),
            std::ptr::null(),
            std::ptr::null(),
            std::ptr::null(),
            windows_sys::Win32::Security::Cryptography::CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        );

        if ok == 0 || out_blob.pbData.is_null() {
            return Err("Windows DPAPI CryptUnprotectData failed".to_string());
        }

        let slice = std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
        let result = slice.to_vec();
        windows_sys::Win32::Foundation::LocalFree(out_blob.pbData as _);
        Ok(result)
    }
}

fn invalidate_legacy_trust(app_dir: Option<&std::path::Path>) {
    let dir = match app_dir {
        Some(d) => Some(d.to_path_buf()),
        None => dirs::data_dir().map(|d| d.join("nas-share")),
    };
    if let Some(d) = dir {
        let db_path = d.join("nas.db");
        if db_path.exists() {
            if let Ok(conn) = rusqlite::Connection::open(&db_path) {
                let _ = conn.execute("UPDATE trusted_devices SET is_revoked = 1", []);
            }
        }
    }
}

// Fallback hostname provider
mod hostname {
    pub fn get() -> Result<std::ffi::OsString, std::io::Error> {
        std::env::var_os("COMPUTERNAME")
            .ok_or_else(|| std::io::Error::new(std::io::ErrorKind::NotFound, "No computer name"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_ed25519_sign_and_verify() {
        let signing_key = SigningKey::generate(&mut OsRng);
        let pubkey_hex = hex::encode(signing_key.verifying_key().to_bytes());
        let message = b"nasend-pairing-transcript-test-12345";
        let sig = signing_key.sign(message);
        let sig_hex = hex::encode(sig.to_bytes());

        // Valid signature verifies
        let result = DeviceIdentity::verify_signature(&pubkey_hex, message, &sig_hex);
        assert!(result.is_ok());
        assert!(result.unwrap());

        // Tampered message fails
        let tampered_result =
            DeviceIdentity::verify_signature(&pubkey_hex, b"tampered-message", &sig_hex);
        assert!(tampered_result.is_err());

        // Tampered signature fails
        let mut tampered_sig_bytes = sig.to_bytes();
        tampered_sig_bytes[0] ^= 0xFF;
        let tampered_sig_hex = hex::encode(tampered_sig_bytes);
        let tampered_sig_result =
            DeviceIdentity::verify_signature(&pubkey_hex, message, &tampered_sig_hex);
        assert!(tampered_sig_result.is_err());
    }

    #[test]
    fn test_validate_public_key() {
        // Valid 32-byte Ed25519 pubkey
        let signing_key = SigningKey::generate(&mut OsRng);
        let valid_hex = hex::encode(signing_key.verifying_key().to_bytes());
        assert!(validate_public_key(&valid_hex).is_ok());

        // Invalid length
        assert!(validate_public_key("abcd").is_err());
        assert!(validate_public_key(&format!("{}00", valid_hex)).is_err());

        // Invalid hex characters
        let mut bad_hex = valid_hex.clone();
        bad_hex.replace_range(0..2, "zz");
        assert!(validate_public_key(&bad_hex).is_err());

        // Non-point invalid key (y = 2 is not on the curve)
        let non_point = "0200000000000000000000000000000000000000000000000000000000000000";
        assert!(validate_public_key(non_point).is_err());
    }

    #[test]
    fn test_dpapi_round_trip() {
        let original = b"super-secret-ed25519-seed-32bytes!";
        let protected = dpapi_protect(original).expect("protect");
        assert_ne!(original.as_slice(), protected.as_slice());
        let unprotected = dpapi_unprotect(&protected).expect("unprotect");
        assert_eq!(original.as_slice(), unprotected.as_slice());
    }

    #[test]
    fn test_identity_persistence_and_repair_lifecycle() {
        let test_dir = std::env::temp_dir().join(format!("nasend_test_id_{}", Uuid::new_v4()));
        let _ = fs::create_dir_all(&test_dir);

        // 1. Fresh creation
        let id1 = DeviceIdentity::get_or_create_in_dir(&test_dir).expect("create fresh identity");
        assert_eq!(id1.pubkey.len(), 64);
        assert!(!id1.requires_repair);

        // Sign test challenge
        let msg = b"nasend-auth-challenge-test-payload";
        let sig = id1.sign_in_dir(&test_dir, msg).expect("sign challenge");
        assert_eq!(sig.len(), 128);
        assert!(DeviceIdentity::verify_signature(&id1.pubkey, msg, &sig).unwrap());

        // 2. Restart simulation: reloading returns exact same identity
        let id2 = DeviceIdentity::get_or_create_in_dir(&test_dir).expect("reload identity");
        assert_eq!(id1.device_id, id2.device_id);
        assert_eq!(id1.pubkey, id2.pubkey);
        assert!(!id2.requires_repair);

        // 3. Corrupt the protected private key file
        let key_file = test_dir.join("identity.key.enc");
        fs::write(&key_file, b"corrupted-invalid-dpapi-data").expect("write corrupt key");

        // Reload should detect corruption, regenerate key safely, and flag requires_repair = true
        let repaired = DeviceIdentity::get_or_create_in_dir(&test_dir).expect("repair identity");
        assert!(repaired.requires_repair);
        assert_ne!(id1.pubkey, repaired.pubkey);

        // Verify newly repaired identity can sign and verify
        let sig_repaired = repaired
            .sign_in_dir(&test_dir, msg)
            .expect("sign with repaired key");
        assert!(DeviceIdentity::verify_signature(&repaired.pubkey, msg, &sig_repaired).unwrap());

        // 4. Subsequent restart preserves requires_repair = true
        let restart_again =
            DeviceIdentity::get_or_create_in_dir(&test_dir).expect("reload repaired");
        assert!(restart_again.requires_repair);
        assert_eq!(repaired.pubkey, restart_again.pubkey);

        let _ = fs::remove_dir_all(&test_dir);
    }
}
