use anyhow::{anyhow, Context, Result};
use iroh::endpoint::{presets, Connection};
use iroh::{Endpoint, EndpointId};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::copy_bidirectional;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;

const ALPN: &[u8] = b"kotozute-sync/1";

struct PeerPool {
    endpoint: Endpoint,
    target: EndpointId,
    conn: Mutex<Option<Connection>>,
}

impl PeerPool {
    async fn open_stream(&self) -> Result<(iroh::endpoint::SendStream, iroh::endpoint::RecvStream)> {
        if let Some(existing) = {
            let guard = self.conn.lock().await;
            guard.as_ref().filter(|c| c.close_reason().is_none()).cloned()
        } {
            if let Ok(bi) = existing.open_bi().await {
                return Ok(bi);
            }
        }

        let conn = tokio::time::timeout(
            Duration::from_secs(20),
            self.endpoint.connect(self.target, ALPN),
        )
        .await
        .context("iroh connect timed out (20s)")?
        .context("iroh connect failed")?;

        {
            let mut guard = self.conn.lock().await;
            *guard = Some(conn.clone());
        }
        conn.open_bi().await.context("open_bi failed")
    }
}

async fn pipe_tcp(mut tcp: TcpStream, pool: Arc<PeerPool>) {
    let _ = tcp.set_nodelay(true);
    let (send, recv) = match pool.open_stream().await {
        Ok(pair) => pair,
        Err(e) => {
            eprintln!("kotozute-iroh-proxy: stream open failed: {e:#}");
            return;
        }
    };
    let mut quic_stream = tokio::io::join(recv, send);
    let _ = copy_bidirectional(&mut tcp, &mut quic_stream).await;
}

fn parse_args() -> Result<(EndpointId, String)> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.is_empty() || args.iter().any(|a| a == "-h" || a == "--help") {
        return Err(anyhow!(
            "Usage: kotozute-iroh-proxy <ENDPOINT_ID | iroh://ENDPOINT_ID> [--listen 127.0.0.1:8420]"
        ));
    }

    let mut raw_id: Option<String> = None;
    let mut listen = "127.0.0.1:8420".to_string();

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--listen" | "-l" => {
                i += 1;
                listen = args
                    .get(i)
                    .ok_or_else(|| anyhow!("missing value for --listen"))?
                    .clone();
            }
            arg if raw_id.is_none() => {
                raw_id = Some(arg.trim().trim_start_matches("iroh://").to_string());
            }
            other => return Err(anyhow!("unexpected argument: {other}")),
        }
        i += 1;
    }

    let id_str = raw_id.ok_or_else(|| anyhow!("missing phone EndpointId"))?;
    let target: EndpointId = id_str.parse().context("invalid Iroh EndpointId")?;
    Ok((target, listen))
}

#[tokio::main]
async fn main() -> Result<()> {
    let (target, listen) = parse_args()?;
    let endpoint = Endpoint::builder(presets::N0)
        .bind()
        .await
        .context("bind local iroh endpoint")?;

    let listener = TcpListener::bind(&listen)
        .await
        .with_context(|| format!("bind local proxy on {listen}"))?;

    eprintln!("kotozute-iroh-proxy: forwarding http://{listen} -> iroh://{target}");
    eprintln!("Open http://{listen} in your browser and enter the 6-digit pairing code from the phone.");

    let pool = Arc::new(PeerPool {
        endpoint: endpoint.clone(),
        target,
        conn: Mutex::new(None),
    });

    loop {
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {
                eprintln!("\nShutting down...");
                endpoint.close().await;
                break;
            }
            res = listener.accept() => {
                let (tcp, _) = res?;
                let pool = pool.clone();
                tokio::spawn(async move {
                    pipe_tcp(tcp, pool).await;
                });
            }
        }
    }

    Ok(())
}
