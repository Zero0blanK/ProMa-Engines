//! Ephemeral micro-JVM DEX worker pool driven over newline-delimited JSON-RPC on stdin/stdout.
//!
//! Design:
//! - Zero JVM process at startup -> 0 MB Java RAM while idle or serving cached responses.
//! - Spawns `java -Xmx<heap>m -XX:+UseSerialGC -Xss8m -cp <worker;libs> engine.WorkerMainKt`
//!   lazily on the first live DEX call or APK conversion.
//! - Auto-kills the worker after `idle_timeout` with zero active calls -> returns to 0 MB Java RAM.
//! - Kills & recycles the worker cleanly on per-call timeout or unexpected EOF.

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, Command};
use tokio::sync::{oneshot, Mutex, RwLock};
use url::Url;

const DEFAULT_IDLE_TIMEOUT_MS: u64 = 60_000;
const DEFAULT_MAX_HEAP_MB: u64 = 128;
const WORKER_READY_TIMEOUT_SECS: u64 = 45;
pub const DEFAULT_SOLVER_TIMEOUT_SECS: u64 = 120;

/// FlareSolverr / Byparr compatible HTTP solver configuration forwarded to the micro-JVM worker.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SolverConfig {
    /// `"off"` | `"flaresolverr"` | `"byparr"`
    pub provider: String,
    /// Base URL without trailing `/v1` or `/` (e.g., `http://127.0.0.1:8191`).
    pub url: Option<String>,
    /// Solver request timeout in seconds (15..=300).
    pub timeout_secs: u64,
    /// When true, falls back to the solver's HTML response if no `cf_clearance` cookie is returned
    /// (recommended for Byparr, whose browser fingerprint often passes challenges passively).
    pub as_response_fallback: bool,
}

impl Default for SolverConfig {
    fn default() -> Self {
        Self {
            provider: "off".to_string(),
            url: None,
            timeout_secs: DEFAULT_SOLVER_TIMEOUT_SECS,
            as_response_fallback: true,
        }
    }
}

impl SolverConfig {
    pub fn is_active(&self) -> bool {
        self.provider != "off" && self.url.as_deref().is_some_and(|u| !u.is_empty())
    }
}

/// Validates and normalizes a FlareSolverr/Byparr base URL:
/// - Requires `http://` or `https://` with a host
/// - Rejects embedded credentials (`user:pass@host`)
/// - Strips trailing slashes and trailing `/v1` (Suwayomi appends `/v1` internally)
pub fn normalize_solver_url(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Solver URL cannot be empty".to_string());
    }
    let parsed = Url::parse(trimmed).map_err(|_| "Solver URL must be a valid http:// or https:// URL".to_string())?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err("Solver URL must use http:// or https://".to_string());
    }
    if parsed.host_str().is_none() {
        return Err("Solver URL must include a host".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("Solver URL must not contain embedded credentials".to_string());
    }
    let mut normalized = trimmed.trim_end_matches('/').to_string();
    if normalized.len() >= 3 && normalized[normalized.len() - 3..].eq_ignore_ascii_case("/v1") {
        normalized.truncate(normalized.len() - 3);
        normalized = normalized.trim_end_matches('/').to_string();
    }
    Ok(normalized)
}

#[derive(Debug, Clone)]
pub struct WorkerConfig {
    pub data_dir: PathBuf,
    pub java_bin: PathBuf,
    pub engine_jar: PathBuf,
    pub libs_jar: PathBuf,
    pub max_heap_mb: u64,
    pub idle_timeout: Duration,
    pub initial_solver: SolverConfig,
}

#[derive(Debug, Clone)]
pub struct WorkerCallError {
    pub status: u16,
    pub message: String,
}

impl WorkerCallError {
    pub fn new(status: u16, msg: impl Into<String>) -> Self {
        Self {
            status,
            message: msg.into(),
        }
    }
}

#[derive(Deserialize)]
struct WorkerReply {
    id: u64,
    ok: bool,
    #[serde(default = "default_status")]
    status: u16,
    #[serde(default)]
    data: Option<Value>,
    #[serde(default)]
    error: Option<String>,
}

fn default_status() -> u16 {
    200
}

#[derive(Serialize)]
struct WorkerReq<'a> {
    id: u64,
    op: &'a str,
    params: Value,
}

struct LiveWorker {
    stdin: Arc<Mutex<ChildStdin>>,
    pending: Arc<Mutex<HashMap<u64, oneshot::Sender<Result<Value, WorkerCallError>>>>>,
    child: Mutex<Child>,
    last_used: Mutex<Instant>,
    next_id: AtomicU64,
}

impl LiveWorker {
    async fn is_idle(&self) -> bool {
        self.pending.lock().await.is_empty()
    }

    async fn terminate(&self) {
        let mut child = self.child.lock().await;
        let _ = child.kill().await;
        let _ = child.wait().await;
    }
}

#[derive(Clone)]
pub struct DexWorkerPool {
    config: Arc<WorkerConfig>,
    solver: Arc<RwLock<SolverConfig>>,
    live: Arc<Mutex<Option<Arc<LiveWorker>>>>,
    spawn_lock: Arc<Mutex<()>>,
}

impl DexWorkerPool {
    pub fn new(config: WorkerConfig) -> Self {
        let initial_solver = config.initial_solver.clone();
        let pool = Self {
            config: Arc::new(config),
            solver: Arc::new(RwLock::new(initial_solver)),
            live: Arc::new(Mutex::new(None)),
            spawn_lock: Arc::new(Mutex::new(())),
        };

        // Background idle reaper: kills the micro-JVM when unused so Java RAM drops back to 0 MB.
        let live_ref = Arc::clone(&pool.live);
        let idle_timeout = pool.config.idle_timeout;
        if idle_timeout > Duration::ZERO {
            tokio::spawn(async move {
                let tick = Duration::from_secs(5).min(idle_timeout);
                loop {
                    tokio::time::sleep(tick).await;
                    let stale = {
                        let mut guard = live_ref.lock().await;
                        let should_reap = match guard.as_ref() {
                            Some(w) => {
                                w.is_idle().await
                                    && w.last_used.lock().await.elapsed() >= idle_timeout
                            }
                            None => false,
                        };
                        if should_reap {
                            guard.take()
                        } else {
                            None
                        }
                    };
                    if let Some(w) = stale {
                        w.terminate().await;
                    }
                }
            });
        }

        pool
    }

    pub async fn is_worker_alive(&self) -> bool {
        self.live.lock().await.is_some()
    }

    pub fn is_worker_configured(&self) -> bool {
        self.config.engine_jar.is_file() && self.config.libs_jar.is_file()
    }

    pub async fn solver_config(&self) -> SolverConfig {
        self.solver.read().await.clone()
    }

    /// Updates the active solver configuration and recycles any live micro-JVM worker so the
    /// next extension call immediately starts with the new FlareSolverr/Byparr properties.
    pub async fn set_solver_config(&self, next: SolverConfig) -> SolverConfig {
        let changed = {
            let mut guard = self.solver.write().await;
            let diff = *guard != next;
            *guard = next.clone();
            diff
        };
        if changed {
            self.shutdown().await;
        }
        next
    }

    /// Extends worker RPC timeouts when a Cloudflare solver is active so FlareSolverr/Byparr
    /// can finish solving without the Rust host prematurely timing out.
    pub async fn effective_timeout(&self, base: Duration) -> Duration {
        let s = self.solver.read().await;
        if s.is_active() {
            base.max(Duration::from_secs(s.timeout_secs.saturating_add(15)))
        } else {
            base
        }
    }

    pub async fn shutdown(&self) {
        let worker = self.live.lock().await.take();
        if let Some(w) = worker {
            w.terminate().await;
        }
    }

    pub async fn unload_package(&self, cache_key: &str) {
        let worker = self.live.lock().await.clone();
        if worker.is_some() {
            let _ = self
                .call("unload", json!({ "cacheKey": cache_key }), Duration::from_secs(5))
                .await;
        }
    }

    pub async fn call(
        &self,
        op: &str,
        params: Value,
        timeout: Duration,
    ) -> Result<Value, WorkerCallError> {
        let worker = self.get_or_spawn().await?;
        *worker.last_used.lock().await = Instant::now();

        let id = worker.next_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        worker.pending.lock().await.insert(id, tx);

        let mut line = serde_json::to_string(&WorkerReq { id, op, params })
            .map_err(|e| WorkerCallError::new(500, format!("Serialize worker req failed: {e}")))?;
        line.push('\n');

        {
            let mut stdin = worker.stdin.lock().await;
            if let Err(e) = stdin.write_all(line.as_bytes()).await {
                worker.pending.lock().await.remove(&id);
                self.shutdown().await;
                return Err(WorkerCallError::new(502, format!("Worker stdin write failed: {e}")));
            }
            let _ = stdin.flush().await;
        }

        let res = tokio::time::timeout(timeout, rx).await;
        *worker.last_used.lock().await = Instant::now();

        match res {
            Ok(Ok(inner)) => inner,
            Ok(Err(_)) => {
                self.shutdown().await;
                Err(WorkerCallError::new(502, "DEX worker exited unexpectedly"))
            }
            Err(_) => {
                worker.pending.lock().await.remove(&id);
                // Kill hung worker so stuck extension threads don't leak memory.
                self.shutdown().await;
                Err(WorkerCallError::new(504, "Upstream source timed out"))
            }
        }
    }

    async fn get_or_spawn(&self) -> Result<Arc<LiveWorker>, WorkerCallError> {
        if let Some(existing) = self.live.lock().await.clone() {
            return Ok(existing);
        }

        let _guard = self.spawn_lock.lock().await;
        if let Some(existing) = self.live.lock().await.clone() {
            return Ok(existing);
        }

        if !self.config.engine_jar.is_file() || !self.config.libs_jar.is_file() {
            return Err(WorkerCallError::new(
                502,
                format!(
                    "DEX worker jars not found (engine={}, libs={})",
                    self.config.engine_jar.display(),
                    self.config.libs_jar.display()
                ),
            ));
        }

        let cp_sep = if cfg!(windows) { ";" } else { ":" };
        let classpath = format!(
            "{}{}{}",
            self.config.engine_jar.display(),
            cp_sep,
            self.config.libs_jar.display()
        );

        let solver_snapshot = self.solver.read().await.clone();
        let mut cmd = Command::new(&self.config.java_bin);
        cmd.arg(format!("-Xmx{}m", self.config.max_heap_mb))
            .arg("-Xms16m")
            .arg("-XX:+UseSerialGC")
            .arg("-XX:MaxMetaspaceSize=160m")
            .arg("-Xss8m")
            .arg("-Dfile.encoding=UTF-8")
            .arg("-Dstdout.encoding=UTF-8")
            .arg("-Djava.awt.headless=true")
            .arg("-cp")
            .arg(&classpath)
            .arg("engine.WorkerMainKt")
            .env("PROMA_ENGINES_DATA", &self.config.data_dir)
            .env("ANIME_ENGINE_DATA", &self.config.data_dir)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .kill_on_drop(true);

        if solver_snapshot.is_active() {
            if let Some(ref url) = solver_snapshot.url {
                cmd.env("PROMA_ENGINES_SOLVER_PROVIDER", &solver_snapshot.provider)
                    .env("PROMA_ENGINES_SOLVER_URL", url)
                    .env(
                        "PROMA_ENGINES_SOLVER_TIMEOUT_SECS",
                        solver_snapshot.timeout_secs.to_string(),
                    )
                    .env(
                        "PROMA_ENGINES_SOLVER_AS_FALLBACK",
                        if solver_snapshot.as_response_fallback {
                            "true"
                        } else {
                            "false"
                        },
                    );
            }
        } else {
            cmd.env_remove("PROMA_ENGINES_SOLVER_URL")
                .env("PROMA_ENGINES_SOLVER_PROVIDER", "off");
        }

        #[cfg(windows)]
        {
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let mut child = cmd
            .spawn()
            .map_err(|e| WorkerCallError::new(502, format!("Failed to launch micro-JVM worker: {e}")))?;

        let stdin = Arc::new(Mutex::new(child.stdin.take().ok_or_else(|| {
            WorkerCallError::new(502, "Worker stdin unavailable")
        })?));
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| WorkerCallError::new(502, "Worker stdout unavailable"))?;

        let mut reader = BufReader::new(stdout);
        let mut line_buf: Vec<u8> = Vec::with_capacity(4096);

        // Wait for `{"ready":true}` banner line from WorkerMain.kt.
        let ready = tokio::time::timeout(Duration::from_secs(WORKER_READY_TIMEOUT_SECS), async {
            loop {
                line_buf.clear();
                match reader.read_until(b'\n', &mut line_buf).await {
                    Ok(0) => return Err("DEX worker exited before reporting ready".to_string()),
                    Ok(_) => {
                        let line = String::from_utf8_lossy(&line_buf);
                        if let Ok(v) = serde_json::from_str::<Value>(line.trim()) {
                            if v.get("ready").and_then(|r| r.as_bool()) == Some(true) {
                                return Ok(());
                            }
                        }
                    }
                    Err(e) => return Err(format!("Failed reading worker stdout: {e}")),
                }
            }
        })
        .await;

        match ready {
            Ok(Ok(())) => {}
            Ok(Err(msg)) => {
                let _ = child.kill().await;
                return Err(WorkerCallError::new(502, msg));
            }
            Err(_) => {
                let _ = child.kill().await;
                return Err(WorkerCallError::new(504, "Timed out starting DEX worker"));
            }
        }

        let pending: Arc<Mutex<HashMap<u64, oneshot::Sender<Result<Value, WorkerCallError>>>>> =
            Arc::new(Mutex::new(HashMap::new()));

        let worker = Arc::new(LiveWorker {
            stdin,
            pending: Arc::clone(&pending),
            child: Mutex::new(child),
            last_used: Mutex::new(Instant::now()),
            next_id: AtomicU64::new(1),
        });

        let live_ref = Arc::clone(&self.live);
        let pending_ref = Arc::clone(&pending);
        tokio::spawn(async move {
            let mut buf: Vec<u8> = Vec::with_capacity(16 * 1024);
            loop {
                buf.clear();
                match reader.read_until(b'\n', &mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {
                        let line = String::from_utf8_lossy(&buf);
                        let trimmed = line.trim();
                        if trimmed.is_empty() {
                            continue;
                        }
                        let Ok(reply) = serde_json::from_str::<WorkerReply>(trimmed) else {
                            continue;
                        };
                        if let Some(tx) = pending_ref.lock().await.remove(&reply.id) {
                            if reply.ok {
                                let _ = tx.send(Ok(reply.data.unwrap_or(Value::Null)));
                            } else {
                                let _ = tx.send(Err(WorkerCallError::new(
                                    reply.status,
                                    reply.error.unwrap_or_else(|| "Extension error".to_string()),
                                )));
                            }
                        }
                    }
                }
            }
            let mut p = pending_ref.lock().await;
            for (_, tx) in p.drain() {
                let _ = tx.send(Err(WorkerCallError::new(502, "DEX worker exited")));
            }
            *live_ref.lock().await = None;
        });

        *self.live.lock().await = Some(Arc::clone(&worker));
        Ok(worker)
    }
}

fn env_opt(primary: &str, legacy: &str) -> Option<String> {
    std::env::var(primary)
        .ok()
        .filter(|v| !v.trim().is_empty())
        .or_else(|| std::env::var(legacy).ok().filter(|v| !v.trim().is_empty()))
}

pub fn resolve_worker_config(data_dir: PathBuf) -> WorkerConfig {
    let java_bin = resolve_java_bin();
    let (engine_jar, libs_jar) = resolve_worker_jars();
    let max_heap_mb = env_opt("PROMA_ENGINES_WORKER_MAX_HEAP_MB", "ANIME_ENGINE_WORKER_MAX_HEAP_MB")
        .and_then(|v| v.parse::<u64>().ok())
        .map(|m| m.clamp(64, 512))
        .unwrap_or(DEFAULT_MAX_HEAP_MB);
    let idle_ms = env_opt("PROMA_ENGINES_WORKER_IDLE_MS", "ANIME_ENGINE_WORKER_IDLE_MS")
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(DEFAULT_IDLE_TIMEOUT_MS);

    let initial_solver = resolve_initial_solver();

    WorkerConfig {
        data_dir,
        java_bin,
        engine_jar,
        libs_jar,
        max_heap_mb,
        idle_timeout: Duration::from_millis(idle_ms),
        initial_solver,
    }
}

fn resolve_initial_solver() -> SolverConfig {
    let raw_provider = env_opt("PROMA_ENGINES_SOLVER_PROVIDER", "ANIME_ENGINE_SOLVER_PROVIDER")
        .unwrap_or_else(|| "off".to_string())
        .to_ascii_lowercase();
    let url = env_opt("PROMA_ENGINES_SOLVER_URL", "ANIME_ENGINE_SOLVER_URL")
        .and_then(|u| normalize_solver_url(&u).ok());
    let provider = match raw_provider.as_str() {
        "flaresolverr" | "byparr" if url.is_some() => raw_provider,
        _ if url.is_some() => "flaresolverr".to_string(),
        _ => "off".to_string(),
    };
    let timeout_secs = env_opt(
        "PROMA_ENGINES_SOLVER_TIMEOUT_SECS",
        "ANIME_ENGINE_SOLVER_TIMEOUT_SECS",
    )
    .and_then(|v| v.parse::<u64>().ok())
    .map(|s| s.clamp(15, 300))
    .unwrap_or(DEFAULT_SOLVER_TIMEOUT_SECS);
    let as_response_fallback = env_opt(
        "PROMA_ENGINES_SOLVER_AS_FALLBACK",
        "ANIME_ENGINE_SOLVER_AS_FALLBACK",
    )
    .map(|v| {
        let lower = v.to_ascii_lowercase();
        lower != "false" && lower != "0"
    })
    .unwrap_or(true);

    SolverConfig {
        provider,
        url,
        timeout_secs,
        as_response_fallback,
    }
}

fn resolve_java_bin() -> PathBuf {
    let exe_name = if cfg!(windows) { "java.exe" } else { "java" };
    if let Some(explicit) = env_opt("PROMA_ENGINES_JAVA_BIN", "ANIME_ENGINE_JAVA_BIN") {
        let p = PathBuf::from(explicit);
        if p.is_file() {
            return p;
        }
    }
    if let Ok(java_home) = std::env::var("JAVA_HOME") {
        let p = PathBuf::from(java_home).join("bin").join(exe_name);
        if p.is_file() {
            return p;
        }
    }
    PathBuf::from(exe_name)
}

fn find_jars_in_dir(dir: &Path) -> Option<(PathBuf, PathBuf)> {
    // Prefer ProMa-Engines branded JARs, with seamless fallback to legacy filenames.
    for (libs_name, prefix) in [
        ("proma-engines-libs.jar", "proma-engines-"),
        ("projektmanga-anime-engine-libs.jar", "projektmanga-anime-engine-"),
    ] {
        let libs = dir.join(libs_name);
        if !libs.is_file() {
            continue;
        }
        let Ok(entries) = std::fs::read_dir(dir) else {
            continue;
        };
        let mut candidates: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
                name.starts_with(prefix) && name.ends_with(".jar") && name != libs_name
            })
            .collect();
        candidates.sort();
        if let Some(engine) = candidates.pop() {
            return Some((engine, libs));
        }
    }
    None
}

fn resolve_worker_jars() -> (PathBuf, PathBuf) {
    if let (Some(e), Some(l)) = (
        env_opt("PROMA_ENGINES_WORKER_JAR", "ANIME_ENGINE_WORKER_JAR"),
        env_opt("PROMA_ENGINES_LIBS_JAR", "ANIME_ENGINE_LIBS_JAR"),
    ) {
        return (PathBuf::from(e), PathBuf::from(l));
    }

    let mut search_dirs = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            search_dirs.push(dir.to_path_buf());
            search_dirs.push(dir.join("worker"));
        }
    }
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    search_dirs.push(manifest_dir.join("../engine/build/release"));
    if let Ok(cwd) = std::env::current_dir() {
        search_dirs.push(cwd.join("engine/build/release"));
    }

    for dir in search_dirs {
        if let Some(pair) = find_jars_in_dir(&dir) {
            return pair;
        }
    }

    (
        PathBuf::from("proma-engines.jar"),
        PathBuf::from("proma-engines-libs.jar"),
    )
}
