use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::Cursor;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::SystemTime;

pub struct ThumbnailManager {
    cache_dir: PathBuf,
    max_cache_bytes: u64,
    cache_lock: Mutex<()>,
}

impl Default for ThumbnailManager {
    fn default() -> Self {
        let app_dir = dirs::data_dir()
            .unwrap_or_else(|| PathBuf::from("."))
            .join("nas-share")
            .join("cache")
            .join("thumbnails");
        Self::new(app_dir, 50 * 1024 * 1024) // 50MB cache cap
    }
}

impl ThumbnailManager {
    pub fn new(cache_dir: PathBuf, max_cache_bytes: u64) -> Self {
        let _ = fs::create_dir_all(&cache_dir);
        Self {
            cache_dir,
            max_cache_bytes,
            cache_lock: Mutex::new(()),
        }
    }

    /// Generates or fetches a cached JPEG thumbnail for the given image file.
    pub fn get_or_generate_thumbnail(&self, source_path: &Path) -> Result<Vec<u8>, String> {
        let meta = source_path
            .metadata()
            .map_err(|e| format!("Failed to read source file metadata: {}", e))?;

        // 1. Bound source file size: skip files > 50MB to prevent allocation exhaustion
        if meta.len() > 50 * 1024 * 1024 {
            return Err("Image exceeds maximum allowed size for thumbnailing (50MB)".to_string());
        }

        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_millis())
            .unwrap_or(0);

        // 2. Cache key: sha256(canonical_path + mtime)
        let canon = source_path.canonicalize().map_err(|e| e.to_string())?;
        let mut hasher = Sha256::new();
        hasher.update(canon.to_string_lossy().as_bytes());
        hasher.update(mtime.to_le_bytes());
        let cache_key = format!("{:x}", hasher.finalize());
        let cache_file = self.cache_dir.join(format!("{}.jpg", cache_key));

        // 3. Cache hit check
        let _guard = self.cache_lock.lock().unwrap();
        if cache_file.exists() {
            if let Ok(bytes) = fs::read(&cache_file) {
                let _ = File::open(&cache_file).and_then(|f| f.set_modified(SystemTime::now()));
                return Ok(bytes);
            }
        }

        // 4. Verify extension
        let ext = source_path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_lowercase();

        match ext.as_str() {
            "jpg" | "jpeg" | "png" | "webp" => {}
            _ => return Err("Unsupported image format for thumbnail".to_string()),
        }

        // 5. Decompression bomb prevention: read dimensions first via Reader
        let reader = image::ImageReader::open(source_path)
            .map_err(|e| format!("Cannot open image: {}", e))?
            .with_guessed_format()
            .map_err(|e| format!("Format detection error: {}", e))?;

        let (width, height) = reader
            .into_dimensions()
            .map_err(|e| format!("Failed to decode image dimensions: {}", e))?;

        // Cap maximum dimensions at 8192x8192 (prevents decompression bomb)
        if width > 8192 || height > 8192 || (width as u64 * height as u64 > 67_108_864) {
            return Err("Image dimensions too large (decompression bomb protection)".to_string());
        }

        // 6. Decode and downscale to 200x200 preserving aspect ratio
        let img = image::open(source_path).map_err(|e| format!("Failed to decode image: {}", e))?;
        let thumb = img.thumbnail(200, 200);

        // 7. Encode to JPEG
        let mut buffer = Vec::new();
        let mut cursor = Cursor::new(&mut buffer);
        thumb
            .write_to(&mut cursor, image::ImageFormat::Jpeg)
            .map_err(|e| format!("JPEG encoding failed: {}", e))?;

        // 8. Cache write and eviction
        let _ = fs::write(&cache_file, &buffer);
        self.evict_if_needed();

        Ok(buffer)
    }

    /// Evicts oldest thumbnails if total cache size exceeds max_cache_bytes
    fn evict_if_needed(&self) {
        if let Ok(entries) = fs::read_dir(&self.cache_dir) {
            let mut files: Vec<(PathBuf, u64, SystemTime)> = Vec::new();
            let mut total_size = 0u64;

            for entry in entries.flatten() {
                if let Ok(meta) = entry.metadata() {
                    if meta.is_file() {
                        let len = meta.len();
                        total_size += len;
                        let atime = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
                        files.push((entry.path(), len, atime));
                    }
                }
            }

            if total_size > self.max_cache_bytes {
                files.sort_by_key(|f| f.2);
                for (path, len, _) in files {
                    let _ = fs::remove_file(path);
                    total_size = total_size.saturating_sub(len);
                    if total_size <= (self.max_cache_bytes * 8 / 10) {
                        break;
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{Rgb, RgbImage};

    #[test]
    fn test_thumbnail_generation_and_caching() {
        let temp_dir =
            std::env::temp_dir().join(format!("nasend_test_thumb_{}", uuid::Uuid::new_v4()));
        let cache_dir = temp_dir.join("cache");
        let images_dir = temp_dir.join("images");
        fs::create_dir_all(&images_dir).unwrap();

        // Create a 800x600 test RGB PNG image
        let mut img = RgbImage::new(800, 600);
        for pixel in img.pixels_mut() {
            *pixel = Rgb([200, 100, 50]);
        }
        let test_image_path = images_dir.join("test.png");
        img.save(&test_image_path).unwrap();

        let mgr = ThumbnailManager::new(cache_dir.clone(), 10 * 1024 * 1024);

        // 1. Generate thumbnail
        let thumb_bytes = mgr.get_or_generate_thumbnail(&test_image_path).unwrap();
        assert!(!thumb_bytes.is_empty());
        // Verify JPEG SOI marker
        assert_eq!(thumb_bytes[0], 0xFF);
        assert_eq!(thumb_bytes[1], 0xD8);

        // Verify dimensions <= 200x200
        let decoded = image::load_from_memory(&thumb_bytes).unwrap();
        assert!(decoded.width() <= 200);
        assert!(decoded.height() <= 200);

        // 2. Cache hit test
        let cache_entries: Vec<_> = fs::read_dir(&cache_dir).unwrap().flatten().collect();
        assert_eq!(cache_entries.len(), 1);

        let cached_thumb = mgr.get_or_generate_thumbnail(&test_image_path).unwrap();
        assert_eq!(thumb_bytes, cached_thumb);

        // 3. Decompression bomb rejection test (mocked with invalid extension/size)
        let invalid_file = images_dir.join("document.pdf");
        fs::write(&invalid_file, "not an image").unwrap();
        assert!(mgr.get_or_generate_thumbnail(&invalid_file).is_err());

        let _ = fs::remove_dir_all(&temp_dir);
    }
}
