use crate::navigation::{resolve_input, InputSource, NavigationTarget};
use crate::policy::is_safe_auto_restore_url;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};

pub type TabId = String;
pub type ViewId = i64;

const MAX_TRACKED_ROUNDS_PER_TAB: usize = 16;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TabMode {
    Normal,
    Private,
}

impl TabMode {
    pub fn from_u32(v: u32) -> Self {
        match v {
            1 => Self::Private,
            _ => Self::Normal,
        }
    }

    pub fn as_u32(self) -> u32 {
        match self {
            Self::Normal => 0,
            Self::Private => 1,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ClearScope {
    HistoryOnly,
    SavedTabs,
    AllBrowsingData,
    BookmarksOnly,
    SiteDataOnly,
}

impl ClearScope {
    pub fn from_u32(v: u32) -> Self {
        match v {
            1 => Self::SavedTabs,
            2 => Self::AllBrowsingData,
            3 => Self::BookmarksOnly,
            4 => Self::SiteDataOnly,
            _ => Self::HistoryOnly,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ViewBinding {
    pub tab_id: TabId,
    pub view_id: ViewId,
    pub nav_seq: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PageEvent {
    PageStarted { url: String, is_redirect: bool },
    PageCommitVisible { url: String },
    PageFinished { url: String },
    MainFrameHttpError { url: String, status_code: u32 },
    MainFrameError { url: String, error_code: i32 },
    SubresourceError { url: String, status_code: u32 },
    SslError { url: String },
    TitleChanged { title: String },
    CancelLoading,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WebViewRendererGoneReason {
    Crash,
    KilledBySystem,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum RendererGoneAction {
    ReturnToPlaceholder,
    AutoReloadOnce,
    ShowManualRetry,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TabSnapshot {
    pub tab_id: TabId,
    pub mode: TabMode,
    pub ordinal: u64,
    pub nav_seq: u64,
    pub revision: u64,
    pub confirmed_url: String,
    pub restore_url: Option<String>,
    pub title: String,
    pub loading: bool,
    pub has_view: bool,
    /// Keep the retry prompt through tab switches and host recreation in this process.
    #[serde(skip)]
    pub needs_manual_retry: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConfirmedVisit {
    pub nav_id: String,
    pub tab_id: TabId,
    pub url: String,
    pub title: String,
}

#[derive(Debug, Clone, Default)]
pub struct StateDelta {
    pub changed: bool,
    pub active_nav_seq: u64,
    pub visits: Vec<ConfirmedVisit>,
    pub toast_code: Option<String>,
}

#[derive(Debug, Clone)]
struct NavRound {
    nav_id: String,
    initial_url: String,
    known_urls: HashSet<String>,
    saw_redirect: bool,
    commit_visible_url: Option<String>,
    failed: bool,
    ambiguous: bool,
    recorded: bool,
    user_initiated: bool,
    started_events: u32,
}

impl NavRound {
    fn can_restore(&self, tab: &TabSnapshot, url: &str) -> bool {
        // Both commit and finish can be emitted again for an already approved document.
        let previously_safe = tab.confirmed_url == url && tab.restore_url.as_deref() == Some(url);
        tab.mode == TabMode::Normal
            && !self.saw_redirect
            && !self.ambiguous
            && !self.failed
            && (self.user_initiated || previously_safe)
            && is_safe_auto_restore_url(url)
    }
}

#[derive(Debug)]
struct TabEntry {
    snapshot: TabSnapshot,
    bound_view_id: Option<ViewId>,
    view_lru: u64,
    rounds: HashMap<u64, NavRound>,
    round_order: VecDeque<u64>,
    last_auto_recovery_ms: Option<u64>,
}

impl TabEntry {
    fn new(snapshot: TabSnapshot) -> Self {
        Self {
            snapshot,
            bound_view_id: None,
            view_lru: 0,
            rounds: HashMap::new(),
            round_order: VecDeque::new(),
            last_auto_recovery_ms: None,
        }
    }

    fn insert_round(&mut self, nav_seq: u64, round: NavRound) {
        if !self.rounds.contains_key(&nav_seq) {
            self.round_order.push_back(nav_seq);
            while self.round_order.len() > MAX_TRACKED_ROUNDS_PER_TAB {
                if let Some(old) = self.round_order.pop_front() {
                    self.rounds.remove(&old);
                }
            }
        }
        self.rounds.insert(nav_seq, round);
    }
}

/// Single-writer ordered tab state machine (design doc sections 4.2, 4.3, 6).
/// Private tabs live only in memory and never produce persistent records.
pub struct TabStateMachine {
    next_view_id: ViewId,
    next_ordinal: u64,
    tabs: HashMap<TabId, TabEntry>,
    selected_tab_id: Option<TabId>,
    lru_clock: u64,
}

impl Default for TabStateMachine {
    fn default() -> Self {
        Self::new()
    }
}

impl TabStateMachine {
    pub fn new() -> Self {
        Self {
            next_view_id: 1,
            next_ordinal: 1,
            tabs: HashMap::new(),
            selected_tab_id: None,
            lru_clock: 1,
        }
    }

    pub fn restore_normal_tab(
        &mut self,
        tab_id: TabId,
        ordinal: u64,
        revision: u64,
        restore_url: Option<String>,
        title: String,
        selected: bool,
    ) -> TabId {
        let safe_restore = restore_url.filter(|u| is_safe_auto_restore_url(u));
        let display_url = safe_restore.clone().unwrap_or_default();
        let snapshot = TabSnapshot {
            tab_id: tab_id.clone(),
            mode: TabMode::Normal,
            ordinal,
            nav_seq: 0,
            revision,
            confirmed_url: display_url,
            restore_url: safe_restore,
            title,
            loading: false,
            has_view: false,
            needs_manual_retry: false,
        };
        self.next_ordinal = self.next_ordinal.max(ordinal.saturating_add(1));
        self.tabs.insert(tab_id.clone(), TabEntry::new(snapshot));
        if selected || self.selected_tab_id.is_none() {
            self.selected_tab_id = Some(tab_id.clone());
        }
        tab_id
    }

    pub fn open_tab(&mut self, mode: TabMode) -> TabId {
        let tab_id = uuid::Uuid::new_v4().to_string();
        let ordinal = self.next_ordinal;
        self.next_ordinal = self.next_ordinal.saturating_add(1);
        let snapshot = TabSnapshot {
            tab_id: tab_id.clone(),
            mode,
            ordinal,
            nav_seq: 0,
            revision: 0,
            confirmed_url: String::new(),
            restore_url: None,
            title: String::new(),
            loading: false,
            has_view: false,
            needs_manual_retry: false,
        };
        self.tabs.insert(tab_id.clone(), TabEntry::new(snapshot));
        self.selected_tab_id = Some(tab_id.clone());
        tab_id
    }

    pub fn close_tab(&mut self, tab_id: &str) -> bool {
        let Some(closed) = self.tabs.remove(tab_id) else {
            return false;
        };
        if self.selected_tab_id.as_deref() == Some(tab_id) {
            // Closing an ordinary page must never bring a private page to the foreground.
            self.selected_tab_id = self
                .tabs
                .values()
                .filter(|e| closed.snapshot.mode == TabMode::Private || e.snapshot.mode == TabMode::Normal)
                .max_by_key(|e| e.snapshot.ordinal)
                .map(|e| e.snapshot.tab_id.clone());
        }
        true
    }

    pub fn close_private_tabs(&mut self) -> Vec<TabId> {
        let ids: Vec<TabId> = self
            .tabs
            .values()
            .filter(|e| e.snapshot.mode == TabMode::Private)
            .map(|e| e.snapshot.tab_id.clone())
            .collect();
        for id in &ids {
            self.close_tab(id);
        }
        ids
    }

    pub fn close_all_tabs(&mut self) -> Vec<TabId> {
        let ids: Vec<TabId> = self.tabs.keys().cloned().collect();
        self.tabs.clear();
        self.selected_tab_id = None;
        ids
    }

    pub fn select_tab(&mut self, tab_id: &str) -> Result<(), &'static str> {
        if !self.tabs.contains_key(tab_id) {
            return Err("tab_not_found");
        }
        self.selected_tab_id = Some(tab_id.to_string());
        if let Some(entry) = self.tabs.get_mut(tab_id) {
            self.lru_clock = self.lru_clock.saturating_add(1);
            entry.view_lru = self.lru_clock;
        }
        Ok(())
    }

    pub fn selected_tab_id(&self) -> Option<&str> {
        self.selected_tab_id.as_deref()
    }

    pub fn get_tab(&self, tab_id: &str) -> Option<&TabSnapshot> {
        self.tabs.get(tab_id).map(|e| &e.snapshot)
    }

    /// Synchronizes an in-memory tab's `revision` with the value committed to storage.
    ///
    /// Storage's `save_tab_snapshot` only applies `WHERE stored_revision < incoming_revision`,
    /// so after a snapshot is committed the in-memory revision must advance to that committed
    /// value. This keeps a subsequent `save_tab_snapshot_now` from issuing a stale revision
    /// while never lowering `revision` or resurrecting a closed/cleared tab.
    pub fn sync_persisted_revision(&mut self, tab_id: &str, persisted_revision: u64) -> bool {
        if let Some(entry) = self.tabs.get_mut(tab_id) {
            if entry.snapshot.mode == TabMode::Normal {
                if persisted_revision > entry.snapshot.revision {
                    entry.snapshot.revision = persisted_revision;
                }
                return true;
            }
        }
        false
    }

    pub fn snapshots(&self) -> Vec<TabSnapshot> {
        let mut list: Vec<TabSnapshot> = self
            .tabs
            .values()
            .map(|e| e.snapshot.clone())
            .collect();
        list.sort_by_key(|t| t.ordinal);
        list
    }

    pub fn normal_snapshots(&self) -> Vec<TabSnapshot> {
        self.snapshots()
            .into_iter()
            .filter(|t| t.mode == TabMode::Normal)
            .collect()
    }

    /// Allocates a fresh view_id for a tab, invalidating any previous binding for that tab.
    pub fn bind_view(&mut self, tab_id: &str) -> Result<ViewBinding, &'static str> {
        let view_id = self.next_view_id;
        self.next_view_id += 1;
        self.lru_clock = self.lru_clock.saturating_add(1);
        let Some(entry) = self.tabs.get_mut(tab_id) else {
            return Err("tab_not_found");
        };
        entry.snapshot.has_view = true;
        entry.bound_view_id = Some(view_id);
        entry.view_lru = self.lru_clock;
        entry.rounds.clear();
        entry.round_order.clear();
        Ok(ViewBinding {
            tab_id: tab_id.to_string(),
            view_id,
            nav_seq: entry.snapshot.nav_seq,
        })
    }

    pub fn unbind_view(&mut self, tab_id: &str) -> bool {
        if let Some(entry) = self.tabs.get_mut(tab_id) {
            if entry.snapshot.has_view {
                entry.bound_view_id = None;
                entry.snapshot.has_view = false;
                entry.snapshot.loading = false;
                entry.rounds.clear();
                entry.round_order.clear();
                return true;
            }
        }
        false
    }

    pub fn current_nav_seq(&self, tab_id: &str) -> Option<u64> {
        self.tabs.get(tab_id).map(|e| e.snapshot.nav_seq)
    }

    fn check_current_view(&self, binding: &ViewBinding) -> Result<(), &'static str> {
        let entry = self.tabs.get(&binding.tab_id).ok_or("tab_not_found")?;
        if !entry.snapshot.has_view || entry.bound_view_id != Some(binding.view_id) {
            return Err("stale_binding");
        }
        Ok(())
    }

    pub fn bound_view_id(&self, tab_id: &str) -> Option<ViewId> {
        self.tabs.get(tab_id).and_then(|e| e.bound_view_id)
    }

    /// Capture a safe first load before the Activity releases its view. An uncommitted
    /// URL must never enter the tab's confirmed or persisted restore state.
    pub fn initial_url_for_recreation(&self, binding: &ViewBinding) -> Option<String> {
        self.check_current_view(binding).ok()?;
        let entry = self.tabs.get(&binding.tab_id)?;
        let tab = &entry.snapshot;
        if self.selected_tab_id() != Some(binding.tab_id.as_str())
            || tab.nav_seq != binding.nav_seq
            || !tab.loading
            || !tab.confirmed_url.is_empty()
            || tab.needs_manual_retry
        {
            return None;
        }
        let round = entry.rounds.get(&binding.nav_seq)?;
        (round.commit_visible_url.is_none() && round.can_restore(tab, &round.initial_url))
            .then(|| round.initial_url.clone())
    }

    /// Starts a new main-frame navigation round on `binding.view_id` (design doc 4.1, 4.2).
    pub fn begin_navigation(
        &mut self,
        binding: &ViewBinding,
        raw_input: &str,
        engine_id: &str,
        source: InputSource,
        resolved_override_url: Option<&str>,
    ) -> Result<ViewBinding, &'static str> {
        self.check_current_view(binding)?;
        let target_url = match resolved_override_url {
            Some(u) => u.to_string(),
            None => match resolve_input(raw_input, engine_id, source) {
                NavigationTarget::Load { url, .. } | NavigationTarget::Search { url } => url,
                NavigationTarget::Noop => return Ok(binding.clone()),
                NavigationTarget::Reject { .. } => return Err("input_rejected"),
            },
        };
        if !is_valid_web_url(&target_url) {
            return Err("input_rejected");
        }
        let clean_url = target_url.trim().to_string();
        let entry = self.tabs.get_mut(&binding.tab_id).ok_or("tab_not_found")?;
        entry.snapshot.nav_seq = entry.snapshot.nav_seq.saturating_add(1);
        let seq = entry.snapshot.nav_seq;
        entry.snapshot.loading = true;
        let user_initiated = !matches!(source, InputSource::Restore | InputSource::InPage);
        if user_initiated {
            entry.snapshot.needs_manual_retry = false;
        }
        let mut known = HashSet::new();
        known.insert(clean_url.clone());
        entry.insert_round(
            seq,
            NavRound {
                nav_id: uuid::Uuid::new_v4().to_string(),
                initial_url: clean_url,
                known_urls: known,
                saw_redirect: false,
                commit_visible_url: None,
                failed: false,
                ambiguous: false,
                recorded: false,
                user_initiated,
                started_events: 0,
            },
        );
        Ok(ViewBinding {
            tab_id: binding.tab_id.clone(),
            view_id: binding.view_id,
            nav_seq: seq,
        })
    }

    /// Applies a callback. `binding.nav_seq` identifies the round the host associated this callback
    /// with; the callback is matched against THAT round's URLs (never blindly applied to latest seq).
    pub fn apply_page_event(
        &mut self,
        binding: &ViewBinding,
        event: &PageEvent,
    ) -> Result<StateDelta, &'static str> {
        self.check_current_view(binding)?;
        let entry = self.tabs.get_mut(&binding.tab_id).ok_or("tab_not_found")?;
        let mode = entry.snapshot.mode;
        let mut delta = StateDelta::default();

        match event {
            PageEvent::PageStarted { url, is_redirect } => {
                let clean = url.trim().to_string();
                if binding.nav_seq > entry.snapshot.nav_seq || !is_valid_web_url(&clean) {
                    return Ok(delta);
                }
                if !*is_redirect && binding.nav_seq == entry.snapshot.nav_seq {
                    let needs_implicit_round = match entry.rounds.get(&binding.nav_seq) {
                        None => false,
                        Some(r) => r.recorded || r.failed,
                    };
                    if needs_implicit_round {
                        entry.snapshot.nav_seq = entry.snapshot.nav_seq.saturating_add(1);
                        let seq = entry.snapshot.nav_seq;
                        let mut known = HashSet::new();
                        known.insert(clean.clone());
                        entry.insert_round(
                            seq,
                            NavRound {
                                nav_id: uuid::Uuid::new_v4().to_string(),
                                initial_url: clean,
                                known_urls: known,
                                saw_redirect: false,
                                commit_visible_url: None,
                                failed: false,
                                ambiguous: false,
                                recorded: false,
                                // Implicit loads have unproven origin: never mark user_initiated for auto-restore.
                                user_initiated: false,
                                started_events: 1,
                            },
                        );
                        entry.snapshot.loading = true;
                        delta.changed = true;
                        delta.active_nav_seq = seq;
                        return Ok(delta);
                    }
                }

                let is_current_round = binding.nav_seq == entry.snapshot.nav_seq;
                if !entry.rounds.contains_key(&binding.nav_seq) {
                    if !is_current_round {
                        return Ok(delta);
                    }
                    let mut known = HashSet::new();
                    known.insert(clean.clone());
                    entry.insert_round(
                        binding.nav_seq,
                        NavRound {
                            nav_id: uuid::Uuid::new_v4().to_string(),
                            initial_url: clean.clone(),
                            known_urls: known,
                            saw_redirect: false,
                            commit_visible_url: None,
                            failed: false,
                            ambiguous: false,
                            recorded: false,
                            user_initiated: false,
                            started_events: 0,
                        },
                    );
                }
                if let Some(round) = entry.rounds.get_mut(&binding.nav_seq) {
                    round.started_events = round.started_events.saturating_add(1);
                    if *is_redirect {
                        round.saw_redirect = true;
                        round.known_urls.insert(clean.clone());
                    } else if round.started_events == 1 && (round.initial_url == clean || round.initial_url.is_empty()) {
                        round.initial_url = clean.clone();
                        round.known_urls.insert(clean.clone());
                    } else if round.initial_url != clean {
                        // Distinct non-redirect loads in the same round: ownership ambiguous.
                        round.ambiguous = true;
                        round.saw_redirect = true;
                        round.known_urls.insert(clean.clone());
                    }
                }
                if is_current_round {
                    entry.snapshot.loading = true;
                }
            }
            PageEvent::PageCommitVisible { url } => {
                let clean = url.trim().to_string();
                if !is_valid_web_url(&clean) {
                    return Ok(delta);
                }
                if !entry.rounds.contains_key(&binding.nav_seq) {
                    if binding.nav_seq != entry.snapshot.nav_seq {
                        return Ok(delta);
                    }
                    let mut known = HashSet::new();
                    known.insert(clean.clone());
                    entry.insert_round(
                        binding.nav_seq,
                        NavRound {
                            nav_id: uuid::Uuid::new_v4().to_string(),
                            initial_url: clean.clone(),
                            known_urls: known,
                            saw_redirect: false,
                            commit_visible_url: None,
                            failed: false,
                            ambiguous: false,
                            recorded: false,
                            user_initiated: false,
                            started_events: 1,
                        },
                    );
                }
                let mut confirmed_for_current: Option<(String, Option<String>)> = None;
                if let Some(round) = entry.rounds.get_mut(&binding.nav_seq) {
                    // URL must belong to this round's navigation chain (initial URL or observed redirect).
                    let same_doc = round.initial_url.split('#').next() == clean.split('#').next();
                    if !round.known_urls.contains(&clean) && !same_doc && round.commit_visible_url.as_deref() != Some(clean.as_str()) {
                        // URL not part of this navigation chain: do not overwrite confirmed_url.
                        return Ok(delta);
                    }
                    if round.commit_visible_url.is_some() && round.commit_visible_url.as_deref() != Some(clean.as_str()) {
                        round.ambiguous = true;
                    }
                    round.commit_visible_url = Some(clean.clone());
                    if binding.nav_seq == entry.snapshot.nav_seq {
                        let restore = round.can_restore(&entry.snapshot, &clean).then(|| clean.clone());
                        confirmed_for_current = Some((clean, restore));
                    }
                }
                if let Some((c, restore)) = confirmed_for_current {
                    if entry.snapshot.confirmed_url != c || entry.snapshot.restore_url != restore {
                        entry.snapshot.confirmed_url = c;
                        entry.snapshot.restore_url = restore;
                        // New page committed: never display prior page's title on the new URL.
                        entry.snapshot.title = String::new();
                        entry.snapshot.revision = entry.snapshot.revision.saturating_add(1);
                        delta.changed = true;
                    }
                }
            }
            PageEvent::PageFinished { url } => {
                let clean = url.trim().to_string();
                if binding.nav_seq != entry.snapshot.nav_seq {
                    return Ok(delta);
                }
                entry.snapshot.loading = false;
                delta.changed = true;
                let mut maybe_visit = None;
                if let Some(round) = entry.rounds.get_mut(&binding.nav_seq) {
                    if round.commit_visible_url.is_none() {
                        round.commit_visible_url = Some(clean.clone());
                    }
                    let matches_commit = round.commit_visible_url.as_deref() == Some(clean.as_str());
                    if !matches_commit {
                        round.ambiguous = true;
                    }
                    if !round.recorded
                        && !round.failed
                        && !round.ambiguous
                        && round.known_urls.contains(&clean)
                        && matches_commit
                        && mode == TabMode::Normal
                        && is_valid_web_url(&clean)
                    {
                        round.recorded = true;
                        let can_restore = round.can_restore(&entry.snapshot, &clean);
                        maybe_visit = Some((
                            round.nav_id.clone(),
                            binding.tab_id.clone(),
                            clean,
                            can_restore,
                        ));
                    }
                }
                if let Some((nav_id, tab_id, url, can_restore)) = maybe_visit {
                    entry.snapshot.confirmed_url = url.clone();
                    entry.snapshot.restore_url = can_restore.then(|| url.clone());
                    entry.snapshot.revision = entry.snapshot.revision.saturating_add(1);
                    delta.visits.push(ConfirmedVisit {
                        nav_id,
                        tab_id,
                        url,
                        title: entry.snapshot.title.clone(),
                    });
                }
            }
            PageEvent::MainFrameHttpError { .. } | PageEvent::MainFrameError { .. } => {
                if let Some(round) = entry.rounds.get_mut(&binding.nav_seq) {
                    round.failed = true;
                    if binding.nav_seq == entry.snapshot.nav_seq {
                        entry.snapshot.loading = false;
                        delta.changed = true;
                    }
                }
            }
            PageEvent::SubresourceError { .. } => {}
            PageEvent::SslError { .. } => {
                if let Some(round) = entry.rounds.get_mut(&binding.nav_seq) {
                    round.failed = true;
                    round.recorded = true;
                }
                if binding.nav_seq == entry.snapshot.nav_seq {
                    entry.snapshot.loading = false;
                    delta.changed = true;
                    delta.toast_code = Some("ssl_error_cancelled".to_string());
                }
            }
            PageEvent::TitleChanged { title } => {
                if binding.nav_seq == entry.snapshot.nav_seq {
                    entry.snapshot.title = title.clone();
                    entry.snapshot.revision = entry.snapshot.revision.saturating_add(1);
                    delta.changed = true;
                }
            }
            PageEvent::CancelLoading => {
                if let Some(round) = entry.rounds.get_mut(&binding.nav_seq) {
                    round.recorded = true;
                    round.failed = true;
                }
                if binding.nav_seq == entry.snapshot.nav_seq {
                    entry.snapshot.loading = false;
                    delta.changed = true;
                }
            }
        }
        delta.active_nav_seq = entry.snapshot.nav_seq;
        Ok(delta)
    }

    /// Renderer crash/kill handling (design doc 4.3 + T02).
    pub fn on_renderer_gone(
        &mut self,
        binding: &ViewBinding,
        now_ms: u64,
        _reason: WebViewRendererGoneReason,
    ) -> Result<RendererGoneAction, &'static str> {
        self.check_current_view(binding)?;
        let is_selected = self.selected_tab_id.as_deref() == Some(binding.tab_id.as_str());
        let entry = self.tabs.get_mut(&binding.tab_id).ok_or("tab_not_found")?;
        entry.snapshot.has_view = false;
        entry.bound_view_id = None;
        entry.snapshot.loading = false;
        entry.rounds.clear();
        entry.round_order.clear();

        let can_auto = !entry.snapshot.needs_manual_retry
            && entry.snapshot.restore_url.as_deref().is_some_and(is_safe_auto_restore_url)
            && entry.last_auto_recovery_ms.is_none_or(|prev| now_ms.saturating_sub(prev) >= 60_000);
        // A background crash also needs this decision when the tab is next selected.
        entry.snapshot.needs_manual_retry = !can_auto && !entry.snapshot.confirmed_url.is_empty();
        if !is_selected {
            Ok(RendererGoneAction::ReturnToPlaceholder)
        } else if can_auto {
            entry.last_auto_recovery_ms = Some(now_ms);
            Ok(RendererGoneAction::AutoReloadOnce)
        } else {
            Ok(RendererGoneAction::ShowManualRetry)
        }
    }

    pub fn tab_ids_by_lru(&self, mode: TabMode) -> Vec<TabId> {
        let mut v: Vec<(&TabId, u64)> = self
            .tabs
            .values()
            .filter(|e| e.snapshot.mode == mode && e.snapshot.has_view)
            .map(|e| (&e.snapshot.tab_id, e.view_lru))
            .collect();
        v.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(b.0)));
        v.into_iter().map(|(id, _)| id.clone()).collect()
    }

    pub fn all_tab_ids_by_lru(&self) -> Vec<TabId> {
        let mut v: Vec<(&TabId, u64)> = self
            .tabs
            .values()
            .filter(|e| e.snapshot.has_view)
            .map(|e| (&e.snapshot.tab_id, e.view_lru))
            .collect();
        v.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(b.0)));
        v.into_iter().map(|(id, _)| id.clone()).collect()
    }

    pub fn evict_views(&mut self, tab_ids: &[TabId]) {
        for id in tab_ids {
            if let Some(e) = self.tabs.get_mut(id) {
                e.snapshot.has_view = false;
                e.bound_view_id = None;
                e.snapshot.loading = false;
                e.rounds.clear();
                e.round_order.clear();
            }
        }
    }

    pub fn clear_memory_snapshots(&mut self) {
        self.tabs.clear();
        self.selected_tab_id = None;
        self.lru_clock = 1;
        self.next_ordinal = 1;
    }

    pub fn existing_tab_ids(&self) -> HashSet<TabId> {
        self.tabs.keys().cloned().collect()
    }
}

fn is_valid_web_url(url: &str) -> bool {
    let Ok(u) = url::Url::parse(url) else {
        return false;
    };
    if u.scheme() != "http" && u.scheme() != "https" {
        return false;
    }
    if !u.username().is_empty() || u.password().is_some() {
        return false;
    }
    u.host_str().map(|h| !h.is_empty()).unwrap_or(false)
}
