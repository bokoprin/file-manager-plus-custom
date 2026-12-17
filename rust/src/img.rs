use std::fs;
use std::io::Read;

use crate::enc::S1;

pub(crate) fn read_exif_orientation(path: &str) -> u16 {
    let mut f = match fs::File::open(path) {
        Ok(f) => f,
        Err(_) => return 1,
    };
    let mut buf = vec![0u8; 65536];
    let n = match f.read(&mut buf) {
        Ok(n) => n,
        Err(_) => return 1,
    };
    let data = &buf[..n];
    if data.len() < 12 || data[0] != 0xFF || data[1] != 0xD8 {
        return 1;
    }
    let mut i = 2usize;
    while i + 4 <= data.len() {
        if data[i] != 0xFF {
            break;
        }
        let marker = data[i + 1];
        if marker == 0xDA || marker == 0xD9 {
            break;
        }
        if marker == 0x00 || (0xD0..=0xD7).contains(&marker) {
            i += 2;
            continue;
        }
        let seg_len = u16::from_be_bytes([data[i + 2], data[i + 3]]) as usize;
        if seg_len < 2 || i + 2 + seg_len > data.len() {
            break;
        }
        if marker == 0xE1 && seg_len >= 16 && &data[i + 4..i + 10] == b"Exif\0\0" {
            let tiff = &data[i + 10..i + 2 + seg_len];
            if let Some(ori) = parse_tiff_orientation(tiff) {
                return ori;
            }
        }
        i += 2 + seg_len;
    }
    1
}

fn parse_tiff_orientation(tiff: &[u8]) -> Option<u16> {
    if tiff.len() < 8 {
        return None;
    }
    let le = match &tiff[0..2] {
        b"II" => true,
        b"MM" => false,
        _ => return None,
    };
    let r16 = |off: usize| -> Option<u16> {
        let s = tiff.get(off..off + 2)?;
        Some(if le {
            u16::from_le_bytes([s[0], s[1]])
        } else {
            u16::from_be_bytes([s[0], s[1]])
        })
    };
    let r32 = |off: usize| -> Option<u32> {
        let s = tiff.get(off..off + 4)?;
        Some(if le {
            u32::from_le_bytes([s[0], s[1], s[2], s[3]])
        } else {
            u32::from_be_bytes([s[0], s[1], s[2], s[3]])
        })
    };
    let ifd0 = r32(4)? as usize;
    let count = r16(ifd0)? as usize;
    for idx in 0..count {
        let entry = ifd0 + 2 + idx * 12;
        let tag = r16(entry)?;
        if tag == 0x0112 {
            return r16(entry + 8);
        }
    }
    None
}

pub(crate) fn apply_orientation(img: image::DynamicImage, ori: u16) -> image::DynamicImage {
    match ori {
        2 => img.fliph(),
        3 => img.rotate180(),
        4 => img.flipv(),
        5 => img.rotate90().fliph(),
        6 => img.rotate90(),
        7 => img.rotate270().fliph(),
        8 => img.rotate270(),
        _ => img,
    }
}

pub fn decode_image(path: &str, max_dim: u32) -> Option<Vec<u8>> {
    let reader = image::ImageReader::open(path).ok()?.with_guessed_format().ok()?;
    let mut img = reader.decode().ok()?;
    let ori = read_exif_orientation(path);
    if ori != 1 {
        img = apply_orientation(img, ori);
    }
    if max_dim > 0 && (img.width() > max_dim || img.height() > max_dim) {
        img = img.resize(max_dim, max_dim, image::imageops::FilterType::Triangle);
    }
    let rgba = img.to_rgba8();
    let (w, h) = rgba.dimensions();
    let raw = rgba.into_raw();
    let mut out = Vec::with_capacity(8 + raw.len());
    out.extend_from_slice(&w.to_le_bytes());
    out.extend_from_slice(&h.to_le_bytes());
    out.extend_from_slice(&raw);
    Some(out)
}

pub fn image_info(path: &str) -> String {
    let reader = match image::ImageReader::open(path).and_then(|r| r.with_guessed_format()) {
        Ok(r) => r,
        Err(_) => return String::new(),
    };
    let fmt = reader
        .format()
        .map(|f| format!("{f:?}").to_uppercase())
        .unwrap_or_else(|| "IMG".to_string());
    let (w, h) = match reader.into_dimensions() {
        Ok(d) => d,
        Err(_) => return String::new(),
    };
    let size = fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    format!("{w}{S1}{h}{S1}{size}{S1}{fmt}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("fmcore_img_{tag}_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn decode_and_info_png_and_jpeg() {
        let root = temp_dir("basic");
        let png_path = root.join("test.png");
        let jpg_path = root.join("test.jpg");

        let img = image::RgbaImage::from_fn(200, 100, |x, _| {
            if x < 100 {
                image::Rgba([255, 0, 0, 255])
            } else {
                image::Rgba([0, 0, 255, 255])
            }
        });
        image::DynamicImage::ImageRgba8(img.clone())
            .save(&png_path)
            .unwrap();
        image::DynamicImage::ImageRgba8(img)
            .to_rgb8()
            .save(&jpg_path)
            .unwrap();

        let info = image_info(&png_path.to_string_lossy());
        assert!(info.starts_with("200\u{1}100\u{1}"));
        assert!(info.ends_with("\u{1}PNG"));

        let dec = decode_image(&jpg_path.to_string_lossy(), 100).unwrap();
        let w = u32::from_le_bytes(dec[0..4].try_into().unwrap());
        let h = u32::from_le_bytes(dec[4..8].try_into().unwrap());
        assert_eq!(w, 100);
        assert_eq!(h, 50);
        assert_eq!(dec.len(), 8 + (w * h * 4) as usize);

        let _ = fs::remove_dir_all(&root);
    }
}
