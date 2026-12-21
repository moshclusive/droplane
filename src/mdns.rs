use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::sync::{Arc, RwLock};

// Lightweight mDNS responder so http://<pc-hostname>.local:4747 resolves reliably on LAN phones
// even if the PC's LAN IP changes across router DHCP leases.
pub fn spawn_mdns_responder(hostname: Arc<RwLock<String>>, lan_ip: Arc<RwLock<Ipv4Addr>>) {
    std::thread::spawn(move || {
        let Ok(sock) = UdpSocket::bind("0.0.0.0:5353") else {
            return;
        };
        let _ = sock.join_multicast_v4(&Ipv4Addr::new(224, 0, 0, 251), &Ipv4Addr::UNSPECIFIED);

        let mut buf = [0u8; 1500];
        loop {
            let Ok((len, src)) = sock.recv_from(&mut buf) else {
                continue;
            };
            if len < 12 {
                continue;
            }
            // Only respond to standard DNS queries (QR == 0)
            if (buf[2] & 0x80) != 0 {
                continue;
            }
            let qdcount = u16::from_be_bytes([buf[4], buf[5]]);
            if qdcount == 0 {
                continue;
            }

            let Some((qname, qtype, qclass)) = parse_first_question(&buf[..len]) else {
                continue;
            };

            let host = hostname.read().map(|h| h.to_lowercase()).unwrap_or_default();
            let target = format!("{host}.local");
            if !host.is_empty() && qname.eq_ignore_ascii_case(&target) && (qtype == 1 || qtype == 255) {
                let ip = *lan_ip.read().unwrap();
                if !ip.is_unspecified() && !ip.is_loopback() {
                    let resp = build_a_response(&target, ip);
                    let dest = if (qclass & 0x8000) != 0 {
                        src
                    } else {
                        std::net::SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::new(224, 0, 0, 251), 5353))
                    };
                    let _ = sock.send_to(&resp, dest);
                }
            }
        }
    });
}

fn parse_first_question(pkt: &[u8]) -> Option<(String, u16, u16)> {
    let mut pos = 12usize;
    let mut labels = Vec::new();
    loop {
        if pos >= pkt.len() {
            return None;
        }
        let l = pkt[pos] as usize;
        pos += 1;
        if l == 0 {
            break;
        }
        if (l & 0xc0) == 0xc0 || pos + l > pkt.len() {
            return None;
        }
        let s = std::str::from_utf8(&pkt[pos..pos + l]).ok()?;
        labels.push(s.to_string());
        pos += l;
    }
    if pos + 4 > pkt.len() {
        return None;
    }
    let qtype = u16::from_be_bytes([pkt[pos], pkt[pos + 1]]);
    let qclass = u16::from_be_bytes([pkt[pos + 2], pkt[pos + 3]]);
    Some((labels.join("."), qtype, qclass))
}

fn build_a_response(fqdn: &str, ip: Ipv4Addr) -> Vec<u8> {
    let mut out = Vec::with_capacity(64);
    // Header: ID=0, Flags=0x8400 (Response, Authoritative), QD=0, AN=1, NS=0, AR=0
    out.extend_from_slice(&[0x00, 0x00, 0x84, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00]);
    for label in fqdn.split('.') {
        let b = label.as_bytes();
        out.push(b.len() as u8);
        out.extend_from_slice(b);
    }
    out.push(0);
    // TYPE A (1), CLASS IN + cache flush (0x8001), TTL 120s, RDLENGTH 4
    out.extend_from_slice(&[0x00, 0x01, 0x80, 0x01, 0x00, 0x00, 0x00, 0x78, 0x00, 0x04]);
    out.extend_from_slice(&ip.octets());
    out
}
