use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::UNIX_EPOCH;

use crate::enc::{esc, unesc, S1, S2};

static EXT_ROOT: Mutex<Option<String>> = Mutex::new(None);

pub fn ext_init(path: &str) {
    *EXT_ROOT.lock().unwrap_or_else(|e| e.into_inner()) = Some(path.to_string());
}

fn ext_root() -> String {
    EXT_ROOT
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
        .unwrap_or_else(|| "/storage/emulated/0".to_string())
}

fn meta_mtime_ms(m: &fs::Metadata) -> i64 {
    m.modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn mtime_ms(p: &Path) -> i64 {
    fs::metadata(p)
        .ok()
        .map(|m| meta_mtime_ms(&m))
        .unwrap_or(0)
}

/// "name\x01isDir\x01size\x01mtime\x02..." dirs first, name-insensitive sort
pub fn list_dir(path: &str, show_hidden: bool) -> String {
    let rd = match fs::read_dir(path) {
        Ok(r) => r,
        Err(_) => return String::new(),
    };
    let mut entries: Vec<(String, String, bool, u64, i64)> = Vec::new();
    for e in rd.flatten() {
        let name = e.file_name().to_string_lossy().to_string();
        if !show_hidden && name.starts_with('.') {
            continue;
        }
        let meta = match e.metadata() {
            Ok(m) => m,
            Err(_) => continue,
        };
        let is_dir = meta.is_dir();
        let size = if is_dir { 0 } else { meta.len() };
        let mtime = meta_mtime_ms(&meta);
        let lower = name.to_lowercase();
        entries.push((name, lower, is_dir, size, mtime));
    }
    entries.sort_by(|a, b| b.2.cmp(&a.2).then_with(|| a.1.cmp(&b.1)));
    let mut out = String::new();
    for (name, _, is_dir, size, mtime) in entries {
        out.push_str(&esc(&name));
        out.push_str(S1);
        out.push_str(if is_dir { "1" } else { "0" });
        out.push_str(S1);
        out.push_str(&size.to_string());
        out.push_str(S1);
        out.push_str(&mtime.to_string());
        out.push_str(S2);
    }
    out
}

/// "bytes\x01count" recursive
pub fn walk_stat(path: &str) -> String {
    let mut bytes = 0u64;
    let mut count = 0u64;
    walk_rec(Path::new(path), &mut bytes, &mut count);
    format!("{bytes}{S1}{count}")
}

fn walk_rec(p: &Path, bytes: &mut u64, count: &mut u64) {
    if let Ok(rd) = fs::read_dir(p) {
        for e in rd.flatten() {
            let path = e.path();
            let meta = match fs::symlink_metadata(&path) {
                Ok(m) => m,
                Err(_) => continue,
            };
            if meta.file_type().is_symlink() {
                continue;
            }
            if meta.is_dir() {
                walk_rec(&path, bytes, count);
            } else {
                *bytes += meta.len();
                *count += 1;
            }
        }
    }
}

pub fn copy_move(paths_sep: &str, dst: &str, move_: bool) -> bool {
    copy_move_opts(paths_sep, dst, move_, 0)
}

pub fn copy_move_opts(paths_sep: &str, dst: &str, move_: bool, conflict_mode: i32) -> bool {
    let dst = PathBuf::from(dst);
    if !dst.exists() && fs::create_dir_all(&dst).is_err() {
        return false;
    }
    let dst_canon = dst.canonicalize().ok();
    let mut ok = true;
    for p in paths_sep.split('\u{1}') {
        if p.is_empty() {
            continue;
        }
        let src = PathBuf::from(p);
        let fname = match src.file_name() {
            Some(n) if !n.is_empty() => n,
            _ => {
                ok = false;
                continue;
            }
        };
        if let (Some(dc), Ok(sc)) = (&dst_canon, src.canonicalize()) {
            if dc == &sc || dc.starts_with(&sc) {
                ok = false;
                continue;
            }
        }
        let target = dst.join(fname);
        if !do_copy_move(&src, &target, move_, conflict_mode) {
            ok = false;
        }
    }
    ok
}

fn unique_path(dst: &Path) -> PathBuf {
    if fs::symlink_metadata(dst).is_err() {
        return dst.to_path_buf();
    }
    let parent = dst.parent().unwrap_or_else(|| Path::new("."));
    let stem = dst.file_stem().and_then(|s| s.to_str()).unwrap_or("file");
    let ext = dst.extension().and_then(|e| e.to_str());
    for i in 1..10_000 {
        let candidate_name = match ext {
            Some(e) if !e.is_empty() => format!("{stem} ({i}).{e}"),
            _ => format!("{stem} ({i})"),
        };
        let p = parent.join(candidate_name);
        if fs::symlink_metadata(&p).is_err() {
            return p;
        }
    }
    parent.join(format!("{stem}_{}", std::process::id()))
}

fn do_copy_move(src: &Path, dst: &Path, move_: bool, conflict_mode: i32) -> bool {
    if src == dst {
        return false;
    }
    let dst_exists = fs::symlink_metadata(dst).is_ok();
    let final_dst = if dst_exists {
        match conflict_mode {
            1 => dst.to_path_buf(), // overwrite
            2 => return true,       // skip without deleting src
            _ => unique_path(dst),  // auto-rename (safe default)
        }
    } else {
        dst.to_path_buf()
    };

    if move_ && fs::symlink_metadata(&final_dst).is_err() && fs::rename(src, &final_dst).is_ok() {
        return true;
    }
    let mut skipped_any = false;
    if !copy_rec(src, &final_dst, conflict_mode, &mut skipped_any) {
        return false;
    }
    if move_ && !skipped_any {
        let is_dir = fs::symlink_metadata(src).map(|m| m.is_dir()).unwrap_or(false);
        if is_dir {
            fs::remove_dir_all(src).is_ok()
        } else {
            fs::remove_file(src).is_ok()
        }
    } else {
        true
    }
}

fn copy_file_atomic(src: &Path, dst: &Path) -> bool {
    let parent = dst.parent().unwrap_or_else(|| Path::new("."));
    let tmp = parent.join(format!(
        ".fm_tmp_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    ));
    if fs::copy(src, &tmp).is_err() {
        let _ = fs::remove_file(&tmp);
        return false;
    }
    if fs::rename(&tmp, dst).is_err() {
        let _ = fs::remove_file(&tmp);
        return false;
    }
    true
}

fn copy_rec(src: &Path, dst: &Path, conflict_mode: i32, skipped_any: &mut bool) -> bool {
    let meta = match fs::symlink_metadata(src) {
        Ok(m) => m,
        Err(_) => return false,
    };
    if meta.file_type().is_symlink() {
        return true;
    }
    if meta.is_dir() {
        if fs::create_dir_all(dst).is_err() {
            return false;
        }
        let rd = match fs::read_dir(src) {
            Ok(r) => r,
            Err(_) => return false,
        };
        for entry in rd {
            let Ok(e) = entry else {
                return false;
            };
            if !copy_rec(&e.path(), &dst.join(e.file_name()), conflict_mode, skipped_any) {
                return false;
            }
        }
        true
    } else {
        let final_dst = if fs::symlink_metadata(dst).is_ok() {
            match conflict_mode {
                1 => dst.to_path_buf(),
                2 => {
                    *skipped_any = true;
                    return true;
                }
                _ => unique_path(dst),
            }
        } else {
            dst.to_path_buf()
        };
        copy_file_atomic(src, &final_dst)
    }
}

pub fn rename(a: &str, b: &str) -> bool {
    fs::rename(a, b).is_ok()
}

pub fn mkdir(p: &str) -> bool {
    fs::create_dir_all(p).is_ok()
}

pub fn delete_paths(paths_sep: &str) -> bool {
    let mut ok = true;
    for p in paths_sep.split('\u{1}') {
        if p.is_empty() {
            continue;
        }
        let path = Path::new(p);
        if path.is_dir() {
            if fs::remove_dir_all(path).is_err() {
                ok = false;
            }
        } else if fs::remove_file(path).is_err() {
            ok = false;
        }
    }
    ok
}

// ---------- zip ----------

fn zip_add_file<W: std::io::Write + std::io::Seek>(
    zw: &mut zip::ZipWriter<W>,
    src: &Path,
    entry_name: &str,
    opts: zip::write::SimpleFileOptions,
) -> bool {
    use std::io::{Read, Write};
    if zw.start_file(entry_name, opts).is_err() {
        return false;
    }
    let mut f = match fs::File::open(src) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut buf = vec![0u8; 65536];
    loop {
        match f.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if zw.write_all(&buf[..n]).is_err() {
                    return false;
                }
            }
            Err(_) => return false,
        }
    }
    true
}

fn zip_add_dir<W: std::io::Write + std::io::Seek>(
    zw: &mut zip::ZipWriter<W>,
    dir: &Path,
    rel_prefix: &str,
    opts: zip::write::SimpleFileOptions,
) -> bool {
    let rd = match fs::read_dir(dir) {
        Ok(r) => r,
        Err(_) => return false,
    };
    let mut has_child = false;
    for e in rd.flatten() {
        has_child = true;
        let p = e.path();
        let meta = match fs::symlink_metadata(&p) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if meta.file_type().is_symlink() {
            continue;
        }
        let name = e.file_name().to_string_lossy().to_string();
        let entry_name = if rel_prefix.is_empty() {
            name
        } else {
            format!("{rel_prefix}/{name}")
        };
        if meta.is_dir() {
            if !zip_add_dir(zw, &p, &entry_name, opts) {
                return false;
            }
        } else if !zip_add_file(zw, &p, &entry_name, opts) {
            return false;
        }
    }
    if !has_child && !rel_prefix.is_empty() {
        let dir_entry = format!("{rel_prefix}/");
        if zw.add_directory(dir_entry, opts).is_err() {
            return false;
        }
    }
    true
}

pub fn zip(paths_sep: &str, dest: &str) -> bool {
    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    let opts: SimpleFileOptions =
        SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    let file = match fs::File::create(dest) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut zw = ZipWriter::new(file);
    for p in paths_sep.split('\u{1}') {
        if p.is_empty() {
            continue;
        }
        let path = Path::new(p);
        let meta = match fs::symlink_metadata(path) {
            Ok(m) => m,
            Err(_) => return false,
        };
        if meta.is_dir() {
            let base = path.file_name().unwrap_or_default().to_string_lossy().to_string();
            if !zip_add_dir(&mut zw, path, &base, opts) {
                return false;
            }
        } else if let Some(name) = path.file_name() {
            if !zip_add_file(&mut zw, path, &name.to_string_lossy(), opts) {
                return false;
            }
        }
    }
    zw.finish().is_ok()
}

pub fn unzip(zip_path: &str, dest: &str) -> bool {
    use std::io::copy;
    use zip::ZipArchive;

    let file = match fs::File::open(zip_path) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut arch = match ZipArchive::new(file) {
        Ok(a) => a,
        Err(_) => return false,
    };
    let dest = PathBuf::from(dest);
    if !dest.exists() && fs::create_dir_all(&dest).is_err() {
        return false;
    }
    for i in 0..arch.len() {
        let mut entry = match arch.by_index(i) {
            Ok(e) => e,
            Err(_) => return false,
        };
        let rel = match entry.enclosed_name() {
            Some(p) => p.to_path_buf(),
            None => return false,
        };
        let out = dest.join(rel);
        if entry.is_dir() {
            if fs::create_dir_all(&out).is_err() {
                return false;
            }
        } else {
            if let Some(parent) = out.parent() {
                if fs::create_dir_all(parent).is_err() {
                    return false;
                }
            }
            let mut f = match fs::File::create(&out) {
                Ok(f) => f,
                Err(_) => return false,
            };
            if copy(&mut entry, &mut f).is_err() {
                return false;
            }
        }
    }
    true
}

// ---------- trash ----------

fn trash_dir() -> PathBuf {
    PathBuf::from(ext_root()).join(".fm_trash")
}

fn meta_path() -> PathBuf {
    trash_dir().join(".meta.txt")
}

fn read_meta() -> Vec<(String, String, bool)> {
    let mut v = Vec::new();
    if let Ok(s) = fs::read_to_string(meta_path()) {
        for line in s.split(S2) {
            if line.is_empty() {
                continue;
            }
            let parts: Vec<&str> = line.split(S1).collect();
            if parts.len() == 3 {
                v.push((
                    unesc(parts[0]),
                    unesc(parts[1]),
                    parts[2] == "1",
                ));
            }
        }
    }
    v
}

fn write_meta(v: &[(String, String, bool)]) {
    let s: String = v
        .iter()
        .map(|(n, o, d)| {
            format!(
                "{}{}{}{}{}",
                esc(n),
                S1,
                esc(o),
                S1,
                if *d { 1 } else { 0 }
            )
            .replace('\n', "")
                + S2
        })
        .collect();
    let mp = meta_path();
    let tmp = trash_dir().join(".meta.txt.tmp");
    if fs::write(&tmp, s).is_ok() {
        let _ = fs::rename(&tmp, &mp);
    }
}

fn unique_name(td: &Path, name: &str) -> String {
    let mut t = name.to_string();
    let mut i = 1;
    while td.join(&t).exists() {
        t = format!("{name}({i})");
        i += 1;
    }
    t
}

pub fn trash_move(paths_sep: &str) -> bool {
    let td = trash_dir();
    if fs::create_dir_all(&td).is_err() {
        return false;
    }
    let mut meta = read_meta();
    let mut ok = true;
    for p in paths_sep.split('\u{1}') {
        if p.is_empty() {
            continue;
        }
        let src = PathBuf::from(p);
        let name = match src.file_name() {
            Some(n) => n.to_string_lossy().to_string(),
            None => continue,
        };
        let is_dir = fs::symlink_metadata(&src).map(|m| m.is_dir()).unwrap_or(false);
        let uniq = unique_name(&td, &name);
        let target = td.join(&uniq);
        if fs::rename(&src, &target).is_ok() || do_copy_move(&src, &target, true, 0) {
            meta.push((uniq, src.to_string_lossy().to_string(), is_dir));
        } else {
            ok = false;
        }
    }
    write_meta(&meta);
    ok
}

pub fn trash_list() -> String {
    let td = trash_dir();
    let mut out = String::new();
    if let Ok(rd) = fs::read_dir(&td) {
        let mut entries: Vec<(String, u64, bool)> = Vec::new();
        for e in rd.flatten() {
            let name = e.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            let is_dir = e.path().is_dir();
            let size = if is_dir {
                walk_stat(&e.path().to_string_lossy())
                    .split(S1)
                    .next()
                    .unwrap_or("0")
                    .parse::<u64>()
                    .unwrap_or(0)
            } else {
                e.metadata().map(|m| m.len()).unwrap_or(0)
            };
            entries.push((name, size, is_dir));
        }
        entries.sort_by(|a, b| b.1.cmp(&a.1));
        for (name, size, is_dir) in entries {
            out.push_str(&esc(&name));
            out.push_str(S1);
            out.push_str(&size.to_string());
            out.push_str(S1);
            out.push_str(if is_dir { "1" } else { "0" });
            out.push_str(S2);
        }
    }
    out
}

pub fn trash_restore(name: &str) -> bool {
    if name.is_empty() || name.contains('/') || name.contains('\\') || name == "." || name == ".." {
        return false;
    }
    let mut meta = read_meta();
    let idx = match meta.iter().position(|(n, _, _)| n == name) {
        Some(i) => i,
        None => return false,
    };
    let orig = meta[idx].1.clone();
    let src = trash_dir().join(name);
    if !src.exists() {
        return false;
    }
    if let Some(parent) = Path::new(&orig).parent() {
        let _ = fs::create_dir_all(parent);
    }
    if fs::rename(&src, &orig).is_ok() {
        meta.remove(idx);
        write_meta(&meta);
        true
    } else if do_copy_move(&src, Path::new(&orig), true, 0) {
        meta.remove(idx);
        write_meta(&meta);
        true
    } else {
        false
    }
}

pub fn trash_empty() -> bool {
    let td = trash_dir();
    if let Ok(rd) = fs::read_dir(&td) {
        for e in rd.flatten() {
            if e.file_name().to_string_lossy() != ".meta.txt" {
                let p = e.path();
                if p.is_dir() {
                    let _ = fs::remove_dir_all(p);
                } else {
                    let _ = fs::remove_file(p);
                }
            }
        }
    }
    write_meta(&[]);
    true
}

pub fn trash_stats() -> String {
    let td = trash_dir();
    let mut bytes = 0u64;
    let mut count = 0u64;
    if let Ok(rd) = fs::read_dir(&td) {
        for e in rd.flatten() {
            if e.file_name().to_string_lossy().starts_with('.') {
                continue;
            }
            let p = e.path();
            if p.is_dir() {
                walk_rec(&p, &mut bytes, &mut count);
            } else if let Ok(m) = p.metadata() {
                bytes += m.len();
                count += 1;
            }
        }
    }
    format!("{bytes}{S1}{count}")
}

// ---------- search ----------

pub fn search(path: &str, query: &str, limit: usize) -> String {
    let q = query.to_lowercase();
    let mut out: Vec<(String, String, bool, u64, i64, PathBuf)> = Vec::new();
    let mut stack = vec![PathBuf::from(path)];
    let base = PathBuf::from(path);
    while let Some(dir) = stack.pop() {
        if out.len() >= limit {
            break;
        }
        if let Ok(rd) = fs::read_dir(&dir) {
            for e in rd.flatten() {
                let p = e.path();
                let name = e.file_name().to_string_lossy().to_string();
                if name == ".fm_trash" {
                    continue;
                }
                let meta = match fs::symlink_metadata(&p) {
                    Ok(m) => m,
                    Err(_) => continue,
                };
                if meta.file_type().is_symlink() {
                    continue;
                }
                let is_dir = meta.is_dir();
                if is_dir {
                    stack.push(p.clone());
                }
                if p != base && name.to_lowercase().contains(&q) {
                    let lower = name.to_lowercase();
                    let size = if is_dir { 0 } else { meta.len() };
                    let mtime = meta_mtime_ms(&meta);
                    out.push((name, lower, is_dir, size, mtime, p));
                }
                if out.len() >= limit {
                    break;
                }
            }
        }
    }
    out.sort_by(|a, b| b.2.cmp(&a.2).then_with(|| a.1.cmp(&b.1)));
    let mut s = String::new();
    for (name, _, _, size, mtime, p) in out {
        s.push_str(&esc(&name));
        s.push_str(S1);
        s.push_str(&esc(&p.to_string_lossy()));
        s.push_str(S1);
        s.push_str(&size.to_string());
        s.push_str(S1);
        s.push_str(&mtime.to_string());
        s.push_str(S2);
    }
    s
}

fn media_ext_matches(name: &str, kind: i32) -> bool {
    let ext = match name.rsplit('.').next() {
        Some(e) if e.len() < name.len() => e.to_ascii_lowercase(),
        _ => return false,
    };
    match kind {
        0 => matches!(
            ext.as_str(),
            "jpg" | "jpeg" | "png" | "gif" | "webp" | "bmp" | "heic" | "heif"
        ),
        1 => matches!(
            ext.as_str(),
            "mp4" | "mkv" | "mov" | "avi" | "3gp" | "webm" | "m4v" | "ts"
        ),
        2 => matches!(
            ext.as_str(),
            "mp3" | "wav" | "m4a" | "flac" | "ogg" | "aac" | "opus" | "amr"
        ),
        _ => false,
    }
}

/// "dir_path\x01dir_name\x01count\x01total_bytes\x01latest_mtime\x01latest_file_path\x02..."
pub fn scan_media_buckets(root: &str, kind: i32, show_hidden: bool) -> String {
    let root_path = PathBuf::from(root);
    let android_dir = root_path.join("Android");
    let mut stack = vec![root_path];
    // (dir_path, dir_name, count, total_bytes, latest_mtime, latest_file_path)
    let mut buckets: Vec<(String, String, u64, u64, i64, String)> = Vec::new();

    while let Some(dir) = stack.pop() {
        let rd = match fs::read_dir(&dir) {
            Ok(r) => r,
            Err(_) => continue,
        };
        let mut has_nomedia = false;
        let mut subdirs: Vec<PathBuf> = Vec::new();
        let mut count = 0u64;
        let mut total_bytes = 0u64;
        let mut latest_mtime = -1i64;
        let mut latest_file = String::new();

        for e in rd.flatten() {
            let name = e.file_name().to_string_lossy().to_string();
            if name == ".nomedia" && !show_hidden {
                has_nomedia = true;
                break;
            }
            if name == ".fm_trash" {
                continue;
            }
            if !show_hidden && name.starts_with('.') {
                continue;
            }
            let p = e.path();
            if p == android_dir {
                continue;
            }
            let Ok(ft) = e.file_type() else {
                continue;
            };
            if ft.is_symlink() {
                continue;
            }
            if ft.is_dir() {
                subdirs.push(p);
            } else if media_ext_matches(&name, kind) {
                let meta = match fs::symlink_metadata(&p) {
                    Ok(m) => m,
                    Err(_) => continue,
                };
                if meta.file_type().is_symlink() || meta.is_dir() {
                    continue;
                }
                let sz = meta.len();
                let mt = meta_mtime_ms(&meta);
                count += 1;
                total_bytes += sz;
                if mt > latest_mtime {
                    latest_mtime = mt;
                    latest_file = p.to_string_lossy().to_string();
                }
            }
        }
        if has_nomedia {
            continue;
        }
        for sd in subdirs {
            stack.push(sd);
        }
        if count > 0 {
            let dir_path = dir.to_string_lossy().to_string();
            let dir_name = dir
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_else(|| "内部ストレージ".to_string());
            buckets.push((dir_path, dir_name, count, total_bytes, latest_mtime, latest_file));
        }
    }

    buckets.sort_by(|a, b| b.4.cmp(&a.4));
    let mut out = String::new();
    for (dp, dn, cnt, bytes, mt, lf) in buckets {
        out.push_str(&esc(&dp));
        out.push_str(S1);
        out.push_str(&esc(&dn));
        out.push_str(S1);
        out.push_str(&cnt.to_string());
        out.push_str(S1);
        out.push_str(&bytes.to_string());
        out.push_str(S1);
        out.push_str(&mt.to_string());
        out.push_str(S1);
        out.push_str(&esc(&lf));
        out.push_str(S2);
    }
    out
}

/// "name\x01full_path\x01size\x01mtime\x02..."
pub fn list_media_dir(dir: &str, kind: i32, show_hidden: bool) -> String {
    let rd = match fs::read_dir(dir) {
        Ok(r) => r,
        Err(_) => return String::new(),
    };
    let mut files: Vec<(String, String, u64, i64)> = Vec::new();
    for e in rd.flatten() {
        let name = e.file_name().to_string_lossy().to_string();
        if !show_hidden && name.starts_with('.') {
            continue;
        }
        if !media_ext_matches(&name, kind) {
            continue;
        }
        let p = e.path();
        let meta = match fs::symlink_metadata(&p) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if meta.file_type().is_symlink() || meta.is_dir() {
            continue;
        }
        files.push((
            name,
            p.to_string_lossy().to_string(),
            meta.len(),
            meta_mtime_ms(&meta),
        ));
    }
    files.sort_by(|a, b| b.3.cmp(&a.3));
    let mut out = String::new();
    for (name, full, size, mt) in files {
        out.push_str(&esc(&name));
        out.push_str(S1);
        out.push_str(&esc(&full));
        out.push_str(S1);
        out.push_str(&size.to_string());
        out.push_str(S1);
        out.push_str(&mt.to_string());
        out.push_str(S2);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("fmcore_test_{tag}_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn enc_roundtrip_ascii_utf8_and_percent() {
        let orig = "100%写真\u{1}テスト\u{2}\n\r.png";
        let e = esc(orig);
        assert!(!e.contains(S1));
        assert!(!e.contains(S2));
        assert_eq!(unesc(&e), orig);
        assert_eq!(unesc("bad%ZZlit"), "bad%ZZlit");
    }

    #[test]
    fn list_dir_dirs_first_and_hidden() {
        let root = temp_dir("listdir");
        fs::create_dir_all(root.join("b_dir")).unwrap();
        fs::create_dir_all(root.join(".hidden_dir")).unwrap();
        fs::write(root.join("a_file.txt"), b"hello").unwrap();
        fs::write(root.join(".dotfile"), b"x").unwrap();

        let visible = list_dir(&root.to_string_lossy(), false);
        assert!(visible.contains("b_dir\u{1}1\u{1}"));
        assert!(visible.contains("a_file.txt\u{1}0\u{1}5\u{1}"));
        assert!(!visible.contains(".hidden_dir"));
        assert!(!visible.contains(".dotfile"));
        assert!(visible.find("b_dir").unwrap() < visible.find("a_file.txt").unwrap());

        let all = list_dir(&root.to_string_lossy(), true);
        assert!(all.contains(".hidden_dir"));
        assert!(all.contains(".dotfile"));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn zip_recursive_and_unzip_zipslip_guard() {
        let root = temp_dir("zip");
        let src = root.join("src");
        let sub = src.join("sub");
        fs::create_dir_all(&sub).unwrap();
        fs::write(src.join("top.txt"), b"top").unwrap();
        fs::write(sub.join("nested.txt"), b"nested").unwrap();

        let zip_file = root.join("out.zip");
        assert!(zip(&src.to_string_lossy(), &zip_file.to_string_lossy()));

        let out = root.join("extracted");
        assert!(unzip(&zip_file.to_string_lossy(), &out.to_string_lossy()));
        assert_eq!(fs::read(out.join("src/top.txt")).unwrap(), b"top");
        assert_eq!(fs::read(out.join("src/sub/nested.txt")).unwrap(), b"nested");

        // Zip-Slip archive should be rejected
        let evil_zip = root.join("evil.zip");
        {
            let f = fs::File::create(&evil_zip).unwrap();
            let mut zw = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            zw.start_file("../escape.txt", opts).unwrap();
            zw.write_all(b"evil").unwrap();
            zw.finish().unwrap();
        }
        let safe_out = root.join("safe");
        assert!(!unzip(&evil_zip.to_string_lossy(), &safe_out.to_string_lossy()));
        assert!(!root.join("escape.txt").exists());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn copy_move_prevents_self_recursion() {
        let root = temp_dir("copymove");
        let src = root.join("folder");
        let child = src.join("child");
        fs::create_dir_all(&child).unwrap();
        assert!(!copy_move(&src.to_string_lossy(), &child.to_string_lossy(), false));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn trash_move_and_restore_duplicate_dir() {
        let root = temp_dir("trash");
        ext_init(&root.to_string_lossy());
        let a = root.join("dir1").join("dup");
        let b = root.join("dir2").join("dup");
        fs::create_dir_all(&a).unwrap();
        fs::create_dir_all(&b).unwrap();
        fs::write(a.join("1.txt"), b"one").unwrap();
        fs::write(b.join("2.txt"), b"two").unwrap();

        assert!(trash_move(&a.to_string_lossy()));
        assert!(trash_move(&b.to_string_lossy()));
        assert!(!a.exists());
        assert!(!b.exists());

        let tl = trash_list();
        assert!(tl.contains("dup\u{1}"));
        assert!(tl.contains("dup(1)\u{1}"));

        assert!(trash_restore("dup(1)"));
        assert!(trash_restore("dup"));
        assert!(a.join("1.txt").exists());
        assert!(b.join("2.txt").exists());
        assert!(!trash_restore("../bad"));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn scan_media_buckets_and_list_dir() {
        let root = temp_dir("media_scan");
        let pic = root.join("Pictures").join("X");
        let hidden_dir = root.join(".secret");
        let nomedia_dir = root.join("NoMedia");
        let android_dir = root.join("Android").join("data");
        fs::create_dir_all(&pic).unwrap();
        fs::create_dir_all(&hidden_dir).unwrap();
        fs::create_dir_all(&nomedia_dir).unwrap();
        fs::create_dir_all(&android_dir).unwrap();

        fs::write(pic.join("a.jpg"), b"1234").unwrap();
        fs::write(pic.join("b.PNG"), b"123456").unwrap();
        fs::write(pic.join(".dot.jpg"), b"1").unwrap();
        fs::write(hidden_dir.join("h.jpg"), b"12").unwrap();
        fs::write(nomedia_dir.join(".nomedia"), b"").unwrap();
        fs::write(nomedia_dir.join("nm.jpg"), b"12").unwrap();
        fs::write(android_dir.join("sys.jpg"), b"12").unwrap();

        let buckets = scan_media_buckets(&root.to_string_lossy(), 0, false);
        assert!(buckets.contains("X\u{1}2\u{1}10\u{1}"));
        assert!(!buckets.contains(".secret"));
        assert!(!buckets.contains("NoMedia"));
        assert!(!buckets.contains("Android"));

        let listed = list_media_dir(&pic.to_string_lossy(), 0, false);
        assert!(listed.contains("a.jpg"));
        assert!(listed.contains("b.PNG"));
        assert!(!listed.contains(".dot.jpg"));

        let listed_hidden = list_media_dir(&pic.to_string_lossy(), 0, true);
        assert!(listed_hidden.contains(".dot.jpg"));

        let _ = fs::remove_dir_all(&root);
    }
}