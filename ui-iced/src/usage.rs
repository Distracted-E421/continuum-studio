//! Usage tab: how much of each AI subscription is spent.
//!
//! The numbers come from the usage dashboard service (`corix/tools/usage-dash`, port 8777),
//! whose `GET /api/snapshot` is already the merged, verified picture of Cursor, z.ai, Gemini
//! and the live context window. This module does not recompute anything: it reads that one
//! JSON document, turns it into a flat list of meters, and draws them. Staying native (rather
//! than embedding the dashboard page) means it works without a web view, scrolls with the rest
//! of the app, and keeps showing the last good numbers, clearly marked stale, when the service
//! is unreachable.
//!
//! Parsing is deliberately tolerant: every field is optional, because the dashboard omits a
//! provider's block when its collector has nothing, and a missing block must read as "no
//! data", never as a crash or as zero usage.

use iced::widget::{column, container, progress_bar, row, scrollable, text, Space};
use iced::{Alignment, Color, Element, Length, Task};
use serde_json::Value;

/// Where the usage dashboard listens. `CONTINUUM_USAGE_URL` overrides it.
pub fn base_url() -> String {
    std::env::var("CONTINUUM_USAGE_URL").unwrap_or_else(|_| "http://127.0.0.1:8777".to_string())
}

/// One bar on screen.
#[derive(Debug, Clone, PartialEq)]
pub struct Meter {
    pub group: String,
    pub label: String,
    /// 0..=100, clamped. Meters without a verified cap are not created at all.
    pub percent: f64,
    /// "158 / 1000 requests", "22,280 / 60,000 credits"...
    pub detail: String,
    /// When it resets, in the dashboard's own words, if it says.
    pub resets: Option<String>,
    /// The collector has not refreshed this block recently; the number may be old.
    pub stale: bool,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct UsageView {
    pub meters: Vec<Meter>,
    /// The agent session currently filling its context window, if one is known.
    pub context: Option<(String, f64)>,
    /// Dashboard clock at the time of the snapshot (informational).
    pub server_time: Option<String>,
}

fn num(v: &Value, key: &str) -> Option<f64> {
    v.get(key).and_then(Value::as_f64)
}

fn string(v: &Value, key: &str) -> Option<String> {
    v.get(key)
        .and_then(Value::as_str)
        .map(str::to_string)
        .filter(|s| !s.is_empty())
}

/// `22280` -> `"22,280"`.
pub fn thousands(n: f64) -> String {
    let s = format!("{}", n.round() as i64);
    let (sign, digits) = match s.strip_prefix('-') {
        Some(d) => ("-", d),
        None => ("", s.as_str()),
    };
    let mut out = String::new();
    for (i, c) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(c);
    }
    format!("{sign}{out}")
}

fn pct(used: f64, cap: f64) -> f64 {
    if cap <= 0.0 {
        0.0
    } else {
        (used / cap * 100.0).clamp(0.0, 100.0)
    }
}

/// Turn the dashboard's snapshot document into meters. Pure, so it is unit-tested against a
/// payload captured from the live service.
pub fn parse_snapshot(body: &str) -> Result<UsageView, String> {
    let root: Value = serde_json::from_str(body).map_err(|e| format!("not JSON: {e}"))?;
    if !root.is_object() {
        return Err("unexpected reply (not an object)".to_string());
    }
    let mut out = UsageView {
        server_time: string(&root, "server_time"),
        ..Default::default()
    };

    // Cursor: used / limit, with a cycle reset date.
    if let Some(c) = root.get("cursor") {
        if let (Some(used), Some(limit)) = (num(c, "used"), num(c, "limit")) {
            let status_stale = root
                .get("cursor_status")
                .and_then(|s| s.get("state"))
                .and_then(Value::as_str)
                .map(|s| s != "ok")
                .unwrap_or(false);
            out.meters.push(Meter {
                group: "Cursor".into(),
                label: "Requests this cycle".into(),
                percent: pct(used, limit),
                detail: format!("{} / {} requests", thousands(used), thousands(limit)),
                resets: string(c, "resets_at").map(|r| r.chars().take(10).collect()),
                stale: status_stale,
            });
        }
    }

    // z.ai: the live block is fresher than the provider list's windows, so prefer it.
    if let Some(z) = root.get("zai") {
        let ok = z.get("ok").and_then(Value::as_bool).unwrap_or(true);
        for (key, label) in [("five_hour", "5 hour window"), ("weekly", "Weekly")] {
            if let Some(w) = z.get(key) {
                if let (Some(used), Some(cap)) = (num(w, "used"), num(w, "cap")) {
                    out.meters.push(Meter {
                        group: "z.ai (GLM)".into(),
                        label: label.into(),
                        percent: pct(used, cap),
                        detail: format!("{} / {} credits", thousands(used), thousands(cap)),
                        resets: string(w, "resets"),
                        stale: !ok,
                    });
                }
            }
        }
    }

    // Everything else in the provider list that has measured windows (Gemini today). Cursor
    // and z.ai are skipped here: they are drawn above from their fresher blocks.
    if let Some(list) = root
        .get("providers")
        .and_then(|p| p.get("list"))
        .and_then(Value::as_array)
    {
        for p in list {
            let name = string(p, "provider").unwrap_or_default();
            if name == "cursor" || name == "zai" {
                continue;
            }
            let stale = p.get("stale").and_then(Value::as_bool).unwrap_or(false);
            let Some(windows) = p.get("windows").and_then(Value::as_array) else {
                continue;
            };
            for w in windows {
                let measured = w.get("measured").and_then(Value::as_bool).unwrap_or(false);
                // The tracker judges each window by its own reading time; a provider can look
                // fresh overall while one window is days old.
                let w_stale = stale || w.get("stale").and_then(Value::as_bool).unwrap_or(false);
                let (Some(used), Some(cap)) = (num(w, "used"), num(w, "cap")) else {
                    continue;
                };
                if !measured {
                    continue;
                }
                let unit = string(w, "unit").unwrap_or_default();
                let detail = if unit == "percent" {
                    format!("{}%", thousands(used))
                } else {
                    format!("{} / {} {}", thousands(used), thousands(cap), unit)
                };
                let mut group = name.clone();
                if let Some(first) = group.get(0..1) {
                    group = format!("{}{}", first.to_uppercase(), &group[1..]);
                }
                out.meters.push(Meter {
                    group,
                    label: string(w, "label").unwrap_or_else(|| "window".into()),
                    percent: pct(used, cap),
                    detail,
                    resets: string(w, "resets_at"),
                    stale: w_stale,
                });
            }
        }
    }

    if let Some(c) = root.get("context") {
        if let (Some(name), Some(p)) = (string(c, "name"), num(c, "percent")) {
            out.context = Some((name, p.clamp(0.0, 100.0)));
        }
    }
    Ok(out)
}

/// Green below 70, amber below 90, red above: the colour is the only thing a glance needs.
pub fn severity(percent: f64) -> Color {
    if percent >= 90.0 {
        Color::from_rgb(0.86, 0.26, 0.26)
    } else if percent >= 70.0 {
        Color::from_rgb(0.95, 0.66, 0.0)
    } else {
        Color::from_rgb(0.18, 0.62, 0.31)
    }
}

// ---------------------------------------------------------------------------------------------
// state, messages, update
// ---------------------------------------------------------------------------------------------

#[derive(Debug, Clone, Default)]
pub struct UsageUi {
    /// Last good snapshot. Kept on failure so a blip does not blank the screen.
    pub view: Option<UsageView>,
    pub error: Option<String>,
    pub loading: bool,
}

#[derive(Debug, Clone)]
pub enum UsageMsg {
    Refresh,
    Loaded(Result<UsageView, String>),
}

async fn fetch() -> Result<UsageView, String> {
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(8))
        .build()
        .map_err(|e| e.to_string())?;
    let url = format!("{}/api/snapshot", base_url());
    let resp = client
        .get(&url)
        .send()
        .await
        .map_err(|e| format!("cannot reach the usage dashboard at {url}: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("usage dashboard answered {}", resp.status()));
    }
    let body = resp.text().await.map_err(|e| e.to_string())?;
    parse_snapshot(&body)
}

pub fn refresh() -> Task<UsageMsg> {
    Task::perform(fetch(), UsageMsg::Loaded)
}

pub fn update(ui: &mut UsageUi, msg: UsageMsg) -> Task<UsageMsg> {
    match msg {
        UsageMsg::Refresh => {
            if ui.loading {
                return Task::none();
            }
            ui.loading = true;
            refresh()
        }
        UsageMsg::Loaded(Ok(v)) => {
            ui.loading = false;
            ui.error = None;
            ui.view = Some(v);
            Task::none()
        }
        UsageMsg::Loaded(Err(e)) => {
            ui.loading = false;
            ui.error = Some(e);
            Task::none()
        }
    }
}

// ---------------------------------------------------------------------------------------------
// view
// ---------------------------------------------------------------------------------------------

fn meter_row<'a>(m: &Meter, dim: bool) -> Element<'a, UsageMsg> {
    let color = severity(m.percent);
    let shade = move |c: Color| if dim { Color { a: 0.45, ..c } } else { c };
    let bar = progress_bar(0.0..=100.0, m.percent as f32)
        .girth(10)
        .style(move |_theme| progress_bar::Style {
            background: iced::Background::Color(Color::from_rgb(0.2, 0.2, 0.22)),
            bar: iced::Background::Color(shade(color)),
            border: iced::Border {
                radius: 5.0.into(),
                ..Default::default()
            },
        });

    let mut right = format!("{:.0}%", m.percent);
    if m.stale {
        right.push_str("  (stale)");
    }
    let mut lines = column![
        row![
            text(m.label.clone()).size(13),
            Space::new().width(Length::Fill),
            text(right).size(13).color(shade(color)),
        ]
        .align_y(Alignment::Center),
        bar,
    ]
    .spacing(4);

    let mut sub = m.detail.clone();
    if let Some(r) = &m.resets {
        sub.push_str(&format!("  ·  resets {r}"));
    }
    lines = lines.push(text(sub).size(11).color(Color::from_rgb(0.55, 0.55, 0.6)));
    lines.into()
}

pub fn view(ui: &UsageUi) -> Element<'_, UsageMsg> {
    let mut body = column![row![
        text("AI usage").size(22),
        Space::new().width(Length::Fill),
        text(if ui.loading { "refreshing…" } else { "" })
            .size(11)
            .color(Color::from_rgb(0.55, 0.55, 0.6)),
    ]
    .align_y(Alignment::Center)]
    .spacing(14);

    // A failure never hides the last numbers; it explains why they might be old.
    let degraded = ui.error.is_some();
    if let Some(e) = &ui.error {
        body = body.push(
            text(format!("Showing the last known numbers. {e}"))
                .size(12)
                .color(Color::from_rgb(0.95, 0.66, 0.0)),
        );
    }

    match &ui.view {
        None if ui.error.is_none() => {
            body = body.push(text("Loading usage…").size(13));
        }
        None => {}
        Some(v) if v.meters.is_empty() => {
            body = body.push(text("The dashboard has no usage data yet.").size(13));
        }
        Some(v) => {
            let mut current_group = String::new();
            for m in &v.meters {
                if m.group != current_group {
                    current_group = m.group.clone();
                    body = body.push(Space::new().height(4));
                    body = body.push(text(current_group.clone()).size(15));
                }
                body = body.push(meter_row(m, degraded));
            }
            if let Some((name, p)) = &v.context {
                body = body.push(Space::new().height(4));
                body = body.push(text("Context window").size(15));
                body = body.push(meter_row(
                    &Meter {
                        group: "Context".into(),
                        label: name.clone(),
                        percent: *p,
                        detail: "of the active agent session's context".into(),
                        resets: None,
                        stale: false,
                    },
                    degraded,
                ));
            }
        }
    }

    scrollable(container(body.max_width(640)).padding(4))
        .width(Length::Fill)
        .into()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Shape captured from the live dashboard (`curl localhost:8777/api/snapshot`,
    /// 2026-12-15), with the large `gpu` block removed because this tab does not read it.
    const LIVE: &str = r#"{"context":{"name":"Lucidix Zig system rewrite","ok":true,"percent":80.07300000000001,"session":"4d4cb0a0","updated_ms":1797381778739.0},"cursor":{"captured_at":"2026-12-16T01:44:42.599311Z","events":[],"limit":1000,"resets_at":"2027-01-12T00:00:00Z","used":158},"cursor_status":{"at":"2026-12-16T01:44:42.601072Z","state":"ok"},"host":{"hostname":"Obsidian","load":[5.6,4.69,3.93],"mem":{"total_mb":32004,"used_pct":43.2}},"providers":{"list":[{"provider":"cursor","stale":false,"windows":[]},{"provider":"easyvoice","stale":true,"windows":[]},{"provider":"gemini","stale":false,"windows":[{"cap":100,"label":"current","limit_verified":true,"measured":true,"resets_at":"21:00 daily","unit":"percent","used":0},{"cap":100,"label":"weekly","limit_verified":true,"measured":true,"resets_at":"2026-12-01T11:00:00-06:00","unit":"percent","used":3}]},{"provider":"zai","stale":false,"windows":[{"cap":12000,"label":"5h","measured":true,"resets_at":"rolling","unit":"credits","used":0},{"cap":60000,"label":"weekly","measured":true,"resets_at":"2026-12-01T00:55:00Z","unit":"credits","used":22280}]}],"ok":true},"rev":1578,"server_time":"2026-12-16T01:52:36.268832Z","zai":{"captured_at":"2026-12-16T01:44:12.936410Z","five_hour":{"cap":12000,"percent":1,"resets":"14:00","used":150},"ok":true,"reset_quota_unused":4,"weekly":{"cap":60000,"percent":1,"resets":"2026-12-22 00:55","used":662}}}"#;

    fn find<'a>(v: &'a UsageView, group: &str, label: &str) -> &'a Meter {
        v.meters
            .iter()
            .find(|m| m.group == group && m.label == label)
            .unwrap_or_else(|| panic!("no meter {group}/{label} in {:?}", v.meters))
    }

    #[test]
    fn a_real_snapshot_yields_every_meter_the_tab_shows() {
        let v = parse_snapshot(LIVE).unwrap();
        let c = find(&v, "Cursor", "Requests this cycle");
        assert_eq!(c.detail, "158 / 1,000 requests");
        assert!((c.percent - 15.8).abs() < 1e-9);
        assert_eq!(c.resets.as_deref(), Some("2027-01-12"));
        assert!(!c.stale);

        let five = find(&v, "z.ai (GLM)", "5 hour window");
        assert_eq!(five.detail, "150 / 12,000 credits");
        let week = find(&v, "z.ai (GLM)", "Weekly");
        assert_eq!(week.detail, "662 / 60,000 credits");

        let g = find(&v, "Gemini", "weekly");
        assert_eq!(g.detail, "3%");
        let (name, p) = v.context.clone().unwrap();
        assert_eq!(name, "Lucidix Zig system rewrite");
        assert!((p - 80.073).abs() < 0.01);
    }

    #[test]
    fn z_ai_is_taken_from_the_live_block_not_the_stale_provider_window() {
        // The provider list carries 22,280 weekly credits (an old collector value); the live
        // block says 662. Showing both would present two different truths for one quota.
        let v = parse_snapshot(LIVE).unwrap();
        let zai: Vec<_> = v.meters.iter().filter(|m| m.group.starts_with("z.ai")).collect();
        assert_eq!(zai.len(), 2, "exactly one pair of z.ai meters: {zai:?}");
        assert!(zai.iter().all(|m| !m.detail.contains("22,280")));
        assert!(!v.meters.iter().any(|m| m.group == "Zai"));
    }

    #[test]
    fn a_missing_block_means_no_meter_not_zero_usage() {
        let v = parse_snapshot(r#"{"server_time":"t"}"#).unwrap();
        assert!(v.meters.is_empty());
        assert!(v.context.is_none());
        let only_cursor = parse_snapshot(r#"{"cursor":{"used":5,"limit":1000}}"#).unwrap();
        assert_eq!(only_cursor.meters.len(), 1);
    }

    #[test]
    fn cursor_is_marked_stale_when_its_collector_is_not_ok() {
        let v = parse_snapshot(
            r#"{"cursor":{"used":5,"limit":10},"cursor_status":{"state":"error"}}"#,
        )
        .unwrap();
        assert!(v.meters[0].stale);
    }

    #[test]
    fn a_window_the_tracker_calls_stale_is_marked_even_if_its_provider_is_fresh() {
        let v = parse_snapshot(
            r#"{"providers":{"list":[{"provider":"gemini","stale":false,"windows":[
              {"label":"weekly","measured":true,"used":3,"cap":100,"unit":"percent","stale":true},
              {"label":"current","measured":true,"used":0,"cap":100,"unit":"percent","stale":false}]}]}}"#,
        )
        .unwrap();
        assert!(find(&v, "Gemini", "weekly").stale);
        assert!(!find(&v, "Gemini", "current").stale);
    }

    #[test]
    fn z_ai_not_ok_marks_both_meters_stale() {
        let v = parse_snapshot(
            r#"{"zai":{"ok":false,"five_hour":{"used":1,"cap":10},"weekly":{"used":2,"cap":20}}}"#,
        )
        .unwrap();
        assert_eq!(v.meters.len(), 2);
        assert!(v.meters.iter().all(|m| m.stale));
    }

    #[test]
    fn percent_is_clamped_and_a_zero_cap_does_not_divide() {
        assert_eq!(pct(5.0, 0.0), 0.0);
        assert_eq!(pct(500.0, 100.0), 100.0);
        assert_eq!(pct(-3.0, 100.0), 0.0);
    }

    #[test]
    fn garbage_is_an_error_not_an_empty_success() {
        assert!(parse_snapshot("<html>502</html>").is_err());
        assert!(parse_snapshot("[1,2]").is_err());
    }

    #[test]
    fn thousands_separators() {
        assert_eq!(thousands(0.0), "0");
        assert_eq!(thousands(999.0), "999");
        assert_eq!(thousands(1000.0), "1,000");
        assert_eq!(thousands(22280.0), "22,280");
        assert_eq!(thousands(1234567.0), "1,234,567");
    }

    #[test]
    fn severity_thresholds() {
        assert_eq!(severity(10.0), severity(69.9));
        assert_ne!(severity(69.9), severity(70.0));
        assert_ne!(severity(89.9), severity(90.0));
    }

    #[test]
    fn a_failed_refresh_keeps_the_last_good_numbers() {
        let mut ui = UsageUi::default();
        let _ = update(&mut ui, UsageMsg::Loaded(Ok(parse_snapshot(LIVE).unwrap())));
        let _ = update(&mut ui, UsageMsg::Loaded(Err("down".into())));
        assert!(ui.view.is_some(), "numbers must survive a blip");
        assert_eq!(ui.error.as_deref(), Some("down"));
        let _ = update(&mut ui, UsageMsg::Loaded(Ok(parse_snapshot(LIVE).unwrap())));
        assert!(ui.error.is_none());
    }
}
