use browser_core::navigation::{
    evaluate_target, parse_navigation_fixtures, resolve_input, InputSource, NavigationTarget,
};
use browser_core::policy::{
    select_views_to_keep, TabProtection, ViewBudget,
};
use browser_core::state::{
    ClearScope, PageEvent, RendererGoneAction, TabMode, TabSnapshot, TabStateMachine, ViewBinding,
    WebViewRendererGoneReason,
};
use browser_storage::{BookmarkRow, PersistedTab, Storage, StorageError, VisitRow};
use std::collections::HashMap;
use std::path::Path;
use std::sync::Mutex;
use std::error::Error;

uniffi::setup_scaffolding!();

// Flat errors serialize as (i32 discriminant, String message) and match Kotlin's
// `sealed class BridgeException(message: String)` ErrorTemplate branch. Using `uniffi::Enum`
// here previously produced EnumShape::Enum (4-byte discriminant only on the Rust wire) while
// Kotlin's error template still read an extra String -> BufferUnderflowException.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
#[uniffi(flat_error)]
pub enum BridgeError {
    InvalidInput,
    StaleBinding,
    TabNotFound,
    InputRejected,
    PrivateWriteDenied,
    StorageFull,
    DatabaseBusy,
    MigrationFailed,
    StorageUnavailable,
    StorageWriteFailed,
}

impl std::fmt::Display for BridgeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let code = match self {
            Self::InvalidInput => "InvalidInput",
            Self::StaleBinding => "StaleBinding",
            Self::TabNotFound => "TabNotFound",
            Self::InputRejected => "InputRejected",
            Self::PrivateWriteDenied => "PrivateWriteDenied",
            Self::StorageFull => "StorageFull",
            Self::DatabaseBusy => "DatabaseBusy",
            Self::MigrationFailed => "MigrationFailed",
            Self::StorageUnavailable => "StorageUnavailable",
            Self::StorageWriteFailed => "StorageWriteFailed",
        };
        write!(f, "{code}")
    }
}

impl Error for BridgeError {}

impl From<StorageError> for BridgeError {
    fn from(err: StorageError) -> Self {
        match err {
            StorageError::StorageFull => BridgeError::StorageFull,
            StorageError::DatabaseBusy => BridgeError::DatabaseBusy,
            StorageError::MigrationFailed(_) => BridgeError::MigrationFailed,
            StorageError::Other(msg) if msg == "InvalidInput" => BridgeError::InvalidInput,
            StorageError::Other(msg) if msg.contains("unavailable") => BridgeError::StorageUnavailable,
            StorageError::Other(_) => BridgeError::StorageWriteFailed,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct NavigationDecisionDto {
    pub action: String,
    pub url: Option<String>,
    pub is_http: bool,
    pub reason_code: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TabInfoDto {
    pub tab_id: String,
    pub mode: u32,
    pub ordinal: u64,
    pub nav_seq: u64,
    pub revision: u64,
    pub confirmed_url: String,
    pub restore_url: Option<String>,
    pub title: String,
    pub loading: bool,
    pub has_view: bool,
    pub needs_manual_retry: bool,
    pub is_selected: bool,
}

impl TabInfoDto {
    fn from_snap(t: &TabSnapshot, selected_id: Option<&str>) -> Self {
        Self {
            tab_id: t.tab_id.clone(),
            mode: t.mode.as_u32(),
            ordinal: t.ordinal,
            nav_seq: t.nav_seq,
            revision: t.revision,
            confirmed_url: t.confirmed_url.clone(),
            restore_url: t.restore_url.clone(),
            title: t.title.clone(),
            loading: t.loading,
            has_view: t.has_view,
            needs_manual_retry: t.needs_manual_retry,
            is_selected: selected_id == Some(t.tab_id.as_str()),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BrowserSnapshotDto {
    pub tabs: Vec<TabInfoDto>,
    pub selected_tab_id: Option<String>,
    pub epoch: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ViewBindingDto {
    pub tab_id: String,
    pub view_id: i64,
    pub nav_seq: u64,
}

impl ViewBindingDto {
    fn from_core(b: &ViewBinding) -> Self {
        Self {
            tab_id: b.tab_id.clone(),
            view_id: b.view_id,
            nav_seq: b.nav_seq,
        }
    }

    fn to_core(&self) -> ViewBinding {
        ViewBinding {
            tab_id: self.tab_id.clone(),
            view_id: self.view_id,
            nav_seq: self.nav_seq,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct VisitDto {
    pub nav_id: String,
    pub tab_id: String,
    pub url: String,
    pub title: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StateDeltaDto {
    pub changed: bool,
    pub active_nav_seq: u64,
    pub confirmed_url: String,
    pub title: String,
    pub toast_code: Option<String>,
    pub persisted_visit_count: u32,
    pub visits: Vec<VisitDto>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct HostEffectsDto {
    pub closed_tab_ids: Vec<String>,
    pub closed_private_tab_ids: Vec<String>,
    pub should_destroy_views: bool,
    pub clear_all_site_data: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CloseTabResultDto {
    pub effects: HostEffectsDto,
    pub snapshot: BrowserSnapshotDto,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BookmarkDto {
    pub id: String,
    pub url: String,
    pub title: String,
    pub created_at_ms: i64,
}

impl From<BookmarkRow> for BookmarkDto {
    fn from(r: BookmarkRow) -> Self {
        Self {
            id: r.id,
            url: r.url,
            title: r.title,
            created_at_ms: r.created_at_ms,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BookmarkPageDto {
    pub items: Vec<BookmarkDto>,
    pub next_cursor: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct VisitRowDto {
    pub nav_id: String,
    pub url: String,
    pub title: String,
    pub visited_at_ms: i64,
}

impl From<VisitRow> for VisitRowDto {
    fn from(r: VisitRow) -> Self {
        Self {
            nav_id: r.nav_id,
            url: r.url,
            title: r.title,
            visited_at_ms: r.visited_at_ms,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct VisitPageDto {
    pub items: Vec<VisitRowDto>,
    pub next_cursor: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ClearResultDto {
    pub epoch: u64,
    pub site_data_cleared: bool,
    pub history_cleared: bool,
    pub saved_tabs_cleared: bool,
    pub bookmarks_cleared: bool,
    pub open_normal_tabs_kept: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ViewBudgetDto {
    pub keep_tab_ids: Vec<String>,
    pub evict_tab_ids: Vec<String>,
    pub reason: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FixtureResultDto {
    pub case_id: String,
    pub action: String,
    pub detail: String,
}

struct BridgeInner {
    core: TabStateMachine,
    storage: Storage,
    epoch: u64,
}

#[derive(uniffi::Object)]
pub struct BrowserBridge {
    inner: Mutex<BridgeInner>,
}

impl BrowserBridge {
    fn build_with_storage(storage: Storage) -> Result<Self, BridgeError> {
        let epoch = storage.current_epoch()?;
        let mut core = TabStateMachine::new();
        Self::restore_core_from_storage(&mut core, &storage, epoch)?;
        Ok(Self {
            inner: Mutex::new(BridgeInner { core, storage, epoch }),
        })
    }

    fn restore_core_from_storage(
        core: &mut TabStateMachine,
        storage: &Storage,
        epoch: u64,
    ) -> Result<(), BridgeError> {
        let persisted = storage.list_normal_tabs()?;
        let any_selected = persisted.iter().any(|t| t.selected);
        let len = persisted.len();
        for (idx, row) in persisted.into_iter().enumerate() {
            let is_sel = if any_selected { row.selected } else { idx + 1 == len };
            core.restore_normal_tab(
                row.id,
                row.position.max(1) as u64,
                row.revision,
                row.restore_url,
                row.title,
                is_sel,
            );
        }
        let _ = epoch;
        Ok(())
    }

    fn snapshot_locked(inner: &BridgeInner) -> BrowserSnapshotDto {
        let sel = inner.core.selected_tab_id().map(str::to_string);
        let tabs = inner
            .core
            .snapshots()
            .iter()
            .map(|t| TabInfoDto::from_snap(t, sel.as_deref()))
            .collect();
        BrowserSnapshotDto {
            tabs,
            selected_tab_id: sel,
            epoch: inner.epoch,
        }
    }

    fn persist_tab_locked(
        inner: &mut BridgeInner,
        tab_id: &str,
        insert_if_missing: bool,
    ) -> Result<bool, BridgeError> {
        let Some(snap) = inner.core.get_tab(tab_id).cloned() else {
            return Ok(false);
        };
        if snap.mode != TabMode::Normal {
            return Ok(false);
        }
        if insert_if_missing {
            let pos = snap.ordinal.min(i64::MAX as u64) as i64;
            let existing_rev = inner.storage.get_tab_revision(tab_id)?;
            if let Some(db_rev) = existing_rev {
                // Row already exists: never INSERT OR IGNORE (which would lose higher revisions
                // or re-insert cleared rows); advance strictly beyond the persisted revision
                // and synchronize core memory to the committed revision.
                let next_rev = db_rev.max(snap.revision).saturating_add(1);
                let updated = inner.storage.save_tab_snapshot(
                    &snap.tab_id,
                    next_rev,
                    inner.epoch,
                    snap.restore_url.as_deref(),
                    &snap.title,
                )?;
                if updated {
                    inner.core.sync_persisted_revision(tab_id, next_rev);
                }
                return Ok(updated);
            }
            let tab = PersistedTab {
                id: snap.tab_id.clone(),
                position: pos,
                revision: snap.revision,
                selected: inner.core.selected_tab_id() == Some(tab_id),
                restore_url: snap.restore_url.clone(),
                title: snap.title.clone(),
            };
            let inserted = inner.storage.insert_tab_snapshot(&tab, inner.epoch)?;
            if !inserted {
                // Concurrent insert race fallback: row now exists, retry strictly above its revision.
                if let Some(db_rev) = inner.storage.get_tab_revision(tab_id)? {
                    let next_rev = db_rev.max(snap.revision).saturating_add(1);
                    let updated = inner.storage.save_tab_snapshot(
                        &snap.tab_id,
                        next_rev,
                        inner.epoch,
                        snap.restore_url.as_deref(),
                        &snap.title,
                    )?;
                    if updated {
                        inner.core.sync_persisted_revision(tab_id, next_rev);
                    }
                    return Ok(updated);
                }
                return Ok(false);
            }
            return Ok(true);
        }
        // Explicit snapshot save (insert_if_missing = false) never resurrects a row that was
        // deleted by close_tab or clear_data. If the row still exists, commit at a strictly new
        // revision and sync core memory to match the committed revision.
        let Some(db_rev) = inner.storage.get_tab_revision(tab_id)? else {
            return Ok(false);
        };
        let next_rev = db_rev.max(snap.revision).saturating_add(1);
        let updated = inner.storage.save_tab_snapshot(
            &snap.tab_id,
            next_rev,
            inner.epoch,
            snap.restore_url.as_deref(),
            &snap.title,
        )?;
        if updated {
            inner.core.sync_persisted_revision(tab_id, next_rev);
        }
        Ok(updated)
    }

    fn apply_delta_locked(
        inner: &mut BridgeInner,
        tab_id: &str,
        delta: browser_core::state::StateDelta,
    ) -> Result<StateDeltaDto, BridgeError> {
        let now_ms = browser_storage::utc_now_ms();
        let mut persisted_visits = Vec::new();
        for v in delta.visits {
            // Core only emits visits for Normal tabs; double-check mode at write boundary.
            if inner.core.get_tab(&v.tab_id).map(|t| t.mode) == Some(TabMode::Normal)
                && inner
                    .storage
                    .record_visit(&v.nav_id, &v.url, &v.title, now_ms, inner.epoch)?
            {
                persisted_visits.push(VisitDto {
                    nav_id: v.nav_id,
                    tab_id: v.tab_id,
                    url: v.url,
                    title: v.title,
                });
            }
        }

        let mut confirmed_url = String::new();
        let mut title = String::new();
        if let Some(snap) = inner.core.get_tab(tab_id) {
            confirmed_url = snap.confirmed_url.clone();
            title = snap.title.clone();
            if snap.mode == TabMode::Normal {
                let _ = Self::persist_tab_locked(inner, tab_id, true)?;
            }
        }
        Ok(StateDeltaDto {
            changed: delta.changed,
            active_nav_seq: delta.active_nav_seq,
            confirmed_url,
            title,
            toast_code: delta.toast_code,
            persisted_visit_count: persisted_visits.len() as u32,
            visits: persisted_visits,
        })
    }
}

#[uniffi::export]
impl BrowserBridge {
    /// Opens or creates a SQLite database at an app-private path supplied by Android.
    /// Call on a background thread.
    #[uniffi::constructor]
    pub fn new(db_path: String) -> Result<std::sync::Arc<Self>, BridgeError> {
        if db_path.trim().is_empty() {
            return Err(BridgeError::InvalidInput);
        }
        let storage = Storage::open(Path::new(&db_path))?;
        Ok(std::sync::Arc::new(Self::build_with_storage(storage)?))
    }

    /// In-memory database bridge for isolated instrumentation tests.
    #[uniffi::constructor]
    pub fn create_in_memory() -> Result<std::sync::Arc<Self>, BridgeError> {
        let storage = Storage::in_memory()?;
        Ok(std::sync::Arc::new(Self::build_with_storage(storage)?))
    }

    pub fn resolve_input(
        &self,
        text: String,
        engine_id: String,
        source_tag: String,
    ) -> Result<NavigationDecisionDto, BridgeError> {
        let source = InputSource::from_tag(&source_tag).ok_or(BridgeError::InvalidInput)?;
        Ok(Self::decision_dto(resolve_input(&text, &engine_id, source)))
    }

    pub fn run_navigation_fixtures(
        &self,
        tsv_content: String,
    ) -> Result<Vec<FixtureResultDto>, BridgeError> {
        let cases = parse_navigation_fixtures(&tsv_content).map_err(|_| BridgeError::InvalidInput)?;
        let mut out = Vec::with_capacity(cases.len());
        for case in cases {
            let source = InputSource::from_tag(&case.source_tag).ok_or(BridgeError::InvalidInput)?;
            let target = resolve_input(&case.input, &case.engine_id, source);
            let (action, detail) = evaluate_target(&target);
            out.push(FixtureResultDto {
                case_id: case.case_id,
                action,
                detail,
            });
        }
        Ok(out)
    }

    pub fn current_epoch(&self) -> u64 {
        self.inner.lock().map(|i| i.epoch).unwrap_or(0)
    }

    pub fn snapshot(&self) -> BrowserSnapshotDto {
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        Self::snapshot_locked(&inner)
    }

    /// Explicitly creates a new tab. Private tabs stay strictly in memory.
    pub fn open_tab(&self, mode: u32, select_new: bool) -> Result<BrowserSnapshotDto, BridgeError> {
        let tab_mode = TabMode::from_u32(mode);
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let prev_selected = inner.core.selected_tab_id().map(str::to_string);
        let id = inner.core.open_tab(tab_mode);
        let selected = if select_new { &id } else { prev_selected.as_ref().unwrap_or(&id) };
        inner.core.select_tab(selected).map_err(|_| BridgeError::TabNotFound)?;
        if tab_mode == TabMode::Normal {
            if let Err(err) = Self::persist_tab_locked(&mut inner, &id, true).and_then(|inserted| {
                inserted.then_some(()).ok_or(BridgeError::StorageWriteFailed)
            }) {
                inner.core.close_tab(&id);
                if let Some(previous) = prev_selected {
                    let _ = inner.core.select_tab(&previous);
                }
                return Err(err);
            }
        }
        Ok(Self::snapshot_locked(&inner))
    }

    pub fn select_tab(&self, tab_id: String) -> Result<BrowserSnapshotDto, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let tab = inner.core.get_tab(&tab_id).ok_or(BridgeError::TabNotFound)?;
        if tab.mode == TabMode::Normal {
            inner.storage.set_tab_selected(&tab_id, true)?;
        } else {
            inner.storage.clear_tab_selection()?;
        }
        inner.core.select_tab(&tab_id).map_err(|_| BridgeError::TabNotFound)?;
        Ok(Self::snapshot_locked(&inner))
    }

    pub fn close_tab(&self, tab_id: String) -> Result<CloseTabResultDto, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let was_private = inner
            .core
            .get_tab(&tab_id)
            .map(|t| t.mode == TabMode::Private)
            .ok_or(BridgeError::TabNotFound)?;
        if was_private {
            inner.core.close_tab(&tab_id);
        } else {
            inner.storage.delete_tab(&tab_id)?;
            inner.core.close_tab(&tab_id);
        }
        let closed_private = if was_private { vec![tab_id.clone()] } else { Vec::new() };
        let effects = HostEffectsDto {
            closed_tab_ids: vec![tab_id],
            closed_private_tab_ids: closed_private.clone(),
            should_destroy_views: true,
            clear_all_site_data: false,
        };
        Ok(CloseTabResultDto {
            effects,
            snapshot: Self::snapshot_locked(&inner),
        })
    }

    pub fn close_private_tabs(&self) -> CloseTabResultDto {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let closed_private = inner.core.close_private_tabs();
        let effects = HostEffectsDto {
            closed_tab_ids: closed_private.clone(),
            closed_private_tab_ids: closed_private,
            should_destroy_views: true,
            clear_all_site_data: false,
        };
        CloseTabResultDto {
            effects,
            snapshot: Self::snapshot_locked(&inner),
        }
    }

    pub fn bind_view(&self, tab_id: String) -> Result<ViewBindingDto, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let b = inner.core.bind_view(&tab_id).map_err(|_| BridgeError::TabNotFound)?;
        Ok(ViewBindingDto::from_core(&b))
    }

    pub fn unbind_view(&self, tab_id: String, view_id: i64) -> bool {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        if inner.core.bound_view_id(&tab_id) != Some(view_id) {
            return false;
        }
        inner.core.unbind_view(&tab_id)
    }

    pub fn initial_url_for_recreation(&self, binding: ViewBindingDto) -> Option<String> {
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        inner.core.initial_url_for_recreation(&binding.to_core())
    }

    /// Begins a host-initiated navigation (address bar, bookmark, restore).
    /// Returns updated binding (with new nav_seq) when a load/search was accepted.
    pub fn begin_navigation(
        &self,
        binding: ViewBindingDto,
        input: String,
        engine_id: String,
        source_tag: String,
        resolved_url_override: Option<String>,
    ) -> Result<ViewBindingDto, BridgeError> {
        let source = InputSource::from_tag(&source_tag).ok_or(BridgeError::InvalidInput)?;
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let b = inner
            .core
            .begin_navigation(
                &binding.to_core(),
                &input,
                &engine_id,
                source,
                resolved_url_override.as_deref(),
            )
            .map_err(|e| match e {
                "tab_not_found" => BridgeError::TabNotFound,
                "stale_binding" => BridgeError::StaleBinding,
                _ => BridgeError::InputRejected,
            })?;
        Ok(ViewBindingDto::from_core(&b))
    }

    /// Called by Kotlin before WebView.loadUrl so URL gets normalized/validated by Rust first.
    pub fn resolve_navigation_url_for_tab(
        &self,
        tab_id: String,
        raw_url: String,
        source_tag: String,
    ) -> Result<NavigationDecisionDto, BridgeError> {
        let source = InputSource::from_tag(&source_tag).ok_or(BridgeError::InvalidInput)?;
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        if inner.core.get_tab(&tab_id).is_none() {
            return Err(BridgeError::TabNotFound);
        }
        Ok(Self::decision_dto(resolve_input(&raw_url, browser_core::DEFAULT_ENGINE_ID, source)))
    }

    pub fn apply_page_event(
        &self,
        binding: ViewBindingDto,
        event_tag: String,
        url: String,
        title: String,
        code: i32,
        is_redirect: bool,
    ) -> Result<StateDeltaDto, BridgeError> {
        let event = match event_tag.as_str() {
            "page_started" => PageEvent::PageStarted { url, is_redirect },
            "page_commit_visible" => PageEvent::PageCommitVisible { url },
            "page_finished" => PageEvent::PageFinished { url },
            "main_frame_http_error" => PageEvent::MainFrameHttpError {
                url,
                status_code: code.max(0) as u32,
            },
            "main_frame_error" => PageEvent::MainFrameError {
                url,
                error_code: code,
            },
            "subresource_error" => PageEvent::SubresourceError {
                url,
                status_code: code.max(0) as u32,
            },
            "ssl_error" => PageEvent::SslError { url },
            "title_changed" => PageEvent::TitleChanged { title },
            "cancel_loading" => PageEvent::CancelLoading,
            _ => return Err(BridgeError::InvalidInput),
        };
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let core_binding = binding.to_core();
        let delta = inner
            .core
            .apply_page_event(&core_binding, &event)
            .map_err(|e| match e {
                "tab_not_found" => BridgeError::TabNotFound,
                _ => BridgeError::StaleBinding,
            })?;
        Self::apply_delta_locked(&mut inner, &binding.tab_id, delta)
    }

    pub fn on_renderer_gone(
        &self,
        binding: ViewBindingDto,
        now_ms: i64,
    ) -> Result<String, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let action = inner
            .core
            .on_renderer_gone(
                &binding.to_core(),
                now_ms.max(0) as u64,
                WebViewRendererGoneReason::Crash,
            )
            .map_err(|e| match e {
                "tab_not_found" => BridgeError::TabNotFound,
                _ => BridgeError::StaleBinding,
            })?;
        Ok(match action {
            RendererGoneAction::ReturnToPlaceholder => "return_to_placeholder".to_string(),
            RendererGoneAction::AutoReloadOnce => "auto_reload_once".to_string(),
            RendererGoneAction::ShowManualRetry => "show_manual_retry".to_string(),
        })
    }

    /// Save current in-memory tab snapshot (normal mode only).
    pub fn save_tab_snapshot_now(&self, tab_id: String) -> Result<bool, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let Some(snap) = inner.core.get_tab(&tab_id).cloned() else {
            return Ok(false);
        };
        if snap.mode == TabMode::Private {
            return Err(BridgeError::PrivateWriteDenied);
        }
        Self::persist_tab_locked(&mut inner, &tab_id, false)
    }

    /// Explicit test surface to exercise T05 epoch/revision semantics over UniFFI.
    pub fn save_tab_snapshot_raw(
        &self,
        id: String,
        revision: u64,
        epoch: u64,
        title: String,
    ) -> Result<bool, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        Ok(inner.storage.save_tab_snapshot(
            &id,
            revision,
            epoch,
            None,
            &title,
        )?)
    }

    pub fn save_bookmark(&self, tab_id: String) -> Result<String, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let Some(snap) = inner.core.get_tab(&tab_id).cloned() else {
            return Err(BridgeError::TabNotFound);
        };
        if snap.mode == TabMode::Private {
            return Err(BridgeError::PrivateWriteDenied);
        }
        let url = if snap.confirmed_url.is_empty() {
            return Err(BridgeError::InvalidInput);
        } else {
            snap.confirmed_url
        };
        Ok(inner
            .storage
            .save_bookmark(&url, &snap.title, browser_storage::utc_now_ms())?)
    }

    /// An explicit favorite editor can save a site without visiting it or creating a history entry.
    pub fn add_favorite(&self, address: String, title: String) -> Result<String, BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        Self::require_normal_selection(&inner.core)?;
        let NavigationTarget::Load { url, .. } = resolve_input(&address, "", InputSource::Bookmark) else {
            return Err(BridgeError::InvalidInput);
        };
        Ok(inner.storage.save_bookmark(&url, title.trim(), browser_storage::utc_now_ms())?)
    }

    pub fn remove_bookmark(&self, id: String) -> Result<(), BridgeError> {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        Self::require_normal_selection(&inner.core)?;
        Ok(inner.storage.remove_bookmark(&id)?)
    }

    pub fn list_bookmarks(
        &self,
        query: String,
        cursor: Option<String>,
        limit: u32,
    ) -> Result<BookmarkPageDto, BridgeError> {
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        let (items, next_cursor) = inner.storage.list_bookmarks(&query, cursor.as_deref(), limit)?;
        Ok(BookmarkPageDto {
            items: items.into_iter().map(BookmarkDto::from).collect(),
            next_cursor,
        })
    }

    pub fn list_visits(
        &self,
        query: String,
        cursor: Option<String>,
        limit: u32,
    ) -> Result<VisitPageDto, BridgeError> {
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        let (items, next_cursor) = inner.storage.list_visits(&query, cursor.as_deref(), limit)?;
        Ok(VisitPageDto {
            items: items.into_iter().map(VisitRowDto::from).collect(),
            next_cursor,
        })
    }

    /// Clears persistent browsing data under a single epoch-bumping transaction.
    /// `scope`: 0=history, 1=saved tabs, 2=all browsing data, 3=bookmarks, 4=site data.
    /// Site data cleanup in WebView Profile is reported back so Kotlin executes it with a visible status.
    pub fn clear_data(&self, scope: u32, include_bookmarks: bool) -> Result<ClearResultDto, BridgeError> {
        let clear_scope = ClearScope::from_u32(scope);
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        let new_epoch = inner.storage.clear_data(clear_scope, include_bookmarks)?;
        inner.epoch = new_epoch;

        let mut open_normal_kept = false;
        let mut clear_all_site_data = false;
        match clear_scope {
            ClearScope::HistoryOnly => {}
            ClearScope::SavedTabs => {
                // Close normal tabs only; private tabs are in-memory and untouched by saved-tab clear.
                let normal_ids: Vec<String> = inner.core.normal_snapshots().into_iter().map(|t| t.tab_id).collect();
                for id in normal_ids {
                    inner.core.close_tab(&id);
                }
            }
            ClearScope::AllBrowsingData => {
                // Close ALL tabs and clear in-memory snapshots first (design doc 6.2).
                inner.core.close_all_tabs();
                inner.core.clear_memory_snapshots();
                clear_all_site_data = true;
            }
            ClearScope::BookmarksOnly | ClearScope::SiteDataOnly => {
                clear_all_site_data = matches!(clear_scope, ClearScope::SiteDataOnly);
            }
        }
        if clear_scope == ClearScope::HistoryOnly {
            // open normal tabs remain alive in memory; re-persist under NEW epoch explicitly.
            for snap in inner.core.normal_snapshots() {
                Self::persist_tab_locked(&mut inner, &snap.tab_id, true)?;
            }
            open_normal_kept = !inner.core.normal_snapshots().is_empty();
        }
        let normal_open = !inner.core.normal_snapshots().is_empty();
        let _ = normal_open;

        Ok(ClearResultDto {
            epoch: inner.epoch,
            site_data_cleared: clear_all_site_data,
            history_cleared: matches!(clear_scope, ClearScope::HistoryOnly | ClearScope::AllBrowsingData),
            saved_tabs_cleared: matches!(clear_scope, ClearScope::SavedTabs | ClearScope::AllBrowsingData),
            bookmarks_cleared: matches!(clear_scope, ClearScope::BookmarksOnly)
                || (matches!(clear_scope, ClearScope::AllBrowsingData) && include_bookmarks),
            open_normal_tabs_kept: open_normal_kept || inner.core.normal_snapshots().iter().any(|t| !t.has_view),
        })
    }

    pub fn plan_view_budget(
        &self,
        selected_tab_id: String,
        low_memory_device: bool,
        protected_tab_ids: Vec<String>,
    ) -> ViewBudgetDto {
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        let recency = inner.core.all_tab_ids_by_lru();
        let mut protected = HashMap::new();
        for id in protected_tab_ids {
            protected.insert(
                id,
                TabProtection {
                    uploading: true,
                    ..Default::default()
                },
            );
        }
        let decision = select_views_to_keep(
            &selected_tab_id,
            &recency,
            ViewBudget { low_memory_device },
            &protected,
        );
        ViewBudgetDto {
            keep_tab_ids: decision.keep_tab_ids,
            evict_tab_ids: decision.evict_tab_ids,
            reason: decision.reason,
        }
    }

    pub fn notify_views_evicted(&self, tab_ids: Vec<String>) -> BrowserSnapshotDto {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        inner.core.evict_views(&tab_ids);
        Self::snapshot_locked(&inner)
    }

    /// Test helper for T08: inject transaction failure on next storage write.
    pub fn inject_transaction_failure_for_test(&self) {
        let mut inner = self.inner.lock().expect("bridge mutex poisoned");
        inner.storage.inject_transaction_failure_once();
    }

    /// Test helper for T08: set SQLite max_page_count to trigger real SQLITE_FULL.
    pub fn set_max_page_count_for_test(&self, pages: i64) -> Result<(), BridgeError> {
        let inner = self.inner.lock().expect("bridge mutex poisoned");
        inner.storage.set_max_page_count_for_test(pages)?;
        Ok(())
    }
}

impl BrowserBridge {
    fn require_normal_selection(core: &TabStateMachine) -> Result<(), BridgeError> {
        match core.selected_tab_id().and_then(|id| core.get_tab(id)) {
            Some(tab) if tab.mode == TabMode::Normal => Ok(()),
            Some(_) => Err(BridgeError::PrivateWriteDenied),
            None => Err(BridgeError::TabNotFound),
        }
    }

    fn decision_dto(target: NavigationTarget) -> NavigationDecisionDto {
        match target {
            NavigationTarget::Load { url, is_http } => NavigationDecisionDto {
                action: "load".to_string(),
                url: Some(url),
                is_http,
                reason_code: None,
            },
            NavigationTarget::Search { url } => NavigationDecisionDto {
                action: "search".to_string(),
                url: Some(url),
                is_http: false,
                reason_code: None,
            },
            NavigationTarget::Noop => NavigationDecisionDto {
                action: "noop".to_string(),
                url: None,
                is_http: false,
                reason_code: None,
            },
            NavigationTarget::Reject { reason } => NavigationDecisionDto {
                action: "reject".to_string(),
                url: None,
                is_http: false,
                reason_code: Some(reason.code().to_string()),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opening_a_foreground_tab_persists_selection_across_restarts() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("tabs.db").to_string_lossy().into_owned();
        let bridge = BrowserBridge::new(path.clone()).unwrap();
        let first = bridge.open_tab(0, true).unwrap().selected_tab_id.unwrap();
        bridge.select_tab(first).unwrap();
        let foreground = bridge.open_tab(0, true).unwrap().selected_tab_id.unwrap();
        bridge.open_tab(0, false).unwrap();
        drop(bridge);

        let restored = BrowserBridge::new(path).unwrap().snapshot();
        assert_eq!(restored.tabs.len(), 3);
        assert_eq!(restored.selected_tab_id.as_deref(), Some(foreground.as_str()));
    }

    #[test]
    fn favorites_use_validated_web_urls_and_only_normal_tabs_can_edit_them() {
        let bridge = BrowserBridge::create_in_memory().unwrap();
        let normal = bridge.open_tab(0, true).unwrap().selected_tab_id.unwrap();
        for address in ["search query", "file:///local", "https://user:pass@site.test/"] {
            assert_eq!(bridge.add_favorite(address.into(), "".into()), Err(BridgeError::InvalidInput));
        }
        let id = bridge.add_favorite("example.org".into(), " Example ".into()).unwrap();
        assert_eq!(bridge.add_favorite("https://example.org/".into(), "".into()).unwrap(), id);
        assert!(bridge.list_visits("".into(), None, 10).unwrap().items.is_empty());
        bridge.open_tab(1, true).unwrap();
        assert_eq!(bridge.add_favorite("site.test".into(), "".into()), Err(BridgeError::PrivateWriteDenied));
        assert_eq!(bridge.remove_bookmark(id.clone()), Err(BridgeError::PrivateWriteDenied));
        bridge.select_tab(normal).unwrap();
        let items = bridge.list_bookmarks("".into(), None, 10).unwrap().items;
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "Example");
        bridge.remove_bookmark(id).unwrap();
        assert!(bridge.list_bookmarks("".into(), None, 10).unwrap().items.is_empty());
    }

    #[test]
    fn repeated_snapshot_saves_keep_memory_and_storage_revisions_consistent() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("bridge.db");
        let bridge = BrowserBridge::new(path.to_str().unwrap().to_string()).unwrap();
        let tab_id = bridge.open_tab(0, true).unwrap().selected_tab_id.unwrap();
        let b0 = bridge.bind_view(tab_id.clone()).unwrap();
        let url = "https://release.test/page".to_string();
        let b2 = bridge
            .begin_navigation(b0, url.clone(), "duckduckgo".into(), "address_bar".into(), Some(url.clone()))
            .unwrap();
        bridge.apply_page_event(b2.clone(), "page_started".into(), url.clone(), "".into(), 0, false).unwrap();
        bridge.apply_page_event(b2.clone(), "page_commit_visible".into(), url.clone(), "".into(), 0, false).unwrap();
        let fin = bridge.apply_page_event(b2, "page_finished".into(), url, "".into(), 0, false).unwrap();
        assert_eq!(fin.persisted_visit_count, 1);

        assert!(bridge.save_tab_snapshot_now(tab_id.clone()).unwrap());
        assert!(bridge.save_tab_snapshot_now(tab_id.clone()).unwrap());
        assert!(bridge.save_tab_snapshot_now(tab_id.clone()).unwrap());

        // Reopen from disk: title and URL persist and revision continues without rollback.
        drop(bridge);
        let reopened = BrowserBridge::new(path.to_str().unwrap().to_string()).unwrap();
        assert!(reopened.save_tab_snapshot_now(tab_id).unwrap());
        assert_eq!(reopened.list_visits("release.test".into(), None, 10).unwrap().items.len(), 1);
    }

    #[test]
    fn clear_history_preserves_open_tabs_and_clear_saved_tabs_never_resurrects() {
        let bridge = BrowserBridge::create_in_memory().unwrap();
        let tab_id = bridge.open_tab(0, true).unwrap().selected_tab_id.unwrap();
        assert!(bridge.save_tab_snapshot_now(tab_id.clone()).unwrap());

        // History-only clear bumps epoch; open tab must be re-persisted under new epoch.
        let h = bridge.clear_data(0, false).unwrap();
        assert!(h.open_normal_tabs_kept);
        assert!(bridge.save_tab_snapshot_now(tab_id.clone()).unwrap());

        // Saved-tabs clear closes normal tabs; subsequent save_snapshot_now must NOT resurrect.
        bridge.clear_data(1, false).unwrap();
        assert!(!bridge.save_tab_snapshot_now(tab_id).unwrap());
    }

    #[test]
    fn bridge_error_flat_lower_error_buffer_matches_kotlin_wire_format() {
        // Kotlin ErrorTemplate (is_flat = true) reads: Int variantIndex, then String (Int len + UTF-8).
        let variants = [
            (BridgeError::InvalidInput, 1, "InvalidInput"),
            (BridgeError::StaleBinding, 2, "StaleBinding"),
            (BridgeError::TabNotFound, 3, "TabNotFound"),
            (BridgeError::InputRejected, 4, "InputRejected"),
            (BridgeError::PrivateWriteDenied, 5, "PrivateWriteDenied"),
            (BridgeError::StorageFull, 6, "StorageFull"),
            (BridgeError::DatabaseBusy, 7, "DatabaseBusy"),
            (BridgeError::MigrationFailed, 8, "MigrationFailed"),
            (BridgeError::StorageUnavailable, 9, "StorageUnavailable"),
            (BridgeError::StorageWriteFailed, 10, "StorageWriteFailed"),
        ];
        for (err, expected_index, expected_msg) in variants {
            let rb = <BridgeError as uniffi::LowerError<UniFfiTag>>::lower_error(err);
            let bytes = rb.destroy_into_vec();
            assert!(bytes.len() >= 8, "flat error buffer must contain discr + string len: {bytes:?}");
            let discr = i32::from_be_bytes(bytes[0..4].try_into().unwrap());
            let len = i32::from_be_bytes(bytes[4..8].try_into().unwrap());
            assert_eq!(discr, expected_index);
            assert!(len > 0);
            assert_eq!(bytes.len(), 8 + len as usize, "no trailing or missing bytes");
            assert_eq!(std::str::from_utf8(&bytes[8..]).unwrap(), expected_msg);
        }
    }
}

