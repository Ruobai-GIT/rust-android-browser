use browser_core::state::ClearScope;
use browser_storage::{Storage, StorageError};
use tempfile::tempdir;

#[test]
fn t05_revision_epoch_and_closed_tab_guards() {
    let dir = tempdir().unwrap();
    let db_path = dir.path().join("browser.db");
    let mut storage = Storage::open(&db_path).unwrap();
    let epoch = storage.current_epoch().unwrap();

    assert!(storage.insert_tab("tab-1", 1, 1, Some("https://example.org/a"), "v1", epoch).unwrap());

    // Write revision 2 first, then deliver revision 1 -> rejected, newer title must not roll back.
    assert!(storage.save_tab_snapshot("tab-1", 2, epoch, Some("https://example.org/a"), "title-2").unwrap());
    assert!(!storage.save_tab_snapshot("tab-1", 1, epoch, Some("https://example.org/old"), "title-1").unwrap());
    assert!(!storage.save_tab_snapshot("tab-1", 2, epoch, Some("https://example.org/a"), "title-2-dup").unwrap());

    let rows = storage.list_normal_tabs().unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].revision, 2);
    assert_eq!(rows[0].title, "title-2");

    // Restart persistence: reopen database, revision continues from stored value.
    drop(storage);
    let mut storage = Storage::open(&db_path).unwrap();
    assert!(storage.save_tab_snapshot("tab-1", 3, epoch, Some("https://example.org/a"), "title-3").unwrap());
    assert!(!storage.save_tab_snapshot("tab-1", 2, epoch, None, "old-after-restart").unwrap());
    assert_eq!(storage.list_normal_tabs().unwrap()[0].title, "title-3");

    // Clear saved tabs (epoch increments), deliver old-epoch snapshot and late visit -> both rejected.
    let old_epoch = storage.current_epoch().unwrap();
    let new_epoch = storage.clear_data(ClearScope::SavedTabs, false).unwrap();
    assert_eq!(new_epoch, old_epoch + 1);
    assert!(!storage.save_tab_snapshot("tab-1", 99, old_epoch, Some("https://example.org/x"), "zombie").unwrap());
    assert!(storage.list_normal_tabs().unwrap().is_empty(), "closed/cleared tab must not reappear via save");

    // Late save to non-existent tab id must NOT insert a row (UPDATE-only).
    assert!(!storage.save_tab_snapshot("closed-tab-id", 10, new_epoch, Some("https://example.org/z"), "zombie").unwrap());
    assert!(storage.list_normal_tabs().unwrap().is_empty());

    // Late visit with old epoch is rejected even with fresh nav_id.
    assert!(!storage.record_visit("nav-old-epoch", "https://private-after-clear.test/", "old", 1000, old_epoch).unwrap());
    assert!(storage.list_visits("", None, 50).unwrap().0.is_empty());
    assert!(storage.record_visit("nav-new-epoch", "https://ok.test/", "ok", 1001, new_epoch).unwrap());
}

#[test]
fn t07_nav_id_dedup_and_url_safety_in_storage() {
    let mut storage = Storage::in_memory().unwrap();
    let epoch = storage.current_epoch().unwrap();
    assert!(storage.record_visit("nav-1", "https://example.org/page", "Title A", 100, epoch).unwrap());
    assert!(!storage.record_visit("nav-1", "https://example.org/page", "Title A dup", 101, epoch).unwrap());
    assert!(!storage.record_visit("nav-2", "javascript:alert(1)", "bad", 102, epoch).unwrap());
    assert!(!storage.record_visit("nav-3", "https://user:pass@example.org/", "cred", 103, epoch).unwrap());
    let visits = storage.list_visits("", None, 50).unwrap().0;
    assert_eq!(visits.len(), 1);
    assert_eq!(visits[0].title, "Title A");
}

#[test]
fn t08_migration_backup_idempotent_bookmarks_pagination_and_disk_full() {
    let dir = tempdir().unwrap();
    let db_path = dir.path().join("legacy.db");

    Storage::create_legacy_v1_for_test(&db_path).unwrap();
    {
        let seed = rusqlite::Connection::open(&db_path).unwrap();
        seed.execute(
            "INSERT INTO normal_tab (id, revision, restore_url, title) VALUES ('legacy-tab', 7, 'https://legacy.test/home', 'Legacy Home')",
            [],
        ).unwrap();
        seed.execute(
            "INSERT INTO bookmark (id, url, title, created_at_ms) VALUES ('bm-old', 'https://legacy.test/bookmark', 'Old Bookmark', 12345)",
            [],
        ).unwrap();
    }

    let mut storage = Storage::open(&db_path).unwrap();
    assert_eq!(storage.pragma_user_version().unwrap(), 2);
    assert!(storage.integrity_check_ok());

    // Pre-migration consistent backup exists and still has user_version == 1 and old schema.
    let bak_path = storage.backup_path().unwrap();
    assert!(bak_path.exists(), "pre-migration backup file must exist");
    let bak_conn = rusqlite::Connection::open(&bak_path).unwrap();
    let bak_ver: i32 = bak_conn.pragma_query_value(None, "user_version", |r| r.get(0)).unwrap();
    assert_eq!(bak_ver, 1);

    // Migrated tab and bookmark preserved, position backfilled.
    let tabs = storage.list_normal_tabs().unwrap();
    assert_eq!(tabs.len(), 1);
    assert_eq!(tabs[0].id, "legacy-tab");
    assert_eq!(tabs[0].revision, 7);
    assert_eq!(tabs[0].position, 1);

    let (bms, _) = storage.list_bookmarks("", None, 50).unwrap();
    assert_eq!(bms.len(), 1);
    assert_eq!(bms[0].title, "Old Bookmark");

    // Duplicate bookmark saves never duplicate rows.
    let epoch = storage.current_epoch().unwrap();
    let _ = epoch;
    for i in 0..5 {
        storage.save_bookmark("https://dup.test/item", &format!("Bookmark {i}"), 1000 + i).unwrap();
    }
    let (bms2, _) = storage.list_bookmarks("", None, 50).unwrap();
    assert_eq!(bms2.len(), 2, "same URL bookmark must be idempotent");

    // Pagination works with has_more cursor and terminates with None.
    for i in 0..12 {
        storage.record_visit(&format!("nav-{i:02}"), &format!("https://site{i}.test/"), &format!("S{i}"), 10_000 + i, storage.current_epoch().unwrap()).unwrap();
    }
    let mut cursor: Option<String> = None;
    let mut seen = Vec::new();
    loop {
        let (page, next) = storage.list_visits("", cursor.as_deref(), 5).unwrap();
        for v in &page {
            assert!(!seen.contains(&v.nav_id), "pagination must not repeat rows");
            seen.push(v.nav_id.clone());
        }
        cursor = next;
        if cursor.is_none() {
            break;
        }
    }
    assert_eq!(seen.len(), 12);

    // Transaction failure injection: fails visibly, no partial commit, DB stays intact.
    let before_count = storage.list_bookmarks("", None, 50).unwrap().0.len();
    storage.inject_transaction_failure_once();
    let err = storage.save_bookmark("https://injected-fail.test/", "fail", 999_999).unwrap_err();
    assert!(matches!(err, StorageError::Other(_)));
    assert_eq!(storage.list_bookmarks("", None, 50).unwrap().0.len(), before_count);
    assert!(storage.integrity_check_ok());

    // Real SQLITE_FULL via PRAGMA max_page_count: StorageFull surfaced, old rows intact, no silent rebuild.
    let cur_pages = storage.pragma_max_page_count().unwrap();
    assert!(cur_pages > 0);
    storage.set_max_page_count_for_test(8).unwrap();
    let huge_title = "X".repeat(512 * 1024);
    let full_result = storage.save_bookmark("https://diskfull.test/unique", &huge_title, 777);
    assert!(matches!(full_result, Err(StorageError::StorageFull)), "expected StorageFull, got {full_result:?}");
    storage.set_max_page_count_for_test(cur_pages + 100).unwrap();
    assert!(storage.integrity_check_ok());
    assert_eq!(storage.list_bookmarks("", None, 50).unwrap().0.len(), before_count);
    assert_eq!(storage.list_normal_tabs().unwrap()[0].title, "Legacy Home");
}


#[test]
fn clear_history_keeps_open_tabs_and_clear_all_preserves_bookmarks_unless_selected() {
    let mut storage = Storage::in_memory().unwrap();
    let epoch = storage.current_epoch().unwrap();
    storage.insert_tab("t1", 1, 1, Some("https://example.org/a"), "A", epoch).unwrap();
    storage.save_bookmark("https://bm.test/", "BM", 10).unwrap();
    storage.record_visit("n1", "https://example.org/a", "A", 20, epoch).unwrap();

    // Clear history: open saved tabs remain, visits gone, epoch bumped.
    let e2 = storage.clear_data(ClearScope::HistoryOnly, false).unwrap();
    assert_eq!(e2, epoch + 1);
    assert_eq!(storage.list_normal_tabs().unwrap().len(), 1);
    assert!(storage.list_visits("", None, 10).unwrap().0.is_empty());
    assert_eq!(storage.list_bookmarks("", None, 10).unwrap().0.len(), 1);

    // Clear all browsing data without explicitly selecting bookmarks: bookmarks survive.
    storage.record_visit("n2", "https://example.org/b", "B", 30, e2).unwrap();
    storage.clear_data(ClearScope::AllBrowsingData, false).unwrap();
    assert!(storage.list_normal_tabs().unwrap().is_empty());
    assert!(storage.list_visits("", None, 10).unwrap().0.is_empty());
    assert_eq!(storage.list_bookmarks("", None, 10).unwrap().0.len(), 1);

    // Explicit bookmark selection deletes them.
    storage.clear_data(ClearScope::BookmarksOnly, true).unwrap();
    assert!(storage.list_bookmarks("", None, 10).unwrap().0.is_empty());
}
