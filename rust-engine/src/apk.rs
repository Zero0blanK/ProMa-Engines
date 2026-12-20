//! Pure-Rust APK utilities: package name validation, raster launcher icon extraction,
//! and image content-type sniffing (zero JVM required).

use std::io::Read;
use std::path::Path;

pub fn validate_package_name(pkg: &str) -> Result<(), String> {
    if pkg.is_empty() || pkg.len() > 200 {
        return Err("Invalid package name".to_string());
    }
    let parts: Vec<&str> = pkg.split('.').collect();
    if parts.len() < 2 {
        return Err("Invalid package name".to_string());
    }
    for (idx, part) in parts.iter().enumerate() {
        if part.is_empty() {
            return Err("Invalid package name".to_string());
        }
        let mut chars = part.chars();
        let first = chars.next().unwrap();
        if idx == 0 {
            if !first.is_ascii_alphabetic() {
                return Err("Invalid package name".to_string());
            }
        } else if !(first.is_ascii_alphanumeric() || first == '_') {
            return Err("Invalid package name".to_string());
        }
        if !chars.all(|c| c.is_ascii_alphanumeric() || c == '_') {
            return Err("Invalid package name".to_string());
        }
    }
    Ok(())
}

pub fn detect_image_content_type(bytes: &[u8]) -> &'static str {
    if bytes.len() >= 8
        && bytes[0] == 0x89
        && bytes[1] == 0x50
        && bytes[2] == 0x4E
        && bytes[3] == 0x47
    {
        return "image/png";
    }
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return "image/webp";
    }
    if bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return "image/jpeg";
    }
    "application/octet-stream"
}

pub fn is_raster_image(bytes: &[u8]) -> bool {
    detect_image_content_type(bytes) != "application/octet-stream"
}

/// Extracts the highest-resolution raster launcher icon from an `.apk` ZIP in pure Rust.
pub fn extract_apk_icon(apk_path: &Path) -> Option<Vec<u8>> {
    let file = std::fs::File::open(apk_path).ok()?;
    let mut archive = zip::ZipArchive::new(file).ok()?;

    let mut best_priority: (u8, usize) = (0, 0);
    let mut best_bytes: Option<Vec<u8>> = None;

    for i in 0..archive.len() {
        let Ok(mut entry) = archive.by_index(i) else {
            continue;
        };
        if entry.is_dir() || entry.size() == 0 || entry.size() > 4 * 1024 * 1024 {
            continue;
        }
        let name = entry.name().to_ascii_lowercase();
        if !name.starts_with("res/") {
            continue;
        }
        if !(name.ends_with(".png")
            || name.ends_with(".webp")
            || name.ends_with(".jpg")
            || name.ends_with(".jpeg"))
        {
            continue;
        }
        let priority: u8 = if name.contains("ic_launcher") && !name.contains("background") {
            3
        } else if name.contains("mipmap") {
            2
        } else if name.contains("drawable") && name.contains("icon") {
            2
        } else {
            1
        };

        let mut buf = Vec::with_capacity(entry.size() as usize);
        if entry.read_to_end(&mut buf).is_err() {
            continue;
        }
        if !is_raster_image(&buf) {
            continue;
        }
        let score = (priority, buf.len());
        if score > best_priority {
            best_priority = score;
            best_bytes = Some(buf);
        }
    }

    best_bytes
}

pub fn write_atomically(target: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = target.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("Create dir failed: {e}"))?;
    }
    let tmp = target.with_extension("tmp");
    std::fs::write(&tmp, bytes).map_err(|e| format!("Write temp failed: {e}"))?;
    std::fs::rename(&tmp, target).map_err(|e| {
        let _ = std::fs::remove_file(&tmp);
        format!("Atomic rename failed: {e}")
    })
}
