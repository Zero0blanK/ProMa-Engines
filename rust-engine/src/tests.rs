use crate::api::{build_router, direct_image_headers, ApiConfig, AppState};
use crate::apk::{detect_image_content_type, extract_apk_icon, validate_package_name};
use crate::ssrf::{build_no_redirect_client, public_addresses, redirect_target, validate_https_url};
use crate::store::{EngineStore, ExtensionRecord, SourceRecord};
use crate::worker_pool::{normalize_solver_url, DexWorkerPool, SolverConfig, WorkerConfig};
use axum::body::Body;
use axum::http::{Request, StatusCode};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::io::Write;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::Mutex;
use tower::ServiceExt;

fn temp_data_dir(label: &str) -> PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("pm-anime-rust-{label}-{nanos}"));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn make_test_state(dir: PathBuf, token: &str) -> AppState {
    let store = EngineStore::open(dir.clone(), 300_000).unwrap();
    let worker = DexWorkerPool::new(WorkerConfig {
        data_dir: dir,
        java_bin: PathBuf::from("java"),
        engine_jar: PathBuf::from("nonexistent.jar"),
        libs_jar: PathBuf::from("nonexistent-libs.jar"),
        max_heap_mb: 128,
        idle_timeout: Duration::from_secs(60),
        initial_solver: SolverConfig::default(),
    });
    AppState {
        config: Arc::new(ApiConfig {
            token: token.to_string(),
            request_timeout: Duration::from_secs(10),
            videos_timeout: Duration::from_secs(20),
        }),
        store,
        worker,
        http: build_no_redirect_client(),
        playback: crate::playback::PlaybackRegistry::new(),
        started_at: Instant::now(),
        install_locks: Arc::new(Mutex::new(HashMap::new())),
    }
}

#[test]
fn validates_package_names_and_ssrf_urls() {
    assert!(validate_package_name("eu.kanade.tachiyomi.animeextension.en.hianime").is_ok());
    assert!(validate_package_name("eu.kanade.tachiyomi.extension.en.mangadex").is_ok());
    assert!(validate_package_name("../evil").is_err());
    assert!(validate_package_name("single").is_err());

    assert!(validate_https_url("https://example.com/ext.apk").is_ok());
    assert!(validate_https_url("http://example.com/ext.apk").is_err());
    assert!(validate_https_url("https://127.0.0.1/ext.apk").is_err());
    assert!(validate_https_url("https://10.0.0.5/ext.apk").is_err());
    assert!(validate_https_url("https://[::1]/ext.apk").is_err());
    assert!(validate_https_url("https://user:pass@example.com/ext.apk").is_err());
    assert!(validate_https_url("https://localhost/ext.apk").is_err());
    assert!(validate_https_url("https://localhost./ext.apk").is_err());
    assert!(validate_https_url("https://reader.local./ext.apk").is_err());
}

#[test]
fn public_https_policy_preserves_checked_addresses_and_validates_redirects() {
    let public = [
        "1.1.1.1:0".parse().unwrap(),
        "[2606:4700:4700::1111]:0".parse().unwrap(),
    ];
    assert_eq!(public_addresses(public).unwrap(), public);
    assert!(public_addresses([]).is_err());
    assert!(public_addresses([public[0], "127.0.0.1:0".parse().unwrap()]).is_err());

    let base = validate_https_url("https://source.example/catalog/list.json").unwrap();
    assert_eq!(
        redirect_target(&base, "../mirror.json").unwrap().as_str(),
        "https://source.example/mirror.json"
    );
    assert!(redirect_target(&base, "https://cdn.example/archive.apk").is_ok());
    assert!(redirect_target(&base, "http://source.example/archive.apk").is_err());
    assert!(redirect_target(&base, "https://[::1]/archive.apk").is_err());
}

#[test]
fn direct_image_headers_scope_source_credentials_to_its_origin() {
    let base = "https://source.example/";
    let source_headers = HashMap::from([
        ("Authorization".into(), "Bearer fixture".into()),
        ("Cookie".into(), "fixture=1".into()),
        ("X-API-Key".into(), "fixture-credential".into()),
        ("Referer".into(), "https://source.example/library?context=fixture".into()),
        ("User-Agent".into(), "Fixture Viewer".into()),
        ("Host".into(), "unrelated.example".into()),
    ]);
    let origin = url::Url::parse(base).unwrap();
    let same_origin = direct_image_headers(&source_headers, base, &origin);
    assert_eq!(same_origin["authorization"], "Bearer fixture");
    assert_eq!(same_origin["cookie"], "fixture=1");
    assert_eq!(same_origin["x-api-key"], "fixture-credential");
    assert!(!same_origin.contains_key("host"));

    let other_port = url::Url::parse("https://source.example:8443/page.png").unwrap();
    let cdn_url = url::Url::parse("https://mirror.example/page.png").unwrap();
    for target in [other_port, cdn_url] {
        let other = direct_image_headers(&source_headers, base, &target);
        assert!(!other.contains_key("authorization"));
        assert!(!other.contains_key("cookie"));
        assert!(!other.contains_key("x-api-key"));
        assert_eq!(other["referer"], base);
        assert_eq!(other["user-agent"], "Fixture Viewer");
    }
}

#[test]
fn extracts_highest_priority_raster_icon_from_apk_zip() {
    let dir = temp_data_dir("icon");
    let apk = dir.join("sample.apk");
    let png_small: Vec<u8> = vec![0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2];
    let png_large: Vec<u8> = vec![0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5, 6];
    {
        let file = std::fs::File::create(&apk).unwrap();
        let mut zip = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default();
        zip.start_file("res/mipmap-mdpi/ic_launcher.png", opts).unwrap();
        zip.write_all(&png_small).unwrap();
        zip.start_file("res/mipmap-xxxhdpi/ic_launcher.png", opts).unwrap();
        zip.write_all(&png_large).unwrap();
        zip.finish().unwrap();
    }
    let extracted = extract_apk_icon(&apk).expect("icon extracted");
    assert_eq!(extracted, png_large);
    assert_eq!(detect_image_content_type(&extracted), "image/png");
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn bearer_auth_health_and_zero_jvm_sqlite_endpoints() {
    let dir = temp_data_dir("api");
    let token = "test-secret-token-with-at-least-32-characters";
    let state = make_test_state(dir.clone(), token);

    // Seed 1 anime extension + 1 manga extension directly into SQLite store.
    state
        .store
        .save_extension(
            &ExtensionRecord {
                kind: "anime".into(),
                pkg: "eu.kanade.tachiyomi.animeextension.en.demo".into(),
                name: "Demo Anime".into(),
                version: "1.0.0".into(),
                lib: Some("16".into()),
                class_name: "eu.kanade.DemoAnime".into(),
                nsfw: false,
                has_icon: false,
            },
            &[SourceRecord {
                id: "1001".into(),
                kind: "anime".into(),
                name: "Demo Anime".into(),
                lang: "en".into(),
                base_url: "https://anime.example".into(),
                supports_latest: true,
                pkg: "eu.kanade.tachiyomi.animeextension.en.demo".into(),
                class_name: "eu.kanade.DemoAnime".into(),
                is_configurable: false,
                supports_related: false,
                supports_url_resolve: false,
                has_icon: false,
                headers: HashMap::new(),
            }],
        )
        .unwrap();

    state
        .store
        .save_extension(
            &ExtensionRecord {
                kind: "manga".into(),
                pkg: "eu.kanade.tachiyomi.extension.en.demomanga".into(),
                name: "Demo Manga".into(),
                version: "1.4.2".into(),
                lib: Some("1.4".into()),
                class_name: "eu.kanade.DemoManga".into(),
                nsfw: false,
                has_icon: false,
            },
            &[SourceRecord {
                id: "2002".into(),
                kind: "manga".into(),
                name: "Demo Manga".into(),
                lang: "en".into(),
                base_url: "https://manga.example".into(),
                supports_latest: true,
                pkg: "eu.kanade.tachiyomi.extension.en.demomanga".into(),
                class_name: "eu.kanade.DemoManga".into(),
                is_configurable: false,
                supports_related: false,
                supports_url_resolve: false,
                has_icon: false,
                headers: HashMap::from([("Referer".into(), "https://manga.example/".into())]),
            }],
        )
        .unwrap();

    // Seed cached popular responses — proves 0 MB JVM cache serving works!
    state.store.cache_put(
        "anime",
        "1001",
        "anime|1001|popular|1",
        &json!({ "animes": [{ "url": "/a/1", "title": "Cached Anime" }], "hasNextPage": false }),
    );
    state.store.cache_put(
        "manga",
        "2002",
        "manga|2002|popular|1",
        &json!({ "mangas": [{ "url": "/m/1", "title": "Cached Manga" }], "hasNextPage": false }),
    );

    let app = build_router(state);

    // 1. Missing bearer token -> 401
    let unauth = app
        .clone()
        .oneshot(Request::builder().uri("/health").body(Body::empty()).unwrap())
        .await
        .unwrap();
    assert_eq!(unauth.status(), StatusCode::UNAUTHORIZED);

    // 2. Authorized /health -> reports both anime & manga counts, workerAlive = false (0 MB JVM!)
    let health = app
        .clone()
        .oneshot(
            Request::builder()
                .uri("/health")
                .header("Authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(health.status(), StatusCode::OK);
    let body = axum::body::to_bytes(health.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let v: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(v["ok"], true);
    assert_eq!(v["runtime"], "rust-axum");
    assert_eq!(v["extensions"], 1);
    assert_eq!(v["sources"], 1);
    assert_eq!(v["mangaExtensions"], 1);
    assert_eq!(v["mangaSources"], 1);
    assert_eq!(v["workerAlive"], false);

    // 3. Cached Anime popular & Manga popular served directly by Rust without ever spawning JVM!
    let anime_pop = app
        .clone()
        .oneshot(
            Request::builder()
                .uri("/sources/1001/popular?page=1")
                .header("Authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(anime_pop.status(), StatusCode::OK);
    let ap_v: Value = serde_json::from_slice(
        &axum::body::to_bytes(anime_pop.into_body(), 1024 * 1024)
            .await
            .unwrap(),
    )
    .unwrap();
    assert_eq!(ap_v["animes"][0]["title"], "Cached Anime");

    let manga_pop = app
        .clone()
        .oneshot(
            Request::builder()
                .uri("/manga/sources/2002/popular?page=1")
                .header("Authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(manga_pop.status(), StatusCode::OK);
    let mp_v: Value = serde_json::from_slice(
        &axum::body::to_bytes(manga_pop.into_body(), 1024 * 1024)
            .await
            .unwrap(),
    )
    .unwrap();
    assert_eq!(mp_v["mangas"][0]["title"], "Cached Manga");

    // 4. Direct image admission returns the policy error before trying the JVM worker.
    let rejected_image = app
        .clone()
        .oneshot(
            Request::builder()
                .method("POST")
                .uri("/manga/sources/2002/image?direct=1")
                .header("Authorization", format!("Bearer {token}"))
                .header("Content-Type", "application/json")
                .body(Body::from(r#"{"imageUrl":"https://localhost./fixture.png"}"#))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(rejected_image.status(), StatusCode::BAD_REQUEST);

    // 5. Manga repos CRUD
    let add_repo = app
        .clone()
        .oneshot(
            Request::builder()
                .method("POST")
                .uri("/manga/repos")
                .header("Authorization", format!("Bearer {token}"))
                .header("Content-Type", "application/json")
                .body(Body::from(
                    r#"{"name":"Keiyoushi","url":"https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.min.json"}"#,
                ))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(add_repo.status(), StatusCode::OK);

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn solver_config_normalizes_urls_and_updates_effective_timeout() {
    assert_eq!(
        normalize_solver_url("http://127.0.0.1:8191/v1/").unwrap(),
        "http://127.0.0.1:8191"
    );
    assert_eq!(
        normalize_solver_url("https://byparr.local:8191/V1").unwrap(),
        "https://byparr.local:8191"
    );
    assert!(normalize_solver_url("file:///etc/passwd").is_err());
    assert!(normalize_solver_url("http://user:pass@127.0.0.1:8191").is_err());

    let dir = temp_data_dir("solver");
    let token = "test-secret-token-with-at-least-32-characters";
    let state = make_test_state(dir.clone(), token);
    let worker_ref = state.worker.clone();
    let app = build_router(state);

    // Base timeout when solver is off
    assert_eq!(
        worker_ref.effective_timeout(Duration::from_secs(45)).await,
        Duration::from_secs(45)
    );

    // Enable Byparr with trailing /v1 -> normalized cleanly & extends timeout
    let put_byparr = app
        .clone()
        .oneshot(
            Request::builder()
                .method("PUT")
                .uri("/config/solver")
                .header("Authorization", format!("Bearer {token}"))
                .header("Content-Type", "application/json")
                .body(Body::from(
                    r#"{"provider":"byparr","url":"http://127.0.0.1:8191/v1/","timeoutSecs":120,"asResponseFallback":true}"#,
                ))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(put_byparr.status(), StatusCode::OK);
    let body: Value = serde_json::from_slice(
        &axum::body::to_bytes(put_byparr.into_body(), 1024 * 1024)
            .await
            .unwrap(),
    )
    .unwrap();
    assert_eq!(body["provider"], "byparr");
    assert_eq!(body["url"], "http://127.0.0.1:8191");
    assert_eq!(body["timeoutSecs"], 120);
    assert_eq!(body["asResponseFallback"], true);
    assert_eq!(
        worker_ref.effective_timeout(Duration::from_secs(45)).await,
        Duration::from_secs(135)
    );

    // Invalid provider -> 400
    let bad = app
        .clone()
        .oneshot(
            Request::builder()
                .method("PUT")
                .uri("/config/solver")
                .header("Authorization", format!("Bearer {token}"))
                .header("Content-Type", "application/json")
                .body(Body::from(r#"{"provider":"invalid","url":"http://127.0.0.1:8191"}"#))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(bad.status(), StatusCode::BAD_REQUEST);

    // Switch back to off -> clears URL and restores base timeout
    let off = app
        .clone()
        .oneshot(
            Request::builder()
                .method("PUT")
                .uri("/config/solver")
                .header("Authorization", format!("Bearer {token}"))
                .header("Content-Type", "application/json")
                .body(Body::from(r#"{"provider":"off"}"#))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(off.status(), StatusCode::OK);
    assert_eq!(
        worker_ref.effective_timeout(Duration::from_secs(45)).await,
        Duration::from_secs(45)
    );

    let _ = std::fs::remove_dir_all(&dir);
}
