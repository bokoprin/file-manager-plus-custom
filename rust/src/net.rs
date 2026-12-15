use std::thread::sleep;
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
    let mut out = String::new();
    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    for (svc, kind) in types {
        let mut browser = match daemon.browse(&svc) {
            Ok(b) => b,
            Err(_) => continue,
        };
        loop {
            if Instant::now() > deadline {
                break;
            }
            match browser.try_recv() {
                Ok(ServiceEvent::ServiceResolved(info)) => {
                    let host = info.get_hostname().trim_end_matches('.').to_string();
                    out.push_str(&kind);
                    out.push_str(S1);
                    out.push_str(&esc(&host));
                    out.push_str(S1);
                    out.push_str(&info.get_port().to_string());
                    out.push_str(S2);
                }
                Ok(_) => sleep(Duration::from_millis(50)),
                Err(_) => break,
            }
        }
    }
    out
}