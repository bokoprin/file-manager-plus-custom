use std::collections::HashSet;
use std::time::{Duration, Instant};

use mdns_sd::{ServiceDaemon, ServiceEvent};

use crate::enc::{esc, S1, S2};

pub fn discover(timeout_ms: u64) -> String {
    let types = [
        ("_ftp._tcp.local.", "ftp"),
        ("_smb._tcp.local.", "smb"),
        ("_webdav._tcp.local.", "webdav"),
    ];
    let daemon = match ServiceDaemon::new() {
        Ok(d) => d,
        Err(_) => return String::new(),
    };
    let mut receivers = Vec::new();
    for (svc, kind) in types {
        if let Ok(rx) = daemon.browse(svc) {
            receivers.push((kind, rx));
        }
    }
    if receivers.is_empty() {
        let _ = daemon.shutdown();
        return String::new();
    }
    let mut seen = HashSet::new();
    let mut out = String::new();
    let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(200, 30_000));
    while Instant::now() < deadline {
        for (kind, rx) in &receivers {
            while let Ok(ev) = rx.recv_timeout(Duration::from_millis(50)) {
                if let ServiceEvent::ServiceResolved(info) = ev {
                    let host = info.get_hostname().trim_end_matches('.').to_string();
                    let port = info.get_port();
                    if !host.is_empty() && seen.insert(((*kind).to_string(), host.clone(), port)) {
                        out.push_str(kind);
                        out.push_str(S1);
                        out.push_str(&esc(&host));
                        out.push_str(S1);
                        out.push_str(&port.to_string());
                        out.push_str(S2);
                    }
                }
                if Instant::now() >= deadline {
                    break;
                }
            }
            if Instant::now() >= deadline {
                break;
            }
        }
    }
    let _ = daemon.shutdown();
    out
}
