use browser_core::state::ClearScope;
use browser_storage::{Storage, StorageError, CURRENT_SCHEMA_VERSION};
use std::path::{Path, PathBuf};
use std::process::Command;
use tempfile::tempdir;

const CHILD_ENV: &str = "M0_SQLITE_CRASH_PHASE";
const CHILD_PATH_ENV: &str = "M0_SQLITE_CRASH_DB";

/// Hard-kills the current process without running destructors, flushing stdio, or closing SQLite handles.
fn hard_kill_self() -> ! {
    #[cfg(unix)]
    unsafe {
        extern "C" {
            fn kill(pid: i32, sig: i32) -> i32;
            fn getpid() -> i32;
        }
        let pid = getpid();
        kill(pid, 9); // SIGKILL
        std::process::abort();
    }
    #[cfg(windows)]
    unsafe {
        extern "system" {
            fn TerminateProcess(hProcess: *mut core::ffi::c_void, uExitCode: u32) -> i32;
            fn GetCurrentProcess() -> *mut core::ffi::c_void;
        }
        TerminateProcess(GetCurrentProcess(), 0xC0000409);
        std::process::abort();
    }
}

fn seed_legacy_v1_with_payload(path: &Path) {
    Storage::create_legacy_v1_for_test(path).unwrap();
    let conn = rusqlite::Connection::open(path).unwrap();
    let blob = "B".repeat(2048);
    for i in 0..60 {
        conn.execute(
            "INSERT INTO bookmark (id, url, title, created_at_ms) VALUES (?1, ?2, ?3, ?4)",
            rusqlite::params![
                format!("bm-{i:03}"),
                format!("https://legacy{i}.test/item"),
                format!("{blob}-{i}"),
                1000 + i,
            ],
        )
        .unwrap();
    }
    conn.execute(
        "INSERT INTO normal_tab (id, revision, restore_url, title) VALUES ('legacy-tab', 7, 'https://legacy.test/home', 'Legacy Home')",
        [],
    )
    .unwrap();
    conn.pragma_update(None, "user_version", 1).unwrap();
    drop(conn);
}

fn assert_tables_complete_for_v2(path: &Path) {
    let conn = rusqlite::Connection::open(path).unwrap();
    let cols: Vec<String> = conn
        .prepare("PRAGMA table_info(normal_tab)")
        .unwrap()
        .query_map([], |r| r.get::<_, String>(1))
        .unwrap()
        .map(|r| r.unwrap())
        .collect();
    assert!(cols.contains(&"position".to_string()), "position column missing: {cols:?}");
    assert!(cols.contains(&"selected".to_string()), "selected column missing: {cols:?}");
    let visit_exists: i64 = conn
        .query_row(
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='visit'",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(visit_exists, 1);
}

fn assert_no_v2_artifacts_in_v1(path: &Path) {
    let conn = rusqlite::Connection::open(path).unwrap();
    let cols: Vec<String> = conn
        .prepare("PRAGMA table_info(normal_tab)")
        .unwrap()
        .query_map([], |r| r.get::<_, String>(1))
        .unwrap()
        .map(|r| r.unwrap())
        .collect();
    assert_eq!(cols, vec!["id", "revision", "restore_url", "title"], "partial ALTER TABLE survived rollback!");
}

fn check_integrity_and_version(path: &Path, expected_version: i32) {
    let storage = Storage::open(path).expect("open after crash must succeed (no unrecoverable partial migration)");
    assert!(storage.integrity_check_ok(), "integrity_check must be ok");
    assert_eq!(storage.pragma_user_version().unwrap(), expected_version);
    let tabs = storage.list_normal_tabs().unwrap();
    assert_eq!(tabs.len(), 1);
    assert_eq!(tabs[0].title, "Legacy Home");
    let (bms, _) = storage.list_bookmarks("", None, 200).unwrap();
    assert_eq!(bms.len(), 60, "all 60 legacy bookmarks must survive crash");
}

fn spawn_child_kill_at(phase: &str, db_path: &Path) -> std::process::Output {
    let exe = std::env::current_exe().expect("current exe");
    let child_test = match phase {
        "walf_before_commit" => "child_wal_uncommitted_kill",
        _ => "child_crash_helper",
    };
    Command::new(exe)
        .arg("--exact")
        .arg(child_test)
        .arg("--nocapture")
        .env(CHILD_ENV, phase)
        .env(CHILD_PATH_ENV, db_path.to_str().unwrap())
        .output()
        .expect("spawn crash child")
}

#[test]
fn child_crash_helper() {
    let phase = match std::env::var(CHILD_ENV) {
        Ok(p) => p,
        Err(_) => return,
    };
    let db_path = PathBuf::from(std::env::var(CHILD_PATH_ENV).unwrap());
    let target_phase = phase.clone();
    let mut hook = move |hook_phase: &'static str, _p: &Path| {
        if hook_phase == target_phase {
            hard_kill_self();
        }
    };
    let _ = Storage::open_with_hook(&db_path, Some(&mut hook));
    std::process::exit(77);
}

fn run_crash_case(phase: &str, expected_version_after_kill: i32) {
    let dir = tempdir().unwrap();
    let db_path = dir.path().join("crash.db");
    seed_legacy_v1_with_payload(&db_path);

    let out = spawn_child_kill_at(phase, &db_path);
    assert_ne!(
        out.status.code(),
        Some(77),
        "phase {phase} hook never fired; stderr={}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(
        !out.status.success(),
        "child must NOT exit cleanly for crash phase {phase}; got {:?}",
        out.status
    );

    {
        let raw = rusqlite::Connection::open(&db_path).unwrap();
        let ver: i32 = raw.pragma_query_value(None, "user_version", |r| r.get(0)).unwrap();
        assert_eq!(ver, expected_version_after_kill, "phase={phase} unexpected persisted user_version");
        let ic: String = raw.query_row("PRAGMA integrity_check", [], |r| r.get(0)).unwrap();
        assert_eq!(ic, "ok", "integrity_check after SIGKILL at {phase}");
        if expected_version_after_kill == 1 {
            assert_no_v2_artifacts_in_v1(&db_path);
        } else {
            assert_tables_complete_for_v2(&db_path);
        }
        drop(raw);
    }

    check_integrity_and_version(&db_path, CURRENT_SCHEMA_VERSION);
    assert_tables_complete_for_v2(&db_path);

    let again = Storage::open(&db_path).unwrap();
    assert!(again.integrity_check_ok());
    assert_eq!(again.pragma_user_version().unwrap(), CURRENT_SCHEMA_VERSION);
    assert_eq!(again.list_normal_tabs().unwrap().len(), 1);
    assert_eq!(again.list_bookmarks("", None, 200).unwrap().0.len(), 60);
}

#[test]
fn a12_kill_before_migration_transaction_starts() {
    run_crash_case("pre_backup_done", 1);
}

#[test]
fn a12_kill_during_migration_transaction_rolls_back_atomically() {
    run_crash_case("mid_migration_tx", 1);
}

#[test]
fn a12_kill_before_commit_still_rolls_back_ddl_and_user_version() {
    run_crash_case("before_migration_commit", 1);
}

#[test]
fn a12_kill_after_transaction_commit_keeps_complete_migration() {
    run_crash_case("post_migration_commit", CURRENT_SCHEMA_VERSION);
}

#[test]
fn a12_kill_during_online_backup_never_corrupts_primary_or_leaves_partial_migration() {
    run_crash_case("mid_backup", 1);
}

#[test]
fn child_wal_uncommitted_kill() {
    if std::env::var(CHILD_ENV).as_deref() != Ok("walf_before_commit") {
        return;
    }
    let db_path = PathBuf::from(std::env::var(CHILD_PATH_ENV).unwrap());
    let conn = rusqlite::Connection::open(&db_path).unwrap();
    conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA synchronous = FULL;").unwrap();
    conn.execute_batch("BEGIN IMMEDIATE; INSERT INTO bookmark (id, url, title, created_at_ms) VALUES ('uncommitted-zombie', 'https://zombie.test/', 'z', 1);").unwrap();
    hard_kill_self();
}

#[test]
fn a12_wal_recovery_after_sigkill_preserves_committed_and_rejects_uncommitted() {
    let dir = tempdir().unwrap();
    let db_path = dir.path().join("wal.db");
    {
        let mut s = Storage::open(&db_path).unwrap();
        let epoch = s.current_epoch().unwrap();
        assert!(s.record_visit("nav-committed-1", "https://ok.test/a", "A", 100, epoch).unwrap());
        assert!(s.save_bookmark("https://bm.test/keep", "Keep", 10).is_ok());
    }
    let out = spawn_child_kill_at("walf_before_commit", &db_path);
    assert!(!out.status.success(), "child must be hard-killed");

    let s = Storage::open(&db_path).unwrap();
    assert!(s.integrity_check_ok(), "WAL recovery integrity_check");
    let visits = s.list_visits("", None, 50).unwrap().0;
    assert_eq!(visits.len(), 1, "committed visit survives SIGKILL");
    assert_eq!(visits[0].nav_id, "nav-committed-1");
    let bms = s.list_bookmarks("", None, 50).unwrap().0;
    assert_eq!(bms.len(), 1, "uncommitted zombie bookmark must NOT survive");
    assert_eq!(bms[0].url, "https://bm.test/keep");
}

#[test]
fn a12_corrupted_database_header_fails_visibly_and_never_silently_wipes_user_data() {
    let dir = tempdir().unwrap();
    let db_path = dir.path().join("corrupt.db");
    {
        let mut s = Storage::open(&db_path).unwrap();
        s.save_bookmark("https://valuable.test/bookmark", "Do not silently lose", 42).unwrap();
    }
    {
        use std::io::{Read, Seek, Write};
        let mut f = std::fs::OpenOptions::new().read(true).write(true).open(&db_path).unwrap();
        f.seek(std::io::SeekFrom::Start(0)).unwrap();
        f.write_all(b"GARBAGE_BROKEN_!").unwrap();
        f.sync_all().unwrap();
        let mut check = vec![0u8; 16];
        f.seek(std::io::SeekFrom::Start(0)).unwrap();
        let _ = f.read(&mut check);
        assert_ne!(&check, b"SQLite format 3\0");
    }
    let res = Storage::open(&db_path);
    assert!(res.is_err(), "corrupted DB header must surface Err, never succeed or silently recreate empty DB");
    let bytes = std::fs::read(&db_path).unwrap();
    assert_eq!(&bytes[0..16], b"GARBAGE_BROKEN_!", "Storage::open must never overwrite corrupt file contents");
}

#[test]
fn a12_sqlite_full_and_clear_scope_guards_regression() {
    let mut s = Storage::in_memory().unwrap();
    let epoch = s.current_epoch().unwrap();
    s.save_bookmark("https://bm1.test/", "b1", 10).unwrap();
    s.record_visit("n1", "https://v.test/1", "t", 10, epoch).unwrap();
    let e2 = s.clear_data(ClearScope::HistoryOnly, false).unwrap();
    assert_eq!(e2, epoch + 1);
    assert!(s.list_visits("", None, 10).unwrap().0.is_empty());
    assert_eq!(s.list_bookmarks("", None, 10).unwrap().0.len(), 1);
    assert!(!s.save_tab_snapshot("nope", 1, epoch, None, "x").unwrap());
    assert!(matches!(
        s.save_bookmark("javascript:alert(1)", "bad", 20),
        Err(StorageError::Other(_))
    ));
}
