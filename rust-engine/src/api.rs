//! Unified Axum HTTP API for Anime (Aniyomi) + Manga (Tachiyomi/Mihon Suwayomi replacement).
//!
//! 100% drop-in compatible with `projektmanga-anime-engine` Kotlin `Api.kt` plus unified
//! `/manga/*` endpoints so one ~6 MB Rust engine replaces both JVM servers.

use crate::apk::{detect_image_content_type, extract_apk_icon, validate_package_name, write_atomically};
use crate::ssrf::{download_apk_safely, fetch_https_json, validate_https_url, PublicHttpsClient};
use crate::store::{EngineStore, ExtensionRecord, SourceRecord};
use crate::worker_pool::{
    normalize_solver_url, DexWorkerPool, SolverConfig, WorkerCallError, DEFAULT_SOLVER_TIMEOUT_SECS,
};
use axum::{
    body::Body,
    extract::{DefaultBodyLimit, Path as AxumPath, Query, State},
    http::{header, HeaderMap, HeaderName, HeaderValue, Request, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
    Json, Router,
};
use base64::Engine;
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::sync::Mutex;

pub const MAX_BODY_BYTES: usize = 128 * 1024;
const MAX_REPO_INDEX_BYTES: usize = 10 * 1024 * 1024;

pub const ENGINE_CAPABILITIES: &[&str] = &[
    "filters",
    "audioTracks",
    "timestamps",
    "preferences",
    "icons",
    "seasons",
    "related",
    "resolveUrl",
    "localHttpServer",
    "workerPlayback",
    "videosFirst",
    "responseCache",
    "manga",
    "mangaRepos",
    "rustHost",
    "solver",
];

#[derive(Clone)]
pub struct ApiConfig {
    pub token: String,
    pub request_timeout: Duration,
    pub videos_timeout: Duration,
}

#[derive(Clone)]
pub struct AppState {
    pub config: Arc<ApiConfig>,
    pub store: EngineStore,
    pub worker: DexWorkerPool,
    pub http: PublicHttpsClient,
    pub(crate) playback: crate::playback::PlaybackRegistry,
    pub started_at: Instant,
    pub install_locks: Arc<Mutex<HashMap<String, Arc<Mutex<()>>>>>,
}

impl AppState {
    async fn lock_for_pkg(&self, key: &str) -> Arc<Mutex<()>> {
        let mut guard = self.install_locks.lock().await;
        Arc::clone(
            guard
                .entry(key.to_string())
                .or_insert_with(|| Arc::new(Mutex::new(()))),
        )
    }
}

fn json_ok(value: Value) -> Response {
    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "application/json; charset=utf-8"),
            (header::CACHE_CONTROL, "no-store"),
        ],
        value.to_string(),
    )
        .into_response()
}

pub(crate) fn json_err(status: StatusCode, msg: impl Into<String>) -> Response {
    let body = json!({ "error": msg.into() }).to_string();
    (
        status,
        [
            (header::CONTENT_TYPE, "application/json; charset=utf-8"),
            (header::CACHE_CONTROL, "no-store"),
        ],
        body,
    )
        .into_response()
}

fn map_worker_err(err: WorkerCallError) -> Response {
    let status = StatusCode::from_u16(err.status).unwrap_or(StatusCode::BAD_GATEWAY);
    json_err(status, err.message)
}

async fn bearer_auth(
    State(state): State<AppState>,
    req: Request<Body>,
    next: Next,
) -> Response {
    let Some(raw) = req
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
    else {
        return json_err(StatusCode::UNAUTHORIZED, "Unauthorised");
    };
    let Some(given) = raw.strip_prefix("Bearer ") else {
        return json_err(StatusCode::UNAUTHORIZED, "Unauthorised");
    };
    let expected = state.config.token.as_bytes();
    let provided = given.as_bytes();
    if expected.len() != provided.len() || expected.ct_eq(provided).unwrap_u8() != 1 {
        return json_err(StatusCode::UNAUTHORIZED, "Unauthorised");
    }
    next.run(req).await
}

fn source_to_anime_dto(s: &SourceRecord) -> Value {
    json!({
        "id": s.id,
        "name": s.name,
        "lang": s.lang,
        "baseUrl": s.base_url,
        "supportsLatest": s.supports_latest,
        "pkg": s.pkg,
        "isConfigurable": s.is_configurable,
        "supportsRelated": s.supports_related,
        "supportsUrlResolve": s.supports_url_resolve,
        "hasIcon": s.has_icon,
    })
}

fn source_to_manga_dto(s: &SourceRecord) -> Value {
    json!({
        "id": s.id,
        "name": s.name,
        "lang": s.lang,
        "baseUrl": s.base_url,
        "supportsLatest": s.supports_latest,
        "pkg": s.pkg,
        "isConfigurable": s.is_configurable,
        "hasIcon": s.has_icon,
        "headers": s.headers,
    })
}

fn extension_to_dto(ext: &ExtensionRecord, sources: &[SourceRecord]) -> Value {
    let srcs: Vec<Value> = if ext.kind == "manga" {
        sources.iter().map(source_to_manga_dto).collect()
    } else {
        sources.iter().map(source_to_anime_dto).collect()
    };
    json!({
        "pkg": ext.pkg,
        "name": ext.name,
        "version": ext.version,
        "lib": ext.lib,
        "nsfw": ext.nsfw,
        "sources": srcs,
        "hasIcon": ext.has_icon,
    })
}

// ─── Health ──────────────────────────────────────────────────────────────────

async fn health(State(state): State<AppState>) -> Response {
    let anime = state
        .store
        .list_extensions_with_sources("anime")
        .unwrap_or_default();
    let manga = state
        .store
        .list_extensions_with_sources("manga")
        .unwrap_or_default();
    let anime_sources: usize = anime.iter().map(|(_, s)| s.len()).sum();
    let manga_sources: usize = manga.iter().map(|(_, s)| s.len()).sum();
    let worker_alive = state.worker.is_worker_alive().await;
    let solver = state.worker.solver_config().await;

    json_ok(json!({
        "ok": true,
        "version": env!("CARGO_PKG_VERSION"),
        "runtime": "rust-axum",
        "uptimeMs": state.started_at.elapsed().as_millis() as u64,
        "extensions": anime.len(),
        "sources": anime_sources,
        "mangaExtensions": manga.len(),
        "mangaSources": manga_sources,
        "workerAlive": worker_alive,
        "workerConfigured": state.worker.is_worker_configured(),
        "solver": {
            "provider": solver.provider,
            "enabled": solver.is_active(),
            "timeoutSecs": solver.timeout_secs,
            "asResponseFallback": solver.as_response_fallback,
        },
        "failedExtensions": {},
        "capabilities": ENGINE_CAPABILITIES,
    }))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpdateSolverBody {
    provider: Option<String>,
    url: Option<String>,
    timeout_secs: Option<u64>,
    as_response_fallback: Option<bool>,
}

async fn get_solver_config(State(state): State<AppState>) -> Response {
    let cfg = state.worker.solver_config().await;
    json_ok(json!(cfg))
}

async fn update_solver_config(
    State(state): State<AppState>,
    Json(body): Json<UpdateSolverBody>,
) -> Response {
    let current = state.worker.solver_config().await;
    let provider = body
        .provider
        .as_deref()
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_else(|| current.provider.clone());
    if !matches!(provider.as_str(), "off" | "flaresolverr" | "byparr") {
        return json_err(
            StatusCode::BAD_REQUEST,
            "Solver provider must be 'off', 'flaresolverr', or 'byparr'",
        );
    }

    let url = if provider == "off" {
        None
    } else if let Some(raw_url) = body.url.as_deref() {
        if raw_url.trim().is_empty() {
            None
        } else {
            match normalize_solver_url(raw_url) {
                Ok(clean) => Some(clean),
                Err(msg) => return json_err(StatusCode::BAD_REQUEST, msg),
            }
        }
    } else {
        current.url.clone()
    };

    if provider != "off" && url.is_none() {
        return json_err(
            StatusCode::BAD_REQUEST,
            "A valid http:// or https:// solver URL is required when solver is enabled",
        );
    }

    let timeout_secs = body
        .timeout_secs
        .unwrap_or(if current.timeout_secs > 0 {
            current.timeout_secs
        } else {
            DEFAULT_SOLVER_TIMEOUT_SECS
        })
        .clamp(15, 300);

    let as_response_fallback = body
        .as_response_fallback
        .unwrap_or(current.as_response_fallback);

    let updated = state
        .worker
        .set_solver_config(SolverConfig {
            provider,
            url,
            timeout_secs,
            as_response_fallback,
        })
        .await;
    json_ok(json!(updated))
}

// ─── Shared Extension Install / List / Remove / Icon ─────────────────────────

#[derive(Deserialize)]
struct InstallBody {
    #[serde(rename = "apkUrl")]
    apk_url: String,
    pkg: String,
}

async fn list_extensions_kind(state: &AppState, kind: &str) -> Response {
    match state.store.list_extensions_with_sources(kind) {
        Ok(list) => {
            let out: Vec<Value> = list
                .iter()
                .map(|(ext, srcs)| extension_to_dto(ext, srcs))
                .collect();
            json_ok(Value::Array(out))
        }
        Err(e) => json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    }
}

async fn install_extension_kind(
    state: &AppState,
    kind: &str,
    body: InstallBody,
) -> Response {
    if let Err(msg) = validate_package_name(&body.pkg) {
        return json_err(StatusCode::BAD_REQUEST, msg);
    }
    if let Err(msg) = validate_https_url(&body.apk_url) {
        return json_err(StatusCode::BAD_REQUEST, msg);
    }

    let lock = state.lock_for_pkg(&format!("{kind}:{}", body.pkg)).await;
    let _guard = lock.lock().await;

    let ext_dir = state.store.extensions_dir(kind);
    let tmp_apk = ext_dir.join(format!("{}.apk.tmp", body.pkg));
    let staged_jar = ext_dir.join(format!("{}.jar.tmp", body.pkg));
    let final_jar = state.store.jar_path(kind, &body.pkg);
    let backup_jar = ext_dir.join(format!("{}.jar.bak", body.pkg));

    // 1. Download APK in pure Rust with strict SSRF & size checks.
    if let Err(msg) = download_apk_safely(&state.http, &body.apk_url, &tmp_apk).await {
        let _ = std::fs::remove_file(&tmp_apk);
        return json_err(StatusCode::BAD_REQUEST, msg);
    }

    // 2. Extract launcher icon in pure Rust before discarding APK.
    let icon_bytes = extract_apk_icon(&tmp_apk);
    let has_icon = icon_bytes.is_some();

    // 3. Convert DEX -> JAR + inspect source classes via ephemeral micro-JVM worker.
    let worker_res = state
        .worker
        .call(
            "convert_apk",
            json!({
                "kind": kind,
                "apkPath": tmp_apk.to_string_lossy(),
                "expectedPkg": body.pkg,
                "outJarPath": staged_jar.to_string_lossy(),
                "hasIcon": has_icon.to_string(),
            }),
            Duration::from_secs(120),
        )
        .await;
    let _ = std::fs::remove_file(&tmp_apk);

    let converted = match worker_res {
        Ok(v) => v,
        Err(err) => {
            let _ = std::fs::remove_file(&staged_jar);
            return map_worker_err(err);
        }
    };

    // 4. Unload previous jar handle on Windows before atomic swap.
    state
        .worker
        .unload_package(&format!("{kind}:{}", body.pkg))
        .await;
    let had_prev = final_jar.exists();
    if had_prev {
        let _ = std::fs::rename(&final_jar, &backup_jar);
    }

    if let Err(e) = std::fs::rename(&staged_jar, &final_jar) {
        if had_prev {
            let _ = std::fs::rename(&backup_jar, &final_jar);
        }
        let _ = std::fs::remove_file(&staged_jar);
        return json_err(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("Failed installing converted jar: {e}"),
        );
    }
    let _ = std::fs::remove_file(&backup_jar);

    if let Some(bytes) = icon_bytes {
        let _ = write_atomically(&state.store.icon_path(kind, &body.pkg), &bytes);
    } else {
        let _ = std::fs::remove_file(state.store.icon_path(kind, &body.pkg));
    }

    let class_name = converted["className"].as_str().unwrap_or("").to_string();
    let ext = ExtensionRecord {
        kind: kind.to_string(),
        pkg: converted["pkg"].as_str().unwrap_or(&body.pkg).to_string(),
        name: converted["name"].as_str().unwrap_or(&body.pkg).to_string(),
        version: converted["version"].as_str().unwrap_or("").to_string(),
        lib: converted["lib"].as_str().map(ToString::to_string),
        class_name: class_name.clone(),
        nsfw: converted["nsfw"].as_bool().unwrap_or(false),
        has_icon,
    };

    let sources: Vec<SourceRecord> = converted["sources"]
        .as_array()
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .filter_map(|s| {
            let id = s.get("id")?.as_str()?.to_string();
            let headers: HashMap<String, String> = s
                .get("headers")
                .and_then(|v| serde_json::from_value(v.clone()).ok())
                .unwrap_or_default();
            Some(SourceRecord {
                id,
                kind: kind.to_string(),
                name: s.get("name")?.as_str()?.to_string(),
                lang: s.get("lang")?.as_str().unwrap_or("en").to_string(),
                base_url: s.get("baseUrl").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                supports_latest: s.get("supportsLatest").and_then(|v| v.as_bool()).unwrap_or(false),
                pkg: ext.pkg.clone(),
                class_name: class_name.clone(),
                is_configurable: s.get("isConfigurable").and_then(|v| v.as_bool()).unwrap_or(false),
                supports_related: s.get("supportsRelated").and_then(|v| v.as_bool()).unwrap_or(false),
                supports_url_resolve: s.get("supportsUrlResolve").and_then(|v| v.as_bool()).unwrap_or(false),
                has_icon,
                headers,
            })
        })
        .collect();

    if let Err(e) = state.store.save_extension(&ext, &sources) {
        return json_err(StatusCode::INTERNAL_SERVER_ERROR, e);
    }

    json_ok(extension_to_dto(&ext, &sources))
}

async fn remove_extension_kind(state: &AppState, kind: &str, pkg: &str) -> Response {
    if let Err(msg) = validate_package_name(pkg) {
        return json_err(StatusCode::BAD_REQUEST, msg);
    }
    let lock = state.lock_for_pkg(&format!("{kind}:{pkg}")).await;
    let _guard = lock.lock().await;
    state.worker.unload_package(&format!("{kind}:{pkg}")).await;
    match state.store.remove_extension(kind, pkg) {
        Ok(()) => json_ok(json!({ "ok": true })),
        Err(e) => json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    }
}

async fn icon_kind(state: &AppState, kind: &str, pkg: &str) -> Response {
    if validate_package_name(pkg).is_err() {
        return json_err(StatusCode::NOT_FOUND, format!("No icon for {pkg}"));
    }
    let path = state.store.icon_path(kind, pkg);
    match tokio::fs::read(&path).await {
        Ok(bytes) if !bytes.is_empty() => {
            let ct = detect_image_content_type(&bytes);
            (
                StatusCode::OK,
                [
                    (header::CONTENT_TYPE, ct),
                    (header::CACHE_CONTROL, "public, max-age=86400"),
                ],
                bytes,
            )
                .into_response()
        }
        _ => json_err(StatusCode::NOT_FOUND, format!("No icon for {pkg}")),
    }
}

// ─── Anime Endpoints (100% Drop-in Parity) ───────────────────────────────────

async fn anime_list_extensions(State(state): State<AppState>) -> Response {
    list_extensions_kind(&state, "anime").await
}

async fn anime_install_extension(
    State(state): State<AppState>,
    Json(body): Json<InstallBody>,
) -> Response {
    install_extension_kind(&state, "anime", body).await
}

async fn anime_remove_extension(
    State(state): State<AppState>,
    AxumPath(pkg): AxumPath<String>,
) -> Response {
    remove_extension_kind(&state, "anime", &pkg).await
}

async fn anime_extension_icon(
    State(state): State<AppState>,
    AxumPath(pkg): AxumPath<String>,
) -> Response {
    icon_kind(&state, "anime", &pkg).await
}

#[derive(Deserialize)]
struct SourceQuery {
    page: Option<i64>,
    q: Option<String>,
    fresh: Option<String>,
    first: Option<String>,
    direct: Option<String>,
}

fn parse_page(q: &SourceQuery) -> i64 {
    q.page.unwrap_or(1).clamp(1, 10_000)
}

async fn dispatch_source_call(
    state: &AppState,
    kind: &str,
    source_id: &str,
    action: &str,
    extra: Value,
    cache_key: Option<String>,
    fresh: bool,
    timeout: Duration,
) -> Response {
    let source = match state.store.get_source(kind, source_id) {
        Ok(Some(s)) => s,
        Ok(None) => return json_err(StatusCode::NOT_FOUND, format!("No installed source {source_id}")),
        Err(e) => return json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    };

    if !fresh {
        if let Some(ref ck) = cache_key {
            if let Some(cached) = state.store.cache_get(ck) {
                return json_ok(cached);
            }
        }
    }

    let effective_timeout = state.worker.effective_timeout(timeout).await;
    let jar_path = state.store.jar_path(kind, &source.pkg);
    let mut params = extra.as_object().cloned().unwrap_or_default();
    params.insert("pkg".to_string(), json!(source.pkg));
    params.insert("className".to_string(), json!(source.class_name));
    params.insert("jarPath".to_string(), json!(jar_path.to_string_lossy()));
    params.insert("sourceId".to_string(), json!(source.id.parse::<i64>().unwrap_or(0)));
    params.insert("action".to_string(), json!(action));
    params.insert("timeoutMs".to_string(), json!(effective_timeout.as_millis() as u64));

    let op = if kind == "manga" { "manga_call" } else { "anime_call" };
    match state.worker.call(op, Value::Object(params), effective_timeout).await {
        Ok(val) => {
            let val = if kind == "anime" && action == "videos" {
                state.playback.annotate(val, &source.pkg, source_id).await
            } else {
                val
            };
            if let Some(ck) = cache_key {
                state.store.cache_put(kind, source_id, &ck, &val);
            }
            json_ok(val)
        }
        Err(err) => map_worker_err(err),
    }
}

async fn anime_popular(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
) -> Response {
    let page = parse_page(&q);
    let ck = format!("anime|{id}|popular|{page}");
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "popular",
        json!({ "page": page }),
        Some(ck),
        q.fresh.as_deref() == Some("1"),
        state.config.request_timeout,
    )
    .await
}

async fn anime_latest(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
) -> Response {
    let page = parse_page(&q);
    let ck = format!("anime|{id}|latest|{page}");
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "latest",
        json!({ "page": page }),
        Some(ck),
        q.fresh.as_deref() == Some("1"),
        state.config.request_timeout,
    )
    .await
}

async fn anime_filters(State(state): State<AppState>, AxumPath(id): AxumPath<String>) -> Response {
    let ck = format!("anime|{id}|filters");
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "filters",
        json!({}),
        Some(ck),
        false,
        state.config.request_timeout,
    )
    .await
}

async fn anime_search_get(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
) -> Response {
    let page = parse_page(&q);
    let query = q.q.unwrap_or_default();
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "search",
        json!({ "page": page, "query": query }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_search_post(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
    Json(body): Json<Value>,
) -> Response {
    let page = parse_page(&q);
    let query = body.get("query").and_then(|v| v.as_str()).unwrap_or("");
    let filters = body.get("filters").cloned().unwrap_or_else(|| json!([]));
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "search",
        json!({ "page": page, "query": query, "filters": filters }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_prefs_get(State(state): State<AppState>, AxumPath(id): AxumPath<String>) -> Response {
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "preferences_get",
        json!({}),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_prefs_post(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    state.store.cache_drop_source("anime", &id);
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "preferences_set",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_details(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
    Json(body): Json<Value>,
) -> Response {
    let url = body.get("url").and_then(|v| v.as_str()).unwrap_or("");
    let title = body.get("title").and_then(|v| v.as_str()).unwrap_or("");
    let thumb = body.get("thumbnailUrl").and_then(|v| v.as_str()).unwrap_or("");
    let ck = format!("anime|{id}|details|{url}|{title}|{thumb}");
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "details",
        json!({ "body": body }),
        Some(ck),
        q.fresh.as_deref() == Some("1"),
        state.config.request_timeout,
    )
    .await
}

async fn anime_episodes(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "episodes",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_seasons(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "seasons",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_related(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "related",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_resolve_url(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    let url = body.get("url").and_then(|v| v.as_str()).unwrap_or("");
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "resolve_url",
        json!({ "url": url }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn anime_videos(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
    Json(body): Json<Value>,
) -> Response {
    let first = q.first.as_deref() == Some("1");
    dispatch_source_call(
        &state,
        "anime",
        &id,
        "videos",
        json!({ "body": body, "first": first.to_string() }),
        None,
        true,
        state.config.videos_timeout,
    )
    .await
}

// ─── Unified Manga / Suwayomi-Replacement Endpoints ──────────────────────────

#[derive(Deserialize)]
struct AddRepoBody {
    name: Option<String>,
    url: String,
}

async fn manga_list_repos(State(state): State<AppState>) -> Response {
    match state.store.list_manga_repos() {
        Ok(repos) => json_ok(json!(repos)),
        Err(e) => json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    }
}

async fn manga_add_repo(
    State(state): State<AppState>,
    Json(body): Json<AddRepoBody>,
) -> Response {
    let parsed = match validate_https_url(&body.url) {
        Ok(u) => u,
        Err(msg) => return json_err(StatusCode::BAD_REQUEST, msg),
    };
    let name = body
        .name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| parsed.host_str().unwrap_or("Repository"));
    match state.store.add_manga_repo(name, body.url.trim()) {
        Ok(repo) => json_ok(json!(repo)),
        Err(e) => json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    }
}

async fn manga_delete_repo(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
) -> Response {
    match state.store.delete_manga_repo(&id) {
        Ok(()) => json_ok(json!({ "ok": true })),
        Err(e) => json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    }
}

/// Fetches Keiyoushi/Tachiyomi `index.min.json` catalogs from all configured repos in pure Rust!
async fn manga_available_extensions(State(state): State<AppState>) -> Response {
    let repos = match state.store.list_manga_repos() {
        Ok(r) => r,
        Err(e) => return json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    };
    let mut out = Vec::new();
    for repo in repos {
        let base_url = repo
            .url
            .rsplit_once('/')
            .map(|(prefix, _)| prefix.to_string())
            .unwrap_or_else(|| repo.url.clone());
        match fetch_https_json(&state.http, &repo.url, MAX_REPO_INDEX_BYTES).await {
            Ok(Value::Array(items)) => {
                for item in items {
                    let pkg = item.get("pkg").and_then(|v| v.as_str()).unwrap_or("");
                    let apk = item.get("apk").and_then(|v| v.as_str()).unwrap_or("");
                    if pkg.is_empty() || apk.is_empty() {
                        continue;
                    }
                    let apk_url = if apk.starts_with("https://") {
                        apk.to_string()
                    } else {
                        format!("{base_url}/apk/{apk}")
                    };
                    let icon_url = format!("{base_url}/icon/{pkg}.png");
                    out.push(json!({
                        "repoId": repo.id,
                        "repoName": repo.name,
                        "pkg": pkg,
                        "name": item.get("name").and_then(|v| v.as_str()).unwrap_or(pkg),
                        "lang": item.get("lang").and_then(|v| v.as_str()).unwrap_or("all"),
                        "version": item.get("version").and_then(|v| v.as_str()).unwrap_or(""),
                        "code": item.get("code").and_then(|v| v.as_i64()).unwrap_or(0),
                        "nsfw": item.get("nsfw").and_then(|v| v.as_i64()).unwrap_or(0) != 0,
                        "apkUrl": apk_url,
                        "iconUrl": icon_url,
                        "sources": item.get("sources").cloned().unwrap_or_else(|| json!([])),
                    }));
                }
            }
            Ok(_) | Err(_) => {}
        }
    }
    json_ok(Value::Array(out))
}

async fn manga_list_extensions(State(state): State<AppState>) -> Response {
    list_extensions_kind(&state, "manga").await
}

async fn manga_install_extension(
    State(state): State<AppState>,
    Json(body): Json<InstallBody>,
) -> Response {
    install_extension_kind(&state, "manga", body).await
}

async fn manga_remove_extension(
    State(state): State<AppState>,
    AxumPath(pkg): AxumPath<String>,
) -> Response {
    remove_extension_kind(&state, "manga", &pkg).await
}

async fn manga_extension_icon(
    State(state): State<AppState>,
    AxumPath(pkg): AxumPath<String>,
) -> Response {
    icon_kind(&state, "manga", &pkg).await
}

async fn manga_list_sources(State(state): State<AppState>) -> Response {
    match state.store.list_sources("manga") {
        Ok(srcs) => json_ok(Value::Array(srcs.iter().map(source_to_manga_dto).collect())),
        Err(e) => json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    }
}

async fn manga_popular(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
) -> Response {
    let page = parse_page(&q);
    let ck = format!("manga|{id}|popular|{page}");
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "popular",
        json!({ "page": page }),
        Some(ck),
        q.fresh.as_deref() == Some("1"),
        state.config.request_timeout,
    )
    .await
}

async fn manga_latest(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
) -> Response {
    let page = parse_page(&q);
    let ck = format!("manga|{id}|latest|{page}");
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "latest",
        json!({ "page": page }),
        Some(ck),
        q.fresh.as_deref() == Some("1"),
        state.config.request_timeout,
    )
    .await
}

async fn manga_filters(State(state): State<AppState>, AxumPath(id): AxumPath<String>) -> Response {
    let ck = format!("manga|{id}|filters");
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "filters",
        json!({}),
        Some(ck),
        false,
        state.config.request_timeout,
    )
    .await
}

async fn manga_search_get(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
) -> Response {
    let page = parse_page(&q);
    let query = q.q.unwrap_or_default();
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "search",
        json!({ "page": page, "query": query }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn manga_search_post(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
    Json(body): Json<Value>,
) -> Response {
    let page = parse_page(&q);
    let query = body.get("query").and_then(|v| v.as_str()).unwrap_or("");
    let filters = body.get("filters").cloned().unwrap_or_else(|| json!([]));
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "search",
        json!({ "page": page, "query": query, "filters": filters }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn manga_prefs_get(State(state): State<AppState>, AxumPath(id): AxumPath<String>) -> Response {
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "preferences_get",
        json!({}),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn manga_prefs_post(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    state.store.cache_drop_source("manga", &id);
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "preferences_set",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn manga_details(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
    Json(body): Json<Value>,
) -> Response {
    let url = body.get("url").and_then(|v| v.as_str()).unwrap_or("");
    let title = body.get("title").and_then(|v| v.as_str()).unwrap_or("");
    let ck = format!("manga|{id}|details|{url}|{title}");
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "details",
        json!({ "body": body }),
        Some(ck),
        q.fresh.as_deref() == Some("1"),
        state.config.request_timeout,
    )
    .await
}

async fn manga_chapters(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "chapters",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

async fn manga_pages(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> Response {
    dispatch_source_call(
        &state,
        "manga",
        &id,
        "pages",
        json!({ "body": body }),
        None,
        true,
        state.config.request_timeout,
    )
    .await
}

pub(crate) fn direct_image_headers(
    source_headers: &HashMap<String, String>,
    source_base: &str,
    destination: &url::Url,
) -> HeaderMap {
    let same_origin = url::Url::parse(source_base)
        .is_ok_and(|source| source.origin() == destination.origin());
    let mut headers = HeaderMap::new();
    for (key, value) in source_headers {
        let Ok(name) = HeaderName::from_bytes(key.as_bytes()) else {
            continue;
        };
        if matches!(
            name.as_str(),
            "host" | "connection" | "keep-alive" | "proxy-connection" | "proxy-authenticate"
                | "proxy-authorization" | "content-length" | "transfer-encoding" | "te"
                | "trailer" | "upgrade" | "accept-encoding"
        ) {
            continue;
        }
        let value = if same_origin
            || matches!(name.as_str(), "accept" | "accept-language" | "user-agent")
        {
            HeaderValue::from_str(value)
        } else if matches!(name.as_str(), "referer" | "origin") {
            // A source may need a CDN referrer. On other origins, omit its path and any
            // private query or account data embedded in the original header.
            let Ok(url) = validate_https_url(value) else {
                continue;
            };
            let origin = url.origin().ascii_serialization();
            if name == header::REFERER {
                HeaderValue::from_str(&format!("{origin}/"))
            } else {
                HeaderValue::from_str(&origin)
            }
        } else {
            continue;
        };
        if let Ok(value) = value {
            headers.insert(name, value);
        }
    }
    headers
}

/// Fetches a manga page or cover. Direct requests use the guarded Rust client. Other
/// requests use the source's JVM image method for custom interceptors or transforms.
async fn manga_image(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<SourceQuery>,
    Json(body): Json<Value>,
) -> Response {
    let source = match state.store.get_source("manga", &id) {
        Ok(Some(s)) => s,
        Ok(None) => return json_err(StatusCode::NOT_FOUND, format!("No installed source {id}")),
        Err(e) => return json_err(StatusCode::INTERNAL_SERVER_ERROR, e),
    };
    let image_url = body.get("imageUrl").and_then(|v| v.as_str());
    let page_url = body.get("url").and_then(|v| v.as_str()).unwrap_or("");

    if q.direct.as_deref() == Some("1") {
        let Some(image_url) = image_url else {
            return json_err(StatusCode::BAD_REQUEST, "Direct image requests require imageUrl");
        };
        if let Err(error) = validate_https_url(image_url) {
            return json_err(StatusCode::BAD_REQUEST, error);
        }
        // Direct mode never hands a rejected destination to the JVM's separate HTTP stack.
        let response = match state
            .http
            .get(image_url, |url| direct_image_headers(&source.headers, &source.base_url, url))
            .await
        {
            Ok(response) => response,
            Err(error) => return json_err(StatusCode::BAD_GATEWAY, format!("Image fetch failed: {error}")),
        };
        if !response.status().is_success() {
            return json_err(StatusCode::BAD_GATEWAY, format!("Image fetch answered {}", response.status()));
        }
        let content_type = response
            .headers()
            .get(header::CONTENT_TYPE)
            .cloned()
            .unwrap_or_else(|| HeaderValue::from_static("image/jpeg"));
        let bytes = match response.bytes().await {
            Ok(bytes) => bytes,
            Err(_) => return json_err(StatusCode::BAD_GATEWAY, "Failed reading image response"),
        };
        return (
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, content_type),
                (header::CACHE_CONTROL, HeaderValue::from_static("private, no-store")),
                (header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff")),
                (header::CONTENT_SECURITY_POLICY, HeaderValue::from_static("default-src 'none'; sandbox")),
            ],
            bytes,
        )
            .into_response();
    }

    let effective_timeout = state
        .worker
        .effective_timeout(state.config.request_timeout)
        .await;
    let jar_path = state.store.jar_path("manga", &source.pkg);
    match state
        .worker
        .call(
            "manga_call",
            json!({
                "pkg": source.pkg,
                "className": source.class_name,
                "jarPath": jar_path.to_string_lossy(),
                "sourceId": source.id.parse::<i64>().unwrap_or(0),
                "action": "image_bytes",
                "url": page_url,
                "imageUrl": image_url,
                "timeoutMs": effective_timeout.as_millis() as u64,
            }),
            effective_timeout,
        )
        .await
    {
        Ok(val) => {
            let ct = val
                .get("contentType")
                .and_then(|v| v.as_str())
                .unwrap_or("image/jpeg")
                .to_string();
            let b64 = val
                .get("bodyBase64")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            match base64::engine::general_purpose::STANDARD.decode(b64) {
                Ok(bytes) => (
                    StatusCode::OK,
                    [
                        (header::CONTENT_TYPE, ct),
                        (header::CACHE_CONTROL, "public, max-age=3600".to_string()),
                    ],
                    bytes,
                )
                    .into_response(),
                Err(_) => json_err(StatusCode::BAD_GATEWAY, "Invalid image payload from worker"),
            }
        }
        Err(err) => map_worker_err(err),
    }
}

async fn not_found() -> Response {
    json_err(StatusCode::NOT_FOUND, "Not found")
}

pub fn build_router(state: AppState) -> Router {
    Router::new()
        .route("/health", get(health))
        .route("/config/solver", get(get_solver_config).put(update_solver_config))
        // ── Anime (Aniyomi) 100% drop-in API ──
        .route("/extensions", get(anime_list_extensions).post(anime_install_extension))
        .route("/extensions/{pkg}", delete(anime_remove_extension))
        .route("/extensions/{pkg}/icon", get(anime_extension_icon))
        .route("/sources/{id}/popular", get(anime_popular))
        .route("/sources/{id}/latest", get(anime_latest))
        .route("/sources/{id}/filters", get(anime_filters))
        .route("/sources/{id}/search", get(anime_search_get).post(anime_search_post))
        .route("/sources/{id}/preferences", get(anime_prefs_get).post(anime_prefs_post))
        .route("/sources/{id}/details", post(anime_details))
        .route("/sources/{id}/episodes", post(anime_episodes))
        .route("/sources/{id}/seasons", post(anime_seasons))
        .route("/sources/{id}/related", post(anime_related))
        .route("/sources/{id}/resolve-url", post(anime_resolve_url))
        .route("/sources/{id}/videos", post(anime_videos))
        // ── Unified Manga (Tachiyomi/Mihon — Suwayomi replacement) API ──
        .route("/manga/repos", get(manga_list_repos).post(manga_add_repo))
        .route("/manga/repos/available", get(manga_available_extensions))
        .route("/manga/repos/{id}", delete(manga_delete_repo))
        .route("/manga/extensions", get(manga_list_extensions).post(manga_install_extension))
        .route("/manga/extensions/{pkg}", delete(manga_remove_extension))
        .route("/manga/extensions/{pkg}/icon", get(manga_extension_icon))
        .route("/manga/sources", get(manga_list_sources))
        .route("/manga/sources/{id}/popular", get(manga_popular))
        .route("/manga/sources/{id}/latest", get(manga_latest))
        .route("/manga/sources/{id}/filters", get(manga_filters))
        .route("/manga/sources/{id}/search", get(manga_search_get).post(manga_search_post))
        .route("/manga/sources/{id}/preferences", get(manga_prefs_get).post(manga_prefs_post))
        .route("/manga/sources/{id}/details", post(manga_details))
        .route("/manga/sources/{id}/chapters", post(manga_chapters))
        .route("/manga/sources/{id}/pages", post(manga_pages))
        .route("/manga/sources/{id}/image", post(manga_image))
        .fallback(not_found)
        .layer(DefaultBodyLimit::max(MAX_BODY_BYTES))
        .route("/playback/{handle}/{*path}", get(crate::playback::playback).head(crate::playback::playback))
        .layer(middleware::from_fn_with_state(state.clone(), bearer_auth))
        .with_state(state)
}
