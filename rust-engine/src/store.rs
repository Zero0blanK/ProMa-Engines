//! Persistent SQLite store for installed Anime & Manga APK extensions, source metadata,
//! manga APK repositories (Keiyoushi/Tachiyomi `index.min.json`), and TTL response cache.
//!
//! Serving `/health`, `/extensions`, `/manga/extensions`, `/manga/sources`, icons, and
//! cached catalog/details responses straight from SQLite keeps Java RAM at 0 MB when idle.

use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExtensionRecord {
    pub kind: String, // "anime" | "manga"
    pub pkg: String,
    pub name: String,
    pub version: String,
    pub lib: Option<String>,
    #[serde(rename = "className")]
    pub class_name: String,
    pub nsfw: bool,
    #[serde(rename = "hasIcon")]
    pub has_icon: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SourceRecord {
    pub id: String,
    pub kind: String,
    pub name: String,
    pub lang: String,
    #[serde(rename = "baseUrl")]
    pub base_url: String,
    #[serde(rename = "supportsLatest")]
    pub supports_latest: bool,
    pub pkg: String,
    #[serde(rename = "className")]
    pub class_name: String,
    #[serde(rename = "isConfigurable")]
    pub is_configurable: bool,
    #[serde(rename = "supportsRelated")]
    pub supports_related: bool,
    #[serde(rename = "supportsUrlResolve")]
    pub supports_url_resolve: bool,
    #[serde(rename = "hasIcon")]
    pub has_icon: bool,
    #[serde(default)]
    pub headers: HashMap<String, String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MangaRepoRecord {
    pub id: String,
    pub name: String,
    pub url: String,
    #[serde(rename = "createdAt")]
    pub created_at: i64,
}

#[derive(Clone)]
pub struct EngineStore {
    db_path: PathBuf,
    data_dir: PathBuf,
    cache_ttl_ms: i64,
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl EngineStore {
    pub fn open(data_dir: PathBuf, cache_ttl_ms: i64) -> Result<Self, String> {
        std::fs::create_dir_all(&data_dir).map_err(|e| format!("Create data dir failed: {e}"))?;
        std::fs::create_dir_all(data_dir.join("extensions"))
            .map_err(|e| format!("Create anime extensions dir failed: {e}"))?;
        std::fs::create_dir_all(data_dir.join("manga-extensions"))
            .map_err(|e| format!("Create manga extensions dir failed: {e}"))?;

        let db_path = data_dir.join("engine.db");
        let store = Self {
            db_path,
            data_dir,
            cache_ttl_ms,
        };
        store.init_schema()?;
        Ok(store)
    }

    fn conn(&self) -> rusqlite::Result<Connection> {
        let conn = Connection::open(&self.db_path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        conn.busy_timeout(std::time::Duration::from_secs(5))?;
        Ok(conn)
    }

    fn init_schema(&self) -> Result<(), String> {
        let conn = self.conn().map_err(|e| format!("Open SQLite failed: {e}"))?;
        conn.execute_batch(
            r#"
            CREATE TABLE IF NOT EXISTS extensions (
                kind TEXT NOT NULL,
                pkg TEXT NOT NULL,
                name TEXT NOT NULL,
                version TEXT NOT NULL,
                lib TEXT,
                class_name TEXT NOT NULL,
                nsfw INTEGER NOT NULL DEFAULT 0,
                has_icon INTEGER NOT NULL DEFAULT 0,
                installed_at INTEGER NOT NULL,
                PRIMARY KEY (kind, pkg)
            );
            CREATE TABLE IF NOT EXISTS sources (
                kind TEXT NOT NULL,
                source_id TEXT NOT NULL,
                pkg TEXT NOT NULL,
                class_name TEXT NOT NULL,
                name TEXT NOT NULL,
                lang TEXT NOT NULL,
                base_url TEXT NOT NULL DEFAULT '',
                supports_latest INTEGER NOT NULL DEFAULT 0,
                is_configurable INTEGER NOT NULL DEFAULT 0,
                supports_related INTEGER NOT NULL DEFAULT 0,
                supports_url_resolve INTEGER NOT NULL DEFAULT 0,
                has_icon INTEGER NOT NULL DEFAULT 0,
                headers_json TEXT NOT NULL DEFAULT '{}',
                PRIMARY KEY (kind, source_id)
            );
            CREATE TABLE IF NOT EXISTS manga_repos (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS response_cache (
                cache_key TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                source_id TEXT NOT NULL,
                body_json TEXT NOT NULL,
                stored_at_ms INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_cache_source ON response_cache(kind, source_id);
            "#,
        )
        .map_err(|e| format!("Init SQLite schema failed: {e}"))?;
        Ok(())
    }

    pub fn extensions_dir(&self, kind: &str) -> PathBuf {
        if kind == "manga" {
            self.data_dir.join("manga-extensions")
        } else {
            self.data_dir.join("extensions")
        }
    }

    pub fn jar_path(&self, kind: &str, pkg: &str) -> PathBuf {
        self.extensions_dir(kind).join(format!("{pkg}.jar"))
    }

    pub fn icon_path(&self, kind: &str, pkg: &str) -> PathBuf {
        self.extensions_dir(kind).join(format!("{pkg}.icon"))
    }

    pub fn save_extension(
        &self,
        ext: &ExtensionRecord,
        sources: &[SourceRecord],
    ) -> Result<(), String> {
        let mut conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        let tx = conn.transaction().map_err(|e| format!("DB tx error: {e}"))?;
        tx.execute(
            "INSERT INTO extensions (kind, pkg, name, version, lib, class_name, nsfw, has_icon, installed_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(kind, pkg) DO UPDATE SET
               name = excluded.name,
               version = excluded.version,
               lib = excluded.lib,
               class_name = excluded.class_name,
               nsfw = excluded.nsfw,
               has_icon = excluded.has_icon,
               installed_at = excluded.installed_at",
            params![
                &ext.kind,
                &ext.pkg,
                &ext.name,
                &ext.version,
                &ext.lib,
                &ext.class_name,
                ext.nsfw as i32,
                ext.has_icon as i32,
                now_ms(),
            ],
        )
        .map_err(|e| format!("Save extension failed: {e}"))?;

        tx.execute(
            "DELETE FROM sources WHERE kind = ?1 AND pkg = ?2",
            params![&ext.kind, &ext.pkg],
        )
        .map_err(|e| format!("Clear old sources failed: {e}"))?;

        for s in sources {
            let hdrs = serde_json::to_string(&s.headers).unwrap_or_else(|_| "{}".to_string());
            tx.execute(
                "INSERT INTO sources
                 (kind, source_id, pkg, class_name, name, lang, base_url, supports_latest,
                  is_configurable, supports_related, supports_url_resolve, has_icon, headers_json)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)
                 ON CONFLICT(kind, source_id) DO UPDATE SET
                  pkg = excluded.pkg,
                  class_name = excluded.class_name,
                  name = excluded.name,
                  lang = excluded.lang,
                  base_url = excluded.base_url,
                  supports_latest = excluded.supports_latest,
                  is_configurable = excluded.is_configurable,
                  supports_related = excluded.supports_related,
                  supports_url_resolve = excluded.supports_url_resolve,
                  has_icon = excluded.has_icon,
                  headers_json = excluded.headers_json",
                params![
                    &ext.kind,
                    &s.id,
                    &ext.pkg,
                    &ext.class_name,
                    &s.name,
                    &s.lang,
                    &s.base_url,
                    s.supports_latest as i32,
                    s.is_configurable as i32,
                    s.supports_related as i32,
                    s.supports_url_resolve as i32,
                    ext.has_icon as i32,
                    &hdrs,
                ],
            )
            .map_err(|e| format!("Save source failed: {e}"))?;
        }
        tx.execute("DELETE FROM response_cache WHERE kind = ?1", params![&ext.kind])
            .map_err(|e| format!("Clear cache failed: {e}"))?;
        tx.commit().map_err(|e| format!("DB commit error: {e}"))?;
        Ok(())
    }

    pub fn remove_extension(&self, kind: &str, pkg: &str) -> Result<(), String> {
        let mut conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        let tx = conn.transaction().map_err(|e| format!("DB tx error: {e}"))?;
        tx.execute(
            "DELETE FROM sources WHERE kind = ?1 AND pkg = ?2",
            params![kind, pkg],
        )
        .map_err(|e| format!("Delete sources failed: {e}"))?;
        tx.execute(
            "DELETE FROM extensions WHERE kind = ?1 AND pkg = ?2",
            params![kind, pkg],
        )
        .map_err(|e| format!("Delete extension failed: {e}"))?;
        tx.execute("DELETE FROM response_cache WHERE kind = ?1", params![kind])
            .map_err(|e| format!("Clear cache failed: {e}"))?;
        tx.commit().map_err(|e| format!("DB commit error: {e}"))?;
        let _ = std::fs::remove_file(self.jar_path(kind, pkg));
        let _ = std::fs::remove_file(self.icon_path(kind, pkg));
        let _ = std::fs::remove_file(self.extensions_dir(kind).join(format!("{pkg}.json")));
        Ok(())
    }

    pub fn list_extensions_with_sources(
        &self,
        kind: &str,
    ) -> Result<Vec<(ExtensionRecord, Vec<SourceRecord>)>, String> {
        let conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        let mut estmt = conn
            .prepare(
                "SELECT kind, pkg, name, version, lib, class_name, nsfw, has_icon
                 FROM extensions WHERE kind = ?1 ORDER BY LOWER(name) ASC",
            )
            .map_err(|e| format!("Query extensions failed: {e}"))?;
        let exts: Vec<ExtensionRecord> = estmt
            .query_map(params![kind], |r| {
                let pkg: String = r.get(1)?;
                let has_icon = self.icon_path(kind, &pkg).exists();
                Ok(ExtensionRecord {
                    kind: r.get(0)?,
                    pkg,
                    name: r.get(2)?,
                    version: r.get(3)?,
                    lib: r.get(4)?,
                    class_name: r.get(5)?,
                    nsfw: r.get::<_, i32>(6)? != 0,
                    has_icon,
                })
            })
            .map_err(|e| format!("Map extensions failed: {e}"))?
            .filter_map(Result::ok)
            .collect();

        let all_sources = self.list_sources(kind)?;
        let mut by_pkg: HashMap<String, Vec<SourceRecord>> = HashMap::new();
        for s in all_sources {
            by_pkg.entry(s.pkg.clone()).or_default().push(s);
        }

        Ok(exts
            .into_iter()
            .map(|e| {
                let srcs = by_pkg.remove(&e.pkg).unwrap_or_default();
                (e, srcs)
            })
            .collect())
    }

    pub fn list_sources(&self, kind: &str) -> Result<Vec<SourceRecord>, String> {
        let conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        let mut stmt = conn
            .prepare(
                "SELECT source_id, kind, name, lang, base_url, supports_latest, pkg, class_name,
                        is_configurable, supports_related, supports_url_resolve, has_icon, headers_json
                 FROM sources WHERE kind = ?1 ORDER BY LOWER(name) ASC",
            )
            .map_err(|e| format!("Query sources failed: {e}"))?;
        let rows = stmt
            .query_map(params![kind], |r| {
                let pkg: String = r.get(6)?;
                let hdrs_str: String = r.get(12)?;
                let headers: HashMap<String, String> =
                    serde_json::from_str(&hdrs_str).unwrap_or_default();
                Ok(SourceRecord {
                    id: r.get(0)?,
                    kind: r.get(1)?,
                    name: r.get(2)?,
                    lang: r.get(3)?,
                    base_url: r.get(4)?,
                    supports_latest: r.get::<_, i32>(5)? != 0,
                    pkg: pkg.clone(),
                    class_name: r.get(7)?,
                    is_configurable: r.get::<_, i32>(8)? != 0,
                    supports_related: r.get::<_, i32>(9)? != 0,
                    supports_url_resolve: r.get::<_, i32>(10)? != 0,
                    has_icon: self.icon_path(kind, &pkg).exists(),
                    headers,
                })
            })
            .map_err(|e| format!("Map sources failed: {e}"))?
            .filter_map(Result::ok)
            .collect();
        Ok(rows)
    }

    pub fn get_source(&self, kind: &str, source_id: &str) -> Result<Option<SourceRecord>, String> {
        let conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        conn.query_row(
            "SELECT source_id, kind, name, lang, base_url, supports_latest, pkg, class_name,
                    is_configurable, supports_related, supports_url_resolve, has_icon, headers_json
             FROM sources WHERE kind = ?1 AND source_id = ?2",
            params![kind, source_id],
            |r| {
                let pkg: String = r.get(6)?;
                let hdrs_str: String = r.get(12)?;
                let headers: HashMap<String, String> =
                    serde_json::from_str(&hdrs_str).unwrap_or_default();
                Ok(SourceRecord {
                    id: r.get(0)?,
                    kind: r.get(1)?,
                    name: r.get(2)?,
                    lang: r.get(3)?,
                    base_url: r.get(4)?,
                    supports_latest: r.get::<_, i32>(5)? != 0,
                    pkg: pkg.clone(),
                    class_name: r.get(7)?,
                    is_configurable: r.get::<_, i32>(8)? != 0,
                    supports_related: r.get::<_, i32>(9)? != 0,
                    supports_url_resolve: r.get::<_, i32>(10)? != 0,
                    has_icon: self.icon_path(kind, &pkg).exists(),
                    headers,
                })
            },
        )
        .optional()
        .map_err(|e| format!("Lookup source failed: {e}"))
    }

    // ─── Persistent TTL Response Cache ───────────────────────────────────────

    pub fn cache_get(&self, key: &str) -> Option<Value> {
        if self.cache_ttl_ms <= 0 {
            return None;
        }
        let conn = self.conn().ok()?;
        let row: Option<(String, i64)> = conn
            .query_row(
                "SELECT body_json, stored_at_ms FROM response_cache WHERE cache_key = ?1",
                params![key],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .ok()?;
        let (body, stored_at) = row?;
        if now_ms() - stored_at >= self.cache_ttl_ms {
            let _ = conn.execute("DELETE FROM response_cache WHERE cache_key = ?1", params![key]);
            return None;
        }
        serde_json::from_str(&body).ok()
    }

    pub fn cache_put(&self, kind: &str, source_id: &str, key: &str, val: &Value) {
        if self.cache_ttl_ms <= 0 {
            return;
        }
        let Ok(body) = serde_json::to_string(val) else {
            return;
        };
        if let Ok(conn) = self.conn() {
            let _ = conn.execute(
                "INSERT INTO response_cache (cache_key, kind, source_id, body_json, stored_at_ms)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(cache_key) DO UPDATE SET body_json = excluded.body_json, stored_at_ms = excluded.stored_at_ms",
                params![key, kind, source_id, &body, now_ms()],
            );
            // Keep cache bounded at ~1024 entries.
            let _ = conn.execute(
                "DELETE FROM response_cache WHERE cache_key NOT IN (
                   SELECT cache_key FROM response_cache ORDER BY stored_at_ms DESC LIMIT 1024
                 )",
                [],
            );
        }
    }

    pub fn cache_drop_source(&self, kind: &str, source_id: &str) {
        if let Ok(conn) = self.conn() {
            let _ = conn.execute(
                "DELETE FROM response_cache WHERE kind = ?1 AND source_id = ?2",
                params![kind, source_id],
            );
        }
    }

    // ─── Manga APK Repositories (Suwayomi replacement) ───────────────────────

    pub fn list_manga_repos(&self) -> Result<Vec<MangaRepoRecord>, String> {
        let conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        let mut stmt = conn
            .prepare("SELECT id, name, url, created_at FROM manga_repos ORDER BY created_at ASC")
            .map_err(|e| format!("Query repos failed: {e}"))?;
        let rows = stmt
            .query_map([], |r| {
                Ok(MangaRepoRecord {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    url: r.get(2)?,
                    created_at: r.get(3)?,
                })
            })
            .map_err(|e| format!("Map repos failed: {e}"))?
            .filter_map(Result::ok)
            .collect();
        Ok(rows)
    }

    pub fn add_manga_repo(&self, name: &str, url: &str) -> Result<MangaRepoRecord, String> {
        let conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        let id = format!("repo-{:x}", now_ms());
        let ts = now_ms();
        conn.execute(
            "INSERT INTO manga_repos (id, name, url, created_at) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(url) DO UPDATE SET name = excluded.name",
            params![&id, name, url, ts],
        )
        .map_err(|e| format!("Add repo failed: {e}"))?;
        conn.query_row(
            "SELECT id, name, url, created_at FROM manga_repos WHERE url = ?1",
            params![url],
            |r| {
                Ok(MangaRepoRecord {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    url: r.get(2)?,
                    created_at: r.get(3)?,
                })
            },
        )
        .map_err(|e| format!("Fetch repo failed: {e}"))
    }

    pub fn delete_manga_repo(&self, id: &str) -> Result<(), String> {
        let conn = self.conn().map_err(|e| format!("DB error: {e}"))?;
        conn.execute("DELETE FROM manga_repos WHERE id = ?1", params![id])
            .map_err(|e| format!("Delete repo failed: {e}"))?;
        Ok(())
    }
}
