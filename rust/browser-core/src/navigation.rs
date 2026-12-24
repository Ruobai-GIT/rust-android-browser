use serde::{Deserialize, Serialize};
use url::Url;

pub const DEFAULT_ENGINE_ID: &str = "duckduckgo";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum InputSource {
    AddressBar,
    Bookmark,
    Restore,
    ExternalView,
    InPage,
}

impl InputSource {
    pub fn from_tag(tag: &str) -> Option<Self> {
        match tag {
            "address_bar" => Some(Self::AddressBar),
            "bookmark" => Some(Self::Bookmark),
            "restore" => Some(Self::Restore),
            "external_view" => Some(Self::ExternalView),
            "in_page" => Some(Self::InPage),
            _ => None,
        }
    }

    pub fn is_external(self) -> bool {
        matches!(self, Self::ExternalView)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SearchEngine {
    DuckDuckGo,
    Google,
    Bing,
}

impl SearchEngine {
    pub fn from_id(id: &str) -> Self {
        match id.trim().to_ascii_lowercase().as_str() {
            "google" => Self::Google,
            "bing" => Self::Bing,
            _ => Self::DuckDuckGo,
        }
    }

    pub fn search_url(self, query: &str) -> String {
        // Percent-encode spaces as %20 (not '+') for deterministic cross-language fixtures (RFC 3986).
        let encoded: String = query
            .as_bytes()
            .iter()
            .map(|b| match b {
                b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                    (*b as char).to_string()
                }
                other => format!("%{:02X}", other),
            })
            .collect();
        let base = match self {
            Self::DuckDuckGo => "https://duckduckgo.com/?q=",
            Self::Google => "https://www.google.com/search?q=",
            Self::Bing => "https://www.bing.com/search?q=",
        };
        format!("{base}{encoded}")
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum RejectReason {
    ControlCharacters,
    EmbeddedCredentials,
    UnsupportedScheme(String),
    InvalidUrl,
    InvalidPort,
    NotWebUrl,
}

impl RejectReason {
    pub fn code(&self) -> &'static str {
        match self {
            Self::ControlCharacters => "control_characters",
            Self::EmbeddedCredentials => "embedded_credentials",
            Self::UnsupportedScheme(_) => "unsupported_scheme",
            Self::InvalidUrl => "invalid_url",
            Self::InvalidPort => "invalid_port",
            Self::NotWebUrl => "not_web_url",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum NavigationTarget {
    Load { url: String, is_http: bool },
    Search { url: String },
    Noop,
    Reject { reason: RejectReason },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum NavigationAction {
    Load,
    Search,
    Noop,
    Reject,
}

impl NavigationTarget {
    pub fn action(&self) -> NavigationAction {
        match self {
            Self::Load { .. } => NavigationAction::Load,
            Self::Search { .. } => NavigationAction::Search,
            Self::Noop => NavigationAction::Noop,
            Self::Reject { .. } => NavigationAction::Reject,
        }
    }
}

pub fn reject_reason_str(target: &NavigationTarget) -> &'static str {
    match target {
        NavigationTarget::Reject { reason } => reason.code(),
        _ => "",
    }
}

fn has_explicit_scheme_prefix(text: &str) -> Option<&str> {
    let bytes = text.as_bytes();
    if bytes.is_empty() || !bytes[0].is_ascii_alphabetic() {
        return None;
    }
    let colon_idx = text.find(':')?;
    let scheme = &text[..colon_idx];
    if !scheme.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.')) {
        return None;
    }
    // Disambiguate host:port ("localhost:8080/status", "example.org:8443/a") from "scheme:...".
    let after_colon = &text[colon_idx + 1..];
    let digits = after_colon.bytes().take_while(|b| b.is_ascii_digit()).count();
    if digits > 0 {
        let tail = &after_colon[digits..];
        let port_is_complete = tail.is_empty() || tail.starts_with(['/', '?', '#']);
        let is_localhost_or_domain = scheme.eq_ignore_ascii_case("localhost") || scheme.contains('.');
        if port_is_complete && is_localhost_or_domain {
            return None;
        }
    }
    Some(scheme)
}

fn has_invalid_port_syntax(authority: &str) -> bool {
    let host_part = match authority.rfind('@') {
        Some(at) => &authority[at + 1..],
        None => authority,
    };
    let after_host = if host_part.starts_with('[') {
        match host_part.find(']') {
            Some(close) => &host_part[close + 1..],
            None => return true,
        }
    } else if let Some(idx) = host_part.find(':') {
        if host_part[idx + 1..].contains(':') {
            return true; // multiple colons without brackets is invalid
        }
        &host_part[idx..]
    } else {
        return false;
    };
    if after_host.is_empty() {
        return false;
    }
    if !after_host.starts_with(':') {
        return true;
    }
    let port_str = &after_host[1..];
    if port_str.is_empty() {
        return true;
    }
    if !port_str.bytes().all(|b| b.is_ascii_digit()) {
        return true;
    }
    !matches!(port_str.parse::<u32>(), Ok(p) if p <= 65535)
}

pub fn resolve_input(raw_text: &str, engine_id: &str, source: InputSource) -> NavigationTarget {
    let text = raw_text.trim();
    if text.is_empty() {
        return NavigationTarget::Noop;
    }

    if text.chars().any(|c| c.is_control()) {
        return NavigationTarget::Reject {
            reason: RejectReason::ControlCharacters,
        };
    }

    if let Some(scheme) = has_explicit_scheme_prefix(text) {
        let scheme_lc = scheme.to_ascii_lowercase();
        if scheme_lc != "http" && scheme_lc != "https" {
            return NavigationTarget::Reject {
                reason: RejectReason::UnsupportedScheme(scheme_lc),
            };
        }
        return parse_http_url(text, true);
    }

    // Host with optional port / path: user@host is credentials, never search.
    if looks_like_host_candidate(text) {
        if text.split(['/', '?', '#']).next().unwrap_or("").contains('@') {
            return NavigationTarget::Reject {
                reason: RejectReason::EmbeddedCredentials,
            };
        }
        let authority = text.split(['/', '?', '#']).next().unwrap_or("");
        if has_invalid_port_syntax(authority) {
            return NavigationTarget::Reject {
                reason: RejectReason::InvalidUrl,
            };
        }
    }

    if source.is_external() {
        return NavigationTarget::Reject {
            reason: RejectReason::NotWebUrl,
        };
    }

    if looks_like_domain_or_host(text) {
        let https_candidate = format!("https://{text}");
        match parse_http_url(&https_candidate, false) {
            t @ NavigationTarget::Load { .. } => return t,
            NavigationTarget::Reject {
                reason: RejectReason::EmbeddedCredentials,
            } => {
                return NavigationTarget::Reject {
                    reason: RejectReason::EmbeddedCredentials,
                }
            }
            _ => {}
        }
    }

    NavigationTarget::Search {
        url: SearchEngine::from_id(engine_id).search_url(text),
    }
}

fn parse_http_url(text: &str, _strict_explicit_scheme: bool) -> NavigationTarget {
    let after_scheme = text
        .split_once("://")
        .map(|(_, rest)| rest)
        .unwrap_or_else(|| text.split_once(':').map(|(_, r)| r).unwrap_or(""));
    let authority = after_scheme.split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') {
        return NavigationTarget::Reject {
            reason: RejectReason::EmbeddedCredentials,
        };
    }
    if has_invalid_port_syntax(authority) {
        return NavigationTarget::Reject {
            reason: RejectReason::InvalidUrl,
        };
    }
    match Url::parse(text) {
        Ok(parsed) => {
            let scheme = parsed.scheme();
            if scheme != "http" && scheme != "https" {
                return NavigationTarget::Reject {
                    reason: RejectReason::UnsupportedScheme(scheme.to_string()),
                };
            }
            if !parsed.username().is_empty() || parsed.password().is_some() {
                return NavigationTarget::Reject {
                    reason: RejectReason::EmbeddedCredentials,
                };
            }
            if parsed.host_str().map(str::is_empty).unwrap_or(true) {
                return NavigationTarget::Reject {
                    reason: RejectReason::InvalidUrl,
                };
            }
            let url = parsed.to_string();
            let is_http = scheme == "http";
            NavigationTarget::Load { url, is_http }
        }
        Err(_) => NavigationTarget::Reject {
            reason: RejectReason::InvalidUrl,
        },
    }
}

fn looks_like_host_candidate(text: &str) -> bool {
    if text.chars().any(char::is_whitespace) {
        return false;
    }
    let authority = text.split(['/', '?', '#']).next().unwrap_or("");
    authority.contains('.') || authority.to_ascii_lowercase().starts_with("localhost") || text.starts_with('[')
}

fn looks_like_domain_or_host(text: &str) -> bool {
    if text.is_empty() || text.chars().any(char::is_whitespace) {
        return false;
    }
    let authority = text.split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') {
        // Reject credentials up front in host-looking strings, else never silently drop them.
        return true;
    }
    let host_only = if authority.starts_with('[') {
        match authority.find(']') {
            Some(close) => &authority[..=close],
            None => return false,
        }
    } else {
        authority.split(':').next().unwrap_or("")
    };
    if host_only.is_empty() {
        return false;
    }
    if host_only.eq_ignore_ascii_case("localhost") {
        return true;
    }
    if host_only.starts_with('[') {
        return host_only[1..host_only.len() - 1].parse::<std::net::Ipv6Addr>().is_ok();
    }
    if host_only.parse::<std::net::Ipv4Addr>().is_ok() {
        return true;
    }
    if !host_only.contains('.') || !host_only.is_ascii() {
        return false;
    }
    let labels: Vec<&str> = host_only.split('.').collect();
    if labels.iter().any(|l| l.is_empty()) {
        return false;
    }
    if !labels.iter().all(|l| l.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')) {
        return false;
    }
    let tld = labels.last().copied().unwrap_or("");
    (tld.len() >= 2 && tld.bytes().all(|b| b.is_ascii_alphabetic()))
        || (tld.starts_with("xn--") && tld.len() >= 5)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FixtureCase {
    pub case_id: String,
    pub source_tag: String,
    pub engine_id: String,
    pub input: String,
    pub expected_action: String,
    pub expected_detail: String,
}

pub fn parse_navigation_fixtures(tsv: &str) -> Result<Vec<FixtureCase>, String> {
    let mut out = Vec::new();
    for (idx, raw_line) in tsv.lines().enumerate() {
        let line = raw_line.trim_end_matches('\r');
        if line.trim().is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() != 6 {
            return Err(format!(
                "fixture line {} has {} columns, expected 6",
                idx + 1,
                cols.len()
            ));
        }
        out.push(FixtureCase {
            case_id: cols[0].to_string(),
            source_tag: cols[1].to_string(),
            engine_id: cols[2].to_string(),
            input: unescape_fixture_field(cols[3]),
            expected_action: cols[4].to_string(),
            expected_detail: cols[5].to_string(),
        });
    }
    Ok(out)
}

fn unescape_fixture_field(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(c) = chars.next() {
        if c == '\\' {
            match chars.next() {
                Some('n') => out.push('\n'),
                Some('t') => out.push('\t'),
                Some('\\') => out.push('\\'),
                Some(other) => {
                    out.push('\\');
                    out.push(other);
                }
                None => out.push('\\'),
            }
        } else {
            out.push(c);
        }
    }
    out
}

pub fn evaluate_target(target: &NavigationTarget) -> (String, String) {
    match target {
        NavigationTarget::Load { url, .. } => ("load".to_string(), url.clone()),
        NavigationTarget::Search { url } => ("search".to_string(), url.clone()),
        NavigationTarget::Noop => ("noop".to_string(), "-".to_string()),
        NavigationTarget::Reject { reason } => {
            ("reject".to_string(), reason.code().to_string())
        }
    }
}
