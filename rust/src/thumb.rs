use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};

use crate::enc::{unesc, S1, S2};

const MICRO_BYTES: usize = 64 * 64 * 2; // 8,192 bytes (64x64 RGB_565)

struct ThumbPack {
    index: RwLock<HashMap<u64, (u64, u32)>>,
    pack_reader: File,
    #[cfg(not(unix))]
    reader_lock: Mutex<()>,
    writers: Mutex<PackWriters>,
}

struct PackWriters {
    pack_writer: File,
    idx_writer: File,
    pack_size: u64,
}

struct MicroPack {
    index: RwLock<HashMap<u64, u64>>,
    pack_reader: File,
    #[cfg(not(unix))]
    reader_lock: Mutex<()>,
    writers: Mutex<PackWriters>,
}

static CACHE_DIR: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();
static PACK: OnceLock<Mutex<Option<Arc<ThumbPack>>>> = OnceLock::new();
static MICRO_PACK: OnceLock<Mutex<Option<Arc<MicroPack>>>> = OnceLock::new();
static WARM_CANCEL: AtomicBool = AtomicBool::new(false);

fn cache_dir_slot() -> &'static Mutex<Option<PathBuf>> {
    CACHE_DIR.get_or_init(|| Mutex::new(None))
}

fn pack_slot() -> &'static Mutex<Option<Arc<ThumbPack>>> {
    PACK.get_or_init(|| Mutex::new(None))
}

fn micro_slot() -> &'static Mutex<Option<Arc<MicroPack>>> {
    MICRO_PACK.get_or_init(|| Mutex::new(None))
}

fn current_pack() -> Option<Arc<ThumbPack>> {
    pack_slot().lock().unwrap_or_else(|e| e.into_inner()).clone()
}

fn current_micro() -> Option<Arc<MicroPack>> {
    micro_slot().lock().unwrap_or_else(|e| e.into_inner()).clone()
}

fn read_exact_at_file(
    file: &File,
    #[cfg(not(unix))] lock: &Mutex<()>,
    buf: &mut [u8],
    off: u64,
) -> Option<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileExt;
        file.read_exact_at(buf, off).ok()?;
    }
    #[cfg(not(unix))]
    {
        use std::io::{Seek, SeekFrom};
        let _lk = lock.lock().unwrap_or_else(|e| e.into_inner());
        let mut r = file;
        r.seek(SeekFrom::Start(off)).ok()?;
        r.read_exact(buf).ok()?;
    }
    Some(())
}

pub fn fnv1a64(s: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in s.as_bytes() {
        h ^= *b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

pub fn thumb_init(cache_dir: &str) {
    let dir = PathBuf::from(cache_dir);
    let _ = fs::create_dir_all(&dir);
    *cache_dir_slot().lock().unwrap_or_else(|e| e.into_inner()) = Some(dir.clone());
    let _ = fs::remove_file(dir.join("thumb_pack.bin"));
    let _ = fs::remove_file(dir.join("thumb_idx.bin"));
    let pack_path = dir.join("thumb_pack_v2.bin");
    let idx_path = dir.join("thumb_idx_v2.bin");

    let pack_writer = match OpenOptions::new().create(true).append(true).open(&pack_path) {
        Ok(f) => f,
        Err(_) => return,
    };
    let pack_size = pack_writer.metadata().map(|m| m.len()).unwrap_or(0);
    let pack_reader = match File::open(&pack_path) {
        Ok(f) => f,
        Err(_) => return,
    };

    let mut idx_map = HashMap::new();
    if let Ok(idx_bytes) = fs::read(&idx_path) {
        for chunk in idx_bytes.chunks_exact(20) {
            let h = u64::from_le_bytes(chunk[0..8].try_into().unwrap());
            let off = u64::from_le_bytes(chunk[8..16].try_into().unwrap());
            let len = u32::from_le_bytes(chunk[16..20].try_into().unwrap());
            if off + len as u64 <= pack_size && len > 0 {
                idx_map.insert(h, (off, len));
            }
        }
    }

    let idx_writer = match OpenOptions::new().create(true).append(true).open(&idx_path) {
        Ok(f) => f,
        Err(_) => return,
    };

    let tp = ThumbPack {
        index: RwLock::new(idx_map),
        pack_reader,
        #[cfg(not(unix))]
        reader_lock: Mutex::new(()),
        writers: Mutex::new(PackWriters {
            pack_writer,
            idx_writer,
            pack_size,
        }),
    };
    *pack_slot().lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::new(tp));

    let micro_path = dir.join("thumb_micro_v1.bin");
    let micro_idx_path = dir.join("thumb_micro_idx_v1.bin");
    let (Ok(micro_writer), Ok(micro_reader)) = (
        OpenOptions::new().create(true).append(true).open(&micro_path),
        File::open(&micro_path),
    ) else {
        return;
    };
    let micro_size = micro_writer.metadata().map(|m| m.len()).unwrap_or(0);
    let mut micro_map = HashMap::new();
    if let Ok(idx_bytes) = fs::read(&micro_idx_path) {
        for chunk in idx_bytes.chunks_exact(16) {
            let h = u64::from_le_bytes(chunk[0..8].try_into().unwrap());
            let off = u64::from_le_bytes(chunk[8..16].try_into().unwrap());
            if off + MICRO_BYTES as u64 <= micro_size {
                micro_map.insert(h, off);
            }
        }
    }
    let Ok(micro_idx_writer) = OpenOptions::new()
        .create(true)
        .append(true)
        .open(&micro_idx_path)
    else {
        return;
    };
    let mp = MicroPack {
        index: RwLock::new(micro_map),
        pack_reader: micro_reader,
        #[cfg(not(unix))]
        reader_lock: Mutex::new(()),
        writers: Mutex::new(PackWriters {
            pack_writer: micro_writer,
            idx_writer: micro_idx_writer,
            pack_size: micro_size,
        }),
    };
    *micro_slot().lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::new(mp));
}

pub fn thumb_has(key: &str) -> bool {
    let h = fnv1a64(key);
    let Some(tp) = current_pack() else {
        return false;
    };
    let exists = tp
        .index
        .read()
        .unwrap_or_else(|e| e.into_inner())
        .contains_key(&h);
    exists
}

pub fn thumb_get(key: &str) -> Option<Vec<u8>> {
    let h = fnv1a64(key);
    let tp = current_pack()?;
    let (off, len) = {
        let map = tp.index.read().unwrap_or_else(|e| e.into_inner());
        *map.get(&h)?
    };
    let mut buf = vec![0u8; len as usize];
    read_exact_at_file(
        &tp.pack_reader,
        #[cfg(not(unix))]
        &tp.reader_lock,
        &mut buf,
        off,
    )?;
    Some(buf)
}

pub fn micro_get(key: &str) -> Option<Vec<u8>> {
    let h = fnv1a64(key);
    let mp = current_micro()?;
    let off = {
        let map = mp.index.read().unwrap_or_else(|e| e.into_inner());
        *map.get(&h)?
    };
    let mut buf = vec![0u8; MICRO_BYTES];
    read_exact_at_file(
        &mp.pack_reader,
        #[cfg(not(unix))]
        &mp.reader_lock,
        &mut buf,
        off,
    )?;
    Some(buf)
}

pub fn micro_put(key: &str, data: &[u8]) {
    if data.len() != MICRO_BYTES {
        return;
    }
    let h = fnv1a64(key);
    let Some(mp) = current_micro() else {
        return;
    };
    {
        let map = mp.index.read().unwrap_or_else(|e| e.into_inner());
        if map.contains_key(&h) {
            return;
        }
    }
    let mut w = mp.writers.lock().unwrap_or_else(|e| e.into_inner());
    {
        let map = mp.index.read().unwrap_or_else(|e| e.into_inner());
        if map.contains_key(&h) {
            return;
        }
    }
    let off = w.pack_size;
    if w.pack_writer.write_all(data).is_err() {
        return;
    }
    let mut rec = [0u8; 16];
    rec[0..8].copy_from_slice(&h.to_le_bytes());
    rec[8..16].copy_from_slice(&off.to_le_bytes());
    if w.idx_writer.write_all(&rec).is_err() {
        return;
    }
    w.pack_size = off + MICRO_BYTES as u64;
    mp.index
        .write()
        .unwrap_or_else(|e| e.into_inner())
        .insert(h, off);
}

const CACHE_FILES: [&str; 4] = [
    "thumb_pack_v2.bin",
    "thumb_idx_v2.bin",
    "thumb_micro_v1.bin",
    "thumb_micro_idx_v1.bin",
];

pub fn thumb_cache_bytes() -> i64 {
    let dir = cache_dir_slot()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    let Some(dir) = dir else {
        return 0;
    };
    let mut total: u64 = 0;
    for name in CACHE_FILES {
        if let Ok(meta) = fs::metadata(dir.join(name)) {
            total = total.saturating_add(meta.len());
        }
    }
    total as i64
}

pub fn thumb_cache_clear() -> bool {
    let dir = cache_dir_slot()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    let Some(dir) = dir else {
        return false;
    };
    // Drop open file handles before removing files on disk.
    *pack_slot().lock().unwrap_or_else(|e| e.into_inner()) = None;
    *micro_slot().lock().unwrap_or_else(|e| e.into_inner()) = None;
    for name in CACHE_FILES {
        let _ = fs::remove_file(dir.join(name));
    }
    thumb_init(&dir.to_string_lossy());
    true
}

pub fn thumb_put(key: &str, data: &[u8]) {
    if data.is_empty() {
        return;
    }
    let h = fnv1a64(key);
    let Some(tp) = current_pack() else {
        return;
    };
    {
        let map = tp.index.read().unwrap_or_else(|e| e.into_inner());
        if map.contains_key(&h) {
            return;
        }
    }
    let mut w = tp.writers.lock().unwrap_or_else(|e| e.into_inner());
    {
        let map = tp.index.read().unwrap_or_else(|e| e.into_inner());
        if map.contains_key(&h) {
            return;
        }
    }
    let off = w.pack_size;
    let len = data.len() as u32;
    if w.pack_writer.write_all(data).is_err() {
        return;
    }
    let mut rec = [0u8; 20];
    rec[0..8].copy_from_slice(&h.to_le_bytes());
    rec[8..16].copy_from_slice(&off.to_le_bytes());
    rec[16..20].copy_from_slice(&len.to_le_bytes());
    if w.idx_writer.write_all(&rec).is_err() {
        return;
    }
    w.pack_size = off + data.len() as u64;
    tp.index
        .write()
        .unwrap_or_else(|e| e.into_inner())
        .insert(h, (off, len));
}

pub fn extract_exif_thumb(path: &str) -> Option<Vec<u8>> {
    let mut f = File::open(path).ok()?;
    let mut buf = vec![0u8; 65536];
    let n = f.read(&mut buf).ok()?;
    let data = &buf[..n];
    if data.len() < 12 || data[0] != 0xFF || data[1] != 0xD8 {
        return None;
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
            if let Some(thumb) = parse_ifd1_thumb(tiff) {
                return Some(thumb);
            }
        }
        i += 2 + seg_len;
    }
    None
}

fn parse_ifd1_thumb(tiff: &[u8]) -> Option<Vec<u8>> {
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
    let ifd0_cnt = r16(ifd0)? as usize;
    let next_ifd_off = ifd0 + 2 + ifd0_cnt * 12;
    let ifd1 = r32(next_ifd_off)? as usize;
    if ifd1 == 0 {
        return None;
    }
    let ifd1_cnt = r16(ifd1)? as usize;
    let mut thumb_off: Option<usize> = None;
    let mut thumb_len: Option<usize> = None;
    for idx in 0..ifd1_cnt {
        let entry = ifd1 + 2 + idx * 12;
        let tag = r16(entry)?;
        if tag == 0x0201 {
            thumb_off = Some(r32(entry + 8)? as usize);
        } else if tag == 0x0202 {
            thumb_len = Some(r32(entry + 8)? as usize);
        }
    }
    let off = thumb_off?;
    let len = thumb_len?;
    if len < 64 || off + len > tiff.len() {
        return None;
    }
    let slice = &tiff[off..off + len];
    if slice[0] == 0xFF && slice[1] == 0xD8 {
        Some(slice.to_vec())
    } else {
        None
    }
}

pub fn thumb_warm_cancel() {
    WARM_CANCEL.store(true, Ordering::Relaxed);
}

fn encode_thumb_jpeg(path: &str, max_dim: u32) -> Option<Vec<u8>> {
    if let Some(exif) = extract_exif_thumb(path) {
        return Some(exif);
    }
    let reader = image::ImageReader::open(path).ok()?.with_guessed_format().ok()?;
    let img = reader.decode().ok()?;
    let resized = if max_dim > 0 && (img.width() > max_dim || img.height() > max_dim) {
        img.resize(max_dim, max_dim, image::imageops::FilterType::Triangle)
    } else {
        img
    };
    let mut out = Vec::with_capacity(8192);
    let mut cur = std::io::Cursor::new(&mut out);
    let mut enc = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut cur, 82);
    enc.encode_image(&resized.to_rgb8()).ok()?;
    Some(out)
}

pub fn thumb_warm_batch(items_sep: &str, max_dim: u32) -> i32 {
    WARM_CANCEL.store(false, Ordering::Relaxed);
    let mut todo: Vec<(String, String)> = Vec::new();
    for line in items_sep.split(S2) {
        if line.is_empty() {
            continue;
        }
        let mut it = line.split(S1);
        let Some(k_raw) = it.next() else { continue };
        let Some(p_raw) = it.next() else { continue };
        let key = unesc(k_raw);
        let path = unesc(p_raw);
        if !key.is_empty() && !path.is_empty() && !thumb_has(&key) {
            todo.push((key, path));
        }
    }
    if todo.is_empty() {
        return 0;
    }
    let n_threads = 4usize.min(todo.len());
    let chunk_size = (todo.len() + n_threads - 1) / n_threads;
    let added = std::sync::atomic::AtomicI32::new(0);
    std::thread::scope(|s| {
        for chunk in todo.chunks(chunk_size) {
            let added_ref = &added;
            s.spawn(move || {
                for (key, path) in chunk {
                    if WARM_CANCEL.load(Ordering::Relaxed) {
                        break;
                    }
                    if let Some(jpeg) = encode_thumb_jpeg(path, max_dim) {
                        thumb_put(key, &jpeg);
                        added_ref.fetch_add(1, Ordering::Relaxed);
                    }
                }
            });
        }
    });
    added.load(Ordering::Relaxed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    static TEST_LOCK: Mutex<()> = Mutex::new(());

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("fmcore_thumb_{tag}_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn thumb_pack_put_get_and_reload() {
        let _g = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let root = temp_dir("pack");
        thumb_init(&root.to_string_lossy());
        thumb_put("k1", b"\xFF\xD8hello\xFF\xD9");
        thumb_put("k2", b"\xFF\xD8world\xFF\xD9");
        assert_eq!(thumb_get("k1").unwrap(), b"\xFF\xD8hello\xFF\xD9");
        assert_eq!(thumb_get("k2").unwrap(), b"\xFF\xD8world\xFF\xD9");
        assert!(thumb_get("missing").is_none());

        // Reload index from disk
        thumb_init(&root.to_string_lossy());
        assert_eq!(thumb_get("k1").unwrap(), b"\xFF\xD8hello\xFF\xD9");
        assert_eq!(thumb_get("k2").unwrap(), b"\xFF\xD8world\xFF\xD9");
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn thumb_warm_batch_builds_pack() {
        let _g = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let root = temp_dir("warm");
        thumb_init(&root.to_string_lossy());
        let p = root.join("sample.png");
        let img = image::RgbaImage::from_fn(120, 80, |_, _| image::Rgba([10, 200, 30, 255]));
        image::DynamicImage::ImageRgba8(img).save(&p).unwrap();

        let batch = format!("warm_k1{S1}{}{S2}", p.to_string_lossy());
        let added = thumb_warm_batch(&batch, 112);
        assert_eq!(added, 1);
        let got = thumb_get("warm_k1").unwrap();
        assert!(got.starts_with(&[0xFF, 0xD8]));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn micro_pack_and_clear_test() {
        let _g = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let root = temp_dir("micro");
        thumb_init(&root.to_string_lossy());
        let raw = vec![0xABu8; MICRO_BYTES];
        micro_put("mk1", &raw);
        micro_put("bad", &[1, 2, 3]);
        assert_eq!(micro_get("mk1").unwrap(), raw);
        assert!(micro_get("bad").is_none());
        assert!(thumb_cache_bytes() >= MICRO_BYTES as i64 + 16);

        // Reload from disk preserves micro pack
        thumb_init(&root.to_string_lossy());
        assert_eq!(micro_get("mk1").unwrap(), raw);

        // Clear removes all cached data and resets size to 0
        assert!(thumb_cache_clear());
        assert!(micro_get("mk1").is_none());
        assert_eq!(thumb_cache_bytes(), 0);
        let _ = fs::remove_dir_all(&root);
    }
}
