# ProMa-Engines

Unified, ultra-low-RAM **Rust + Ephemeral Micro-JVM** extension engine for [Projekt Manga](https://github.com/Zero0blanK/Projekt-Manga) — running both **Aniyomi (Anime)** and **Tachiyomi/Mihon (Manga, Suwayomi replacement)** Android `.apk` extensions from a single `~3.9 MB` native Rust host binary.

## Architecture

- **Native Rust Host (`rust-engine/`, ~2 MB RAM at idle, <100 ms cold start):**
  - Axum loopback HTTP JSON API with constant-time Bearer auth and 128 KB body cap.
  - Persistent SQLite store (`engine.db`, WAL mode) for installed Anime & Manga extensions, source metadata, Tachiyomi/Keiyoushi manga repositories, and TTL response cache.
  - Pure-Rust HTTPS SSRF-guarded APK/repo downloader and ZIP raster launcher icon extractor.
  - Serves `/health`, `/extensions`, `/manga/repos`, `/manga/extensions`, `/manga/sources`, icons, and cached catalog/details responses in `<10 ms` with **0 MB Java RAM**.
- **Ephemeral Headless Micro-JVM DEX Worker (`engine/src/main/kotlin/engine/WorkerMain.kt`):**
  - Lazily spawned over UTF-8 newline-delimited JSON-RPC on `stdin`/`stdout` **only on cache misses, live scrapes, or 1-shot `dex2jar` APK conversion**.
  - Runs with `-Xmx128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=160m`, LRU cap of 2 loaded extension JARs, no HTTP server, no H2 DB, no WebUI, and no eager `loadAll()`.
  - Automatically shuts down after `ANIME_ENGINE_WORKER_IDLE_MS` (default `60000` ms) -> returns Java RAM to **0.0 MB**.

## Build & Test

### Rust Unified Engine Host
```powershell
cargo test --workspace
cargo build --release --workspace
# Binary: target/release/projektmanga-anime-engine[.exe]
```

### Headless Micro-JVM DEX Worker JARs (JDK 21)
```powershell
.\setup.ps1        # or ./setup.sh on Linux/macOS
cd upstream
.\gradlew.bat :anime-engine:test :anime-engine:releaseAssets "-PengineVersion=0.4.0"
```

## Run

```powershell
$env:ANIME_ENGINE_TOKEN = "<32+ random characters>"
$env:ANIME_ENGINE_DATA = "<folder for engine.db and installed extensions>"
.\target\release\projektmanga-anime-engine.exe
```

Optional environment variables:
- `ANIME_ENGINE_PORT` — loopback port to bind (`0` or absent picks a free port)
- `ANIME_ENGINE_REQUEST_TIMEOUT_MS` — per-request timeout in ms (default `45000`)
- `ANIME_ENGINE_VIDEOS_TIMEOUT_MS` — video resolution timeout in ms (default `90000`)
- `ANIME_ENGINE_CACHE_TTL_MS` — SQLite cache TTL in ms (`0..3600000`, default `300000`)
- `ANIME_ENGINE_WORKER_IDLE_MS` — auto-sleep idle timeout for the micro-JVM worker (default `60000`)
- `ANIME_ENGINE_WORKER_MAX_HEAP_MB` — max micro-JVM heap in MB (`64..512`, default `128`)
- `ANIME_ENGINE_JAVA_BIN`, `ANIME_ENGINE_WORKER_JAR`, `ANIME_ENGINE_LIBS_JAR` — explicit worker paths

Prints `ANIME_ENGINE_LISTENING port=<n> version=<v>` on stdout once ready. Every request requires `Authorization: Bearer <token>`.

## API Summary

### Core & Anime (Aniyomi)
- `GET /health`
- `GET /extensions`, `POST /extensions`, `DELETE /extensions/{pkg}`, `GET /extensions/{pkg}/icon`
- `GET /sources/{id}/popular`, `/latest`, `/filters`, `/search`, `/preferences`
- `POST /sources/{id}/search`, `/preferences`, `/details`, `/episodes`, `/seasons`, `/related`, `/resolve-url`, `/videos`

### Unified Manga (Tachiyomi/Mihon — Suwayomi Replacement)
- `GET /manga/repos`, `POST /manga/repos`, `DELETE /manga/repos/{id}`, `GET /manga/repos/available`
- `GET /manga/extensions`, `POST /manga/extensions`, `DELETE /manga/extensions/{pkg}`, `GET /manga/extensions/{pkg}/icon`
- `GET /manga/sources`
- `GET /manga/sources/{id}/popular`, `/latest`, `/filters`, `/search`, `/preferences`
- `POST /manga/sources/{id}/search`, `/preferences`, `/details`, `/chapters`, `/pages`, `/image` (`?direct=1` for zero-JVM pure-Rust image proxy)

## Licence

[MPL-2.0](LICENSE). See [NOTICE](NOTICE) for upstream Suwayomi / Aniyomi attributions.
