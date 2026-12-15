pub const S1: &str = "\u{1}";
pub const S2: &str = "\u{2}";

pub fn esc(s: &str) -> String {
    s.replace(S1, "%01")
        .replace(S2, "%02")
        .replace('\n', "%0A")
        .replace('\r', "%0D")
}

pub fn unesc(s: &str) -> String {
    if !s.contains('%') {
        return s.to_string();
    }
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("00");
            if let Ok(v) = u32::from_str_radix(hex, 16) {
                if let Some(c) = char::from_u32(v) {
                    out.extend(c.to_string().into_bytes());
                    i += 3;
                    continue;
                }
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}