use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};

use crate::enc::{unesc, S1, S2};

const ULTRA_DIM: usize = 32;
pub const ULTRA_BYTES: usize = ULTRA_DIM * ULTRA_DIM * 2; // 2,048 bytes (32x32 RGB_565)
const ULTRA_SLOTS_PER_SEG: usize = 8192; // 16 MB per segment

const MICRO_DIM: usize = 64;
pub const MICRO_BYTES: usize = MICRO_DIM * MICRO_DIM * 2; // 8,192 bytes (64x64 RGB_565)
const MICRO_SLOTS_PER_SEG: usize = 2048; // 16 MB per segment

const MAX_SEGS: usize = 64;
const INDEX_CAP: usize = 1 << 19; // 524,288 entries
const INDEX_MASK: usize = INDEX_CAP - 1;
const MAX_INDEX_ITEMS: usize = (INDEX_CAP * 3) / 4; // 75% load factor cap
const IDX_FLUSH_BATCH: usize = 32;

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

#[inline]
fn norm_hash(h: u64) -> u64 {
    if h == 0 {
        1
    } else {
        h
    }
}

struct FlatIndex {
    keys: Box<[AtomicU64]>,
    vals: Box<[AtomicU64]>,
}

impl FlatIndex {
    fn new() -> Self {
        let mut keys = Vec::with_capacity(INDEX_CAP);
        let mut vals = Vec::with_capacity(INDEX_CAP);
        for _ in 0..INDEX_CAP {
            keys.push(AtomicU64::new(0));
            vals.push(AtomicU64::new(0));
        }
        Self {
            keys: keys.into_boxed_slice(),
            vals: vals.into_boxed_slice(),
        }
    }

    #[inline]
    fn get(&self, h: u64) -> Option<(usize, usize)> {
        let k = norm_hash(h);
        let mut pos = (k as usize) & INDEX_MASK;
        for _ in 0..INDEX_CAP {
            let cur = self.keys[pos].load(Ordering::Acquire);
            if cur == 0 {
                return None;
            }
            if cur == k {
                let v = self.vals[pos].load(Ordering::Acquire);
                return Some(((v >> 32) as usize, (v & 0xFFFF_FFFF) as usize));
            }
            pos = (pos + 1) & INDEX_MASK;
        }
        None
    }

    fn insert(&self, h: u64, seg_id: usize, slot_idx: usize) -> bool {
        let k = norm_hash(h);
        let packed = ((seg_id as u64) << 32) | (slot_idx as u64);
        let mut pos = (k as usize) & INDEX_MASK;
        for _ in 0..INDEX_CAP {
            let cur = self.keys[pos].load(Ordering::Relaxed);
            if cur == 0 {
                self.vals[pos].store(packed, Ordering::Release);
                self.keys[pos].store(k, Ordering::Release);
                return true;
            }
            if cur == k {
                return false;
            }
            pos = (pos + 1) & INDEX_MASK;
        }
        false
    }

    #[inline]
    fn contains(&self, h: u64) -> bool {
        self.get(h).is_some()
    }
}

#[cfg(unix)]
struct MmapSegment {
    ptr: *mut u8,
    len: usize,
}

#[cfg(unix)]
unsafe impl Send for MmapSegment {}
#[cfg(unix)]
unsafe impl Sync for MmapSegment {}

#[cfg(unix)]
impl Drop for MmapSegment {
    fn drop(&mut self) {
        if !self.ptr.is_null() && self.len > 0 {
            unsafe {
                libc::munmap(self.ptr as *mut libc::c_void, self.len);
            }
        }
    }
}

#[cfg(unix)]
impl MmapSegment {
    fn open(path: &Path, seg_bytes: usize) -> std::io::Result<Self> {
        use std::os::unix::io::AsRawFd;
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .open(path)?;
        let cur_len = file.metadata()?.len();
        if cur_len < seg_bytes as u64 {
            file.set_len(seg_bytes as u64)?;
        }
        let ptr = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                seg_bytes,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED,
                file.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED {
            return Err(std::io::Error::last_os_error());
        }
        Ok(Self {
            ptr: ptr as *mut u8,
            len: seg_bytes,
        })
    }

    #[inline]
    fn slot_slice(&self, slot_idx: usize, item_bytes: usize) -> &[u8] {
        let off = slot_idx * item_bytes;
        unsafe { std::slice::from_raw_parts(self.ptr.add(off), item_bytes) }
    }

    #[inline]
    fn write_slot(&self, slot_idx: usize, item_bytes: usize, data: &[u8]) {
        let off = slot_idx * item_bytes;
        unsafe {
            std::ptr::copy_nonoverlapping(data.as_ptr(), self.ptr.add(off), item_bytes);
        }
    }
}

#[cfg(not(unix))]
struct MmapSegment {
    buf: Vec<u8>,
}

#[cfg(not(unix))]
impl MmapSegment {
    fn open(path: &Path, seg_bytes: usize) -> std::io::Result<Self> {
        let mut buf = vec![0u8; seg_bytes];
        if let Ok(mut f) = File::open(path) {
            let _ = f.read(&mut buf);
        }
        Ok(Self { buf })
    }

    #[inline]
    fn slot_slice(&self, slot_idx: usize, item_bytes: usize) -> &[u8] {
        let off = slot_idx * item_bytes;
        &self.buf[off..off + item_bytes]
    }

    #[inline]
    fn write_slot(&self, _slot_idx: usize, _item_bytes: usize, _data: &[u8]) {}
}

struct SegWriter {
    next_seg: usize,
    next_slot: usize,
    used_slots: usize,
    idx_writer: File,
    pending_idx: Vec<u8>,
    pending_count: usize,
}

struct SegmentedMmapPack {
    dir: PathBuf,
    prefix: &'static str,
    idx_name: &'static str,
    item_bytes: usize,
    slots_per_seg: usize,
    index: FlatIndex,
    segments: Vec<OnceLock<MmapSegment>>,
    writer: Mutex<SegWriter>,
}

impl SegmentedMmapPack {
    fn seg_path(dir: &Path, prefix: &str, seg_id: usize) -> PathBuf {
        dir.join(format!("{prefix}_{seg_id:04}.bin"))
    }

    fn open(
        dir: &Path,
        prefix: &'static str,
        idx_name: &'static str,
        item_bytes: usize,
        slots_per_seg: usize,
    ) -> Option<Self> {
        let index = FlatIndex::new();
        let idx_path = dir.join(idx_name);
        let mut max_seg_seen: Option<usize> = None;
        let mut max_slot_in_max_seg = 0usize;
        let mut used_slots = 0usize;

        let mut seg_exists: [Option<bool>; MAX_SEGS] = [None; MAX_SEGS];

        if let Ok(idx_bytes) = fs::read(&idx_path) {
            for chunk in idx_bytes.chunks_exact(16) {
                let h = u64::from_le_bytes(chunk[0..8].try_into().unwrap());
                let packed = u64::from_le_bytes(chunk[8..16].try_into().unwrap());
                let seg_id = (packed >> 32) as usize;
                let slot_idx = (packed & 0xFFFF_FFFF) as usize;
                if seg_id < MAX_SEGS && slot_idx < slots_per_seg {
                    let exists = *seg_exists[seg_id]
                        .get_or_insert_with(|| Self::seg_path(dir, prefix, seg_id).exists());
                    if exists {
                        if index.insert(h, seg_id, slot_idx) {
                            used_slots += 1;
                        }
                        match max_seg_seen {
                            None => {
                                max_seg_seen = Some(seg_id);
                                max_slot_in_max_seg = slot_idx;
                            }
                            Some(ms) if seg_id > ms => {
                                max_seg_seen = Some(seg_id);
                                max_slot_in_max_seg = slot_idx;
                            }
                            Some(ms) if seg_id == ms && slot_idx > max_slot_in_max_seg => {
                                max_slot_in_max_seg = slot_idx;
                            }
                            _ => {}
                        }
                    }
                }
            }
        }

        let mut segments = Vec::with_capacity(MAX_SEGS);
        for _ in 0..MAX_SEGS {
            segments.push(OnceLock::new());
        }
        let seg_bytes = item_bytes * slots_per_seg;
        if let Some(ms) = max_seg_seen {
            for s in 0..=ms {
                if seg_exists[s] == Some(true) {
                    let p = Self::seg_path(dir, prefix, s);
                    if let Ok(seg) = MmapSegment::open(&p, seg_bytes) {
                        let _ = segments[s].set(seg);
                    }
                }
            }
        }

        let (next_seg, next_slot) = match max_seg_seen {
            None => (0, 0),
            Some(ms) => {
                if max_slot_in_max_seg + 1 >= slots_per_seg {
                    (ms + 1, 0)
                } else {
                    (ms, max_slot_in_max_seg + 1)
                }
            }
        };

        let idx_writer = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&idx_path)
            .ok()?;

        Some(Self {
            dir: dir.to_path_buf(),
            prefix,
            idx_name,
            item_bytes,
            slots_per_seg,
            index,
            segments,
            writer: Mutex::new(SegWriter {
                next_seg,
                next_slot,
                used_slots,
                idx_writer,
                pending_idx: Vec::with_capacity(IDX_FLUSH_BATCH * 16),
                pending_count: 0,
            }),
        })
    }

    #[inline]
    fn get_slice(&self, h: u64) -> Option<&[u8]> {
        let (seg_id, slot_idx) = self.index.get(h)?;
        let seg = self.segments.get(seg_id)?.get()?;
        Some(seg.slot_slice(slot_idx, self.item_bytes))
    }

    fn put_hash(&self, h: u64, data: &[u8]) -> bool {
        if data.len() != self.item_bytes {
            return false;
        }
        if self.index.contains(h) {
            return true;
        }
        let mut w = self.writer.lock().unwrap_or_else(|e| e.into_inner());
        if self.index.contains(h) {
            return true;
        }
        if w.next_seg >= MAX_SEGS || w.used_slots >= MAX_INDEX_ITEMS {
            return false;
        }
        let seg_id = w.next_seg;
        let slot_idx = w.next_slot;
        let seg_bytes = self.item_bytes * self.slots_per_seg;
        if self.segments[seg_id].get().is_none() {
            let p = Self::seg_path(&self.dir, self.prefix, seg_id);
            match MmapSegment::open(&p, seg_bytes) {
                Ok(seg) => {
                    let _ = self.segments[seg_id].set(seg);
                }
                Err(_) => return false,
            }
        }
        let Some(seg) = self.segments[seg_id].get() else {
            return false;
        };
        seg.write_slot(slot_idx, self.item_bytes, data);
        if self.index.insert(h, seg_id, slot_idx) {
            w.used_slots += 1;
            let k = norm_hash(h);
            let packed = ((seg_id as u64) << 32) | (slot_idx as u64);
            w.pending_idx.extend_from_slice(&k.to_le_bytes());
            w.pending_idx.extend_from_slice(&packed.to_le_bytes());
            w.pending_count += 1;
            if w.pending_count >= IDX_FLUSH_BATCH {
                Self::flush_writer(&mut w);
            }
        }
        w.next_slot += 1;
        if w.next_slot >= self.slots_per_seg {
            w.next_slot = 0;
            w.next_seg += 1;
        }
        true
    }

    fn flush_writer(w: &mut SegWriter) {
        if !w.pending_idx.is_empty() {
            if w.idx_writer.write_all(&w.pending_idx).is_ok() {
                let _ = w.idx_writer.flush();
                w.pending_idx.clear();
                w.pending_count = 0;
            }
        }
    }

    fn flush(&self) {
        let mut w = self.writer.lock().unwrap_or_else(|e| e.into_inner());
        Self::flush_writer(&mut w);
    }

    fn used_bytes(&self) -> u64 {
        let w = self.writer.lock().unwrap_or_else(|e| e.into_inner());
        let data_bytes = (w.used_slots as u64) * (self.item_bytes as u64);
        let idx_disk = fs::metadata(self.dir.join(self.idx_name))
            .map(|m| m.len())
            .unwrap_or(0);
        data_bytes + idx_disk + (w.pending_idx.len() as u64)
    }
}

impl Drop for SegmentedMmapPack {
    fn drop(&mut self) {
        self.flush();
    }
}

static CACHE_DIR: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();
static PACK: OnceLock<Mutex<Option<Arc<ThumbPack>>>> = OnceLock::new();
static ULTRA_PACK: OnceLock<RwLock<Option<Arc<SegmentedMmapPack>>>> = OnceLock::new();
static MICRO_PACK: OnceLock<RwLock<Option<Arc<SegmentedMmapPack>>>> = OnceLock::new();
static WARM_CANCEL: AtomicBool = AtomicBool::new(false);
static WARM_PAUSED: AtomicBool = AtomicBool::new(false);
static WARM_GENERATION: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

pub fn thumb_set_warm_paused(paused: bool) {
    WARM_PAUSED.store(paused, Ordering::Relaxed);
}

fn cache_dir_slot() -> &'static Mutex<Option<PathBuf>> {
    CACHE_DIR.get_or_init(|| Mutex::new(None))
}

fn pack_slot() -> &'static Mutex<Option<Arc<ThumbPack>>> {
    PACK.get_or_init(|| Mutex::new(None))
}

fn ultra_slot() -> &'static RwLock<Option<Arc<SegmentedMmapPack>>> {
    ULTRA_PACK.get_or_init(|| RwLock::new(None))
}

fn micro_slot() -> &'static RwLock<Option<Arc<SegmentedMmapPack>>> {
    MICRO_PACK.get_or_init(|| RwLock::new(None))
}

fn current_pack() -> Option<Arc<ThumbPack>> {
    pack_slot().lock().unwrap_or_else(|e| e.into_inner()).clone()
}

fn current_ultra() -> Option<Arc<SegmentedMmapPack>> {
    ultra_slot().read().unwrap_or_else(|e| e.into_inner()).clone()
}

fn current_micro() -> Option<Arc<SegmentedMmapPack>> {
    micro_slot().read().unwrap_or_else(|e| e.into_inner()).clone()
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
    thumb_flush();
    let dir = PathBuf::from(cache_dir);
    let _ = fs::create_dir_all(&dir);
    *cache_dir_slot().lock().unwrap_or_else(|e| e.into_inner()) = Some(dir.clone());
    let _ = fs::remove_file(dir.join("thumb_pack.bin"));
    let _ = fs::remove_file(dir.join("thumb_idx.bin"));
    let _ = fs::remove_file(dir.join("thumb_micro_v1.bin"));
    let _ = fs::remove_file(dir.join("thumb_micro_idx_v1.bin"));
    if dir.join("ultra_idx_v1.bin").exists() || dir.join("micro_idx_v1.bin").exists() {
        let _ = fs::remove_file(dir.join("ultra_idx_v1.bin"));
        let _ = fs::remove_file(dir.join("micro_idx_v1.bin"));
        for seg_id in 0..MAX_SEGS {
            let _ = fs::remove_file(SegmentedMmapPack::seg_path(&dir, "ultra_seg", seg_id));
            let _ = fs::remove_file(SegmentedMmapPack::seg_path(&dir, "micro_seg", seg_id));
        }
    }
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

    let up = SegmentedMmapPack::open(
        &dir,
        "ultra2_seg",
        "ultra_idx_v2.bin",
        ULTRA_BYTES,
        ULTRA_SLOTS_PER_SEG,
    )
    .map(Arc::new);
    *ultra_slot().write().unwrap_or_else(|e| e.into_inner()) = up;

    let mp = SegmentedMmapPack::open(
        &dir,
        "micro2_seg",
        "micro_idx_v2.bin",
        MICRO_BYTES,
        MICRO_SLOTS_PER_SEG,
    )
    .map(Arc::new);
    *micro_slot().write().unwrap_or_else(|e| e.into_inner()) = mp;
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
    let mp = current_micro()?;
    let slice = mp.get_slice(fnv1a64(key))?;
    Some(slice.to_vec())
}

pub fn micro_put(key: &str, data: &[u8]) {
    micro_put_hash(fnv1a64(key), data);
}

pub fn ultra_put_hash(hash: u64, data: &[u8]) -> bool {
    current_ultra().map(|up| up.put_hash(hash, data)).unwrap_or(false)
}

pub fn thumb_cache_flags(hash: u64) -> i32 {
    let mut flags = 0;
    if current_ultra()
        .map(|up| up.index.contains(hash))
        .unwrap_or(false)
    {
        flags |= 1;
    }
    if current_micro()
        .map(|mp| mp.index.contains(hash))
        .unwrap_or(false)
    {
        flags |= 2;
    }
    flags
}

pub fn ultra_has_hash(hash: u64) -> bool {
    (thumb_cache_flags(hash) & 1) != 0
}

pub fn micro_put_hash(hash: u64, data: &[u8]) -> bool {
    current_micro().map(|mp| mp.put_hash(hash, data)).unwrap_or(false)
}

pub fn thumb_flush() {
    if let Some(up) = current_ultra() {
        up.flush();
    }
    if let Some(mp) = current_micro() {
        mp.flush();
    }
}

pub fn micro_get_into_slice(hash: u64, dst_pixels: &mut [u8], dst_stride: usize) -> bool {
    let Some(mp) = current_micro() else {
        return false;
    };
    let Some(src) = mp.get_slice(hash) else {
        return false;
    };
    let row_bytes = MICRO_DIM * 2;
    if dst_stride < row_bytes || dst_pixels.len() < (MICRO_DIM - 1) * dst_stride + row_bytes {
        return false;
    }
    for r in 0..MICRO_DIM {
        let s_off = r * row_bytes;
        let d_off = r * dst_stride;
        dst_pixels[d_off..d_off + row_bytes].copy_from_slice(&src[s_off..s_off + row_bytes]);
    }
    true
}

pub fn fill_atlas_bytes(
    tile_dim: usize,
    hashes: &[u64],
    dst_slots: &[i32],
    dst_pixels: &mut [u8],
    dst_stride: usize,
    atlas_cols: usize,
    out_hit_mask: &mut [u8],
) -> i32 {
    if atlas_cols == 0 || (tile_dim != ULTRA_DIM && tile_dim != MICRO_DIM) {
        return 0;
    }
    let pack = if tile_dim == ULTRA_DIM {
        current_ultra()
    } else {
        current_micro()
    };
    let Some(pack) = pack else {
        for m in out_hit_mask.iter_mut() {
            *m = 0;
        }
        return 0;
    };
    let row_bytes = tile_dim * 2;
    let n = hashes.len().min(dst_slots.len()).min(out_hit_mask.len());
    let mut hits = 0i32;
    for i in 0..n {
        let slot = dst_slots[i];
        if slot < 0 {
            out_hit_mask[i] = 0;
            continue;
        }
        let slot = slot as usize;
        let Some(src) = pack.get_slice(hashes[i]) else {
            out_hit_mask[i] = 0;
            continue;
        };
        let Some(dx_bytes) = (slot % atlas_cols).checked_mul(row_bytes) else {
            out_hit_mask[i] = 0;
            continue;
        };
        let Some(dy) = (slot / atlas_cols).checked_mul(tile_dim) else {
            out_hit_mask[i] = 0;
            continue;
        };
        let Some(row_end) = dx_bytes.checked_add(row_bytes) else {
            out_hit_mask[i] = 0;
            continue;
        };
        let Some(last_row_off) = dy.checked_add(tile_dim - 1).and_then(|r| r.checked_mul(dst_stride)) else {
            out_hit_mask[i] = 0;
            continue;
        };
        let Some(max_off) = last_row_off.checked_add(row_end) else {
            out_hit_mask[i] = 0;
            continue;
        };
        if dst_stride < row_end || max_off > dst_pixels.len() {
            out_hit_mask[i] = 0;
            continue;
        }
        for r in 0..tile_dim {
            let s_off = r * row_bytes;
            let d_off = (dy + r) * dst_stride + dx_bytes;
            unsafe {
                std::ptr::copy_nonoverlapping(
                    src.as_ptr().add(s_off),
                    dst_pixels.as_mut_ptr().add(d_off),
                    row_bytes,
                );
            }
        }
        out_hit_mask[i] = 1;
        hits += 1;
    }
    hits
}

pub fn fill_direct_buffer_bytes(
    tile_dim: usize,
    hashes: &[u64],
    dst_buf: &mut [u8],
    out_hit_mask: &mut [u8],
) -> i32 {
    if tile_dim != ULTRA_DIM && tile_dim != MICRO_DIM {
        return 0;
    }
    let item_bytes = tile_dim * tile_dim * 2;
    let pack = if tile_dim == ULTRA_DIM {
        current_ultra()
    } else {
        current_micro()
    };
    let n = hashes
        .len()
        .min(out_hit_mask.len())
        .min(dst_buf.len() / item_bytes);
    let Some(pack) = pack else {
        for m in out_hit_mask.iter_mut().take(n) {
            *m = 0;
        }
        return 0;
    };
    let mut hits = 0i32;
    for i in 0..n {
        let Some(src) = pack.get_slice(hashes[i]) else {
            out_hit_mask[i] = 0;
            continue;
        };
        let d_off = i * item_bytes;
        dst_buf[d_off..d_off + item_bytes].copy_from_slice(src);
        out_hit_mask[i] = 1;
        hits += 1;
    }
    hits
}

const CACHE_FILES: [&str; 4] = [
    "thumb_pack_v2.bin",
    "thumb_idx_v2.bin",
    "ultra_idx_v2.bin",
    "micro_idx_v2.bin",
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
    for name in ["thumb_pack_v2.bin", "thumb_idx_v2.bin"] {
        if let Ok(meta) = fs::metadata(dir.join(name)) {
            total = total.saturating_add(meta.len());
        }
    }
    if let Some(up) = current_ultra() {
        total = total.saturating_add(up.used_bytes());
    }
    if let Some(mp) = current_micro() {
        total = total.saturating_add(mp.used_bytes());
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
    // Drop open file handles and unmap segments before removing files on disk.
    *pack_slot().lock().unwrap_or_else(|e| e.into_inner()) = None;
    *ultra_slot().write().unwrap_or_else(|e| e.into_inner()) = None;
    *micro_slot().write().unwrap_or_else(|e| e.into_inner()) = None;
    for name in CACHE_FILES {
        let _ = fs::remove_file(dir.join(name));
    }
    for seg_id in 0..MAX_SEGS {
        let _ = fs::remove_file(SegmentedMmapPack::seg_path(&dir, "ultra2_seg", seg_id));
        let _ = fs::remove_file(SegmentedMmapPack::seg_path(&dir, "micro2_seg", seg_id));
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
    w.pack_size = off + data.len() as u64;
    let mut rec = [0u8; 20];
    rec[0..8].copy_from_slice(&h.to_le_bytes());
    rec[8..16].copy_from_slice(&off.to_le_bytes());
    rec[16..20].copy_from_slice(&len.to_le_bytes());
    if w.idx_writer.write_all(&rec).is_err() {
        return;
    }
    tp.index
        .write()
        .unwrap_or_else(|e| e.into_inner())
        .insert(h, (off, len));
}

pub fn extract_exif_thumb(path: &str) -> Option<Vec<u8>> {
    let mut buf = [0u8; 65536];
    extract_exif_thumb_and_ori_with_buf(path, &mut buf).map(|(t, _)| t)
}

fn parse_ifd0_orientation(tiff: &[u8]) -> u16 {
    if tiff.len() < 8 {
        return 1;
    }
    let le = match &tiff[0..2] {
        b"II" => true,
        b"MM" => false,
        _ => return 1,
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
    let Some(ifd0) = r32(4).map(|v| v as usize) else { return 1 };
    let Some(cnt) = r16(ifd0).map(|v| v as usize) else { return 1 };
    for idx in 0..cnt {
        let Some(entry) = ifd0.checked_add(2).and_then(|b| b.checked_add(idx * 12)) else { break };
        if r16(entry) == Some(0x0112) {
            return r16(entry + 8).unwrap_or(1);
        }
    }
    1
}

fn extract_exif_thumb_and_ori_with_buf(path: &str, buf: &mut [u8]) -> Option<(Vec<u8>, u16)> {
    let mut f = File::open(path).ok()?;
    let n = f.read(buf).ok()?;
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
                let ori = parse_ifd0_orientation(tiff);
                return Some((thumb, ori));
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
    let next_ifd_off = ifd0.checked_add(2)?.checked_add(ifd0_cnt.checked_mul(12)?)?;
    let ifd1 = r32(next_ifd_off)? as usize;
    if ifd1 == 0 {
        return None;
    }
    let ifd1_cnt = r16(ifd1)? as usize;
    let mut thumb_off: Option<usize> = None;
    let mut thumb_len: Option<usize> = None;
    for idx in 0..ifd1_cnt {
        let entry = ifd1.checked_add(2)?.checked_add(idx.checked_mul(12)?)?;
        let tag = r16(entry)?;
        if tag == 0x0201 {
            thumb_off = Some(r32(entry.checked_add(8)?)? as usize);
        } else if tag == 0x0202 {
            thumb_len = Some(r32(entry.checked_add(8)?)? as usize);
        }
    }
    let off = thumb_off?;
    let len = thumb_len?;
    let end = off.checked_add(len)?;
    if len < 64 || end > tiff.len() {
        return None;
    }
    let slice = &tiff[off..end];
    if slice[0] == 0xFF && slice[1] == 0xD8 {
        Some(slice.to_vec())
    } else {
        None
    }
}

pub fn thumb_warm_generation() -> u64 {
    WARM_GENERATION.load(Ordering::Acquire)
}

pub fn thumb_warm_cancel() {
    WARM_CANCEL.store(true, Ordering::Relaxed);
    WARM_GENERATION.fetch_add(1, Ordering::AcqRel);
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

fn dyn_to_rgb565_le(img: &image::DynamicImage, dim: u32) -> Vec<u8> {
    let resized = img.resize_to_fill(dim, dim, image::imageops::FilterType::Triangle);
    let rgb = resized.to_rgb8();
    let mut out = Vec::with_capacity((dim * dim * 2) as usize);
    for px in rgb.pixels() {
        let r = (px[0] as u16) >> 3;
        let g = (px[1] as u16) >> 2;
        let b = (px[2] as u16) >> 3;
        let v = (r << 11) | (g << 5) | b;
        out.extend_from_slice(&v.to_le_bytes());
    }
    out
}

pub fn thumb_warm_exif_batch(items: &str) -> i32 {
    let gen = WARM_GENERATION.load(Ordering::Acquire);
    thumb_warm_exif_batch_gen(items, gen)
}

pub fn thumb_warm_exif_batch_gen(items: &str, expected_gen: u64) -> i32 {
    if expected_gen != WARM_GENERATION.load(Ordering::Acquire) {
        return 0;
    }
    let up = current_ultra();
    let mp = current_micro();
    let mut added: i32 = 0;
    let mut scratch = [0u8; 65536];
    for entry in items.split(S2) {
        if entry.is_empty() {
            continue;
        }
        while WARM_PAUSED.load(Ordering::Relaxed)
            && WARM_GENERATION.load(Ordering::Acquire) == expected_gen
        {
            std::thread::sleep(std::time::Duration::from_millis(60));
        }
        if WARM_GENERATION.load(Ordering::Acquire) != expected_gen {
            break;
        }
        let mut it = entry.splitn(2, S1);
        let Some(h_str) = it.next() else { continue };
        let Some(path) = it.next() else { continue };
        let Ok(h_i64) = h_str.parse::<i64>() else {
            continue;
        };
        let h = h_i64 as u64;
        let has_u = up.as_ref().map(|p| p.index.contains(h)).unwrap_or(false);
        let has_m = mp.as_ref().map(|p| p.index.contains(h)).unwrap_or(false);
        if has_u && has_m {
            continue;
        }
        let Some((exif, ori)) = extract_exif_thumb_and_ori_with_buf(path, &mut scratch) else {
            continue;
        };
        let Ok(mut img) = image::load_from_memory(&exif) else {
            continue;
        };
        if ori != 1 {
            img = crate::img::apply_orientation(img, ori);
        }
        let ok_m = if has_m {
            true
        } else {
            let m64 = dyn_to_rgb565_le(&img, MICRO_DIM as u32);
            micro_put_hash(h, &m64)
        };
        let ok_u = if has_u {
            true
        } else {
            let u32_raw = dyn_to_rgb565_le(&img, ULTRA_DIM as u32);
            ultra_put_hash(h, &u32_raw)
        };
        if ok_m && ok_u {
            added += 1;
        }
    }
    thumb_flush();
    added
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

    #[test]
    fn ultra_and_micro_mmap_atlas_test() {
        let _g = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let root = temp_dir("atlas");
        thumb_init(&root.to_string_lossy());

        let u_raw = vec![0x33u8; ULTRA_BYTES];
        let m_raw = vec![0x77u8; MICRO_BYTES];
        let h1 = fnv1a64("item_1");
        let h2 = fnv1a64("item_2");
        ultra_put_hash(h1, &u_raw);
        micro_put_hash(h1, &m_raw);
        thumb_flush();

        let mut atlas_u = vec![0u8; 512 * 512 * 2];
        let mut mask = [0u8; 2];
        let hits = fill_atlas_bytes(
            ULTRA_DIM,
            &[h1, h2],
            &[17, 18],
            &mut atlas_u,
            512 * 2,
            16,
            &mut mask,
        );
        assert_eq!(hits, 1);
        assert_eq!(mask, [1, 0]);
        // Slot 17 is col 1, row 1 -> y=32, x=32px (64 bytes)
        let off = 32 * (512 * 2) + 32 * 2;
        assert_eq!(&atlas_u[off..off + 64], &u_raw[0..64]);

        // Reload from disk preserves flushed index and mmap data
        thumb_init(&root.to_string_lossy());
        let mut atlas_m = vec![0u8; 1024 * 1024 * 2];
        let hits_m = fill_atlas_bytes(
            MICRO_DIM,
            &[h1, h2],
            &[1, 2],
            &mut atlas_m,
            1024 * 2,
            16,
            &mut mask,
        );
        assert_eq!(hits_m, 1);
        assert_eq!(mask, [1, 0]);

        let mut single_dst = vec![0u8; MICRO_BYTES];
        assert!(micro_get_into_slice(h1, &mut single_dst, MICRO_DIM * 2));
        assert_eq!(single_dst, m_raw);

        assert!(thumb_cache_clear());
        assert_eq!(thumb_cache_bytes(), 0);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn direct_buffer_and_exif_warm_test() {
        let _g = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let root = temp_dir("direct");
        thumb_init(&root.to_string_lossy());
        thumb_set_warm_paused(false);

        let u_raw = vec![0x55u8; ULTRA_BYTES];
        let h1 = fnv1a64("d1");
        let h2 = fnv1a64("d2");
        ultra_put_hash(h1, &u_raw);
        thumb_flush();

        let mut dbuf = vec![0u8; ULTRA_BYTES * 2];
        let mut mask = [0u8; 2];
        let hits = fill_direct_buffer_bytes(ULTRA_DIM, &[h1, h2], &mut dbuf, &mut mask);
        assert_eq!(hits, 1);
        assert_eq!(mask, [1, 0]);
        assert_eq!(&dbuf[0..ULTRA_BYTES], &u_raw[..]);

        assert!(thumb_cache_clear());
        let _ = fs::remove_dir_all(&root);
    }
}
