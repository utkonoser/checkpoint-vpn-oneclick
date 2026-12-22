use std::sync::Arc;

use tracing::debug;
#[cfg(not(target_os = "android"))]
use tun::AbstractDevice;

#[cfg(target_os = "android")]
use crate::platform::android::AndroidTunHandle;

#[cfg(not(target_os = "android"))]
pub type AsyncTunInner = tun::AsyncDevice;

#[cfg(target_os = "android")]
pub type AsyncTunInner = AndroidTunHandle;

pub struct TunDevice {
    inner: Arc<AsyncTunInner>,
    dev_name: String,
}

impl TunDevice {
    #[cfg(not(target_os = "android"))]
    pub fn new(name: &str) -> anyhow::Result<Self> {
        let mut config = tun::Configuration::default();

        // macOS utun devices must be named `utunN`; the custom hint is rejected, so let the
        // kernel assign a name (read back below). Linux/Windows keep honoring the hint.
        #[cfg(not(target_os = "macos"))]
        config.tun_name(name).up();
        #[cfg(target_os = "macos")]
        {
            let _ = name;
            config.up();
        }

        let dev = tun::create_as_async(&config)?;

        let dev_name = dev.tun_name()?;

        debug!("Created tun device: {dev_name}");

        Ok(Self {
            inner: Arc::new(dev),
            dev_name,
        })
    }

    #[cfg(target_os = "android")]
    pub fn new(name: &str) -> anyhow::Result<Self> {
        let dev = AndroidTunHandle::establish()?;
        let dev_name = if name.is_empty() {
            "tun0".to_owned()
        } else {
            name.to_owned()
        };
        debug!("Attached Android VpnService tun device: {dev_name}");
        Ok(Self {
            inner: Arc::new(dev),
            dev_name,
        })
    }

    pub fn name(&self) -> &str {
        &self.dev_name
    }

    pub fn inner(&self) -> Arc<AsyncTunInner> {
        self.inner.clone()
    }
}
