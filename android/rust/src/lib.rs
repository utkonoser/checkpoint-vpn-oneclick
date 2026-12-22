use std::{
    path::PathBuf,
    sync::{
        Arc, LazyLock, Mutex, Once,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};

use anyhow::{Context, anyhow};
use ipnet::Ipv4Net;
use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JClass, JObject, JString, JValue},
    sys::jstring,
};
use secrecy::ExposeSecret;
use serde::{Deserialize, Serialize};
use snxcore::{
    model::{
        MfaType, SessionState,
        params::{TunnelParams, TunnelType},
        proto::LoginOption,
    },
    platform::{
        Platform, PlatformAccess,
        android::{self, AndroidTunSpec},
    },
    tunnel::{TunnelCommand, TunnelConnectorFactory, TunnelEvent, connector::CheckPointConnectorFactory},
};
use tokio::sync::{mpsc, oneshot};
use tracing::{debug, error, info, warn};
use tracing_subscriber::layer::SubscriberExt;
use tracing_subscriber::util::SubscriberInitExt;

static LOG_INIT: Once = Once::new();

static RUNTIME: LazyLock<tokio::runtime::Runtime> = LazyLock::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("Failed to create Tokio runtime")
});

struct ActiveControl {
    session_id: u64,
    cmd_tx: Option<mpsc::Sender<TunnelCommand>>,
    cancel_tx: Option<oneshot::Sender<()>>,
}

static NEXT_SESSION_ID: AtomicU64 = AtomicU64::new(1);

static ACTIVE: LazyLock<Mutex<ActiveControl>> = LazyLock::new(|| {
    Mutex::new(ActiveControl {
        session_id: 0,
        cmd_tx: None,
        cancel_tx: None,
    })
});

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ConnectRequest {
    server: String,
    login_type: String,
    username: String,
    password: String,
    mfa_code: String,
    #[serde(default = "default_true")]
    ignore_server_cert: bool,
    #[serde(default)]
    add_routes: Vec<String>,
    #[serde(default)]
    ignore_routes: Vec<String>,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct TunSpecPayload {
    address: String,
    prefix_len: u8,
    mtu: u16,
    gateway_ip: Option<String>,
    full_route: bool,
    routes: Vec<String>,
    dns_servers: Vec<String>,
    search_domains: Vec<String>,
}

impl From<AndroidTunSpec> for TunSpecPayload {
    fn from(spec: AndroidTunSpec) -> Self {
        Self {
            address: spec.address.addr().to_string(),
            prefix_len: spec.address.prefix_len(),
            mtu: if spec.mtu == 0 { 1350 } else { spec.mtu },
            gateway_ip: spec.gateway_ip.map(|ip| ip.to_string()),
            full_route: spec.full_route,
            routes: spec.routes.into_iter().map(|r| r.to_string()).collect(),
            dns_servers: spec.dns_servers.into_iter().map(|ip| ip.to_string()).collect(),
            search_domains: spec.search_domains,
        }
    }
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct DiscoverResponse {
    login_types: Vec<LoginOptionInfo>,
    error: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct LoginOptionInfo {
    id: String,
    display_name: String,
    factors: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ConnectedDetail {
    ip: String,
    server: String,
}

fn jstring_to_string(env: &mut JNIEnv, input: JString) -> anyhow::Result<String> {
    Ok(env.get_string(&input)?.into())
}

fn string_to_jstring(env: &JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn notify_state(vm: &JavaVM, callbacks: &GlobalRef, state: &str, detail: &str) {
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let Ok(j_state) = env.new_string(state) else {
        return;
    };
    let Ok(j_detail) = env.new_string(detail) else {
        return;
    };
    let _ = env.call_method(
        callbacks.as_obj(),
        "onStateChanged",
        "(Ljava/lang/String;Ljava/lang/String;)V",
        &[JValue::Object(&j_state), JValue::Object(&j_detail)],
    );
    let _ = env.exception_clear();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_checkpointvpn_oneclick_vpn_NativeBridge_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    data_dir: JString,
) {
    LOG_INIT.call_once(|| {
        if let Ok(android_layer) = tracing_android::layer("snxandroid") {
            let _ = tracing_subscriber::registry()
                .with(tracing_subscriber::filter::LevelFilter::DEBUG)
                .with(android_layer)
                .try_init();
        }
    });

    if let Ok(dir) = jstring_to_string(&mut env, data_dir) {
        android::set_data_dir(PathBuf::from(dir));
    }
    Platform::get().init();
    info!("snxandroid initialized");
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_checkpointvpn_oneclick_vpn_NativeBridge_nativeSetOnline(
    _env: JNIEnv,
    _class: JClass,
    online: jni::sys::jboolean,
) {
    android::set_online(online != 0);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_checkpointvpn_oneclick_vpn_NativeBridge_nativeDiscoverLoginTypes(
    mut env: JNIEnv,
    _class: JClass,
    server: JString,
    ignore_cert: jni::sys::jboolean,
) -> jstring {
    let server = match jstring_to_string(&mut env, server) {
        Ok(s) => s,
        Err(e) => {
            let resp = DiscoverResponse {
                login_types: vec![],
                error: Some(e.to_string()),
            };
            return string_to_jstring(&env, &serde_json::to_string(&resp).unwrap_or_default());
        }
    };

    let result = RUNTIME.block_on(async move {
        let params = Arc::new(TunnelParams {
            server_name: server,
            ignore_server_cert: ignore_cert != 0,
            tunnel_type: TunnelType::IPsec,
            ..TunnelParams::default()
        });
        let factory = CheckPointConnectorFactory::default();
        let connector = factory.new_gateway_connector(params);
        let info = connector.get_gateway_information().await?;
        let mut list = info
            .login_options_data
            .map(|d| d.login_options_list)
            .unwrap_or_default();
        if list.is_empty() {
            list.insert(String::new(), LoginOption::unspecified());
        }
        let mut out = Vec::new();
        for opt in list.into_values().filter(|o| o.show_realm != 0) {
            let factors = opt
                .factors
                .into_values()
                .map(|f| f.factor_type)
                .collect::<Vec<_>>()
                .join(", ");
            out.push(LoginOptionInfo {
                id: opt.id,
                display_name: opt.display_name,
                factors,
            });
        }
        Ok::<_, anyhow::Error>(out)
    });

    let resp = match result {
        Ok(login_types) => DiscoverResponse {
            login_types,
            error: None,
        },
        Err(e) => DiscoverResponse {
            login_types: vec![],
            error: Some(e.to_string()),
        },
    };

    string_to_jstring(&env, &serde_json::to_string(&resp).unwrap_or_default())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_checkpointvpn_oneclick_vpn_NativeBridge_nativeConnect(
    mut env: JNIEnv,
    _class: JClass,
    config_json: JString,
    callbacks: JObject,
) -> jstring {
    let config_str = match jstring_to_string(&mut env, config_json) {
        Ok(s) => s,
        Err(e) => return string_to_jstring(&env, &e.to_string()),
    };
    let req: ConnectRequest = match serde_json::from_str(&config_str) {
        Ok(r) => r,
        Err(e) => return string_to_jstring(&env, &format!("Invalid connect config: {e}")),
    };

    let vm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(e) => return string_to_jstring(&env, &format!("Failed to get JavaVM: {e}")),
    };
    let cb_ref = match env.new_global_ref(callbacks) {
        Ok(r) => Arc::new(r),
        Err(e) => return string_to_jstring(&env, &format!("Failed to pin callbacks: {e}")),
    };

    let session_id = NEXT_SESSION_ID.fetch_add(1, Ordering::SeqCst);

    // Register TUN establishment bridge.
    let tun_vm = vm.clone();
    let tun_cb = cb_ref.clone();
    android::set_tun_callback(Arc::new(move |spec: AndroidTunSpec| {
        let payload = serde_json::to_string(&TunSpecPayload::from(spec))?;
        let mut env = tun_vm
            .attach_current_thread()
            .map_err(|e| anyhow!("JNI attach failed: {e}"))?;
        let j_payload = env
            .new_string(&payload)
            .map_err(|e| anyhow!("JNI new_string failed: {e}"))?;
        let fd = env
            .call_method(
                tun_cb.as_obj(),
                "establishTun",
                "(Ljava/lang/String;)I",
                &[JValue::Object(&j_payload)],
            )
            .map_err(|e| {
                let _ = env.exception_clear();
                anyhow!("establishTun JNI call failed: {e}")
            })?
            .i()
            .map_err(|e| anyhow!("establishTun return type error: {e}"))?;
        if fd < 0 {
            anyhow::bail!("VpnService failed to establish TUN interface (fd={fd})");
        }
        Ok(fd)
    }));

    notify_state(&vm, &cb_ref, "connecting", "");

    let result = RUNTIME.block_on(run_tunnel(session_id, req, vm.clone(), cb_ref.clone()));

    {
        let mut active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        if active.session_id == session_id {
            active.cmd_tx = None;
            active.cancel_tx = None;
            android::clear_tun_callback();
        }
    }

    notify_state(&vm, &cb_ref, "disconnected", "");

    match result {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => {
            error!("Tunnel error: {e:#}");
            string_to_jstring(&env, &e.to_string())
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_checkpointvpn_oneclick_vpn_NativeBridge_nativeDisconnect(
    _env: JNIEnv,
    _class: JClass,
) {
    info!("nativeDisconnect requested");
    let (cmd_tx, cancel_tx) = {
        let mut active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        (active.cmd_tx.take(), active.cancel_tx.take())
    };
    if let Some(tx) = cancel_tx {
        let _ = tx.send(());
    }
    if let Some(tx) = cmd_tx {
        let _ = tx.try_send(TunnelCommand::Terminate(true));
    }
}

async fn run_tunnel(
    session_id: u64,
    req: ConnectRequest,
    vm: Arc<JavaVM>,
    callbacks: Arc<GlobalRef>,
) -> anyhow::Result<()> {
    let add_routes: Vec<Ipv4Net> = req
        .add_routes
        .iter()
        .map(|s| s.parse::<Ipv4Net>().with_context(|| format!("Invalid CIDR: {s}")))
        .collect::<anyhow::Result<Vec<_>>>()?;

    let ignore_routes: Vec<Ipv4Net> = req
        .ignore_routes
        .iter()
        .filter_map(|s| s.parse::<Ipv4Net>().ok())
        .collect();

    let params = Arc::new(TunnelParams {
        server_name: req.server.clone(),
        login_type: req.login_type,
        user_name: req.username,
        password: req.password.into(),
        mfa_code: Some(req.mfa_code),
        keychain: false,
        tunnel_type: TunnelType::IPsec,
        ignore_server_cert: req.ignore_server_cert,
        default_route: false,
        no_routing: !add_routes.is_empty(),
        add_routes,
        ignore_routes,
        no_keepalive: true,
        ..TunnelParams::default()
    });

    let (cancel_tx, mut cancel_rx) = oneshot::channel::<()>();
    let (cmd_tx, cmd_rx) = mpsc::channel::<TunnelCommand>(16);

    {
        let mut active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        active.session_id = session_id;
        active.cancel_tx = Some(cancel_tx);
        active.cmd_tx = Some(cmd_tx.clone());
    }

    let factory = CheckPointConnectorFactory::default();
    let gw_connector = factory.new_gateway_connector(params.clone());

    let info = tokio::select! {
        _ = &mut cancel_rx => return Ok(()),
        res = gw_connector.get_gateway_information() => res?,
    };

    if !info.is_supported_login_type(&params.login_type) {
        anyhow::bail!("Gateway does not support login type '{}'", params.login_type);
    }

    let mut tunnel_connector = tokio::select! {
        _ = &mut cancel_rx => return Ok(()),
        res = factory.new_tunnel_connector(params.clone()) => res?,
    };

    let mut session = tokio::select! {
        _ = &mut cancel_rx => return Ok(()),
        res = tunnel_connector.authenticate() => res?,
    };

    let mut mfa_index: usize = 0;
    while let SessionState::PendingChallenge(challenge) = session.state.clone() {
        let input = match challenge.mfa_type {
            MfaType::PasswordInput => {
                mfa_index += 1;
                if !params.password.expose_secret().is_empty() && mfa_index == params.password_factor {
                    params.password.expose_secret().to_owned()
                } else if let Some(ref code) = params.mfa_code
                    && mfa_index != params.password_factor
                {
                    code.clone()
                } else {
                    anyhow::bail!("Unexpected interactive MFA prompt: {}", challenge.prompt);
                }
            }
            MfaType::UserNameInput => params.user_name.clone(),
            other => anyhow::bail!("Unsupported MFA type on Android: {other:?}"),
        };

        session = tokio::select! {
            _ = &mut cancel_rx => return Ok(()),
            res = tunnel_connector.challenge_code(session, &input) => res?,
        };
    }

    let mut tunnel = tokio::select! {
        _ = &mut cancel_rx => return Ok(()),
        res = tunnel_connector.create_tunnel(session, cmd_tx.clone()) => res?,
    };

    // Auth finished; disconnect from here on uses cmd_tx.
    {
        let mut active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        if active.session_id == session_id {
            active.cancel_tx = None;
        }
    }

    let (event_tx, mut event_rx) = mpsc::channel::<TunnelEvent>(32);

    let event_vm = vm.clone();
    let event_cb = callbacks.clone();
    let server_name = req.server.clone();

    let event_loop = async move {
        while let Some(event) = event_rx.recv().await {
            let is_disconnected = matches!(event, TunnelEvent::Disconnected);
            match &event {
                TunnelEvent::Connected(info) => {
                    let detail = serde_json::to_string(&ConnectedDetail {
                        ip: info.ip_address.addr().to_string(),
                        server: server_name.clone(),
                    })
                    .unwrap_or_default();
                    notify_state(&event_vm, &event_cb, "connected", &detail);
                }
                TunnelEvent::Disconnected => {
                    debug!("Tunnel emitted Disconnected event");
                }
                _ => {}
            }
            if let Err(e) = tunnel_connector.handle_tunnel_event(event).await {
                warn!("handle_tunnel_event error: {e}");
            }
            if is_disconnected {
                break;
            }
        }
        let _ = tokio::time::timeout(
            Duration::from_secs(3),
            tunnel_connector.terminate_tunnel(true),
        )
        .await;
    };

    let tunnel_fut = async move {
        let res = tunnel.run(cmd_rx, event_tx).await;
        drop(tunnel);
        res
    };
    let (tunnel_res, ()) = tokio::join!(tunnel_fut, event_loop);
    tunnel_res
}
