//! Away Mode control panel.
//!
//! Away Mode is a switch in the Synapsix dialog daemon that overrides hold mode: while it is
//! on, every agent dialog is answered automatically with a saved message saying the owner
//! cannot answer and the agent should keep working autonomously. This module is the
//! Continuum Studio side: it reads and drives the daemon's `/api/away` HTTP endpoints and
//! renders the control (message editor, saved presets, end time, status).
//!
//! The daemon is the source of truth. The panel never decides anything on its own: it sends
//! the owner's wishes and shows what the daemon reports back, which is why a poll keeps the
//! view honest when Away Mode is changed from the phone or switches itself off.

use iced::widget::{
    button, column, container, pick_list, row, scrollable, text, text_editor, text_input, Space,
};
use iced::{Alignment, Element, Length, Task};
use serde::Deserialize;
use std::fmt;

/// Where the daemon listens. `CONTINUUM_DIALOG_URL` overrides it (e.g. the neon daemon).
pub fn base_url() -> String {
    std::env::var("CONTINUUM_DIALOG_URL").unwrap_or_else(|_| "http://127.0.0.1:8080".to_string())
}

// ---------------------------------------------------------------------------------------------
// wire types
// ---------------------------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Default)]
pub struct Preset {
    pub id: String,
    pub name: String,
    pub message: String,
}

impl fmt::Display for Preset {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}", self.name)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Default)]
pub struct Reply {
    pub dialog_id: String,
    pub title: String,
    pub at_unix: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Default)]
pub struct AwaySnapshot {
    pub active: bool,
    pub message: String,
    #[serde(default)]
    pub preset_id: Option<String>,
    #[serde(default)]
    pub until_unix: Option<u64>,
    #[serde(default)]
    pub seconds_left: Option<u64>,
    #[serde(default)]
    pub max_replies: Option<u32>,
    #[serde(default)]
    pub replies: u32,
    #[serde(default)]
    pub stopped_reason: Option<String>,
    #[serde(default)]
    pub hold_mode: bool,
    #[serde(default)]
    pub presets: Vec<Preset>,
    #[serde(default)]
    pub recent: Vec<Reply>,
}

#[derive(Debug, Deserialize)]
struct Envelope {
    success: bool,
    data: Option<AwaySnapshot>,
    error: Option<String>,
}

/// Parse a daemon response body into a snapshot, surfacing the daemon's own error text.
pub fn parse_envelope(body: &str) -> Result<AwaySnapshot, String> {
    let env: Envelope = serde_json::from_str(body).map_err(|e| format!("bad reply: {e}"))?;
    match (env.success, env.data) {
        (true, Some(d)) => Ok(d),
        (_, _) => Err(env.error.unwrap_or_else(|| "daemon refused the request".to_string())),
    }
}

// ---------------------------------------------------------------------------------------------
// duration choices
// ---------------------------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Duration {
    UntilOff,
    Min30,
    Hour1,
    Hour2,
    Hour4,
    #[default]
    Hour8,
    Hour12,
}

impl Duration {
    pub const ALL: [Duration; 7] = [
        Duration::UntilOff,
        Duration::Min30,
        Duration::Hour1,
        Duration::Hour2,
        Duration::Hour4,
        Duration::Hour8,
        Duration::Hour12,
    ];

    /// Minutes for the daemon; 0 means no end time.
    pub fn minutes(self) -> u64 {
        match self {
            Duration::UntilOff => 0,
            Duration::Min30 => 30,
            Duration::Hour1 => 60,
            Duration::Hour2 => 120,
            Duration::Hour4 => 240,
            Duration::Hour8 => 480,
            Duration::Hour12 => 720,
        }
    }
}

impl fmt::Display for Duration {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Duration::UntilOff => "Until I switch it off",
            Duration::Min30 => "30 minutes",
            Duration::Hour1 => "1 hour",
            Duration::Hour2 => "2 hours",
            Duration::Hour4 => "4 hours",
            Duration::Hour8 => "8 hours",
            Duration::Hour12 => "12 hours",
        })
    }
}

/// "2h 05m", "9m 30s", "45s".
pub fn format_remaining(secs: u64) -> String {
    let (h, m, s) = (secs / 3600, (secs % 3600) / 60, secs % 60);
    if h > 0 {
        format!("{h}h {m:02}m")
    } else if m > 0 {
        format!("{m}m {s:02}s")
    } else {
        format!("{s}s")
    }
}

// ---------------------------------------------------------------------------------------------
// HTTP
// ---------------------------------------------------------------------------------------------

async fn fetch() -> Result<AwaySnapshot, String> {
    let body = reqwest::Client::new()
        .get(format!("{}/api/away", base_url()))
        .timeout(std::time::Duration::from_secs(4))
        .send()
        .await
        .map_err(|e| format!("daemon unreachable: {e}"))?
        .text()
        .await
        .map_err(|e| e.to_string())?;
    parse_envelope(&body)
}

async fn post(path: &str, payload: serde_json::Value) -> Result<AwaySnapshot, String> {
    let body = reqwest::Client::new()
        .post(format!("{}{}", base_url(), path))
        .timeout(std::time::Duration::from_secs(4))
        .json(&payload)
        .send()
        .await
        .map_err(|e| format!("daemon unreachable: {e}"))?
        .text()
        .await
        .map_err(|e| e.to_string())?;
    // The preset routes answer with `{id, presets}`, not a snapshot: re-read the truth.
    match parse_envelope(&body) {
        Ok(s) => Ok(s),
        Err(_) if body.contains("\"presets\"") && body.contains("\"success\":true") => fetch().await,
        Err(e) => Err(e),
    }
}

async fn delete_preset(id: String) -> Result<AwaySnapshot, String> {
    let body = reqwest::Client::new()
        .delete(format!("{}/api/away/presets/{}", base_url(), id))
        .timeout(std::time::Duration::from_secs(4))
        .send()
        .await
        .map_err(|e| format!("daemon unreachable: {e}"))?
        .text()
        .await
        .map_err(|e| e.to_string())?;
    if body.contains("\"success\":true") {
        fetch().await
    } else {
        Err(parse_envelope(&body).err().unwrap_or_else(|| "delete failed".into()))
    }
}

// ---------------------------------------------------------------------------------------------
// state, messages, update
// ---------------------------------------------------------------------------------------------

pub struct AwayUi {
    /// Last snapshot the daemon reported.
    pub snap: Option<AwaySnapshot>,
    /// Set when the daemon could not be reached or refused a request.
    pub error: Option<String>,
    /// The message being edited. Separate from the daemon's copy so typing is not overwritten
    /// by the poll.
    pub editor: text_editor::Content,
    /// True once the owner has typed; stops the poll from replacing their text.
    pub edited: bool,
    pub duration: Duration,
    pub preset_name: String,
}

impl Default for AwayUi {
    fn default() -> Self {
        Self {
            snap: None,
            error: None,
            editor: text_editor::Content::new(),
            edited: false,
            duration: Duration::default(),
            preset_name: String::new(),
        }
    }
}

#[derive(Debug, Clone)]
pub enum AwayMsg {
    /// Poll the daemon.
    Refresh,
    Loaded(Result<AwaySnapshot, String>),
    Edit(text_editor::Action),
    PresetPicked(Preset),
    DurationPicked(Duration),
    /// Switch on (with the edited message and chosen end time) or off.
    SetActive(bool),
    /// Send the edited message while Away Mode is already on.
    ApplyMessage,
    PresetNameChanged(String),
    SavePreset,
    DeletePreset(String),
}

impl AwayUi {
    pub fn message_text(&self) -> String {
        // `text()` always ends with a newline the owner did not type.
        self.editor.text().trim_end_matches('\n').to_string()
    }

    fn adopt(&mut self, snap: AwaySnapshot) {
        // Only take the daemon's message when the owner is not mid-edit.
        if !self.edited {
            self.editor = text_editor::Content::with_text(&snap.message);
        }
        self.error = None;
        self.snap = Some(snap);
    }

    /// The preset currently matching the daemon's message, for the pick list.
    fn selected_preset(&self) -> Option<Preset> {
        let snap = self.snap.as_ref()?;
        let text = self.message_text();
        snap.presets.iter().find(|p| p.message == text).cloned()
    }
}

pub fn refresh() -> Task<AwayMsg> {
    Task::perform(fetch(), AwayMsg::Loaded)
}

pub fn update(ui: &mut AwayUi, msg: AwayMsg) -> Task<AwayMsg> {
    match msg {
        AwayMsg::Refresh => refresh(),
        AwayMsg::Loaded(Ok(snap)) => {
            ui.adopt(snap);
            Task::none()
        }
        AwayMsg::Loaded(Err(e)) => {
            ui.error = Some(e);
            Task::none()
        }
        AwayMsg::Edit(action) => {
            if action.is_edit() {
                ui.edited = true;
            }
            ui.editor.perform(action);
            Task::none()
        }
        AwayMsg::PresetPicked(p) => {
            ui.editor = text_editor::Content::with_text(&p.message);
            ui.edited = true;
            Task::none()
        }
        AwayMsg::DurationPicked(d) => {
            ui.duration = d;
            Task::none()
        }
        AwayMsg::SetActive(on) => {
            let mut body = serde_json::json!({ "active": on });
            if on {
                body["message"] = serde_json::json!(ui.message_text());
                body["minutes"] = serde_json::json!(ui.duration.minutes());
                // The edit is now the daemon's truth, so polling may replace it again.
                ui.edited = false;
            }
            Task::perform(post("/api/away", body), AwayMsg::Loaded)
        }
        AwayMsg::ApplyMessage => {
            ui.edited = false;
            let body = serde_json::json!({ "message": ui.message_text() });
            Task::perform(post("/api/away", body), AwayMsg::Loaded)
        }
        AwayMsg::PresetNameChanged(s) => {
            ui.preset_name = s;
            Task::none()
        }
        AwayMsg::SavePreset => {
            let name = ui.preset_name.trim().to_string();
            if name.is_empty() {
                ui.error = Some("Give the preset a name first".to_string());
                return Task::none();
            }
            let body = serde_json::json!({ "id": "", "name": name, "message": ui.message_text() });
            ui.preset_name.clear();
            Task::perform(post("/api/away/presets", body), AwayMsg::Loaded)
        }
        AwayMsg::DeletePreset(id) => Task::perform(delete_preset(id), AwayMsg::Loaded),
    }
}

// ---------------------------------------------------------------------------------------------
// view
// ---------------------------------------------------------------------------------------------

pub fn view(ui: &AwayUi) -> Element<'_, AwayMsg> {
    let active = ui.snap.as_ref().map(|s| s.active).unwrap_or(false);

    let badge = if active {
        text("AWAY MODE ON").size(13).color(iced::Color::from_rgb(0.95, 0.55, 0.2))
    } else {
        text("Away mode off").size(13)
    };

    let mut col = column![
        row![
            text("Away mode").size(16),
            Space::new().width(Length::Fill),
            badge
        ]
        .align_y(Alignment::Center),
        text("Auto-replies to agent dialogs with the message below, overriding hold mode. The agent keeps working instead of waiting for you.")
            .size(11),
    ]
    .spacing(8);

    if let Some(err) = &ui.error {
        col = col.push(text(err.clone()).size(12).color(iced::Color::from_rgb(0.9, 0.35, 0.3)));
    }

    let presets: Vec<Preset> = ui.snap.as_ref().map(|s| s.presets.clone()).unwrap_or_default();
    let selected = ui.selected_preset();
    col = col.push(
        row![
            text("Message").size(12),
            pick_list(presets, selected.clone(), AwayMsg::PresetPicked)
                .placeholder("Saved messages")
                .width(Length::Fixed(220.0)),
        ]
        .spacing(8)
        .align_y(Alignment::Center),
    );
    col = col.push(
        text_editor(&ui.editor)
            .placeholder("What should an agent be told while you are away?")
            .on_action(AwayMsg::Edit)
            .height(Length::Fixed(120.0)),
    );

    // Save / delete presets.
    let mut presets_row = row![
        text_input("Name to save this message as", &ui.preset_name)
            .on_input(AwayMsg::PresetNameChanged)
            .on_submit(AwayMsg::SavePreset)
            .width(Length::Fixed(220.0)),
        button(text("Save as preset").size(12)).on_press(AwayMsg::SavePreset),
    ]
    .spacing(8)
    .align_y(Alignment::Center);
    if let Some(p) = selected {
        presets_row = presets_row.push(
            button(text(format!("Delete \"{}\"", p.name)).size(12))
                .on_press(AwayMsg::DeletePreset(p.id))
                .style(button::secondary),
        );
    }
    col = col.push(presets_row);

    // End time + switch.
    let switch: Element<'_, AwayMsg> = if active {
        let mut r = row![button(text("Turn off Away mode").size(13))
            .on_press(AwayMsg::SetActive(false))
            .style(button::danger)]
        .spacing(8);
        let differs = ui
            .snap
            .as_ref()
            .map(|s| s.message != ui.message_text())
            .unwrap_or(false);
        if differs {
            r = r.push(button(text("Apply edited message").size(13)).on_press(AwayMsg::ApplyMessage));
        }
        r.into()
    } else {
        row![
            pick_list(Duration::ALL, Some(ui.duration), AwayMsg::DurationPicked)
                .width(Length::Fixed(190.0)),
            button(text("Turn on Away mode").size(13))
                .on_press(AwayMsg::SetActive(true))
                .style(button::primary),
        ]
        .spacing(8)
        .align_y(Alignment::Center)
        .into()
    };
    col = col.push(switch);

    // Status.
    if let Some(s) = &ui.snap {
        let mut status = Vec::new();
        if s.active {
            let cap = s.max_replies.map(|c| format!(" of {c}")).unwrap_or_default();
            status.push(format!("{} auto-replies{}", s.replies, cap));
            if let Some(left) = s.seconds_left {
                status.push(format!("ends in {}", format_remaining(left)));
            }
            if s.hold_mode {
                status.push("hold mode is on (Away overrides it)".to_string());
            }
        } else if let Some(why) = &s.stopped_reason {
            status.push(format!("switched itself off: {why} ({} auto-replies)", s.replies));
        }
        if !status.is_empty() {
            col = col.push(text(status.join("  |  ")).size(12));
        }
        if !s.recent.is_empty() {
            let items = s.recent.iter().take(8).fold(column![].spacing(2), |c, r| {
                c.push(text(format!("replied: {}", r.title)).size(11))
            });
            col = col.push(
                container(scrollable(items).height(Length::Fixed(90.0))).padding([4, 0]),
            );
        }
    } else if ui.error.is_none() {
        col = col.push(text("Contacting the dialog daemon...").size(12));
    }

    container(col).padding(12).width(Length::Fill).into()
}

#[cfg(test)]
mod tests {
    use super::*;

    const SNAP: &str = r#"{"success":true,"data":{"active":true,"message":"m","preset_id":"sleeping",
        "since_unix":1,"until_unix":null,"seconds_left":null,"max_replies":200,"replies":3,
        "recent":[{"dialog_id":"d","title":"t","at_unix":2}],"stopped_reason":null,
        "hold_mode":true,"presets":[{"id":"sleeping","name":"Sleeping","message":"m"}]},"error":null}"#;

    #[test]
    fn parses_the_real_daemon_shape() {
        let s = parse_envelope(SNAP).unwrap();
        assert!(s.active && s.hold_mode);
        assert_eq!(s.replies, 3);
        assert_eq!(s.max_replies, Some(200));
        assert_eq!(s.presets[0].name, "Sleeping");
        assert_eq!(s.recent[0].title, "t");
    }

    #[test]
    fn a_refusal_surfaces_the_daemons_own_words() {
        let e = parse_envelope(r#"{"success":false,"data":null,"error":"message must not be empty"}"#)
            .unwrap_err();
        assert_eq!(e, "message must not be empty");
    }

    #[test]
    fn garbage_is_an_error_not_a_panic() {
        assert!(parse_envelope("<html>502</html>").is_err());
    }

    #[test]
    fn duration_zero_means_no_end_time() {
        assert_eq!(Duration::UntilOff.minutes(), 0);
        assert_eq!(Duration::Hour8.minutes(), 480);
        assert_eq!(Duration::ALL.len(), 7);
    }

    #[test]
    fn remaining_time_reads_naturally() {
        assert_eq!(format_remaining(45), "45s");
        assert_eq!(format_remaining(570), "9m 30s");
        assert_eq!(format_remaining(7500), "2h 05m");
    }

    #[test]
    fn the_poll_does_not_overwrite_text_the_owner_is_typing() {
        let mut ui = AwayUi::default();
        ui.adopt(parse_envelope(SNAP).unwrap());
        assert_eq!(ui.message_text(), "m");
        ui.editor = text_editor::Content::with_text("my edit");
        ui.edited = true;
        ui.adopt(parse_envelope(SNAP).unwrap());
        assert_eq!(ui.message_text(), "my edit", "an unsent edit must survive a poll");
    }

    #[test]
    fn a_poll_replaces_the_text_when_the_owner_has_not_edited() {
        let mut ui = AwayUi::default();
        ui.adopt(parse_envelope(SNAP).unwrap());
        let mut s2 = parse_envelope(SNAP).unwrap();
        s2.message = "changed from the phone".into();
        ui.adopt(s2);
        assert_eq!(ui.message_text(), "changed from the phone");
    }

    #[test]
    fn selected_preset_follows_the_text() {
        let mut ui = AwayUi::default();
        ui.adopt(parse_envelope(SNAP).unwrap());
        assert_eq!(ui.selected_preset().unwrap().id, "sleeping");
        ui.editor = text_editor::Content::with_text("something else");
        assert!(ui.selected_preset().is_none());
    }
}
