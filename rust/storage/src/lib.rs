use browser_core::state::ClearScope;
use rusqlite::backup::Backup;
use rusqlite::{params, Connection, ErrorCode, OptionalExtension, TransactionBehavior};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;

pub const CURRENT_SCHEMA_VERSION: i32 = 2;
pub const DEFAULT_PAGE_LIMIT: u32 = 50;
pub const MAX_PAGE_LIMIT: u32 = 200;

pub type MigrationCrashHook<'a> = dyn FnMut(&'static str, &Path) + 'a;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("storage_full")]
    StorageFull,
    #[error("database_busy")]
    DatabaseBusy,
    #[error("migration_failed")]
    MigrationFailed(String),
    #[error("storage_error")]
    Other(String),
}

impl StorageError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::StorageFull => "StorageFull",
            Self::DatabaseBusy => "DatabaseBusy",
            Self::MigrationFailed(_) => "MigrationFailed",
            Self::Other(_) => "StorageError",
        }
    }
}

impl From<rusqlite::Error> for StorageError {
    fn from(err: rusqlite::Error) -> Self {
        match &err {
            rusqlite::Error::SqliteFailure(e, _) => match e.code {
                ErrorCode::DiskFull => Self::StorageFull,
                ErrorCode::DatabaseBusy | ErrorCode::DatabaseLocked => Self::DatabaseBusy,
                ErrorCode::CannotOpen | ErrorCode::ReadOnly => {
                    Self::Other("storage_unavailable".to_string())
                }
                _ => Self::Other(format!("sqlite_{:?}", e.code)),
            },
            _ => Self::Other("storage_error".to_string()),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PersistedTab {
    pub id: String,
    pub position: i64,
    pub revision: u64,
    pub selected: bool,
    pub restore_url: Option<String>,
    pub title: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BookmarkRow {
    pub id: String,
    pub url: String,
    pub title: String,
    pub created_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VisitRow {
    pub nav_id: String,
    pub url: String,
    pub title: String,
    pub visited_at_ms: i64,
}

pub struct Storage {
    conn: Connection,
    db_path: Option<PathBuf>,
    fail_next_transaction: bool,
}

impl Storage {
    pub fn open(path: &Path) -> Result<Self, StorageError> {
        Self::open_with_hook(path, None)
    }

    /// Opens storage with an optional fault-injection hook used ONLY by crash-recovery tests.
    /// Hook phases: "open_after_wal", "pre_backup_done", "mid_backup", "pre_migration_tx",
    /// "mid_migration_tx", "post_migration_commit".
    pub fn open_with_hook(
        path: &Path,
        mut hook: Option<&mut MigrationCrashHook<'_>>,
    ) -> Result<Self, StorageError> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| StorageError::Other(format!("create_dir_failed: {e}")))?;
        }
        let mut conn = Connection::open(path)?;
        conn.busy_timeout(std::time::Duration::from_millis(5_000))?;
        // synchronous=FULL in WAL mode guarantees committed transactions survive both process SIGKILL
        // and OS/power crashes; WAL recovery replays committed frames automatically on next open.
        conn.execute_batch(
            "PRAGMA foreign_keys = ON; PRAGMA journal_mode = WAL; PRAGMA synchronous = FULL;",
        )?;
        if let Some(h) = hook.as_deref_mut() {
            h("open_after_wal", path);
        }

        // Reset any persistent max_page_count left behind by an interrupted test/fault-injection run.
        let max_pages: i64 = conn
            .pragma_query_value(None, "max_page_count", |r| r.get(0))
            .unwrap_or(1_073_741_823);
        if max_pages < 1_000_000 {
            let _ = conn.execute_batch("PRAGMA max_page_count = 1073741823;");
        }

        let version: i32 = conn.pragma_query_value(None, "user_version", |r| r.get(0))?;
        if version > CURRENT_SCHEMA_VERSION {
            return Err(StorageError::MigrationFailed(
                "database_schema_newer_than_app".to_string(),
            ));
        }
        if version > 0 && version < CURRENT_SCHEMA_VERSION {
            // Verify existing primary DB integrity before backing up.
            let quick: String = conn
                .query_row("PRAGMA quick_check", [], |r| r.get(0))
                .unwrap_or_else(|_| "error".to_string());
            if quick != "ok" {
                return Err(StorageError::MigrationFailed("pre_migration_integrity_check_failed".to_string()));
            }
            // Create a consistent SQLite Online Backup before any migration mutates pages (T08).
            let backup_path = sibling_backup_path(path);
            let tmp_backup = sibling_backup_tmp_path(path);
            let _ = std::fs::remove_file(&tmp_backup);
            {
                let mut backup_conn = Connection::open(&tmp_backup).map_err(|e| {
                    StorageError::MigrationFailed(format!("pre_migration_backup_open_failed: {e}"))
                })?;
                // Use stepwise Backup::run via backup step loop so crash tests can interrupt mid-backup.
                use rusqlite::backup::StepResult;
                if hook.is_some() {
                    let backup = Backup::new(&conn, &mut backup_conn).map_err(|e| {
                        StorageError::MigrationFailed(format!("pre_migration_backup_new_failed: {e}"))
                    })?;
                    let mut steps = 0u32;
                    loop {
                        match backup.step(8).map_err(|e| StorageError::MigrationFailed(format!("pre_migration_backup_step_failed: {e}")))? {
                            StepResult::Done => break,
                            StepResult::More => {
                                steps += 1;
                                if let Some(h) = hook.as_deref_mut() {
                                    h("mid_backup", &tmp_backup);
                                }
                                std::thread::sleep(std::time::Duration::from_millis(1));
                            }
                            StepResult::Busy | StepResult::Locked => {
                                std::thread::sleep(std::time::Duration::from_millis(5));
                            }
                            _ => break,
                        }
                    }
                    let _ = steps;
                } else {
                    let backup = Backup::new(&conn, &mut backup_conn).map_err(|e| {
                        StorageError::MigrationFailed(format!("pre_migration_backup_new_failed: {e}"))
                    })?;
                    backup.run_to_completion(32, std::time::Duration::from_millis(2), None).map_err(|e| {
                        StorageError::MigrationFailed(format!("pre_migration_backup_failed: {e}"))
                    })?;
                }
            }
            // Validate the backup BEFORE promoting it to .bak and BEFORE migrating main DB.
            {
                let bconn = Connection::open(&tmp_backup).map_err(|e| {
                    StorageError::MigrationFailed(format!("pre_migration_backup_verify_open: {e}"))
                })?;
                let bver: i32 = bconn.pragma_query_value(None, "user_version", |r| r.get(0)).map_err(|e| {
                    StorageError::MigrationFailed(format!("pre_migration_backup_verify_version: {e}"))
                })?;
                if bver != version {
                    let _ = std::fs::remove_file(&tmp_backup);
                    return Err(StorageError::MigrationFailed("pre_migration_backup_version_mismatch".to_string()));
                }
            }
            std::fs::rename(&tmp_backup, &backup_path).map_err(|e| {
                StorageError::MigrationFailed(format!("pre_migration_backup_promote_failed: {e}"))
            })?;
            if let Some(h) = hook.as_deref_mut() {
                h("pre_backup_done", path);
            }
        }
        Self::migrate_with_hook(&mut conn, version, path, &mut hook)?;
        Ok(Self {
            conn,
            db_path: Some(path.to_path_buf()),
            fail_next_transaction: false,
        })
    }

    pub fn in_memory() -> Result<Self, StorageError> {
        let mut conn = Connection::open_in_memory()?;
        conn.busy_timeout(std::time::Duration::from_millis(1000))?;
        Self::migrate_with_hook(&mut conn, 0, Path::new(""), &mut None)?;
        Ok(Self {
            conn,
            db_path: None,
            fail_next_transaction: false,
        })
    }

    fn migrate_with_hook(
        conn: &mut Connection,
        from_version: i32,
        path: &Path,
        hook: &mut Option<&mut MigrationCrashHook<'_>>,
    ) -> Result<(), StorageError> {
        if from_version == CURRENT_SCHEMA_VERSION {
            return Ok(());
        }
        if let Some(h) = hook.as_deref_mut() {
            h("pre_migration_tx", path);
        }
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(StorageError::from)?;
        if from_version == 0 {
            tx.execute_batch(SCHEMA_V2_SQL).map_err(StorageError::from)?;
        } else if from_version == 1 {
            // Execute step by step to allow deterministic mid-migration kill hook between DDL statements.
            let statements = MIGRATE_1_TO_2_STATEMENTS;
            for (idx, stmt) in statements.iter().enumerate() {
                tx.execute_batch(stmt).map_err(StorageError::from)?;
                if idx == 0 {
                    if let Some(h) = hook.as_deref_mut() {
                        h("mid_migration_tx", path);
                    }
                }
            }
        } else {
            return Err(StorageError::MigrationFailed(format!(
                "unsupported_schema_version_{from_version}"
            )));
        }
        tx.pragma_update(None, "user_version", CURRENT_SCHEMA_VERSION)?;
        if let Some(h) = hook.as_deref_mut() {
            h("before_migration_commit", path);
        }
        tx.commit().map_err(StorageError::from)?;
        if let Some(h) = hook.as_deref_mut() {
            h("post_migration_commit", path);
        }
        Ok(())
    }

    /// Test helper: create a legacy v1 database at `path` (must not already exist), then run normal open/migration.
    pub fn create_legacy_v1_for_test(path: &Path) -> Result<(), StorageError> {
        let conn = Connection::open(path)?;
        conn.execute_batch(SCHEMA_V1_SQL)?;
        conn.pragma_update(None, "user_version", 1)?;
        Ok(())
    }

    /// Test helper: execute raw SQL (used to seed legacy rows before migration).
    pub fn execute_raw_batch_for_test(&self, sql: &str) -> Result<(), StorageError> {
        self.conn.execute_batch(sql).map_err(StorageError::from)
    }

    pub fn inject_transaction_failure_once(&mut self) {
        self.fail_next_transaction = true;
    }

    pub fn pragma_user_version(&self) -> Result<i32, StorageError> {
        self.conn
            .pragma_query_value(None, "user_version", |r| r.get(0))
            .map_err(StorageError::from)
    }

    pub fn current_epoch(&self) -> Result<u64, StorageError> {
        self.conn
            .query_row("SELECT epoch FROM browser_meta WHERE singleton = 1", [], |r| {
                r.get::<_, i64>(0)
            })
            .map(|v| v.max(0) as u64)
            .map_err(StorageError::from)
    }

    pub fn set_max_page_count_for_test(&self, pages: i64) -> Result<(), StorageError> {
        self.conn
            .execute_batch(&format!("PRAGMA max_page_count = {pages};"))?;
        Ok(())
    }

    pub fn pragma_max_page_count(&self) -> Result<i64, StorageError> {
        self.conn
            .pragma_query_value(None, "max_page_count", |r| r.get(0))
            .map_err(StorageError::from)
    }

    /// Explicit tab creation ONLY. Never called from background save tasks (design doc 6.2).
    pub fn insert_tab(
        &self,
        id: &str,
        position: i64,
        revision: u64,
        restore_url: Option<&str>,
        title: &str,
        expected_epoch: u64,
    ) -> Result<bool, StorageError> {
        let tab = PersistedTab {
            id: id.into(),
            position,
            revision,
            selected: false,
            restore_url: restore_url.map(str::to_owned),
            title: title.into(),
        };
        self.insert_tab_snapshot(&tab, expected_epoch)
    }

    pub fn insert_tab_snapshot(&self, tab: &PersistedTab, expected_epoch: u64) -> Result<bool, StorageError> {
        let safe_restore = tab.restore_url.as_deref().filter(|u| browser_core::is_safe_auto_restore_url(u));
        let tx = self.conn.unchecked_transaction()?;
        let current: i64 = tx.query_row(
            "SELECT epoch FROM browser_meta WHERE singleton = 1",
            [],
            |r| r.get(0),
        )?;
        if current as u64 != expected_epoch {
            tx.rollback()?;
            return Ok(false);
        }
        let inserted = tx.execute(
            "INSERT OR IGNORE INTO normal_tab (id, position, revision, selected, restore_url, title)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![tab.id, tab.position, tab.revision as i64, tab.selected, safe_restore, tab.title],
        )?;
        if inserted > 0 && tab.selected {
            tx.execute("UPDATE normal_tab SET selected = 0 WHERE selected <> 0 AND id <> ?1", [&tab.id])?;
        }
        tx.commit()?;
        Ok(inserted > 0)
    }

    pub fn set_tab_selected(&self, id: &str, selected: bool) -> Result<(), StorageError> {
        self.conn.execute(
            "UPDATE normal_tab SET selected = (id = ?1 AND ?2) WHERE id = ?1 OR (?2 AND selected <> 0)",
            params![id, selected],
        )?;
        Ok(())
    }

    pub fn clear_tab_selection(&self) -> Result<(), StorageError> {
        self.conn.execute("UPDATE normal_tab SET selected = 0 WHERE selected <> 0", [])?;
        Ok(())
    }

    /// Background save task: UPDATE only, strictly monotonic revision + matching epoch.
    /// Returns Ok(false) when 0 rows affected (stale revision, old epoch, or closed tab).
    pub fn save_tab_snapshot(
        &mut self,
        id: &str,
        revision: u64,
        epoch: u64,
        restore_url: Option<&str>,
        title: &str,
    ) -> Result<bool, StorageError> {
        self.guard_transaction_injection()?;
        let safe_restore = restore_url.filter(|u| browser_core::is_safe_auto_restore_url(u));
        let n = self.conn.execute(
            "UPDATE normal_tab
                SET revision = ?1, restore_url = ?2, title = ?3
              WHERE id = ?4 AND revision < ?1
                AND ?5 = (SELECT epoch FROM browser_meta WHERE singleton = 1)",
            params![revision as i64, safe_restore, title, id, epoch as i64],
        )?;
        Ok(n > 0)
    }

    pub fn get_tab_revision(&self, id: &str) -> Result<Option<u64>, StorageError> {
        let mut stmt = self
            .conn
            .prepare("SELECT revision FROM normal_tab WHERE id = ?1")?;
        let mut rows = stmt.query(params![id])?;
        if let Some(row) = rows.next()? {
            let rev: i64 = row.get(0)?;
            Ok(Some(rev.max(0) as u64))
        } else {
            Ok(None)
        }
    }

    pub fn delete_tab(&self, id: &str) -> Result<(), StorageError> {
        self.conn
            .execute("DELETE FROM normal_tab WHERE id = ?1", params![id])?;
        Ok(())
    }

    pub fn list_normal_tabs(&self) -> Result<Vec<PersistedTab>, StorageError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, position, revision, selected, restore_url, title
               FROM normal_tab ORDER BY position ASC, id ASC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(PersistedTab {
                id: row.get(0)?,
                position: row.get(1)?,
                revision: row.get::<_, i64>(2)? as u64,
                selected: row.get::<_, i64>(3)? != 0,
                restore_url: row.get(4)?,
                title: row.get(5)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>().map_err(StorageError::from)
    }

    pub fn record_visit(
        &mut self,
        nav_id: &str,
        url: &str,
        title: &str,
        visited_at_ms: i64,
        epoch: u64,
    ) -> Result<bool, StorageError> {
        self.guard_transaction_injection()?;
        if !is_safe_to_store_visit(url) {
            return Ok(false);
        }
        let tx = self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let current_epoch: i64 = tx.query_row(
            "SELECT epoch FROM browser_meta WHERE singleton = 1",
            [],
            |r| r.get(0),
        )?;
        if current_epoch as u64 != epoch {
            tx.rollback()?;
            return Ok(false);
        }
        let inserted = tx.execute(
            "INSERT OR IGNORE INTO visit (nav_id, url, title, visited_at_ms, epoch)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![nav_id, url, title, visited_at_ms, epoch as i64],
        )?;
        tx.commit()?;
        Ok(inserted > 0)
    }

    /// Saves bookmark with idempotent URL uniqueness so repeated saves never duplicate (T08).
    pub fn save_bookmark(&mut self, url: &str, title: &str, now_ms: i64) -> Result<String, StorageError> {
        if !is_safe_to_store_visit(url) {
            return Err(StorageError::Other("InvalidInput".to_string()));
        }
        self.guard_transaction_injection()?;
        let tx = self.conn.transaction()?;
        let existing: Option<String> = tx
            .query_row("SELECT id FROM bookmark WHERE url = ?1", params![url], |r| r.get(0))
            .optional()?;
        let id = match existing {
            Some(id) => {
                if !title.is_empty() {
                    tx.execute(
                        "UPDATE bookmark SET title = ?2 WHERE id = ?1",
                        params![id, title],
                    )?;
                }
                id
            }
            None => {
                let new_id = format!("bm-{}", uuid::Uuid::new_v4());
                tx.execute(
                    "INSERT INTO bookmark (id, url, title, created_at_ms) VALUES (?1, ?2, ?3, ?4)",
                    params![new_id, url, title, now_ms],
                )?;
                new_id
            }
        };
        tx.commit()?;
        Ok(id)
    }

    pub fn remove_bookmark(&mut self, id: &str) -> Result<(), StorageError> {
        self.guard_transaction_injection()?;
        self.conn.execute("DELETE FROM bookmark WHERE id = ?1", params![id])?;
        Ok(())
    }

    pub fn list_bookmarks(
        &self,
        query: &str,
        cursor: Option<&str>,
        limit: u32,
    ) -> Result<(Vec<BookmarkRow>, Option<String>), StorageError> {
        let lim = normalize_limit(limit);
        let (before_ts, before_id) = decode_cursor(cursor);
        let like = format!("%{}%", escape_like(query));
        let sql = if query.trim().is_empty() {
            "SELECT id, url, title, created_at_ms FROM bookmark
              WHERE (?1 IS NULL OR (created_at_ms < ?1 OR (created_at_ms = ?1 AND id < ?2)))
              ORDER BY created_at_ms DESC, id DESC LIMIT ?3".to_string()
        } else {
            "SELECT id, url, title, created_at_ms FROM bookmark
              WHERE (title LIKE ?4 ESCAPE '\\' OR url LIKE ?4 ESCAPE '\\')
                AND (?1 IS NULL OR (created_at_ms < ?1 OR (created_at_ms = ?1 AND id < ?2)))
              ORDER BY created_at_ms DESC, id DESC LIMIT ?3".to_string()
        };
        let mut stmt = self.conn.prepare(&sql)?;
        let mut rows = if query.trim().is_empty() {
            stmt.query_map(params![before_ts, before_id, lim as i64 + 1], |r| {
                Ok(BookmarkRow {
                    id: r.get(0)?,
                    url: r.get(1)?,
                    title: r.get(2)?,
                    created_at_ms: r.get(3)?,
                })
            })?
            .collect::<Result<Vec<_>, _>>()?
        } else {
            stmt.query_map(params![before_ts, before_id, lim as i64 + 1, like], |r| {
                Ok(BookmarkRow {
                    id: r.get(0)?,
                    url: r.get(1)?,
                    title: r.get(2)?,
                    created_at_ms: r.get(3)?,
                })
            })?
            .collect::<Result<Vec<_>, _>>()?
        };
        let has_more = rows.len() > lim as usize;
        rows.truncate(lim as usize);
        let next_cursor = if has_more {
            rows.last().map(|r| encode_cursor(r.created_at_ms, &r.id))
        } else {
            None
        };
        Ok((rows, next_cursor))
    }

    pub fn list_visits(
        &self,
        query: &str,
        cursor: Option<&str>,
        limit: u32,
    ) -> Result<(Vec<VisitRow>, Option<String>), StorageError> {
        let lim = normalize_limit(limit);
        let (before_ts, before_id) = decode_cursor(cursor);
        let like = format!("%{}%", escape_like(query));
        let mut stmt = if query.trim().is_empty() {
            self.conn.prepare(
                "SELECT nav_id, url, title, visited_at_ms FROM visit
                  WHERE (?1 IS NULL OR (visited_at_ms < ?1 OR (visited_at_ms = ?1 AND nav_id < ?2)))
                  ORDER BY visited_at_ms DESC, nav_id DESC LIMIT ?3",
            )?
        } else {
            self.conn.prepare(
                "SELECT nav_id, url, title, visited_at_ms FROM visit
                  WHERE (title LIKE ?4 ESCAPE '\\' OR url LIKE ?4 ESCAPE '\\')
                    AND (?1 IS NULL OR (visited_at_ms < ?1 OR (visited_at_ms = ?1 AND nav_id < ?2)))
                  ORDER BY visited_at_ms DESC, nav_id DESC LIMIT ?3",
            )?
        };
        let mut rows = if query.trim().is_empty() {
            stmt.query_map(params![before_ts, before_id, lim as i64 + 1], |r| {
                Ok(VisitRow {
                    nav_id: r.get(0)?,
                    url: r.get(1)?,
                    title: r.get(2)?,
                    visited_at_ms: r.get(3)?,
                })
            })?
            .collect::<Result<Vec<_>, _>>()?
        } else {
            stmt.query_map(params![before_ts, before_id, lim as i64 + 1, like], |r| {
                Ok(VisitRow {
                    nav_id: r.get(0)?,
                    url: r.get(1)?,
                    title: r.get(2)?,
                    visited_at_ms: r.get(3)?,
                })
            })?
            .collect::<Result<Vec<_>, _>>()?
        };
        let has_more = rows.len() > lim as usize;
        rows.truncate(lim as usize);
        let next_cursor = if has_more {
            rows.last().map(|r| encode_cursor(r.visited_at_ms, &r.nav_id))
        } else {
            None
        };
        Ok((rows, next_cursor))
    }

    pub fn clear_data(
        &mut self,
        scope: ClearScope,
        include_bookmarks: bool,
    ) -> Result<u64, StorageError> {
        self.guard_transaction_injection()?;
        let tx = self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute(
            "UPDATE browser_meta SET epoch = epoch + 1 WHERE singleton = 1",
            [],
        )?;
        match scope {
            ClearScope::HistoryOnly => {
                tx.execute("DELETE FROM visit", [])?;
            }
            ClearScope::SavedTabs => {
                tx.execute("DELETE FROM normal_tab", [])?;
            }
            ClearScope::BookmarksOnly => {
                tx.execute("DELETE FROM bookmark", [])?;
            }
            ClearScope::SiteDataOnly => {
                // Site data lives in the WebView Profile; storage only bumps epoch.
            }
            ClearScope::AllBrowsingData => {
                tx.execute("DELETE FROM visit", [])?;
                tx.execute("DELETE FROM normal_tab", [])?;
                if include_bookmarks {
                    tx.execute("DELETE FROM bookmark", [])?;
                }
            }
        }
        tx.commit()?;
        self.current_epoch()
    }

    pub fn integrity_check_ok(&self) -> bool {
        self.conn
            .query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))
            .map(|s| s == "ok")
            .unwrap_or(false)
    }

    pub fn backup_path(&self) -> Option<PathBuf> {
        self.db_path.as_ref().map(|p| sibling_backup_path(p))
    }

    fn guard_transaction_injection(&mut self) -> Result<(), StorageError> {
        if self.fail_next_transaction {
            self.fail_next_transaction = false;
            return Err(StorageError::Other("transaction_failed_injected".to_string()));
        }
        Ok(())
    }
}

fn sibling_backup_path(path: &Path) -> PathBuf {
    let mut name = path.as_os_str().to_os_string();
    name.push(".pre-migration.bak");
    PathBuf::from(name)
}

fn sibling_backup_tmp_path(path: &Path) -> PathBuf {
    let mut name = path.as_os_str().to_os_string();
    name.push(".pre-migration.bak.tmp");
    PathBuf::from(name)
}

fn normalize_limit(limit: u32) -> u32 {
    if limit == 0 {
        DEFAULT_PAGE_LIMIT
    } else {
        limit.min(MAX_PAGE_LIMIT)
    }
}

fn encode_cursor(ts: i64, id: &str) -> String {
    format!("{ts}:{id}")
}

fn decode_cursor(cursor: Option<&str>) -> (Option<i64>, Option<String>) {
    let Some(c) = cursor else {
        return (None, None);
    };
    let Some((ts_str, id)) = c.split_once(':') else {
        return (None, None);
    };
    match ts_str.parse::<i64>() {
        Ok(ts) => (Some(ts), Some(id.to_string())),
        Err(_) => (None, None),
    }
}

fn escape_like(q: &str) -> String {
    q.replace('\\', "\\\\").replace('%', "\\%").replace('_', "\\_")
}

fn is_safe_to_store_visit(url: &str) -> bool {
    let Ok(u) = url::Url::parse(url) else {
        return false;
    };
    if u.scheme() != "http" && u.scheme() != "https" {
        return false;
    }
    if !u.username().is_empty() || u.password().is_some() {
        return false;
    }
    true
}

pub fn utc_now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis().min(i64::MAX as u128) as i64)
        .unwrap_or(0)
}

const SCHEMA_V2_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS browser_meta (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    epoch INTEGER NOT NULL DEFAULT 0
);
INSERT OR IGNORE INTO browser_meta (singleton, epoch) VALUES (1, 0);

CREATE TABLE IF NOT EXISTS normal_tab (
    id TEXT PRIMARY KEY NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    revision INTEGER NOT NULL DEFAULT 0,
    selected INTEGER NOT NULL DEFAULT 0,
    restore_url TEXT,
    title TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS bookmark (
    id TEXT PRIMARY KEY NOT NULL,
    url TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL DEFAULT '',
    created_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_bookmark_time ON bookmark(created_at_ms DESC, id DESC);

CREATE TABLE IF NOT EXISTS visit (
    nav_id TEXT PRIMARY KEY NOT NULL,
    url TEXT NOT NULL,
    title TEXT NOT NULL DEFAULT '',
    visited_at_ms INTEGER NOT NULL,
    epoch INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_visit_time ON visit(visited_at_ms DESC, nav_id DESC);
"#;

const SCHEMA_V1_SQL: &str = r#"
CREATE TABLE browser_meta (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    epoch INTEGER NOT NULL DEFAULT 0
);
INSERT INTO browser_meta (singleton, epoch) VALUES (1, 0);
CREATE TABLE normal_tab (
    id TEXT PRIMARY KEY NOT NULL,
    revision INTEGER NOT NULL DEFAULT 0,
    restore_url TEXT,
    title TEXT NOT NULL DEFAULT ''
);
CREATE TABLE bookmark (
    id TEXT PRIMARY KEY NOT NULL,
    url TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL DEFAULT '',
    created_at_ms INTEGER NOT NULL
);
"#;

const MIGRATE_1_TO_2_STATEMENTS: &[&str] = &[
    "ALTER TABLE normal_tab ADD COLUMN position INTEGER NOT NULL DEFAULT 0;",
    "ALTER TABLE normal_tab ADD COLUMN selected INTEGER NOT NULL DEFAULT 0;",
    "UPDATE normal_tab SET position = rowid;",
    "CREATE TABLE IF NOT EXISTS visit (nav_id TEXT PRIMARY KEY NOT NULL, url TEXT NOT NULL, title TEXT NOT NULL DEFAULT '', visited_at_ms INTEGER NOT NULL, epoch INTEGER NOT NULL DEFAULT 0);",
    "CREATE INDEX IF NOT EXISTS idx_visit_time ON visit(visited_at_ms DESC, nav_id DESC);",
    "CREATE INDEX IF NOT EXISTS idx_bookmark_time ON bookmark(created_at_ms DESC, id DESC);",
];

