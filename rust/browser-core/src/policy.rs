use url::Url;

/// Prototype automatic restore scope (design doc section 4.3):
/// - HTTPS GET only, no query, no fragment
/// - only explicitly confirmed safe web navigations (callers filter method/reload flags)
pub fn is_safe_auto_restore_url(raw_url: &str) -> bool {
    let Ok(url) = Url::parse(raw_url) else {
        return false;
    };
    if url.scheme() != "https" {
        return false;
    }
    if !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    if url.query().is_some() || url.fragment().is_some() {
        return false;
    }
    true
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RestoreSafety {
    AutoRestoreSafe,
    RequiresManualReopen,
    BlankPlaceholder,
}

impl RestoreSafety {
    pub fn code(self) -> u8 {
        match self {
            Self::AutoRestoreSafe => 0,
            Self::RequiresManualReopen => 1,
            Self::BlankPlaceholder => 2,
        }
    }
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct TabProtection {
    pub uploading: bool,
    pub playing_media: bool,
    pub pending_authorization: bool,
}

impl TabProtection {
    pub fn any(self) -> bool {
        self.uploading || self.playing_media || self.pending_authorization
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ViewBudget {
    pub low_memory_device: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ViewBudgetDecision {
    pub keep_tab_ids: Vec<String>,
    pub evict_tab_ids: Vec<String>,
    pub reason: String,
}

/// Keep selected tab plus most-recently-used background tabs up to budget:
/// default 1 foreground + 2 background (max 3); low-memory device 1 total.
/// Protected tabs (uploading/media/pending auth) are never evicted, recorded in `reason`.
pub fn select_views_to_keep(
    selected_tab_id: &str,
    candidate_tab_ids_by_recency: &[String],
    budget: ViewBudget,
    protected: &std::collections::HashMap<String, TabProtection>,
) -> ViewBudgetDecision {
    let max_total = if budget.low_memory_device { 1 } else { 3 };
    let mut keep = Vec::new();
    let mut evict = Vec::new();
    let mut protected_extra = Vec::new();

    if candidate_tab_ids_by_recency.iter().any(|t| t == selected_tab_id) {
        keep.push(selected_tab_id.to_string());
    }

    for tid in candidate_tab_ids_by_recency {
        if tid == selected_tab_id {
            continue;
        }
        let is_protected = protected.get(tid).map(|p| p.any()).unwrap_or(false);
        if keep.len() < max_total || is_protected {
            if keep.len() >= max_total && is_protected {
                protected_extra.push(tid.clone());
            }
            keep.push(tid.clone());
        } else {
            evict.push(tid.clone());
        }
    }

    let reason = if protected_extra.is_empty() {
        format!("budget={max_total}")
    } else {
        format!(
            "budget={max_total} exceeded by {} protected tab(s)",
            protected_extra.len()
        )
    };

    ViewBudgetDecision {
        keep_tab_ids: keep,
        evict_tab_ids: evict,
        reason,
    }
}
