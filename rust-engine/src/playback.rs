use crate::{
    api::{json_err, AppState},
    worker_pool::{DexWorkerPool, WorkerUse, MEDIA_LEASE},
};
use axum::{
    body::Body,
    extract::{OriginalUri, Path, State},
    http::{header, HeaderMap, Method, StatusCode},
    response::{IntoResponse, Response},
};
use base64::{engine::general_purpose, Engine};
use futures_util::StreamExt;
use serde_json::{json, Value};
use std::{collections::HashMap, sync::Arc, time::{Duration, Instant}};
use tokio::{sync::Mutex, task::JoinHandle};
use url::Url;

const MAX_GRANTS: usize = 64;

#[derive(Clone)]
struct Grant {
    pkg: String,
    source_id: i64,
    port: u16,
    expires: Instant,
}

#[derive(Clone)]
pub(crate) struct PlaybackRegistry {
    grants: Arc<Mutex<HashMap<String, Grant>>>,
    client: reqwest::Client,
}

fn origin(port: u16) -> String {
    format!("http://127.0.0.1:{port}")
}

fn matches_origin(url: Option<&str>, port: u16) -> bool {
    url.and_then(|url| Url::parse(url).ok()).is_some_and(|url| {
        url.scheme() == "http" && url.host_str() == Some("127.0.0.1")
            && url.port() == Some(port) && url.username().is_empty() && url.password().is_none()
    })
}

impl PlaybackRegistry {
    pub(crate) fn new() -> Self {
        let client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .read_timeout(Duration::from_secs(30))
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .expect("build worker playback client");
        Self { grants: Arc::new(Mutex::new(HashMap::new())), client }
    }

    pub(crate) async fn annotate(&self, mut reply: Value, pkg: &str, source_id: &str) -> Value {
        let Some(port) = reply["localPlaybackPort"].as_u64().and_then(|port| u16::try_from(port).ok()).filter(|port| *port != 0) else {
            return reply;
        };
        let mut videos = reply["videos"].take();
        let (Some(videos), Ok(source_id)) = (videos.as_array_mut(), source_id.parse::<i64>()) else {
            return json!([]);
        };
        let mut random = [0u8; 24];
        if getrandom::fill(&mut random).is_err() {
            return Value::Array(std::mem::take(videos));
        }
        let handle = general_purpose::URL_SAFE_NO_PAD.encode(random);
        let capability = json!({ "handle": handle, "origin": origin(port) });
        let mut issued = false;
        for video in videos.iter_mut() {
            if matches_origin(video["url"].as_str(), port) {
                video["workerPlayback"] = capability.clone();
                issued = true;
            }
            for field in ["subtitles", "audioTracks"] {
                if let Some(tracks) = video.get_mut(field).and_then(Value::as_array_mut) {
                    for track in tracks {
                        if matches_origin(track["url"].as_str(), port) {
                            track["workerPlayback"] = capability.clone();
                            issued = true;
                        }
                    }
                }
            }
        }
        if issued {
            let now = Instant::now();
            let mut grants = self.grants.lock().await;
            grants.retain(|_, grant| grant.expires > now);
            if grants.len() >= MAX_GRANTS {
                if let Some(oldest) = grants.iter().min_by_key(|(_, grant)| grant.expires).map(|(key, _)| key.clone()) {
                    grants.remove(&oldest);
                }
            }
            grants.insert(handle, Grant {
                pkg: format!("anime:{pkg}"), source_id, port, expires: now + MEDIA_LEASE,
            });
        }
        Value::Array(std::mem::take(videos))
    }

    async fn grant(&self, handle: &str) -> Option<Grant> {
        let now = Instant::now();
        let mut entries = self.grants.lock().await;
        entries.retain(|_, grant| grant.expires > now);
        let grant = entries.get_mut(handle)?;
        grant.expires = now + MEDIA_LEASE;
        Some(grant.clone())
    }
}

struct StreamLease {
    _worker: WorkerUse,
    heartbeat: JoinHandle<()>,
}

impl Drop for StreamLease {
    fn drop(&mut self) {
        self.heartbeat.abort();
    }
}

async fn renew(worker: DexWorkerPool, grant: Grant) {
    loop {
        tokio::time::sleep(Duration::from_secs(40)).await;
        if worker.lease_playback(&grant.pkg, grant.source_id, grant.port).await.is_err() {
            break;
        }
    }
}

pub(crate) async fn playback(
    State(state): State<AppState>,
    Path((handle, _)): Path<(String, String)>,
    OriginalUri(uri): OriginalUri,
    method: Method,
    headers: HeaderMap,
) -> Response {
    let Some(grant) = state.playback.grant(&handle).await else {
        return json_err(StatusCode::GONE, "Playback session expired");
    };
    let path = uri.path().strip_prefix(&format!("/playback/{handle}")).unwrap_or("/");
    let Ok(mut url) = Url::parse(&format!("{}{path}", origin(grant.port))) else {
        return json_err(StatusCode::BAD_REQUEST, "Invalid playback path");
    };
    url.set_query(uri.query());
    if !matches_origin(Some(url.as_str()), grant.port) {
        return json_err(StatusCode::BAD_REQUEST, "Invalid playback origin");
    }
    let worker = match state.worker.lease_playback(&grant.pkg, grant.source_id, grant.port).await {
        Ok(worker) => worker,
        Err(_) => return json_err(StatusCode::GONE, "Playback session expired"),
    };
    let mut request = state.playback.client.request(method.clone(), url);
    if let Some(range) = headers.get(header::RANGE) {
        request = request.header(header::RANGE, range);
    }
    let Ok(upstream) = request.send().await else {
        return json_err(StatusCode::BAD_GATEWAY, "Unable to reach the playback worker");
    };
    if upstream.status().is_redirection() {
        return json_err(StatusCode::BAD_GATEWAY, "The local playback server returned a redirect");
    }
    let mut response = Response::builder().status(upstream.status()).header(header::CACHE_CONTROL, "no-store");
    for key in [header::CONTENT_TYPE, header::CONTENT_LENGTH, header::ACCEPT_RANGES, header::CONTENT_RANGE] {
        if let Some(value) = upstream.headers().get(&key) {
            response = response.header(key, value);
        }
    }
    if method == Method::HEAD {
        return response.body(Body::empty()).unwrap_or_else(|_| StatusCode::BAD_GATEWAY.into_response());
    }
    let lease = StreamLease {
        _worker: worker,
        heartbeat: tokio::spawn(renew(state.worker.clone(), grant)),
    };
    let body = Body::from_stream(upstream.bytes_stream().map(move |result| {
        let _lease = &lease;
        result
    }));
    response.body(body).unwrap_or_else(|_| StatusCode::BAD_GATEWAY.into_response())
}
