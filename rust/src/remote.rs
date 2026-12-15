use std::io::{Read, Write};

use crate::enc::{esc, S1, S2};

pub struct Conn {
    pub kind: String,
    pub host: String,
    pub port: u16,
    pub user: String,
    pub pass: String,
}

fn jget(s: &str, key: &str) -> String {
    let k = format!("\"{key}\"");
    if let Some(i) = s.find(&k) {
        let rest = &s[i + k.len()..];
        if let Some(c) = rest.find(':') {
            let v = rest[c + 1..].trim_start().to_string();
            if v.starts_with('"') {
                let mut out = String::new();
                let mut it = v[1..].chars();
                while let Some(ch) = it.next() {
                    if ch == '"' {
                        break;
                    }
                    if ch == '\\' {
                        if let Some(n) = it.next() {
                            out.push(n);
                        }
                    } else {
                        out.push(ch);
                    }
                }
                out
            } else {
                let end = v.find(|c| c == ',' || c == '}').unwrap_or(v.len());
                v[..end].trim().to_string()
            }
        } else {
            String::new()
        }
    } else {
        String::new()
    }
}

pub fn parse_conn(json: &str) -> Conn {
    let port = jget(json, "port").parse().unwrap_or(21);
    Conn {
        kind: jget(json, "type"),
        host: jget(json, "host"),
        port,
        user: jget(json, "user"),
        pass: jget(json, "pass"),
    }
}

fn enc_line(name: &str, is_dir: bool, size: u64, mtime: i64) -> String {
    format!(
        "{}{S1}{}{S1}{}{S1}{}{S2}",
        esc(name),
        if is_dir { 1 } else { 0 },
        size,
        mtime
    )
}

fn percent_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' | b'/' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

fn url_decode(s: &str) -> String {
    let bytes: Vec<u8> = s
        .split('%')
        .enumerate()
        .map(|(i, part)| {
            if i == 0 {
                part.as_bytes().to_vec()
            } else if part.len() >= 2 {
                if let Ok(v) = u8::from_str_radix(&part[..2], 16) {
                    vec![v]
                } else {
                    part.as_bytes().to_vec()
                }
            } else {
                part.as_bytes().to_vec()
            }
        })
        .flatten()
        .collect();
    String::from_utf8_lossy(&bytes).to_string()
}

// ---------------- FTP ----------------

fn ftp_connect(c: &Conn) -> Result<suppaftp::FtpStream, String> {
    use suppaftp::FtpStream;
    let mut ftp = FtpStream::connect((c.host.as_str(), c.port)).map_err(|e| e.to_string())?;
    ftp.login(&c.user, &c.pass).map_err(|e| e.to_string())?;
    ftp.cwd("/").map_err(|e| e.to_string())?;
    Ok(ftp)
}

fn parse_list_line(line: &str) -> Option<(String, bool, u64)> {
    // MLSD style: type=dir modify=... size=...; name
    if line.starts_with("type=") {
        let mut is_dir = false;
        let mut size = 0u64;
        let mut name = String::new();
        let mut facts = false;
        for part in line.split(';') {
            if part.starts_with("type=") {
                facts = true;
                if part == "type=dir" {
                    is_dir = true;
                }
            } else if part.starts_with("size=") && facts {
                size = part[5..].parse().unwrap_or(0);
            } else if facts {
                name = part.to_string();
            }
        }
        if !name.is_empty() {
            return Some((name, is_dir, size));
        }
        return None;
    }
    // unix ls -l style
    let parts: Vec<&str> = line.split_whitespace().collect();
    if parts.len() < 9 {
        return None;
    }
    let is_dir = parts[0].starts_with('d');
    let size = parts[4].parse().unwrap_or(0);
    let name = parts[8..].join(" ");
    if name.is_empty() || name == "." || name == ".." {
        return None;
    }
    Some((name, is_dir, size))
}

fn ftp_list(c: &Conn, path: &str) -> Result<String, String> {
    let mut ftp = ftp_connect(c)?;
    let lines = ftp.list(Some(path)).map_err(|e| e.to_string())?;
    let mut out = String::new();
    for line in &lines {
        if let Some((name, is_dir, size)) = parse_list_line(line) {
            out.push_str(&enc_line(&name, is_dir, size, 0));
        }
    }
    Ok(out)
}

fn ftp_download(c: &Conn, rpath: &str, local: &str) -> Result<(), String> {
    let mut ftp = ftp_connect(c)?;
    let mut stream = ftp.retr_as_stream(rpath).map_err(|e| e.to_string())?;
    let mut f = std::fs::File::create(local).map_err(|e| e.to_string())?;
    std::io::copy(&mut stream, &mut f).map_err(|e| e.to_string())?;
    Ok(())
}

fn ftp_upload(c: &Conn, local: &str, rpath: &str) -> Result<(), String> {
    let mut ftp = ftp_connect(c)?;
    let mut f = std::fs::File::open(local).map_err(|e| e.to_string())?;
    ftp.put_file(rpath, &mut f).map_err(|e| e.to_string())?;
    Ok(())
}

fn ftp_mkdir(c: &Conn, path: &str) -> Result<(), String> {
    let mut ftp = ftp_connect(c)?;
    ftp.mkdir(path).map_err(|e| e.to_string())
}

fn ftp_delete(c: &Conn, path: &str, is_dir: bool) -> Result<(), String> {
    let mut ftp = ftp_connect(c)?;
    if is_dir {
        ftp.rmdir(path).map_err(|e| e.to_string())
    } else {
        ftp.rm(path).map_err(|e| e.to_string())
    }
}

// ---------------- WebDAV ----------------

fn basic_auth(user: &str, pass: &str) -> String {
    use std::fmt::Write;
    let input = format!("{user}:{pass}");
    let table = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let bytes = input.as_bytes();
    let mut out = String::new();
    let mut i = 0;
    while i < bytes.len() {
        let b0 = bytes[i] as u32;
        let b1 = if i + 1 < bytes.len() { bytes[i + 1] as u32 } else { 0 };
        let b2 = if i + 2 < bytes.len() { bytes[i + 2] as u32 } else { 0 };
        let tri = (b0 << 16) | (b1 << 8) | b2;
        let _ = write!(out, "{}{}{}{}",
            table[(tri >> 18 & 63) as usize] as char,
            table[(tri >> 12 & 63) as usize] as char,
            if i + 1 < bytes.len() { table[(tri >> 6 & 63) as usize] as char } else { '=' },
            if i + 2 < bytes.len() { table[(tri & 63) as usize] as char } else { '=' });
        i += 3;
    }
    format!("Basic {out}")
}

fn webdav_url(c: &Conn, path: &str) -> String {
    let base = c.host.trim_end_matches('/');
    if path.is_empty() || path == "/" {
        format!("{base}/")
    } else {
        format!("{base}/{}", percent_encode(path.trim_start_matches('/')))
    }
}

fn webdav_req(c: &Conn, method: &str, url: &str) -> Result<u16, String> {
    let resp = ureq::request(method, url)
        .set("Authorization", &basic_auth(&c.user, &c.pass))
        .call()
        .map_err(|e| e.to_string())?;
    Ok(resp.status())
}

fn webdav_list(c: &Conn, path: &str) -> Result<String, String> {
    let url = webdav_url(c, path);
    let resp = ureq::request("PROPFIND", &url)
        .set("Depth", "1")
        .set("Authorization", &basic_auth(&c.user, &c.pass))
        .call()
        .map_err(|e| e.to_string())?;
    let body = resp.into_string().map_err(|e| e.to_string())?;
    let mut out = String::new();
    // split responses (handle both <d:response> and <response>)
    let chunks: Vec<&str> = if body.contains("<d:response") {
        body.split("<d:response").collect()
    } else {
        body.split("<response").collect()
    };
    let base_clean = path.trim_matches('/').to_string();
    for chunk in chunks {
        let href = extract_between(chunk, "<d:href>")
            .or_else(|| extract_between(chunk, "<href>"))
            .unwrap_or_default();
        if href.is_empty() {
            continue;
        }
        let href = url_decode(&href);
        let is_dir = chunk.contains("<d:collection") || chunk.contains("<collection");
        let size: u64 = extract_between(chunk, "<d:getcontentlength>")
            .or_else(|| extract_between(chunk, "<getcontentlength>"))
            .unwrap_or_default()
            .parse()
            .unwrap_or(0);
        let name = extract_between(chunk, "<d:displayname>")
            .or_else(|| extract_between(chunk, "<displayname>"))
            .unwrap_or_default();
        // derive trailing segment from href
        let trimmed = href.trim_end_matches('/');
        let seg = trimmed.rsplit('/').next().unwrap_or("").to_string();
        let display = if !name.is_empty() { name } else { seg.clone() };
        if display.is_empty() || display == "." {
            continue;
        }
        if seg == base_clean || display == base_clean {
            continue; // skip the directory itself
        }
        out.push_str(&enc_line(&display, is_dir, size, 0));
    }
    Ok(out)
}

fn extract_between<'a>(s: &'a str, open: &str) -> Option<String> {
    let start = s.find(open)? + open.len();
    let open_tag_close = start + s[start..].find('>')?;
    let _ = open_tag_close;
    let close = find_close_tag(s, open)?;
    Some(s[start..close].to_string())
}

fn find_close_tag(s: &str, open: &str) -> Option<usize> {
    // find "</tag>" where tag corresponds to open like <d:href>
    let tag = open.trim_start_matches('<').trim_end_matches('>');
    let close = format!("</{tag}>");
    let simple = format!("</{}", tag.split(':').last().unwrap_or(tag));
    if let Some(p) = s.find(&close) {
        return Some(p);
    }
    s.find(&simple)
}

fn webdav_download(c: &Conn, rpath: &str, local: &str) -> Result<(), String> {
    let url = webdav_url(c, rpath);
    let mut resp = ureq::get(&url)
        .set("Authorization", &basic_auth(&c.user, &c.pass))
        .call()
        .map_err(|e| e.to_string())?;
    let mut reader = resp.into_reader();
    let mut f = std::fs::File::create(local).map_err(|e| e.to_string())?;
    std::io::copy(&mut reader, &mut f).map_err(|e| e.to_string())?;
    Ok(())
}

fn webdav_upload(c: &Conn, local: &str, rpath: &str) -> Result<(), String> {
    let url = webdav_url(c, rpath);
    let data = std::fs::read(local).map_err(|e| e.to_string())?;
    let status = ureq::put(&url)
        .set("Authorization", &basic_auth(&c.user, &c.pass))
        .send_bytes(&data)
        .map_err(|e| e.to_string())?
        .status();
    if (200..300).contains(&status) {
        Ok(())
    } else {
        Err(format!("status {status}"))
    }
}

// ---------------- public API ----------------

pub fn list(json: &str, path: &str) -> String {
    let c = parse_conn(json);
    match c.kind.as_str() {
        "webdav" => webdav_list(&c, path).unwrap_or_default(),
        _ => ftp_list(&c, path).unwrap_or_default(),
    }
}

pub fn download(json: &str, rpath: &str, local: &str) -> bool {
    let c = parse_conn(json);
    match c.kind.as_str() {
        "webdav" => webdav_download(&c, rpath, local).is_ok(),
        _ => ftp_download(&c, rpath, local).is_ok(),
    }
}

pub fn upload(json: &str, local: &str, rpath: &str) -> bool {
    let c = parse_conn(json);
    match c.kind.as_str() {
        "webdav" => webdav_upload(&c, local, rpath).is_ok(),
        _ => ftp_upload(&c, local, rpath).is_ok(),
    }
}

pub fn mkdir(json: &str, path: &str) -> bool {
    let c = parse_conn(json);
    match c.kind.as_str() {
        "webdav" => {
            let url = webdav_url(&c, path);
            webdav_req(&c, "MKCOL", &url).map(|s| (200..400).contains(&s)).unwrap_or(false)
        }
        _ => ftp_mkdir(&c, path).is_ok(),
    }
}

pub fn delete(json: &str, path: &str, is_dir: bool) -> bool {
    let c = parse_conn(json);
    match c.kind.as_str() {
        "webdav" => {
            let url = webdav_url(&c, path);
            webdav_req(&c, "DELETE", &url).map(|s| (200..400).contains(&s)).unwrap_or(false)
        }
        _ => ftp_delete(&c, path, is_dir).is_ok(),
    }
}