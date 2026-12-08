use std::path::{Path, PathBuf};

pub struct Security;

impl Security {
    /// Sanitizes and resolves a requested relative path against a base shared directory.
    /// Ensures that the resolved path stays strictly within the base folder boundary.
    pub fn sanitize_path(base_dir: &Path, requested: &str) -> Result<PathBuf, String> {
        let trimmed = requested.trim();
        if trimmed.is_empty() {
            return Err("Empty path rejected".to_string());
        }

        // 1. Reject NUL bytes
        if trimmed.contains('\0') {
            return Err("NUL byte in path rejected".to_string());
        }

        // 2. Reject URL-encoded characters (e.g. %2e, %2f, %5c)
        if trimmed.contains('%') {
            return Err("URL-encoded path rejected".to_string());
        }

        // 3. Reject Windows drive-qualified and UNC paths explicitly
        if trimmed.starts_with('\\')
            || trimmed.starts_with("//")
            || trimmed.starts_with("\\\\")
            || (trimmed.len() >= 2 && trimmed.as_bytes()[1] == b':')
            || trimmed.contains(":\\")
            || trimmed.contains(":/")
        {
            return Err("Absolute, drive-qualified or UNC path rejected".to_string());
        }

        // 4. Reject Unix absolute path
        if trimmed.starts_with('/') {
            return Err("Absolute Unix path rejected".to_string());
        }

        // 5. Canonicalize base directory
        let canon_base = base_dir
            .canonicalize()
            .map_err(|e| format!("Invalid base directory: {}", e))?;

        // 6. Split into components and validate each segment
        let mut clean_components = Vec::new();
        for segment in trimmed.split(['/', '\\']) {
            if segment.is_empty() || segment == "." {
                continue;
            }
            if segment == ".." {
                return Err("Directory traversal attempt blocked ('..')".to_string());
            }

            if !Self::is_safe_filename(segment) {
                return Err(format!("Unsafe path component rejected: '{}'", segment));
            }

            clean_components.push(segment);
        }

        if clean_components.is_empty() {
            return Ok(canon_base);
        }

        // Construct candidate path relative to canon_base
        let mut target = canon_base.clone();
        for comp in clean_components {
            target.push(comp);
        }

        // 7. Verify boundaries:
        if target.exists() {
            let canon_target = target
                .canonicalize()
                .map_err(|e| format!("Failed to canonicalize target: {}", e))?;

            // Component-wise prefix check (handles /share vs /share-other properly)
            if !canon_target.starts_with(&canon_base) {
                return Err("Access denied: path escapes shared boundary".to_string());
            }
            return Ok(canon_target);
        }

        // 8. If target does not exist (e.g. upload destination), find nearest existing ancestor
        let mut ancestor = target.clone();
        while !ancestor.exists() {
            if let Some(parent) = ancestor.parent() {
                ancestor = parent.to_path_buf();
            } else {
                break;
            }
        }

        let canon_ancestor = ancestor
            .canonicalize()
            .map_err(|e| format!("Failed to canonicalize ancestor: {}", e))?;

        if !canon_ancestor.starts_with(&canon_base) {
            return Err("Access denied: upload destination escapes shared boundary".to_string());
        }

        Ok(target)
    }

    /// Validates filename for safety on Windows filesystems
    pub fn is_safe_filename(name: &str) -> bool {
        if name.is_empty() || name.len() > 255 {
            return false;
        }

        // Reject trailing dot or trailing space (Windows filesystem naming flaw)
        if name.ends_with('.') || name.ends_with(' ') {
            return false;
        }

        // Invalid Windows characters
        let invalid_chars = ['<', '>', ':', '"', '/', '\\', '|', '?', '*', '\0'];
        if name.chars().any(|c| invalid_chars.contains(&c)) {
            return false;
        }

        // Windows reserved device names
        let reserved = [
            "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7",
            "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        ];

        let upper = name.to_uppercase();
        let stem = upper.split('.').next().unwrap_or("");
        !reserved.contains(&stem)
    }

    /// Resolves a virtual path across configured, enabled shared folders.
    /// Strictly verifies canonical path components and ACL mode.
    pub fn resolve_safe_path(
        db: &crate::db::Database,
        requested: &str,
        require_write: bool,
    ) -> Result<PathBuf, String> {
        let folders = db
            .get_shared_folders()
            .map_err(|e| format!("Database error: {e}"))?;
        let enabled_folders: Vec<_> = folders.into_iter().filter(|f| f.enabled).collect();
        if enabled_folders.is_empty() {
            return Err("No active shared folders configured".to_string());
        }

        let cleaned = requested.trim_matches(|c| c == '/' || c == '\\');
        if cleaned.is_empty() {
            return Err("Empty path rejected".to_string());
        }

        let (top_segment, sub_path) = match cleaned.find(['/', '\\']) {
            Some(idx) => (&cleaned[..idx], &cleaned[idx + 1..]),
            None => (cleaned, ""),
        };

        // 1. Try matching top_segment with folder.label
        for folder in &enabled_folders {
            if folder.label.eq_ignore_ascii_case(top_segment) {
                if require_write && folder.acl != "READWRITE" {
                    return Err(format!("Shared folder '{}' is read-only", folder.label));
                }
                let base = Path::new(&folder.path);
                let target = if sub_path.is_empty() {
                    base.canonicalize()
                        .map_err(|e| format!("Invalid base directory: {e}"))?
                } else {
                    Self::sanitize_path(base, sub_path)?
                };
                return Ok(target);
            }
        }

        // 2. Direct relative match against each folder
        for folder in &enabled_folders {
            if require_write && folder.acl != "READWRITE" {
                continue;
            }
            let base = Path::new(&folder.path);
            if let Ok(safe) = Self::sanitize_path(base, cleaned) {
                return Ok(safe);
            }
        }

        // 3. Fallback for write: single file without folder prefix writes to first READWRITE folder
        if require_write && !cleaned.contains(['/', '\\']) {
            if let Some(folder) = enabled_folders.iter().find(|f| f.acl == "READWRITE") {
                let base = Path::new(&folder.path);
                return Self::sanitize_path(base, cleaned);
            }
        }

        Err("Access denied: path is outside configured shared folders".to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn test_adversarial_sandbox_cases() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_sandbox_{}", uuid::Uuid::new_v4()));
        let share_dir = temp_dir.join("share");
        let sibling_dir = temp_dir.join("share-other");

        fs::create_dir_all(&share_dir).unwrap();
        fs::create_dir_all(&sibling_dir).unwrap();

        let secret_file = temp_dir.join("secret.txt");
        fs::write(&secret_file, "confidential").unwrap();

        let sibling_file = sibling_dir.join("sibling_secret.txt");
        fs::write(&sibling_file, "sibling confidential").unwrap();

        let valid_file = share_dir.join("hello.txt");
        fs::write(&valid_file, "hello world").unwrap();

        // 1. Valid file access
        let res = Security::sanitize_path(&share_dir, "hello.txt");
        assert!(res.is_ok());

        // 2. Traversal: ../secret.txt
        assert!(Security::sanitize_path(&share_dir, "../secret.txt").is_err());

        // 3. Traversal: a/../../secret.txt
        assert!(Security::sanitize_path(&share_dir, "a/../../secret.txt").is_err());

        // 4. Backslash traversal: ..\..\secret.txt
        assert!(Security::sanitize_path(&share_dir, r"..\secret.txt").is_err());

        // 5. URL-encoded traversal: %2e%2e%2f
        assert!(Security::sanitize_path(&share_dir, "%2e%2e%2fsecret.txt").is_err());

        // 6. Absolute Unix-style path: /secret.txt
        assert!(Security::sanitize_path(&share_dir, "/secret.txt").is_err());

        // 7. Windows drive path: C:\Windows
        assert!(Security::sanitize_path(&share_dir, r"C:\Windows\System32").is_err());
        assert!(Security::sanitize_path(&share_dir, "C:secret.txt").is_err());

        // 8. UNC path: \\server\share
        assert!(Security::sanitize_path(&share_dir, r"\\127.0.0.1\share\test").is_err());
        assert!(Security::sanitize_path(&share_dir, "//127.0.0.1/share/test").is_err());

        // 9. Sibling named with the same prefix as the share: share vs share-other
        let sibling_escape =
            Security::sanitize_path(&share_dir, "../share-other/sibling_secret.txt");
        assert!(sibling_escape.is_err());

        // 10. Nonexistent nested upload destination inside share
        let nested_upload = Security::sanitize_path(&share_dir, "folder1/folder2/new_file.txt");
        assert!(nested_upload.is_ok());

        // 11. Unicode filenames
        assert!(Security::sanitize_path(&share_dir, "résumé_2026.pdf").is_ok());
        assert!(Security::sanitize_path(&share_dir, "文档_report.docx").is_ok());

        // 12. Empty path
        assert!(Security::sanitize_path(&share_dir, "").is_err());
        assert!(Security::sanitize_path(&share_dir, "   ").is_err());

        // 13. Filename safety: Windows reserved names
        assert!(!Security::is_safe_filename("CON"));
        assert!(!Security::is_safe_filename("con.txt"));
        assert!(!Security::is_safe_filename("aux.json"));
        assert!(!Security::is_safe_filename("nul.tar.gz"));
        assert!(!Security::is_safe_filename("com1.dat"));

        // 14. Filename safety: Trailing dots and spaces
        assert!(!Security::is_safe_filename("file.txt."));
        assert!(!Security::is_safe_filename("file.txt "));

        // 15. Filename safety: Max length (255 valid, 256 invalid)
        let name_255 = "a".repeat(255);
        let name_256 = "a".repeat(256);
        assert!(Security::is_safe_filename(&name_255));
        assert!(!Security::is_safe_filename(&name_256));

        // Cleanup
        let _ = fs::remove_dir_all(&temp_dir);
    }
}
