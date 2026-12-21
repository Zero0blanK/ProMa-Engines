# ProMa-Engines

Unified, ultra-low-RAM **Rust + Ephemeral Micro-JVM** extension engine for [Projekt Manga](https://github.com/Zero0blanK/Projekt-Manga) — running both **Aniyomi (Anime)** and **Tachiyomi / Mihon (Manga)** Android `.apk` extensions from a single native Rust host binary.

## Architecture

- **Native Rust Host (`rust-engine/`, ~2 MB RAM at idle, <100 ms cold start)**
  - Loopback HTTP JSON API built on Axum + Tokio with constant-time Bearer token verification and a 128 KB request body cap.
  - Persistent SQLite store (`engine.db`, WAL mode) for installed Anime & Manga extensions, source metadata, Tachiyomi / Mihon / Keiyoushi manga repositories, and TTL response caching.
  - Pure-Rust HTTPS SSRF-guarded APK/repository downloader and ZIP launcher icon extractor.
  - Serves `/health`, `/extensions`, `/manga/repos`, `/manga/extensions`, `/manga/sources`, icons, and cached catalog/details responses in `<10 ms` with **0 MB Java RAM**.
- **Ephemeral Headless Micro-JVM DEX Worker (`engine/src/main/kotlin/engine/WorkerMain.kt`)**
  - Lazily spawned over UTF-8 newline-delimited JSON-RPC on `stdin`/`stdout` **only** on cache misses, live source scrapes, or one-shot `dex2jar` APK conversion.
  - Runs with `-Xmx128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=160m`, an LRU cap of 2 loaded extension JARs, no embedded HTTP server, no H2 database, no WebUI, and no eager `loadAll()`.
  - Automatically shuts down after idle timeout (`PROMA_ENGINES_WORKER_IDLE_MS`, default `60000` ms), returning Java memory usage to **0.0 MB**.

## Build & Test

### 1. Rust Unified Engine Host
```powershell
cargo test --workspace
cargo build --release --workspace
# Binary: target/release/proma-engines[.exe]
```

### 2. Headless Micro-JVM DEX Worker JARs (JDK 21)
```powershell
.\setup.ps1        # or ./setup.sh on Linux/macOS
cd upstream
.\gradlew.bat :anime-engine:test :anime-engine:releaseAssets "-PengineVersion=0.4.1"
# Artifacts in engine/build/release/:
#   proma-engines-0.4.1.jar
#   proma-engines-libs.jar
```

## Run

```powershell
$env:PROMA_ENGINES_TOKEN = "<32+ random characters>"
$env:PROMA_ENGINES_DATA = "<folder for engine.db and installed extensions>"
.\target\release\proma-engines.exe
```

### Environment Variables

All `PROMA_ENGINES_*` variables also accept their legacy `ANIME_ENGINE_*` names for backwards compatibility.

| Variable | Legacy Alias | Default | Description |
| --- | --- | --- | --- |
| `PROMA_ENGINES_TOKEN` | `ANIME_ENGINE_TOKEN` | *(required, ≥32 chars)* | Bearer token required on every HTTP request |
| `PROMA_ENGINES_DATA` | `ANIME_ENGINE_DATA` | `proma-engines-data` | Directory for `engine.db`, installed JARs, and icons |
| `PROMA_ENGINES_PORT` | `ANIME_ENGINE_PORT` | `0` (ephemeral) | Loopback TCP port to bind on `127.0.0.1` |
| `PROMA_ENGINES_REQUEST_TIMEOUT_MS` | `ANIME_ENGINE_REQUEST_TIMEOUT_MS` | `45000` | Per-request timeout in ms (`5000..180000`) |
| `PROMA_ENGINES_VIDEOS_TIMEOUT_MS` | `ANIME_ENGINE_VIDEOS_TIMEOUT_MS` | `90000` | Video stream resolution timeout in ms (`10000..240000`) |
| `PROMA_ENGINES_CACHE_TTL_MS` | `ANIME_ENGINE_CACHE_TTL_MS` | `300000` | SQLite response cache TTL in ms (`0..3600000`) |
| `PROMA_ENGINES_WORKER_IDLE_MS` | `ANIME_ENGINE_WORKER_IDLE_MS` | `60000` | Auto-sleep idle timeout for the micro-JVM worker |
| `PROMA_ENGINES_WORKER_MAX_HEAP_MB` | `ANIME_ENGINE_WORKER_MAX_HEAP_MB` | `128` | Maximum micro-JVM heap in MB (`64..512`) |
| `PROMA_ENGINES_JAVA_BIN` | `ANIME_ENGINE_JAVA_BIN` | `JAVA_HOME` / `PATH` | Explicit path to the Java 21 runtime binary |
| `PROMA_ENGINES_WORKER_JAR` | `ANIME_ENGINE_WORKER_JAR` | auto-discovered | Explicit path to `proma-engines-<version>.jar` |
| `PROMA_ENGINES_LIBS_JAR` | `ANIME_ENGINE_LIBS_JAR` | auto-discovered | Explicit path to `proma-engines-libs.jar` |
| `PROMA_ENGINES_SOLVER_PROVIDER` | `ANIME_ENGINE_SOLVER_PROVIDER` | `off` | Optional Cloudflare solver: `off`, `flaresolverr`, or `byparr` |
| `PROMA_ENGINES_SOLVER_URL` | `ANIME_ENGINE_SOLVER_URL` | *(unset)* | Base HTTP(S) URL for FlareSolverr or Byparr (e.g. `http://127.0.0.1:8191`; trailing `/v1` stripped) |
| `PROMA_ENGINES_SOLVER_TIMEOUT_SECS` | `ANIME_ENGINE_SOLVER_TIMEOUT_SECS` | `120` | Solver challenge timeout in seconds (`15..300`); automatically extends worker RPC timeouts |
| `PROMA_ENGINES_SOLVER_AS_FALLBACK` | `ANIME_ENGINE_SOLVER_AS_FALLBACK` | `true` | Return solver HTML response when no `cf_clearance` cookie is issued (recommended for Byparr) |

Once bound, stdout prints `ANIME_ENGINE_LISTENING port=<n> version=<v>`. Every HTTP request requires `Authorization: Bearer <token>`.

## API Summary

### Core & Anime (Aniyomi)
- `GET /health`
- `GET /config/solver`, `PUT /config/solver` (hot-updates FlareSolverr / Byparr config and recycles the ephemeral micro-JVM worker)
- `GET /extensions`, `POST /extensions`, `DELETE /extensions/{pkg}`, `GET /extensions/{pkg}/icon`
- `GET /sources/{id}/popular`, `/latest`, `/filters`, `/search`, `/preferences`
- `POST /sources/{id}/search`, `/preferences`, `/details`, `/episodes`, `/seasons`, `/related`, `/resolve-url`, `/videos`

### Unified Manga (Tachiyomi / Mihon)
- `GET /manga/repos`, `POST /manga/repos`, `DELETE /manga/repos/{id}`, `GET /manga/repos/available`
- `GET /manga/extensions`, `POST /manga/extensions`, `DELETE /manga/extensions/{pkg}`, `GET /manga/extensions/{pkg}/icon`
- `GET /manga/sources`
- `GET /manga/sources/{id}/popular`, `/latest`, `/filters`, `/search`, `/preferences`
- `POST /manga/sources/{id}/search`, `/preferences`, `/details`, `/chapters`, `/pages`, `/image` (`?direct=1` for zero-JVM pure-Rust image proxy)

## Credits & Third-Party Software

ProMa-Engines stands on the shoulders of the Tachiyomi, Mihon, Aniyomi, and Suwayomi open-source ecosystems, along with the Kotlin/JVM and Rust communities. Full copyright and modification notices are documented in [NOTICE](NOTICE).

### Upstream Projects & Compatibility Layers

| Project | Role in ProMa-Engines | License |
| --- | --- | --- |
| [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server) (`4081b05f0245`) | `AndroidCompat` runtime shim, APK/DEX loader, `NetworkHelper`, and Tachiyomi manga source runtime (fetched at build time via `setup.ps1`/`setup.sh`) | MPL-2.0 |
| [Aniyomi](https://github.com/aniyomiorg/aniyomi) (`97414446b8a9`) | `source-api` (`animesource/**`) and `torrentutils/**` ported for headless JVM execution | Apache-2.0 |
| [Mihon](https://github.com/mihonapp/mihon) | Manga extension compatibility and `mihon.core.common.extensions` helpers | Apache-2.0 |
| [Tachiyomi](https://github.com/tachiyomiorg/tachiyomi) | Original manga extension & source API design | Apache-2.0 |
| [dex2jar](https://github.com/pxb1988/dex2jar) *(via Suwayomi)* | Android Dalvik `.dex` to JVM `.jar` bytecode conversion | Apache-2.0 |

### JVM Worker Libraries

| Library | Role | License |
| --- | --- | --- |
| [Kotlin](https://github.com/JetBrains/kotlin), [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines), [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) | Worker runtime language, async execution, and JSON-RPC serialization | Apache-2.0 |
| [OkHttp](https://github.com/square/okhttp) | Extension HTTP client & interceptors | Apache-2.0 |
| [Jsoup](https://github.com/jhy/jsoup) | HTML parser used by parsed extensions | MIT |
| [OW2 ASM](https://asm.ow2.io/) | Bytecode inspection and `SimpleDateFormat` `StackMapTable` repair (`BytecodeFix.kt`) | BSD-3-Clause |
| [Bouncy Castle](https://www.bouncycastle.org/) | JCE cryptographic provider for extensions | MIT |
| [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd) (`2.3.1`) | Local `HttpServer` support for Aniyomi extensions | BSD-3-Clause |
| [Injekt](https://github.com/kohesive/injekt) | Dependency injection container expected by extensions | MIT |
| [RxJava](https://github.com/ReactiveX/RxJava) | Reactive `Observable` API expected by legacy extensions | Apache-2.0 |
| [Android Open Source Project (android-stubs)](https://source.android.com/) | Android SDK stub definitions | Apache-2.0 |
| [Eclipse Temurin (Adoptium OpenJDK 21)](https://adoptium.net/) | External JDK 21 runtime used to execute the worker | GPL-2.0-with-classpath-exception |
| [FlareSolverr](https://github.com/FlareSolverr/FlareSolverr) / [Byparr](https://github.com/ThePhaseless/Byparr) | Optional user-configured external `/v1` Cloudflare challenge solvers (not bundled) | MIT |

### Rust Host Crates

| Crate | Role | License |
| --- | --- | --- |
| [Axum](https://github.com/tokio-rs/axum), [Tokio](https://github.com/tokio-rs/tokio), [Tower](https://github.com/tower-rs/tower) | Async runtime and loopback HTTP API server | MIT |
| [Reqwest](https://github.com/seanmonstar/reqwest) & [Rustls](https://github.com/rustls/rustls) | Pure-Rust TLS HTTP client for SSRF-guarded APK/repo fetches & image proxy | MIT / Apache-2.0 |
| [Rusqlite](https://github.com/rusqlite/rusqlite) & [SQLite](https://www.sqlite.org/) | Bundled embedded WAL SQLite store (`engine.db`) | MIT / Public Domain |
| [Serde](https://github.com/serde-rs/serde) & [serde_json](https://github.com/serde-rs/json) | JSON API & JSON-RPC serialization | MIT / Apache-2.0 |
| [zip](https://github.com/zip-rs/zip2) | APK ZIP inspection and launcher icon extraction | MIT |
| [subtle](https://github.com/dalek-cryptography/subtle) | Constant-time Bearer token comparison | BSD-3-Clause |
| [base64](https://github.com/marshallpierce/rust-base64), [url](https://github.com/servo/rust-url), [futures-util](https://github.com/rust-lang/futures-rs) | Encoding, URL validation, and async stream utilities | MIT / Apache-2.0 |

## Disclaimer

ProMa-Engines is a standalone extension execution runtime. It does **not** bundle, host, index, or distribute any third-party extension APKs, repositories, or copyrighted media. Users are solely responsible for the extensions and sources they choose to install.

## License

ProMa-Engines is licensed under the **Mozilla Public License Version 2.0 (MPL-2.0)** — see [LICENSE](LICENSE) for the full text and [NOTICE](NOTICE) for required third-party attributions, modification statements, and source availability notices.
