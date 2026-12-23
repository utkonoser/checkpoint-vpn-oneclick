#![allow(unsafe_code)]

use std::{
    net::{Ipv4Addr, SocketAddr},
    sync::{Arc, Mutex},
    time::Duration,
};

use anyhow::{Context, anyhow};
use system_configuration::{
    core_foundation::{
        array::CFArray,
        base::{CFType, TCFType},
        dictionary::CFDictionary,
        propertylist::CFPropertyList,
        string::CFString,
    },
    dynamic_store::SCDynamicStoreBuilder,
};
use tokio::{net::UdpSocket, task::JoinHandle, time::timeout};
use tracing::{debug, warn};

const LISTEN: &str = "127.0.0.1:53";
const QUERY_TIMEOUT: Duration = Duration::from_secs(2);
const FALLBACK_UPSTREAM: Ipv4Addr = Ipv4Addr::new(1, 1, 1, 1);

static TASK: Mutex<Option<JoinHandle<()>>> = Mutex::new(None);
static SAVED_UPSTREAM: Mutex<Vec<Ipv4Addr>> = Mutex::new(Vec::new());

/// Public DNS first; office DNS only when the public answer is missing or a sinkhole.
pub async fn start(office: &[Ipv4Addr]) -> anyhow::Result<()> {
    stop();
    let upstream = pick_upstream(office);
    if upstream.is_empty() {
        anyhow::bail!("no public DNS upstream for the split resolver");
    }
    *SAVED_UPSTREAM.lock().unwrap_or_else(|e| e.into_inner()) = upstream.clone();

    let sock = UdpSocket::bind(LISTEN)
        .await
        .with_context(|| format!("bind DNS stub {LISTEN}"))?;
    let sock = Arc::new(sock);
    let office = office.to_vec();
    debug!("DNS stub on {LISTEN}: public={upstream:?} office={office:?}");

    let handle = tokio::spawn(async move {
        let mut buf = [0u8; 4096];
        loop {
            let Ok((n, peer)) = sock.recv_from(&mut buf).await else {
                break;
            };
            let query = buf[..n].to_vec();
            let sock = sock.clone();
            let upstream = upstream.clone();
            let office = office.clone();
            tokio::spawn(async move {
                if let Some(reply) = resolve(&query, &upstream, &office).await
                    && let Err(e) = sock.send_to(&reply, peer).await
                {
                    debug!("DNS stub reply failed: {e}");
                }
            });
        }
    });
    *TASK.lock().unwrap_or_else(|e| e.into_inner()) = Some(handle);
    Ok(())
}

pub fn stop() {
    if let Some(handle) = TASK.lock().unwrap_or_else(|e| e.into_inner()).take() {
        handle.abort();
    }
}

async fn resolve(query: &[u8], upstream: &[Ipv4Addr], office: &[Ipv4Addr]) -> Option<Vec<u8>> {
    let public = query_servers(query, upstream).await;
    if public.as_deref().is_some_and(public_answer_usable) {
        return public;
    }
    if let Some(office_reply) = query_servers(query, office).await
        && public_answer_usable(&office_reply)
    {
        return Some(office_reply);
    }
    public
}

async fn query_servers(query: &[u8], servers: &[Ipv4Addr]) -> Option<Vec<u8>> {
    for server in servers {
        match udp_query(query, *server).await {
            Ok(reply) => return Some(reply),
            Err(e) => debug!("DNS query to {server} failed: {e}"),
        }
    }
    None
}

async fn udp_query(query: &[u8], server: Ipv4Addr) -> anyhow::Result<Vec<u8>> {
    let sock = UdpSocket::bind("0.0.0.0:0").await?;
    let dest = SocketAddr::from((server, 53));
    sock.send_to(query, dest).await?;
    let mut buf = [0u8; 4096];
    let (n, from) = timeout(QUERY_TIMEOUT, sock.recv_from(&mut buf))
        .await
        .map_err(|_| anyhow!("timeout"))??;
    if from.ip() != server {
        anyhow::bail!("unexpected DNS peer {from}");
    }
    Ok(buf[..n].to_vec())
}

fn pick_upstream(office: &[Ipv4Addr]) -> Vec<Ipv4Addr> {
    let mut servers = system_dns_servers();
    servers.retain(|ip| usable_upstream(*ip, office));
    servers.dedup();
    if servers.is_empty() {
        servers = SAVED_UPSTREAM
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .iter()
            .copied()
            .filter(|ip| usable_upstream(*ip, office))
            .collect();
    }
    if servers.is_empty() {
        warn!("No public DNS upstream found, using {FALLBACK_UPSTREAM}");
        servers.push(FALLBACK_UPSTREAM);
    }
    servers
}

fn usable_upstream(ip: Ipv4Addr, office: &[Ipv4Addr]) -> bool {
    !ip.is_loopback() && !ip.is_unspecified() && !office.contains(&ip)
}

fn system_dns_servers() -> Vec<Ipv4Addr> {
    let Some(store) = SCDynamicStoreBuilder::new("snx-rs-dns").build() else {
        return Vec::new();
    };
    let mut servers = dns_servers_at(&store, "State:/Network/Global/DNS");
    if let Some(service) = primary_service(&store) {
        servers.extend(dns_servers_at(&store, &format!("State:/Network/Service/{service}/DNS")));
    }
    servers
}

fn primary_service(store: &system_configuration::dynamic_store::SCDynamicStore) -> Option<String> {
    let dict = store
        .get("State:/Network/Global/IPv4")
        .and_then(CFPropertyList::downcast_into::<CFDictionary>)?;
    cf_dict_string(&dict, "PrimaryService")
}

fn dns_servers_at(store: &system_configuration::dynamic_store::SCDynamicStore, key: &str) -> Vec<Ipv4Addr> {
    let Some(dict) = store.get(key).and_then(CFPropertyList::downcast_into::<CFDictionary>) else {
        return Vec::new();
    };
    cf_dict_string_array(&dict, "ServerAddresses")
        .into_iter()
        .filter_map(|s| s.parse().ok())
        .collect()
}

fn cf_dict_string(dict: &CFDictionary, key: &str) -> Option<String> {
    let key = CFString::new(key);
    let ptr = dict.find(key.as_CFTypeRef() as *const _)?;
    unsafe { CFType::wrap_under_get_rule(*ptr) }
        .downcast_into::<CFString>()
        .map(|s| s.to_string())
}

fn cf_dict_string_array(dict: &CFDictionary, key: &str) -> Vec<String> {
    let key = CFString::new(key);
    let Some(ptr) = dict.find(key.as_CFTypeRef() as *const _) else {
        return Vec::new();
    };
    let Some(array) = (unsafe { CFType::wrap_under_get_rule(*ptr) }).downcast_into::<CFArray>() else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for item in &array {
        if let Some(s) = (unsafe { CFType::wrap_under_get_rule(*item) }).downcast_into::<CFString>() {
            out.push(s.to_string());
        }
    }
    out
}

/// NOERROR with at least one non-sinkhole address, or a non-address answer such as CNAME/AAAA.
pub(crate) fn public_answer_usable(msg: &[u8]) -> bool {
    if msg.len() < 12 || msg[3] & 0x0f != 0 {
        return false;
    }
    let questions = u16::from_be_bytes([msg[4], msg[5]]) as usize;
    let answers = u16::from_be_bytes([msg[6], msg[7]]) as usize;
    if answers == 0 {
        return false;
    }
    let mut i = 12;
    for _ in 0..questions {
        i = match skip_name(msg, i) {
            Some(next) if next + 4 <= msg.len() => next + 4,
            _ => return false,
        };
    }
    let mut saw_address = false;
    let mut saw_usable_address = false;
    let mut saw_other = false;
    for _ in 0..answers {
        let Some(name_end) = skip_name(msg, i) else {
            return false;
        };
        if name_end + 10 > msg.len() {
            return false;
        }
        let rtype = u16::from_be_bytes([msg[name_end], msg[name_end + 1]]);
        let rdlen = u16::from_be_bytes([msg[name_end + 8], msg[name_end + 9]]) as usize;
        let rdata = name_end + 10;
        if rdata + rdlen > msg.len() {
            return false;
        }
        match rtype {
            1 if rdlen == 4 => {
                saw_address = true;
                let ip = Ipv4Addr::new(msg[rdata], msg[rdata + 1], msg[rdata + 2], msg[rdata + 3]);
                if !ip.is_loopback() && !ip.is_unspecified() {
                    saw_usable_address = true;
                }
            }
            28 if rdlen == 16 => {
                saw_address = true;
                if msg[rdata..rdata + 15].iter().any(|b| *b != 0) || msg[rdata + 15] != 1 {
                    saw_usable_address = true;
                }
            }
            _ => saw_other = true,
        }
        i = rdata + rdlen;
    }
    saw_usable_address || (!saw_address && saw_other)
}

fn skip_name(msg: &[u8], mut i: usize) -> Option<usize> {
    loop {
        let len = *msg.get(i)?;
        if len & 0xc0 == 0xc0 {
            return (i + 1 < msg.len()).then_some(i + 2);
        }
        if len == 0 {
            return Some(i + 1);
        }
        if len & 0xc0 != 0 {
            return None;
        }
        i = i.checked_add(1 + len as usize)?;
        if i > msg.len() {
            return None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::public_answer_usable;

    fn packet(rcode: u8, answers: &[(u16, Vec<u8>)]) -> Vec<u8> {
        let mut msg = vec![0, 1, 0x81, rcode, 0, 1, 0, answers.len() as u8, 0, 0, 0, 0];
        msg.extend_from_slice(&[1, b'a', 0, 0, 1, 0, 1]);
        for (rtype, rdata) in answers {
            msg.extend_from_slice(&[0xc0, 0x0c]);
            msg.extend_from_slice(&rtype.to_be_bytes());
            msg.extend_from_slice(&1u16.to_be_bytes());
            msg.extend_from_slice(&60u32.to_be_bytes());
            msg.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
            msg.extend_from_slice(rdata);
        }
        msg
    }

    #[test]
    fn public_sinkhole_and_nxdomain_need_office_dns() {
        assert!(public_answer_usable(&packet(0, &[(1, vec![142, 251, 151, 4])])));
        assert!(!public_answer_usable(&packet(0, &[(1, vec![127, 0, 0, 127])])));
        assert!(!public_answer_usable(&packet(3, &[])));
        assert!(public_answer_usable(&packet(0, &[(5, vec![0xc0, 0x0c])])));
    }

    #[test]
    fn system_dns_servers_reads_ipv4_resolvers() {
        assert!(!super::system_dns_servers().is_empty());
    }
}
