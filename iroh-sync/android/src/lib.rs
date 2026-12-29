use anyhow::{Context, Result};
use iroh::endpoint::presets;
use iroh::{Endpoint, SecretKey};
use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use jni::JNIEnv;
use std::fs;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use tokio::io::copy_bidirectional;
use tokio::net::TcpStream;
use tokio::runtime::Runtime;
use tokio::sync::oneshot;

pub const ALPN: &[u8] = b"kotozute-sync/1";

struct RunningRelay {
    endpoint_id: String,
    shutdown: Option<oneshot::Sender<()>>,
}

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static RELAY: OnceLock<Mutex<Option<RunningRelay>>> = OnceLock::new();

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("tokio runtime")
    })
}

fn relay_slot() -> &'static Mutex<Option<RunningRelay>> {
    RELAY.get_or_init(|| Mutex::new(None))
}

/// Loads the persistent 32-byte Ed25519 secret key from `key_dir/iroh_node.key`,
/// or generates and saves a fresh one on first enable.
pub fn load_or_create_key(key_dir: &str) -> Result<SecretKey> {
    let dir = PathBuf::from(key_dir);
    fs::create_dir_all(&dir)?;
    let path = dir.join("iroh_node.key");
    if path.exists() {
        let bytes = fs::read(&path)?;
        if bytes.len() == 32 {
            let mut arr = [0u8; 32];
            arr.copy_from_slice(&bytes);
            return Ok(SecretKey::from_bytes(&arr));
        }
    }
    let key = SecretKey::generate();
    fs::write(&path, key.to_bytes())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
    }
    Ok(key)
}

/// Forwards each bidirectional QUIC stream on `conn` to `127.0.0.1:<local_port>`.
/// Kotozute's own DesktopSyncServer handles pairing codes, per-browser bearer tokens,
/// HttpOnly session cookies, and WebSocket upgrades on loopback.
async fn handle_connection(conn: iroh::endpoint::Connection, local_port: u16) {
    loop {
        let Ok((mut quic_send, quic_recv)) = conn.accept_bi().await else {
            break;
        };
        tokio::spawn(async move {
            let Ok(mut tcp) = TcpStream::connect(("127.0.0.1", local_port)).await else {
                let _ = quic_send.reset(1u32.into());
                return;
            };
            let _ = tcp.set_nodelay(true);
            let mut quic_stream = tokio::io::join(quic_recv, quic_send);
            let _ = copy_bidirectional(&mut quic_stream, &mut tcp).await;
        });
    }
}

pub async fn start_relay_async(key_dir: String, local_port: u16) -> Result<String> {
    let secret_key = load_or_create_key(&key_dir)?;
    let endpoint = Endpoint::builder(presets::N0)
        .secret_key(secret_key)
        .alpns(vec![ALPN.to_vec()])
        .bind()
        .await
        .context("bind iroh endpoint")?;

    let endpoint_id = endpoint.id().to_string();
    let (tx, mut rx) = oneshot::channel::<()>();

    let accept_ep = endpoint.clone();
    tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = &mut rx => {
                    accept_ep.close().await;
                    break;
                }
                incoming = accept_ep.accept() => {
                    let Some(incoming) = incoming else { break; };
                    tokio::spawn(async move {
                        if let Ok(conn) = incoming.await {
                            handle_connection(conn, local_port).await;
                        }
                    });
                }
            }
        }
    });

    let mut guard = relay_slot().lock().unwrap();
    if let Some(mut old) = guard.take() {
        if let Some(stop) = old.shutdown.take() {
            let _ = stop.send(());
        }
    }
    *guard = Some(RunningRelay {
        endpoint_id: endpoint_id.clone(),
        shutdown: Some(tx),
    });

    Ok(endpoint_id)
}

pub fn stop_relay() {
    let mut guard = relay_slot().lock().unwrap();
    if let Some(mut running) = guard.take() {
        if let Some(stop) = running.shutdown.take() {
            let _ = stop.send(());
        }
    }
}

fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).expect("new_string").into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_wanderwildwood_kotozute_feature_desktopsync_DesktopSyncIroh_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    key_dir: JString,
    local_port: jint,
) -> jstring {
    let dir: String = match env.get_string(&key_dir) {
        Ok(s) => s.into(),
        Err(e) => return to_jstring(&mut env, &format!("ERR:{e}")),
    };
    let port = match u16::try_from(local_port) {
        Ok(p) if p > 0 => p,
        _ => return to_jstring(&mut env, "ERR:invalid local port"),
    };
    match runtime().block_on(start_relay_async(dir, port)) {
        Ok(id) => to_jstring(&mut env, &id),
        Err(e) => to_jstring(&mut env, &format!("ERR:{e:#}")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_wanderwildwood_kotozute_feature_desktopsync_DesktopSyncIroh_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    stop_relay();
}

#[no_mangle]
pub extern "system" fn Java_com_wanderwildwood_kotozute_feature_desktopsync_DesktopSyncIroh_nativeEndpointId(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let guard = relay_slot().lock().unwrap();
    let id = guard.as_ref().map(|r| r.endpoint_id.as_str()).unwrap_or("");
    to_jstring(&mut env, id)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    #[test]
    fn key_persists_across_reloads() {
        let dir = std::env::temp_dir().join(format!("kotozute-iroh-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let k1 = load_or_create_key(dir.to_str().unwrap()).unwrap();
        let k2 = load_or_create_key(dir.to_str().unwrap()).unwrap();
        assert_eq!(k1.public(), k2.public());
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn forwards_stream_to_loopback_tcp() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            let (mut sock, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 5];
            sock.read_exact(&mut buf).await.unwrap();
            assert_eq!(&buf, b"hello");
            sock.write_all(b"world").await.unwrap();
        });

        let server_ep = Endpoint::builder(presets::Minimal)
            .alpns(vec![ALPN.to_vec()])
            .bind()
            .await
            .unwrap();
        let server_addr = server_ep.addr();
        let accept_ep = server_ep.clone();
        tokio::spawn(async move {
            if let Some(inc) = accept_ep.accept().await {
                if let Ok(conn) = inc.await {
                    handle_connection(conn, port).await;
                }
            }
        });

        let client_ep = Endpoint::builder(presets::Minimal).bind().await.unwrap();
        let conn = client_ep.connect(server_addr, ALPN).await.unwrap();
        let (mut send, mut recv) = conn.open_bi().await.unwrap();
        send.write_all(b"hello").await.unwrap();
        let mut resp = [0u8; 5];
        recv.read_exact(&mut resp).await.unwrap();
        assert_eq!(&resp, b"world");

        client_ep.close().await;
        server_ep.close().await;
    }
}
