//! ProMa-Engines — Native Rust unified Anime (Aniyomi) & Manga (Tachiyomi/Mihon) APK extension engine.
//!
//! Starts in <10 ms using ~5-8 MB Private RAM (0 MB Java at idle), serves all metadata,
//! repositories, icons, and cached catalog/details directly from SQLite, and spawns a
//! stripped micro-JVM DEX worker only on cache misses / live scrapes (auto-sleeping back
//! to 0 MB Java RAM after 60s idle).

mod api;
mod apk;
mod playback;
mod ssrf;
mod store;
mod worker_pool;

#[cfg(test)]
mod tests;

use api::{build_router, ApiConfig, AppState};
use ssrf::build_no_redirect_client;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};
use store::EngineStore;
use tokio::net::TcpListener;
use tokio::sync::Mutex;
use worker_pool::{resolve_worker_config, DexWorkerPool};

fn env_var(primary: &str, legacy: &str) -> Option<String> {
    std::env::var(primary)
        .ok()
        .filter(|v| !v.trim().is_empty())
        .or_else(|| std::env::var(legacy).ok().filter(|v| !v.trim().is_empty()))
}

#[tokio::main]
async fn main() {
    let token = env_var("PROMA_ENGINES_TOKEN", "ANIME_ENGINE_TOKEN")
        .filter(|t| t.len() >= 32)
        .unwrap_or_else(|| {
            eprintln!("PROMA_ENGINES_TOKEN (or ANIME_ENGINE_TOKEN) must be set to at least 32 characters");
            std::process::exit(1);
        });

    let data_dir = env_var("PROMA_ENGINES_DATA", "ANIME_ENGINE_DATA")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("proma-engines-data"));
    let data_dir = if data_dir.is_absolute() {
        data_dir
    } else {
        std::env::current_dir()
            .unwrap_or_else(|_| PathBuf::from("."))
            .join(data_dir)
    };

    let port: u16 = env_var("PROMA_ENGINES_PORT", "ANIME_ENGINE_PORT")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);

    let request_timeout_ms: u64 =
        env_var("PROMA_ENGINES_REQUEST_TIMEOUT_MS", "ANIME_ENGINE_REQUEST_TIMEOUT_MS")
            .and_then(|v| v.parse().ok())
            .map(|v: u64| v.clamp(5_000, 180_000))
            .unwrap_or(45_000);

    let videos_timeout_ms: u64 =
        env_var("PROMA_ENGINES_VIDEOS_TIMEOUT_MS", "ANIME_ENGINE_VIDEOS_TIMEOUT_MS")
            .and_then(|v| v.parse().ok())
            .map(|v: u64| v.clamp(10_000, 240_000))
            .unwrap_or(90_000);

    let cache_ttl_ms: i64 = env_var("PROMA_ENGINES_CACHE_TTL_MS", "ANIME_ENGINE_CACHE_TTL_MS")
        .and_then(|v| v.parse().ok())
        .map(|v: i64| v.clamp(0, 3_600_000))
        .unwrap_or(300_000);

    let store = EngineStore::open(data_dir.clone(), cache_ttl_ms).unwrap_or_else(|e| {
        eprintln!("Failed opening engine SQLite store: {e}");
        std::process::exit(1);
    });

    let worker = DexWorkerPool::new(resolve_worker_config(data_dir));
    let worker_shutdown = worker.clone();

    let state = AppState {
        config: Arc::new(ApiConfig {
            token,
            request_timeout: Duration::from_millis(request_timeout_ms),
            videos_timeout: Duration::from_millis(videos_timeout_ms),
        }),
        store,
        worker,
        http: build_no_redirect_client(),
        playback: playback::PlaybackRegistry::new(),
        started_at: Instant::now(),
        install_locks: Arc::new(Mutex::new(HashMap::new())),
    };

    let listener = TcpListener::bind(SocketAddr::from(([127, 0, 0, 1], port)))
        .await
        .unwrap_or_else(|e| {
            eprintln!("Failed binding 127.0.0.1:{port}: {e}");
            std::process::exit(1);
        });
    let bound_port = listener.local_addr().expect("local addr").port();

    println!(
        "ANIME_ENGINE_LISTENING port={} version={}",
        bound_port,
        env!("CARGO_PKG_VERSION")
    );

    let app = build_router(state);
    axum::serve(listener, app)
        .with_graceful_shutdown(async move {
            let _ = tokio::signal::ctrl_c().await;
            worker_shutdown.shutdown().await;
        })
        .await
        .expect("serve HTTP API");
}
