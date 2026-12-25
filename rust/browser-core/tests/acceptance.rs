use browser_core::navigation::{
    evaluate_target, parse_navigation_fixtures, resolve_input, InputSource, NavigationTarget,
};
use browser_core::policy::{
    is_safe_auto_restore_url, select_views_to_keep, TabProtection, ViewBudget,
};
use browser_core::state::{
    PageEvent, RendererGoneAction, TabMode, TabStateMachine, ViewBinding, WebViewRendererGoneReason,
};
use std::collections::HashMap;

const FIXTURES: &str = include_str!("../../../fixtures/navigation.tsv");

#[test]
fn navigation_fixtures_all_pass() {
    let cases = parse_navigation_fixtures(FIXTURES).expect("parse fixtures");
    assert!(cases.len() >= 25, "expected >=25 fixture cases, got {}", cases.len());
    for case in &cases {
        let source = InputSource::from_tag(&case.source_tag)
            .unwrap_or_else(|| panic!("{}: bad source {}", case.case_id, case.source_tag));
        let target = resolve_input(&case.input, &case.engine_id, source);
        let (action, detail) = evaluate_target(&target);
        assert_eq!(
            action, case.expected_action,
            "case {} action mismatch for {:?}: target={target:?}",
            case.case_id, case.input
        );
        assert_eq!(
            detail, case.expected_detail,
            "case {} detail mismatch for {:?}: target={target:?}",
            case.case_id, case.input
        );
    }
}

#[test]
fn external_input_never_falls_back_to_search_or_credentials() {
    for bad in ["just words", "example.org", "https://u:p@example.org/", "javascript:x"] {
        match resolve_input(bad, "duckduckgo", InputSource::ExternalView) {
            NavigationTarget::Reject { .. } => {}
            other => panic!("external input {bad:?} must reject, got {other:?}"),
        }
    }
}

fn open_bound_tab(sm: &mut TabStateMachine, mode: TabMode) -> (String, ViewBinding) {
    let tab_id = sm.open_tab(mode);
    let binding = sm.bind_view(&tab_id).expect("bind view");
    (tab_id, binding)
}

fn complete_load(sm: &mut TabStateMachine, b0: &ViewBinding, url: &str, title: &str) -> browser_core::state::StateDelta {
    let b1 = sm
        .begin_navigation(b0, url, "duckduckgo", InputSource::AddressBar, None)
        .expect("begin nav");
    let _ = sm.apply_page_event(
        &b1,
        &PageEvent::PageStarted { url: url.to_string(), is_redirect: false },
    );
    let _ = sm
        .apply_page_event(&b1, &PageEvent::PageCommitVisible { url: url.to_string() })
        .expect("commit");
    let _ = sm.apply_page_event(&b1, &PageEvent::TitleChanged { title: title.to_string() });
    sm.apply_page_event(&b1, &PageEvent::PageFinished { url: url.to_string() })
        .expect("finish")
}

#[test]
fn recreation_reads_only_the_current_uncommitted_first_load() {
    let mut sm = TabStateMachine::new();
    let (tab, view) = open_bound_tab(&mut sm, TabMode::Normal);
    let url = "https://start.test/page";
    let old = sm.begin_navigation(&view, url, "duckduckgo", InputSource::ExternalView, None).unwrap();
    let current = sm.begin_navigation(&old, url, "duckduckgo", InputSource::ExternalView, None).unwrap();
    let before = sm.snapshots();
    assert_eq!(sm.initial_url_for_recreation(&current).as_deref(), Some(url));
    assert_eq!(sm.snapshots(), before);
    assert_eq!(sm.initial_url_for_recreation(&old), None);
    let stale = ViewBinding { view_id: current.view_id + 1, ..current.clone() };
    assert_eq!(sm.initial_url_for_recreation(&stale), None);

    sm.open_tab(TabMode::Normal);
    assert_eq!(sm.initial_url_for_recreation(&current), None);
    sm.select_tab(&tab).unwrap();
    sm.apply_page_event(&current, &PageEvent::PageStarted { url: url.into(), is_redirect: false }).unwrap();
    assert_eq!(sm.initial_url_for_recreation(&current).as_deref(), Some(url));
    sm.apply_page_event(&current, &PageEvent::PageCommitVisible { url: url.into() }).unwrap();
    assert_eq!(sm.initial_url_for_recreation(&current), None);
    let next = sm.begin_navigation(&current, url, "duckduckgo", InputSource::AddressBar, None).unwrap();
    assert_eq!(sm.initial_url_for_recreation(&next), None);
}

#[test]
fn recreation_rejects_private_unsafe_and_ambiguous_loads() {
    let mut sm = TabStateMachine::new();
    let url = "https://start.test/page";
    for (mode, source, target) in [
        (TabMode::Private, InputSource::AddressBar, url),
        (TabMode::Normal, InputSource::Restore, url),
        (TabMode::Normal, InputSource::InPage, url),
        (TabMode::Normal, InputSource::ExternalView, "http://start.test/"),
        (TabMode::Normal, InputSource::ExternalView, "https://start.test/?a=1"),
        (TabMode::Normal, InputSource::ExternalView, "https://start.test/#section"),
    ] {
        let (_, view) = open_bound_tab(&mut sm, mode);
        let binding = sm.begin_navigation(&view, target, "duckduckgo", source, None).unwrap();
        assert_eq!(sm.initial_url_for_recreation(&binding), None, "{mode:?} {source:?} {target}");
    }
    let (_, view) = open_bound_tab(&mut sm, TabMode::Normal);
    for event in [
        PageEvent::PageStarted { url: url.into(), is_redirect: true },
        PageEvent::PageStarted { url: "https://other.test/".into(), is_redirect: false },
        PageEvent::SslError { url: url.into() },
        PageEvent::CancelLoading,
    ] {
        let binding = sm.begin_navigation(&view, url, "duckduckgo", InputSource::AddressBar, None).unwrap();
        sm.apply_page_event(&binding, &event).unwrap();
        assert_eq!(sm.initial_url_for_recreation(&binding), None, "{event:?}");
    }
}

#[test]
fn closing_a_normal_tab_never_selects_a_private_page() {
    let mut sm = TabStateMachine::new();
    let first = sm.open_tab(TabMode::Normal);
    let second = sm.open_tab(TabMode::Normal);
    let private = sm.open_tab(TabMode::Private);
    sm.select_tab(&second).unwrap();
    assert!(sm.close_tab(&second));
    assert_eq!(sm.selected_tab_id(), Some(first.as_str()));
    assert!(sm.close_tab(&first));
    assert_eq!(sm.selected_tab_id(), None);
    sm.select_tab(&private).unwrap();
    assert_eq!(sm.selected_tab_id(), Some(private.as_str()));
}

#[test]
fn t07_redirect_chain_records_only_final_url_once() {
    let mut sm = TabStateMachine::new();
    let (_id, b0) = open_bound_tab(&mut sm, TabMode::Normal);
    let b1 = sm
        .begin_navigation(&b0, "https://a.test/start", "duckduckgo", InputSource::AddressBar, None)
        .unwrap();

    // Two redirects along the same round (WebView emits onPageStarted with redirect chain)
    let _ = sm.apply_page_event(&b1, &PageEvent::PageStarted { url: "https://a.test/start".into(), is_redirect: false }).unwrap();
    let _ = sm.apply_page_event(&b1, &PageEvent::PageStarted { url: "https://b.test/mid".into(), is_redirect: true }).unwrap();
    let _ = sm.apply_page_event(&b1, &PageEvent::PageStarted { url: "https://c.test/final".into(), is_redirect: true }).unwrap();
    let _ = sm.apply_page_event(&b1, &PageEvent::PageCommitVisible { url: "https://c.test/final".into() }).unwrap();
    let d = sm.apply_page_event(&b1, &PageEvent::PageFinished { url: "https://c.test/final".into() }).unwrap();
    assert_eq!(d.visits.len(), 1);
    assert_eq!(d.visits[0].url, "https://c.test/final");
    assert_eq!(d.visits[0].title, "");

    // Duplicate onPageFinished for same round must NOT record again.
    let d2 = sm.apply_page_event(&b1, &PageEvent::PageFinished { url: "https://c.test/final".into() }).unwrap();
    assert_eq!(d2.visits.len(), 0);

    // Title changes after finish update title, never confirmed_url.
    let d3 = sm.apply_page_event(&b1, &PageEvent::TitleChanged { title: "Final Page Title".into() }).unwrap();
    assert_eq!(d3.visits.len(), 0);
    let snap = sm.get_tab(&b1.tab_id).unwrap();
    assert_eq!(snap.confirmed_url, "https://c.test/final");
    assert_eq!(snap.title, "Final Page Title");
}

#[test]
fn t07_fast_a_to_b_and_stale_callbacks_do_not_pollute_history() {
    let mut sm = TabStateMachine::new();
    let (_id, b0) = open_bound_tab(&mut sm, TabMode::Normal);

    // Round 1 begins A, then caller starts round 2 B before A finishes.
    let b_a = sm.begin_navigation(&b0, "https://a.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let b_b = sm.begin_navigation(&b0, "https://b.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    assert_ne!(b_a.nav_seq, b_b.nav_seq);

    // Late callbacks from A's old nav_seq must be ignored.
    let _ = sm.apply_page_event(&b_a, &PageEvent::PageCommitVisible { url: "https://a.test/".into() }).unwrap();
    let d_late = sm.apply_page_event(&b_a, &PageEvent::PageFinished { url: "https://a.test/".into() }).unwrap();
    assert_eq!(d_late.visits.len(), 0);
    assert_eq!(sm.get_tab(&b_a.tab_id).unwrap().confirmed_url, "");

    // B completes normally.
    let d_b = complete_load(&mut sm, &b0, "https://b.test/", "B");
    // Note: b0 had seq from begin_navigation; complete_load starts a new round on b0 (view still bound).
    assert_eq!(d_b.visits.len(), 1);
    assert_eq!(d_b.visits[0].url, "https://b.test/");
    assert_ne!(sm.get_tab(&b_a.tab_id).unwrap().title, "A");

    // Two distinct non-redirect PageStarted inside one round without seq bump -> ambiguous, no visit.
    let b_c = sm.begin_navigation(&b0, "https://c.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b_c, &PageEvent::PageStarted { url: "https://c.test/".into(), is_redirect: false }).unwrap();
    let _ = sm.apply_page_event(&b_c, &PageEvent::PageStarted { url: "https://d.test/".into(), is_redirect: false }).unwrap();
    let _ = sm.apply_page_event(&b_c, &PageEvent::PageCommitVisible { url: "https://d.test/".into() }).unwrap();
    let d_amb = sm.apply_page_event(&b_c, &PageEvent::PageFinished { url: "https://d.test/".into() }).unwrap();
    assert_eq!(d_amb.visits.len(), 0, "ambiguous rapid A->B must skip visit");
}

#[test]
fn t07_subresource_404_ignored_mainframe_error_and_ssl_not_recorded() {
    let mut sm = TabStateMachine::new();
    let (_id, b0) = open_bound_tab(&mut sm, TabMode::Normal);

    let b1 = sm.begin_navigation(&b0, "https://ok.test/page", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b1, &PageEvent::PageStarted { url: "https://ok.test/page".into(), is_redirect: false }).unwrap();
    let d_sub = sm.apply_page_event(&b1, &PageEvent::SubresourceError { url: "https://ok.test/missing.png".into(), status_code: 404 }).unwrap();
    assert_eq!(d_sub.visits.len(), 0);
    let d_commit = sm.apply_page_event(&b1, &PageEvent::PageCommitVisible { url: "https://ok.test/page".into() }).unwrap();
    assert_eq!(d_commit.visits.len(), 0);
    let d_fin = sm.apply_page_event(&b1, &PageEvent::PageFinished { url: "https://ok.test/page".into() }).unwrap();
    assert_eq!(d_fin.visits.len(), 1, "subresource 404 must not block main frame visit");

    // Main frame HTTP 404 must not record.
    let b2 = sm.begin_navigation(&b0, "https://err.test/404", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b2, &PageEvent::PageStarted { url: "https://err.test/404".into(), is_redirect: false }).unwrap();
    let _ = sm.apply_page_event(&b2, &PageEvent::MainFrameHttpError { url: "https://err.test/404".into(), status_code: 404 }).unwrap();
    let d404 = sm.apply_page_event(&b2, &PageEvent::PageFinished { url: "https://err.test/404".into() }).unwrap();
    assert_eq!(d404.visits.len(), 0);

    // Main frame network error must not record.
    let b3 = sm.begin_navigation(&b0, "https://down.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b3, &PageEvent::MainFrameError { url: "https://down.test/".into(), error_code: -2 }).unwrap();
    let _ = sm.apply_page_event(&b3, &PageEvent::PageCommitVisible { url: "https://down.test/".into() }).unwrap();
    let derr = sm.apply_page_event(&b3, &PageEvent::PageFinished { url: "https://down.test/".into() }).unwrap();
    assert_eq!(derr.visits.len(), 0);

    // SSL error cancels and never records.
    let b4 = sm.begin_navigation(&b0, "https://badssl.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b4, &PageEvent::PageStarted { url: "https://badssl.test/".into(), is_redirect: false }).unwrap();
    let dssl = sm.apply_page_event(&b4, &PageEvent::SslError { url: "https://badssl.test/".into() }).unwrap();
    assert_eq!(dssl.toast_code.as_deref(), Some("ssl_error_cancelled"));
    let dssl_fin = sm.apply_page_event(&b4, &PageEvent::PageFinished { url: "https://badssl.test/".into() }).unwrap();
    assert_eq!(dssl_fin.visits.len(), 0);
}

#[test]
fn t07_private_tabs_never_emit_visits() {
    let mut sm = TabStateMachine::new();
    let (_id, b0) = open_bound_tab(&mut sm, TabMode::Private);
    let d = complete_load(&mut sm, &b0, "https://secret.test/login", "Secret");
    assert_eq!(d.visits.len(), 0);
    assert_eq!(sm.get_tab(&b0.tab_id).unwrap().restore_url, None);
}

#[test]
fn t05_view_binding_and_stale_seq_protection() {
    let mut sm = TabStateMachine::new();
    let tab_id = sm.open_tab(TabMode::Normal);
    let v1 = sm.bind_view(&tab_id).unwrap();
    let v2 = sm.bind_view(&tab_id).unwrap();
    assert_ne!(v1.view_id, v2.view_id);

    // Old view_id must be rejected even if nav_seq matches.
    assert_eq!(sm.begin_navigation(&v1, "https://x.test/", "duckduckgo", InputSource::AddressBar, None).unwrap_err(), "stale_binding");

    // Old nav_seq on current view_id cannot overwrite newer confirmed_url.
    let n1 = sm.begin_navigation(&v2, "https://new.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let old_seq_binding = ViewBinding { tab_id: tab_id.clone(), view_id: v2.view_id, nav_seq: n1.nav_seq - 1 };
    let _ = sm.apply_page_event(&old_seq_binding, &PageEvent::PageCommitVisible { url: "https://old.test/".into() }).unwrap();
    let _ = sm.apply_page_event(&old_seq_binding, &PageEvent::PageFinished { url: "https://old.test/".into() }).unwrap();
    let _ = sm.apply_page_event(&n1, &PageEvent::PageCommitVisible { url: "https://new.test/".into() }).unwrap();
    assert_eq!(sm.get_tab(&tab_id).unwrap().confirmed_url, "https://new.test/");

    // Close tab invalidates binding immediately.
    assert!(sm.close_tab(&tab_id));
    assert_eq!(sm.begin_navigation(&v2, "https://z.test/", "duckduckgo", InputSource::AddressBar, None).unwrap_err(), "tab_not_found");
    assert!(sm.apply_page_event(&v2, &PageEvent::PageFinished { url: "https://z.test/".into() }).is_err());
}

#[test]
fn t01_t02_view_budget_and_renderer_gone_rules() {
    let mut sm = TabStateMachine::new();
    let mut normal_ids = Vec::new();
    for i in 0..20 {
        let id = sm.restore_normal_tab(
            format!("tab-{i:02}"),
            i,
            0,
            Some(format!("https://t01.example.test/page{i}")),
            format!("Page {i}"),
            i == 5,
        );
        normal_ids.push(id);
    }
    // Cold restore: no view created yet, only list exists.
    assert_eq!(sm.normal_snapshots().len(), 20);
    assert!(sm.normal_snapshots().iter().all(|t| !t.has_view));
    assert_eq!(sm.selected_tab_id(), Some("tab-05"));

    // Open view for selected tab; bind_view does NOT auto-load (Kotlin decides on creation).
    let sel_binding = sm.bind_view("tab-05").unwrap();
    complete_load(&mut sm, &sel_binding, "https://t01.example.test/page5", "Page 5");

    // Renderer gone on foreground safe page: auto reload once within 60s, second crash -> manual retry.
    let act1 = sm.on_renderer_gone(&sel_binding, 1_000, WebViewRendererGoneReason::Crash).unwrap();
    assert_eq!(act1, RendererGoneAction::AutoReloadOnce);
    assert!(!sm.get_tab("tab-05").unwrap().has_view);
    assert!(!sm.get_tab("tab-05").unwrap().needs_manual_retry);

    let sel_v2 = sm.bind_view("tab-05").unwrap();
    let act2 = sm.on_renderer_gone(&sel_v2, 10_000, WebViewRendererGoneReason::Crash).unwrap();
    assert_eq!(act2, RendererGoneAction::ShowManualRetry);
    assert!(sm.get_tab("tab-05").unwrap().needs_manual_retry);

    // Rebinding alone cannot dismiss the prompt. An explicit retry allows recovery again after 60s.
    let sel_v3 = sm.bind_view("tab-05").unwrap();
    assert!(sm.get_tab("tab-05").unwrap().needs_manual_retry);
    complete_load(&mut sm, &sel_v3, "https://t01.example.test/page5", "Page 5");
    assert!(!sm.get_tab("tab-05").unwrap().needs_manual_retry);
    let act3 = sm.on_renderer_gone(&sel_v3, 70_000, WebViewRendererGoneReason::KilledBySystem).unwrap();
    assert_eq!(act3, RendererGoneAction::AutoReloadOnce);

    // Background tab renderer gone -> always returns to placeholder (no auto reload).
    sm.select_tab("tab-01").unwrap();
    let bg_view = sm.bind_view("tab-02").unwrap();
    sm.select_tab("tab-01").unwrap();
    let bg_act = sm.on_renderer_gone(&bg_view, 5_000, WebViewRendererGoneReason::Crash).unwrap();
    assert_eq!(bg_act, RendererGoneAction::ReturnToPlaceholder);
    assert!(!sm.get_tab("tab-02").unwrap().needs_manual_retry);

    // Foreground with query param -> ShowManualRetry (not safe auto-restore).
    let (unsafe_tab, view) = open_bound_tab(&mut sm, TabMode::Normal);
    let query = "https://example.test/?session=123";
    let nav = sm.begin_navigation(&view, query, "duckduckgo", InputSource::AddressBar, None).unwrap();
    sm.apply_page_event(&nav, &PageEvent::PageCommitVisible { url: query.into() }).unwrap();
    sm.apply_page_event(&nav, &PageEvent::PageFinished { url: query.into() }).unwrap();
    assert_eq!(sm.get_tab(&unsafe_tab).unwrap().confirmed_url, query);
    assert_eq!(sm.get_tab(&unsafe_tab).unwrap().restore_url, None);
    let unsafe_act = sm.on_renderer_gone(&nav, 100_000, WebViewRendererGoneReason::Crash).unwrap();
    assert_eq!(unsafe_act, RendererGoneAction::ShowManualRetry);
    let paused = sm.get_tab(&unsafe_tab).unwrap();
    assert!(paused.needs_manual_retry);
    let stored = serde_json::to_value(paused).unwrap();
    assert!(stored.get("needs_manual_retry").is_none());
    let restored: browser_core::state::TabSnapshot = serde_json::from_value(stored).unwrap();
    assert!(!restored.needs_manual_retry);

    let retry = sm.bind_view(&unsafe_tab).unwrap();
    assert!(sm.begin_navigation(&retry, "file:///", "duckduckgo", InputSource::AddressBar, None).is_err());
    assert!(sm.get_tab(&unsafe_tab).unwrap().needs_manual_retry);
    complete_load(&mut sm, &retry, query, "Query");
    assert!(!sm.get_tab(&unsafe_tab).unwrap().needs_manual_retry);
    sm.select_tab("tab-01").unwrap();
    let bg_query = sm.on_renderer_gone(&retry, 110_000, WebViewRendererGoneReason::Crash).unwrap();
    assert_eq!(bg_query, RendererGoneAction::ReturnToPlaceholder);
    sm.select_tab(&unsafe_tab).unwrap();
    assert!(sm.get_tab(&unsafe_tab).unwrap().needs_manual_retry);

    // A healthy private tab can rotate (A07), but a crashed private page waits for the user.
    let (private_id, private_view) = open_bound_tab(&mut sm, TabMode::Private);
    complete_load(&mut sm, &private_view, "https://private.test/page", "Private");
    assert!(sm.unbind_view(&private_id));
    assert!(!sm.get_tab(&private_id).unwrap().needs_manual_retry);
    let rotated = sm.bind_view(&private_id).unwrap();
    sm.on_renderer_gone(&rotated, 120_000, WebViewRendererGoneReason::Crash).unwrap();
    assert!(sm.get_tab(&private_id).unwrap().needs_manual_retry);

    let (blank_id, blank_view) = open_bound_tab(&mut sm, TabMode::Normal);
    sm.on_renderer_gone(&blank_view, 130_000, WebViewRendererGoneReason::Crash).unwrap();
    assert!(!sm.get_tab(&blank_id).unwrap().needs_manual_retry);

    // View budget policy: default max 3, low-memory max 1, protected tabs preserved.
    let candidates: Vec<String> = (0..8).map(|i| format!("c{i}")).collect();
    let decision = select_views_to_keep("c0", &candidates, ViewBudget { low_memory_device: false }, &HashMap::new());
    assert_eq!(decision.keep_tab_ids.len(), 3);
    assert_eq!(decision.evict_tab_ids.len(), 5);

    let low = select_views_to_keep("c0", &candidates, ViewBudget { low_memory_device: true }, &HashMap::new());
    assert_eq!(low.keep_tab_ids, vec!["c0".to_string()]);

    let mut prot = HashMap::new();
    prot.insert("c4".to_string(), TabProtection { uploading: true, ..Default::default() });
    let with_prot = select_views_to_keep("c0", &candidates, ViewBudget { low_memory_device: false }, &prot);
    assert!(with_prot.keep_tab_ids.contains(&"c4".to_string()));
    assert_eq!(with_prot.keep_tab_ids.len(), 4);
    assert!(with_prot.reason.contains("protected"));

    // Auto restore safety rules
    assert!(is_safe_auto_restore_url("https://example.org/path"));
    assert!(!is_safe_auto_restore_url("http://example.org/path"));
    assert!(!is_safe_auto_restore_url("https://example.org/path?q=1"));
    assert!(!is_safe_auto_restore_url("https://example.org/path#frag"));
    assert!(!is_safe_auto_restore_url("https://user:pass@example.org/"));
}

#[test]
fn round2_unredirected_auto_restore_and_strict_url_chain_ownership() {
    let mut sm = TabStateMachine::new();
    let (id, b0) = open_bound_tab(&mut sm, TabMode::Normal);

    // 1. HTTPS -> HTTP downgrade redirect: never sets restore_url, never sets confirmed_url to non-chain URL.
    let b1 = sm.begin_navigation(&b0, "https://start.test/", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b1, &PageEvent::PageStarted { url: "https://start.test/".into(), is_redirect: false }).unwrap();
    // A completely unrelated URL (old page commit arriving late with current binding) is NOT in round chain:
    let _ = sm.apply_page_event(&b1, &PageEvent::PageCommitVisible { url: "https://unrelated-old.test/".into() }).unwrap();
    assert_eq!(sm.get_tab(&id).unwrap().confirmed_url, "", "unrelated URL not in chain must not set confirmed_url");

    let _ = sm.apply_page_event(&b1, &PageEvent::PageStarted { url: "http://downgraded.test/plain".into(), is_redirect: true }).unwrap();
    let _ = sm.apply_page_event(&b1, &PageEvent::PageCommitVisible { url: "http://downgraded.test/plain".into() }).unwrap();
    assert_eq!(sm.get_tab(&id).unwrap().confirmed_url, "http://downgraded.test/plain", "legitimate HTTP redirect final commit updates confirmed_url");
    assert_eq!(sm.get_tab(&id).unwrap().restore_url, None, "HTTP URL is never auto-restored");
    let fin = sm.apply_page_event(&b1, &PageEvent::PageFinished { url: "http://downgraded.test/plain".into() }).unwrap();
    assert_eq!(fin.visits.len(), 1);
    assert_eq!(sm.get_tab(&id).unwrap().restore_url, None);

    // 2. User-initiated redirected HTTPS final URL: recorded in history, but restore_url remains None (design 4.3).
    let b2 = sm.begin_navigation(&b1, "https://short.test/abc", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b2, &PageEvent::PageStarted { url: "https://short.test/abc".into(), is_redirect: false }).unwrap();
    let _ = sm.apply_page_event(&b2, &PageEvent::PageStarted { url: "https://target.test/final".into(), is_redirect: true }).unwrap();
    let _ = sm.apply_page_event(&b2, &PageEvent::PageCommitVisible { url: "https://target.test/final".into() }).unwrap();
    assert_eq!(sm.get_tab(&id).unwrap().restore_url, None, "commit after redirect must NOT prematurely set restore_url");
    let fin2 = sm.apply_page_event(&b2, &PageEvent::PageFinished { url: "https://target.test/final".into() }).unwrap();
    assert_eq!(fin2.visits.len(), 1, "redirect final URL is still recorded in visit history");
    assert_eq!(sm.get_tab(&id).unwrap().restore_url, None, "redirected URL must NOT be auto-restored (§4.3)");
    assert_eq!(sm.get_tab(&id).unwrap().title, "", "new URL must not display previous page title");

    // 3. Title from old round does not overwrite current title after another round starts.
    let b3 = sm.begin_navigation(&b2, "https://newpage.test/x", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b2, &PageEvent::TitleChanged { title: "STALE TITLE".into() }).unwrap();
    assert_ne!(sm.get_tab(&id).unwrap().title, "STALE TITLE");
    let _ = sm.apply_page_event(&b3, &PageEvent::PageCommitVisible { url: "https://newpage.test/x".into() }).unwrap();
    let _ = sm.apply_page_event(&b3, &PageEvent::TitleChanged { title: "Fresh Title".into() }).unwrap();
    assert_eq!(sm.get_tab(&id).unwrap().title, "Fresh Title");
    assert_eq!(sm.get_tab(&id).unwrap().confirmed_url, "https://newpage.test/x");

    // 4. Safe unredirected HTTPS GET restores cleanly; query param URL does not.
    let (_id2, c0) = open_bound_tab(&mut sm, TabMode::Normal);
    let d_clean = complete_load(&mut sm, &c0, "https://clean.test/path", "Clean");
    assert_eq!(d_clean.visits.len(), 1);
    let clean_snap = sm.get_tab(&c0.tab_id).unwrap();
    assert_eq!(clean_snap.restore_url.as_deref(), Some("https://clean.test/path"));

    let b_q = sm.begin_navigation(&c0, "https://clean.test/path?token=abc", "duckduckgo", InputSource::AddressBar, None).unwrap();
    let _ = sm.apply_page_event(&b_q, &PageEvent::PageCommitVisible { url: "https://clean.test/path?token=abc".into() }).unwrap();
    assert_eq!(sm.get_tab(&c0.tab_id).unwrap().restore_url, None, "navigating to query URL must clear prior restore_url");
}


#[test]
fn round2_bundle_restore_preserves_safe_restore_and_closed_tab_rejects_late_writes() {
    let mut sm = TabStateMachine::new();
    let (id, b0) = open_bound_tab(&mut sm, TabMode::Normal);
    let _ = complete_load(&mut sm, &b0, "https://persisted.test/home", "Persisted Home");
    assert_eq!(sm.get_tab(&id).unwrap().restore_url.as_deref(), Some("https://persisted.test/home"));

    // Simulate Activity recreation Bundle restore: unbind view, bind a fresh view_id,
    // restoreState emits page_commit_visible with user_initiated=false on the same URL.
    assert!(sm.unbind_view(&b0.tab_id));
    let b_re = sm.bind_view(&b0.tab_id).unwrap();
    assert_ne!(b_re.view_id, b0.view_id);
    sm.apply_page_event(
        &b_re,
        &PageEvent::PageCommitVisible { url: "https://persisted.test/home".to_string() },
    )
    .unwrap();
    sm.apply_page_event(
        &b_re,
        &PageEvent::PageFinished { url: "https://persisted.test/home".into() },
    )
    .unwrap();
    assert_eq!(
        sm.get_tab(&id).unwrap().restore_url.as_deref(),
        Some("https://persisted.test/home"),
        "Bundle restore on the same safe URL must preserve restore_url"
    );

    // Non-gesture / programmatic in-page navigation must NOT enable silent auto-restore.
    let b_inpage = sm
        .begin_navigation(&b_re, "https://js-redirect.test/auto", "duckduckgo", InputSource::InPage, None)
        .unwrap();
    let _ = sm.apply_page_event(&b_inpage, &PageEvent::PageStarted { url: "https://js-redirect.test/auto".to_string(), is_redirect: false }).unwrap();
    let _ = sm.apply_page_event(&b_inpage, &PageEvent::PageCommitVisible { url: "https://js-redirect.test/auto".to_string() }).unwrap();
    let fin = sm.apply_page_event(&b_inpage, &PageEvent::PageFinished { url: "https://js-redirect.test/auto".to_string() }).unwrap();
    assert_eq!(sm.get_tab(&id).unwrap().restore_url, None, "in_page source must not auto-restore");
    assert_eq!(fin.visits.len(), 1, "completed in_page navigation is still recorded once");

    // Closed tab must reject all subsequent late callbacks (never writes to database).
    assert!(sm.close_tab(&id));
    let stale_result = sm.apply_page_event(
        &b_inpage,
        &PageEvent::PageFinished { url: "https://js-redirect.test/auto".to_string() },
    );
    assert_eq!(stale_result.unwrap_err(), "tab_not_found", "closed tab callbacks must be rejected by core");
}
