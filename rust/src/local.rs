use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::UNIX_EPOCH;

use crate::enc::{esc, unesc, S1, S2};

static EXT_ROOT: Mutex<Option<String>> = Mutex::new(None);

pub fn ext_init(path: &str) {
    *EXT_ROOT.lock().unwrap() = Some(path.to_string());
}

fn ext_root() -> String {
    EXT_ROOT
        .lock()
        .unwrap()
        .clone()
        .unwrap_or_else(|| "/storage/emulated/0".to_string())
}

fn mtime_ms(p: &Path) -> i64 {
    fs::metadata(p)
        .ok()
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// "name\x01isDir\x01size\x01mtime\x02..." dirs first, name-insensitive sort
pub fn list_dir(path: &str, show_hidden: bool) -> String {
    let rd = match fs::read_dir(path) {
        Ok(r) => r,
        Err(_) => return String::new(),
    };
    let mut entries: Vec<(String, bool, u64, i64)> = Vec::new();
    for e in rd.flatten() {
        let name = e.file_name().to_string_lossy().to_string();
        if !show_hidden && name.starts_with('.') {
            continue;
        }
        let is_dir = e.path().is_dir();
        let size = if is_dir {
            0
        } else {
            e.metadata().map(|m| m.len()).unwrap_or(0)
        };
        entries.push((name, is_dir, size, mtime_ms(&e.path())));
    }
    entries.sort_by(|a, b| {
        b.1.cmp(&a.1).then_with(|| a.0.to_lowercase().cmp(&b.0.to_lowercase()))
    });
    let mut out = String::new();
    for (name, is_dir, size, mtime) in entries {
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
            if path.is_dir() {
                walk_rec(&path, bytes, count);
            } else if let Ok(m) = path.metadata() {
                *bytes += m.len();
                *count += 1;
            }
        }
    }
}

pub fn copy_move(paths_sep: &str, dst: &str, move_: bool) -> bool {
    let dst = PathBuf::from(dst);
    if !dst.exists() && fs::create_dir_all(&dst).is_err() {
        return false;
    }
    let mut ok = true;
    for p in paths_sep.split('\u{1}') {
        if p.is_empty() {
            continue;
        }
        let src = PathBuf::from(p);
        let target = dst.join(src.file_name().unwrap_or_default());
        if !do_copy_move(&src, &target, move_) {
            ok = false;
        }
    }
    ok
}

fn do_copy_move(src: &Path, dst: &Path, move_: bool) -> bool {
    if move_ && fs::rename(src, dst).is_ok() {
        return true;
    }
    if !copy_rec(src, dst) {
        return false;
    }
    if move_ {
        fs::remove_dir_all(src).is_ok() || (!src.is_dir() && fs::remove_file(src).is_ok())
    } else {
        true
    }
}

fn copy_rec(src: &Path, dst: &Path) -> bool {
    if src.is_dir() {
        if fs::create_dir_all(dst).is_err() {
            return false;
        }
        if let Ok(rd) = fs::read_dir(src) {
            for e in rd.flatten() {
                if !copy_rec(&e.path(), &dst.join(e.file_name())) {
                    return false;
                }
            }
        }
        true
    } else {
        fs::copy(src, dst).is_ok()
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

pub fn zip(paths_sep: &str, dest: &str) -> bool {
    use std::io::{Read, Write};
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
        if path.is_dir() {
            let base = path.file_name().unwrap_or_default().to_string_lossy().to_string();
            if let Ok(rd) = fs::read_dir(path) {
                for e in rd.flatten().filter(|e| e.path().is_file()) {
                    let name = format!("{}/{}", base, e.file_name().to_string_lossy());
                    if zw.start_file(name, opts).is_err() {
                        return false;
                    }
                    let mut f = match fs::File::open(e.path()) {
                        Ok(f) => f,
                        Err(_) => return false,
                    };
                    let mut buf = vec![0u8; 65536];
                    loop {
                        match f.read(&mut buf) {
                            Ok(0) | Err(_) => break,
                            Ok(n) => {
                                if zw.write_all(&buf[..n]).is_err() {
                                    return false;
                                }
                            }
                        }
                    }
                }
            }
        } else if let Some(name) = path.file_name() {
            if zw
                .start_file(name.to_string_lossy().to_string(), opts)
                .is_err()
            {
                return false;
            }
            let mut f = match fs::File::open(path) {
                Ok(f) => f,
                Err(_) => return false,
            };
            let mut buf = vec![0u8; 65536];
            loop {
                match f.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        if zw.write_all(&buf[..n]).is_err() {
                            return false;
                        }
                    }
                }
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
    let base = dest.canonicalize().unwrap_or_else(|_| dest.clone());
    for i in 0..arch.len() {
        let mut entry = match arch.by_index(i) {
            Ok(e) => e,
            Err(_) => return false,
        };
        let name = entry.name().to_string();
        let out = dest.join(&name);
        if !out.starts_with(&base) {
            return false;
        }
        if entry.is_dir() {
            if fs::create_dir_all(&out).is_err() {
                return false;
            }
        } else {
            if let Some(parent) = out.parent() {
                let _ = fs::create_dir_all(parent);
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
        .map(|(n, o, d)| format!("{}{}{}{}{}", esc(n), S1, esc(o), S1, if *d { 1 } else { 0 }).replace("\n","") + S2)
        .collect();
    let _ = fs::write(meta_path(), s);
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
        let target = td.join(unique_name(&td, &name));
        if fs::rename(&src, &target).is_ok() {
            meta.push((name, src.to_string_lossy().to_string(), src.is_dir()));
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
    } else if do_copy_move(&src, Path::new(&orig), true) {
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
    let mut out = Vec::new();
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
                let is_dir = p.is_dir();
                if is_dir {
                    stack.push(p.clone());
                }
                if p != base && name.to_lowercase().contains(&q) {
                    out.push((name, is_dir, p));
                }
                if out.len() >= limit {
                    break;
                }
            }
        }
    }
    out.sort_by(|a, b| {
        b.1.cmp(&a.1).then_with(|| a.0.to_lowercase().cmp(&b.0.to_lowercase()))
    });
    let mut s = String::new();
    for (name, is_dir, p) in out {
        let size = if is_dir {
            0
        } else {
            fs::metadata(&p).map(|m| m.len()).unwrap_or(0)
        };
        s.push_str(&esc(&name));
        s.push_str(S1);
        s.push_str(&p.to_string_lossy());
        s.push_str(S1);
        s.push_str(&size.to_string());
        s.push_str(S1);
        s.push_str(&mtime_ms(&p).to_string());
        s.push_str(S2);
    }
    s
}