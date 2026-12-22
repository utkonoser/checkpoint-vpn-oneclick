#![allow(unsafe_code)]

use std::{
    fs,
    io,
    net::{Ipv4Addr, SocketAddr, UdpSocket as StdUdpSocket},
    os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd},
    path::PathBuf,
    sync::{
        Arc, LazyLock, Mutex, RwLock,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use anyhow::anyhow;
use async_trait::async_trait;
use ipnet::Ipv4Net;
use secrecy::SecretString;
use tokio::{io::unix::AsyncFd, net::UdpSocket};
use tracing::debug;
use uuid::Uuid;

use crate::{
    model::{IPsecSession, LiveStats, params::TunnelType},
    platform::{
        DeviceConfig, IPsecConfigurator, Keychain, NetworkInterface, PlatformAccess, PlatformFeatures,
        ResolverConfig, ResolverConfigurator, RoutingConfig, RoutingConfigurator, SingleInstance, StatsPoller,
        UdpEncapType, UdpSocketExt,
    },
};

#[derive(Debug, Clone, Default)]
pub struct AndroidTunSpec {
    pub address: Ipv4Net,
    pub mtu: u16,
    pub gateway_ip: Option<Ipv4Addr>,
    pub full_route: bool,
    pub routes: Vec<Ipv4Net>,
    pub dns_servers: Vec<Ipv4Addr>,
    pub search_domains: Vec<String>,
}

pub type TunEstablishCallback = Arc<dyn Fn(AndroidTunSpec) -> anyhow::Result<RawFd> + Send + Sync>;

static DATA_DIR: LazyLock<RwLock<PathBuf>> = LazyLock::new(|| RwLock::new(PathBuf::from("/data/local/tmp")));
static TUN_CALLBACK: LazyLock<RwLock<Option<TunEstablishCallback>>> = LazyLock::new(|| RwLock::new(None));
static PENDING_SPEC: LazyLock<Mutex<AndroidTunSpec>> = LazyLock::new(|| Mutex::new(AndroidTunSpec::default()));
static ONLINE: AtomicBool = AtomicBool::new(true);

pub fn set_data_dir(path: PathBuf) {
    if let Ok(mut guard) = DATA_DIR.write() {
        *guard = path;
    }
}

pub fn set_online(online: bool) {
    ONLINE.store(online, Ordering::SeqCst);
}

pub fn set_tun_callback(callback: TunEstablishCallback) {
    if let Ok(mut guard) = TUN_CALLBACK.write() {
        *guard = Some(callback);
    }
}

pub fn clear_tun_callback() {
    if let Ok(mut guard) = TUN_CALLBACK.write() {
        *guard = None;
    }
}

pub fn reset_pending_spec() {
    if let Ok(mut guard) = PENDING_SPEC.lock() {
        *guard = AndroidTunSpec::default();
    }
}

pub struct AndroidTunHandle {
    fd: AsyncFd<OwnedFd>,
}

impl AndroidTunHandle {
    pub fn establish() -> anyhow::Result<Self> {
        let spec = PENDING_SPEC
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        let cb = TUN_CALLBACK
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .ok_or_else(|| anyhow!("Android TUN callback is not registered"))?;
        let raw_fd = cb(spec)?;
        if raw_fd < 0 {
            anyhow::bail!("VpnService.establish() returned invalid fd {raw_fd}");
        }
        // SAFETY: VpnService.Builder.establish().detachFd() transfers fd ownership to Rust.
        let owned = unsafe { OwnedFd::from_raw_fd(raw_fd) };
        set_nonblocking(owned.as_raw_fd())?;
        let fd = AsyncFd::new(owned)?;
        Ok(Self { fd })
    }

    pub async fn recv(&self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let mut guard = self.fd.readable().await?;
            match guard.try_io(|inner| read_raw(inner.get_ref().as_raw_fd(), buf)) {
                Ok(result) => return result,
                Err(_would_block) => continue,
            }
        }
    }

    pub async fn send(&self, buf: &[u8]) -> io::Result<usize> {
        loop {
            let mut guard = self.fd.writable().await?;
            match guard.try_io(|inner| write_raw(inner.get_ref().as_raw_fd(), buf)) {
                Ok(result) => return result,
                Err(_would_block) => continue,
            }
        }
    }
}

fn set_nonblocking(fd: RawFd) -> io::Result<()> {
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 {
        return Err(io::Error::last_os_error());
    }
    if unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn read_raw(fd: RawFd, buf: &mut [u8]) -> io::Result<usize> {
    let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

fn write_raw(fd: RawFd, buf: &[u8]) -> io::Result<usize> {
    let n = unsafe { libc::write(fd, buf.as_ptr().cast(), buf.len()) };
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

impl UdpSocketExt for UdpSocket {
    fn set_encapsulation(&self, _encap: UdpEncapType) -> anyhow::Result<()> {
        Ok(())
    }

    fn set_no_check(&self, _flag: bool) -> anyhow::Result<()> {
        Ok(())
    }

    fn bind_to_tunnel(&self, _device: &str) -> anyhow::Result<()> {
        Ok(())
    }

    async fn send_receive(&self, data: &[u8], timeout: Duration, target: SocketAddr) -> anyhow::Result<Vec<u8>> {
        super::udp_send_receive(self, data, timeout, target).await
    }
}

pub struct AndroidPlatformAccess;

impl PlatformAccess for AndroidPlatformAccess {
    async fn get_features(&self) -> PlatformFeatures {
        // ponytail: userspace ESP via TunIPsecTunnel; keepalive/SCV disabled because VpnService disallows
        // own package to avoid routing loops. Upgrade path: synthesize raw IPv4+UDP keepalive/SCV packets
        // directly into esp_codec_out if a gateway enforces SCV or drops idle sessions.
        PlatformFeatures {
            ipsec_native: false,
            ipsec_keepalive: false,
            split_dns: false,
        }
    }

    fn new_resolver_configurator<S: AsRef<str>>(
        &self,
        _device: S,
    ) -> anyhow::Result<Box<dyn ResolverConfigurator + Send + Sync>> {
        Ok(Box::new(AndroidResolverConfigurator))
    }

    fn new_keychain(&self) -> impl Keychain + Send + Sync {
        AndroidKeychain
    }

    fn get_machine_uuid(&self) -> anyhow::Result<Uuid> {
        let dir = self.data_dir();
        let path = dir.join("machine-id");
        if let Ok(text) = fs::read_to_string(&path)
            && let Ok(uuid) = Uuid::try_parse(text.trim())
        {
            return Ok(uuid);
        }
        let uuid = Uuid::new_v4();
        let _ = fs::create_dir_all(&dir);
        let _ = fs::write(&path, uuid.to_string());
        Ok(uuid)
    }

    fn is_root(&self) -> bool {
        true
    }

    fn init(&self) {
        // Point vendored OpenSSL at Android's system CA bundle so ignore_server_cert=false works.
        if std::env::var_os("SSL_CERT_DIR").is_none() {
            // SAFETY: called once during nativeInit before worker threads start.
            unsafe {
                std::env::set_var("SSL_CERT_DIR", "/system/etc/security/cacerts");
            }
        }
    }

    fn new_ipsec_configurator(
        &self,
        _device_config: DeviceConfig,
        _ipsec_session: IPsecSession,
        _src_ip: Ipv4Addr,
        _src_port: u16,
        _dest_ip: Ipv4Addr,
        _dest_port: u16,
    ) -> impl IPsecConfigurator + use<> + Send + Sync {
        AndroidIPsecStub
    }

    async fn new_routing_configurator<S: AsRef<str> + Send>(
        &self,
        _device: S,
        _tunnel_type: TunnelType,
    ) -> anyhow::Result<impl RoutingConfigurator + Send + Sync + 'static> {
        Ok(AndroidRoutingConfigurator)
    }

    fn new_network_interface(&self) -> impl NetworkInterface + Send + Sync + 'static {
        AndroidNetworkInterface
    }

    fn new_single_instance<S: AsRef<str>>(&self, _name: S) -> anyhow::Result<impl SingleInstance + 'static> {
        Ok(AndroidSingleInstance)
    }

    fn data_dir(&self) -> PathBuf {
        DATA_DIR.read().unwrap_or_else(|e| e.into_inner()).clone()
    }
}

struct AndroidResolverConfigurator;

#[async_trait]
impl ResolverConfigurator for AndroidResolverConfigurator {
    async fn configure(&self, config: &ResolverConfig) -> anyhow::Result<()> {
        let mut spec = PENDING_SPEC.lock().unwrap_or_else(|e| e.into_inner());
        spec.dns_servers = config.dns_servers.clone();
        spec.search_domains = config.search_domains.iter().map(|d| d.name.clone()).collect();
        debug!(
            "Android DNS spec: servers={:?} domains={:?}",
            spec.dns_servers, spec.search_domains
        );
        Ok(())
    }

    async fn cleanup(&self, _config: &ResolverConfig) -> anyhow::Result<()> {
        Ok(())
    }
}

struct AndroidRoutingConfigurator;

#[async_trait]
impl RoutingConfigurator for AndroidRoutingConfigurator {
    async fn configure(&self, config: &RoutingConfig) -> anyhow::Result<()> {
        let mut spec = PENDING_SPEC.lock().unwrap_or_else(|e| e.into_inner());
        match config {
            RoutingConfig::Full { destination, .. } => {
                spec.gateway_ip = Some(*destination);
                spec.full_route = true;
                spec.routes.clear();
            }
            RoutingConfig::Split { destination, routes } => {
                spec.gateway_ip = Some(*destination);
                spec.full_route = false;
                spec.routes = routes.clone();
            }
            RoutingConfig::Cleanup { .. } => {}
        }
        debug!(
            "Android routing spec: gw={:?} full={} routes={}",
            spec.gateway_ip,
            spec.full_route,
            spec.routes.len()
        );
        Ok(())
    }
}

struct AndroidIPsecStub;

#[async_trait]
impl IPsecConfigurator for AndroidIPsecStub {
    async fn configure(&self) -> anyhow::Result<()> {
        anyhow::bail!("Native kernel IPsec is not used on Android")
    }

    async fn rekey(&mut self, _session: &IPsecSession) -> anyhow::Result<()> {
        anyhow::bail!("Native kernel IPsec is not used on Android")
    }

    async fn cleanup(&self) {}
}

struct AndroidKeychain;

impl Keychain for AndroidKeychain {
    async fn acquire_password(&self, _profile_id: Uuid) -> anyhow::Result<String> {
        anyhow::bail!("Android secrets are managed by Android Keystore")
    }

    async fn store_password(&self, _profile_id: Uuid, _password: &SecretString) -> anyhow::Result<()> {
        Ok(())
    }

    async fn delete_password(&self, _profile_id: Uuid) -> anyhow::Result<()> {
        Ok(())
    }
}

struct AndroidStatsPoller;

#[async_trait]
impl StatsPoller for AndroidStatsPoller {
    async fn poll(&self) -> anyhow::Result<LiveStats> {
        Ok(LiveStats::default())
    }
}

struct AndroidNetworkInterface;

impl NetworkInterface for AndroidNetworkInterface {
    async fn start_network_state_monitoring(&self) -> anyhow::Result<()> {
        Ok(())
    }

    async fn get_default_ipv4(&self) -> anyhow::Result<Ipv4Addr> {
        let sock = StdUdpSocket::bind("0.0.0.0:0")?;
        sock.connect("8.8.8.8:53")?;
        match sock.local_addr()? {
            SocketAddr::V4(v4) => Ok(*v4.ip()),
            SocketAddr::V6(_) => anyhow::bail!("Default route did not yield an IPv4 address"),
        }
    }

    async fn delete_device(&self, _device_name: &str) -> anyhow::Result<()> {
        Ok(())
    }

    async fn configure_device(&self, device_config: &DeviceConfig) -> anyhow::Result<()> {
        let mut spec = PENDING_SPEC.lock().unwrap_or_else(|e| e.into_inner());
        spec.address = device_config.address;
        spec.mtu = device_config.mtu;
        debug!(
            "Android device spec: addr={} mtu={}",
            spec.address, spec.mtu
        );
        Ok(())
    }

    async fn replace_ip_address(
        &self,
        _device_name: &str,
        _old_address: Ipv4Net,
        new_address: Ipv4Net,
    ) -> anyhow::Result<()> {
        let mut spec = PENDING_SPEC.lock().unwrap_or_else(|e| e.into_inner());
        spec.address = new_address;
        Ok(())
    }

    async fn new_stats_poller(
        &self,
        _device_name: &str,
    ) -> anyhow::Result<impl StatsPoller + Send + Sync + 'static> {
        Ok(AndroidStatsPoller)
    }

    fn is_online(&self) -> bool {
        ONLINE.load(Ordering::SeqCst)
    }
}

struct AndroidSingleInstance;

impl SingleInstance for AndroidSingleInstance {
    fn is_single(&self) -> bool {
        true
    }
}
