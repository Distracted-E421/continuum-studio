//! Local agent chat: talks to the gateway in `crates/local-agent` (SSE over POST), which fronts a
//! llama.cpp server on the framework laptop. Mirrors the Android screen so both clients agree.
//!
//! Everything that can be wrong without a window (frame parsing, transcript rules, request body,
//! address handling) is a pure function with a test; the iced glue below it only moves messages.

use iced::widget::{button, column, container, row, scrollable, slider, text, text_input, Space};
use iced::{Alignment, Color, Element, Length, Task};
use serde_json::{json, Value};

/// Gateway address. `CONTINUUM_AGENT_URL` overrides it (bound to the tailnet address, no credential).
pub fn base_url() -> String {
    let raw = std::env::var("CONTINUUM_AGENT_URL").unwrap_or_default();
    normalize_url(&raw).unwrap_or_else(|| DEFAULT_URL.to_string())
}

pub const DEFAULT_URL: &str = "http://100.125.140.107:8090";

/// Turns kept in a request. The model has a finite window and prompt processing is the slow part.
pub const MAX_HISTORY: usize = 20;

#[derive(Debug, Clone, PartialEq)]
pub enum Event {
    Token(String),
    Thinking(String),
    ToolCall { name: String, args: String },
    ToolResult,
    Done,
    Error(String),
    /// The stream ended (after Done, an Error, or the socket closing).
    Finished,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct ChatMessage {
    pub role: String,
    pub content: String,
    pub thinking: String,
    pub tools: Vec<String>,
    pub failed: bool,
}

impl ChatMessage {
    pub fn new(role: &str, content: &str) -> Self {
        Self { role: role.into(), content: content.into(), ..Default::default() }
    }
}

/// One SSE line to an event. Comments, blanks, unknown types and malformed JSON are `None`: a
/// stream must survive a frame it does not understand.
pub fn parse_line(line: &str) -> Option<Event> {
    let data = line.trim().strip_prefix("data:")?.trim();
    if data.is_empty() {
        return None;
    }
    let v: Value = serde_json::from_str(data).ok()?;
    let s = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or("").to_string();
    match v.get("type")?.as_str()? {
        "token" => Some(Event::Token(s("text"))),
        "thinking" => Some(Event::Thinking(s("text"))),
        "tool_call" => Some(Event::ToolCall { name: s("name"), args: s("args") }),
        "tool_result" => Some(Event::ToolResult),
        "done" => Some(Event::Done),
        "error" => Some(Event::Error(s("message"))),
        _ => None,
    }
}

/// Apply one event to the transcript. The last message must be the assistant's placeholder.
pub fn reduce(messages: &mut Vec<ChatMessage>, ev: &Event) {
    let Some(last) = messages.last_mut() else { return };
    if last.role != "assistant" {
        return;
    }
    match ev {
        Event::Token(t) => last.content.push_str(t),
        Event::Thinking(t) => last.thinking.push_str(t),
        Event::ToolCall { name, args } => {
            let a: String = args.chars().take(60).collect();
            last.tools.push(format!("{name}({a})"));
        }
        Event::Error(e) => {
            if last.content.trim().is_empty() {
                last.content = e.clone();
            } else {
                last.content.push_str(&format!("\n[{e}]"));
            }
            last.failed = true;
        }
        Event::ToolResult | Event::Done | Event::Finished => {}
    }
}

/// The POST body: only non-empty, non-failed user/assistant turns, newest [`MAX_HISTORY`], and
/// never the model's thinking (a scratchpad, not conversation).
pub fn request_body(messages: &[ChatMessage], slider: u8, tools: bool) -> Value {
    let usable: Vec<&ChatMessage> = messages
        .iter()
        .filter(|m| (m.role == "user" || m.role == "assistant") && !m.content.trim().is_empty() && !m.failed)
        .collect();
    let start = usable.len().saturating_sub(MAX_HISTORY);
    let msgs: Vec<Value> = usable[start..]
        .iter()
        .map(|m| json!({"role": m.role, "content": m.content}))
        .collect();
    json!({"messages": msgs, "slider": slider.min(100), "tools": tools})
}

/// Same cut points as the gateway's `profile::from_slider`, for the label only.
pub fn profile_label(slider: u8) -> &'static str {
    match slider.min(100) {
        0..=33 => "Fast",
        34..=66 => "Balanced",
        _ => "Deep",
    }
}

/// Accepts `host:8090` or a full URL; a trimmed http(s) base URL, or `None` if unusable.
pub fn normalize_url(input: &str) -> Option<String> {
    let raw = input.trim();
    if raw.is_empty() || raw.chars().any(char::is_whitespace) {
        return None;
    }
    let with_scheme = if raw.starts_with("http://") || raw.starts_with("https://") {
        raw.to_string()
    } else {
        format!("http://{raw}")
    };
    // Trim slashes after the scheme only: trimming first turns "http://" into "http:".
    let (scheme, rest) = with_scheme.split_once("://")?;
    let rest = rest.trim_end_matches('/');
    let host = rest.split('/').next().unwrap_or("");
    if host.is_empty() || host.starts_with(':') {
        return None;
    }
    Some(format!("{scheme}://{rest}"))
}

// ---------------------------------------------------------------------------------------------
// state and update
// ---------------------------------------------------------------------------------------------

pub struct AgentUi {
    pub messages: Vec<ChatMessage>,
    pub input: String,
    pub slider: u8,
    pub tools: bool,
    pub busy: bool,
    /// Increments per send so late events from an aborted run cannot touch a newer one.
    run: u64,
    handle: Option<iced::task::Handle>,
}

impl Default for AgentUi {
    fn default() -> Self {
        Self { messages: Vec::new(), input: String::new(), slider: 50, tools: true, busy: false, run: 0, handle: None }
    }
}

#[derive(Debug, Clone)]
pub enum AgentMsg {
    InputChanged(String),
    Send,
    Stop,
    Clear,
    SliderChanged(u8),
    ToggleTools,
    Event(u64, Event),
}

pub fn update(ui: &mut AgentUi, msg: AgentMsg) -> Task<AgentMsg> {
    match msg {
        AgentMsg::InputChanged(s) => {
            ui.input = s;
            Task::none()
        }
        AgentMsg::SliderChanged(v) => {
            ui.slider = v.min(100);
            Task::none()
        }
        AgentMsg::ToggleTools => {
            ui.tools = !ui.tools;
            Task::none()
        }
        AgentMsg::Clear => {
            stop(ui);
            ui.messages.clear();
            Task::none()
        }
        AgentMsg::Stop => {
            stop(ui);
            Task::none()
        }
        AgentMsg::Send => {
            let text = ui.input.trim().to_string();
            if text.is_empty() || ui.busy {
                return Task::none();
            }
            ui.input.clear();
            ui.messages.push(ChatMessage::new("user", &text));
            let body = request_body(&ui.messages, ui.slider, ui.tools);
            ui.messages.push(ChatMessage::new("assistant", ""));
            ui.busy = true;
            ui.run += 1;
            let run = ui.run;
            let (task, handle) = Task::run(stream_chat(base_url(), body), move |ev| AgentMsg::Event(run, ev)).abortable();
            ui.handle = Some(handle);
            task
        }
        AgentMsg::Event(run, ev) => {
            if run != ui.run {
                return Task::none(); // a run we already abandoned
            }
            reduce(&mut ui.messages, &ev);
            if ev == Event::Finished {
                ui.busy = false;
                ui.handle = None;
            }
            Task::none()
        }
    }
}

fn stop(ui: &mut AgentUi) {
    if let Some(h) = ui.handle.take() {
        h.abort();
    }
    ui.run += 1; // anything still in flight is now stale
    ui.busy = false;
}

/// POST and relay the SSE stream. Always ends with `Event::Finished`.
fn stream_chat(base: String, body: Value) -> impl iced::futures::Stream<Item = Event> {
    iced::stream::channel(64, move |mut out: iced::futures::channel::mpsc::Sender<Event>| async move {
        use iced::futures::SinkExt;
        let client = match reqwest::Client::builder().connect_timeout(std::time::Duration::from_secs(8)).build() {
            Ok(c) => c,
            Err(e) => {
                let _ = out.send(Event::Error(e.to_string())).await;
                let _ = out.send(Event::Finished).await;
                return;
            }
        };
        let url = format!("{base}/v1/agent/chat");
        let mut resp = match client.post(&url).json(&body).send().await {
            Ok(r) if r.status().is_success() => r,
            Ok(r) => {
                let _ = out.send(Event::Error(format!("gateway answered HTTP {}", r.status().as_u16()))).await;
                let _ = out.send(Event::Finished).await;
                return;
            }
            Err(e) => {
                let _ = out.send(Event::Error(format!("cannot reach the local agent at {base}: {e}"))).await;
                let _ = out.send(Event::Finished).await;
                return;
            }
        };
        let mut buf = String::new();
        loop {
            // A deep answer can think for a long while; the gateway sends keep-alives well inside this.
            let chunk = tokio::time::timeout(std::time::Duration::from_secs(180), resp.chunk()).await;
            match chunk {
                Ok(Ok(Some(bytes))) => {
                    buf.push_str(&String::from_utf8_lossy(&bytes));
                    while let Some(pos) = buf.find('\n') {
                        let line: String = buf.drain(..=pos).collect();
                        if let Some(ev) = parse_line(&line) {
                            if out.send(ev).await.is_err() {
                                return;
                            }
                        }
                    }
                }
                Ok(Ok(None)) => break,
                Ok(Err(e)) => {
                    let _ = out.send(Event::Error(format!("stream broke: {e}"))).await;
                    break;
                }
                Err(_) => {
                    let _ = out.send(Event::Error("no data for 3 minutes".into())).await;
                    break;
                }
            }
        }
        let _ = out.send(Event::Finished).await;
    })
}

// ---------------------------------------------------------------------------------------------
// view
// ---------------------------------------------------------------------------------------------

fn bubble(m: &ChatMessage, streaming: bool) -> Element<'_, AgentMsg> {
    let mine = m.role == "user";
    let mut col = column![].spacing(4);
    if !m.thinking.trim().is_empty() {
        let tail: String = {
            let chars: Vec<char> = m.thinking.chars().collect();
            chars[chars.len().saturating_sub(280)..].iter().collect()
        };
        col = col.push(text(format!("Thinking: {tail}")).size(11).color(Color::from_rgb(0.55, 0.55, 0.6)));
    }
    for t in &m.tools {
        col = col.push(text(format!("tool  {t}")).size(11).color(Color::from_rgb(0.45, 0.65, 0.9)));
    }
    let shown = if m.content.is_empty() && streaming { "…" } else { m.content.as_str() };
    let body = text(shown).size(13).color(if m.failed { Color::from_rgb(0.95, 0.45, 0.45) } else { Color::WHITE });
    col = col.push(body);
    let bg = if mine { Color::from_rgb(0.16, 0.24, 0.36) } else { Color::from_rgb(0.15, 0.15, 0.18) };
    container(col)
        .padding(10)
        .width(Length::Fill)
        .style(move |_| container::Style {
            background: Some(iced::Background::Color(bg)),
            border: iced::Border { radius: 8.0.into(), ..Default::default() },
            ..Default::default()
        })
        .into()
}

pub fn view(ui: &AgentUi) -> Element<'_, AgentMsg> {
    let last = ui.messages.len().saturating_sub(1);
    let list: Vec<Element<AgentMsg>> = ui
        .messages
        .iter()
        .enumerate()
        .map(|(i, m)| bubble(m, ui.busy && i == last))
        .collect();

    let tools_label = if ui.tools { "[x] tools" } else { "[ ] tools" };
    let header = row![
        text("Local agent").size(22),
        Space::new().width(Length::Fill),
        button(text("Clear").size(12)).on_press(AgentMsg::Clear).padding([4, 10]),
    ]
    .align_y(Alignment::Center);

    let controls = row![
        text(profile_label(ui.slider)).size(13).width(Length::Fixed(70.0)),
        slider(0..=100u8, ui.slider, AgentMsg::SliderChanged).width(Length::Fixed(220.0)),
        button(text(tools_label).size(12)).on_press(AgentMsg::ToggleTools).padding([4, 10]),
        text("Fast answers directly. Deep thinks first: slower, better on hard questions.")
            .size(11)
            .color(Color::from_rgb(0.55, 0.55, 0.6)),
    ]
    .spacing(12)
    .align_y(Alignment::Center);

    let action = if ui.busy {
        button(text("Stop").size(13)).on_press(AgentMsg::Stop).padding([8, 16])
    } else {
        button(text("Send").size(13))
            .on_press_maybe((!ui.input.trim().is_empty()).then_some(AgentMsg::Send))
            .padding([8, 16])
    };
    let input = row![
        text_input("Ask about the fleet, the repos, usage…", &ui.input)
            .on_input(AgentMsg::InputChanged)
            .on_submit(AgentMsg::Send)
            .padding(8)
            .size(13)
            .width(Length::Fill),
        action,
    ]
    .spacing(8);

    column![
        header,
        controls,
        scrollable(column(list).spacing(8).padding(4))
            .anchor_bottom()
            .width(Length::Fill)
            .height(Length::Fill),
        input,
    ]
    .spacing(10)
    .padding(4)
    .into()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gateway_frames_parse() {
        assert_eq!(parse_line(r#"data: {"type":"token","text":"Hi"}"#), Some(Event::Token("Hi".into())));
        assert_eq!(parse_line(r#"data:{"type":"thinking","text":"hm"}"#), Some(Event::Thinking("hm".into())));
        assert_eq!(
            parse_line(r#"data: {"type":"tool_call","name":"read_file","args":"{\"path\":\"x\"}"}"#),
            Some(Event::ToolCall { name: "read_file".into(), args: r#"{"path":"x"}"#.into() })
        );
        assert_eq!(parse_line(r#"data: {"type":"done","profile":"deep"}"#), Some(Event::Done));
        assert_eq!(parse_line(r#"data: {"type":"error","message":"boom"}"#), Some(Event::Error("boom".into())));
    }

    #[test]
    fn a_stream_survives_frames_it_does_not_understand() {
        for l in [
            "",
            ": keep-alive",
            "event: ping",
            r#"{"type":"token","text":"no prefix"}"#,
            "data:",
            "data: not json",
            r#"data: {"type":"future_thing"}"#,
            r#"data: {"no":"type"}"#,
        ] {
            assert_eq!(parse_line(l), None, "{l:?}");
        }
    }

    #[test]
    fn tokens_accumulate_into_the_placeholder() {
        let mut m = vec![ChatMessage::new("user", "q"), ChatMessage::new("assistant", "")];
        for e in [
            Event::Thinking("a".into()),
            Event::Token("Hel".into()),
            Event::Token("lo".into()),
            Event::ToolCall { name: "list_projects".into(), args: "{}".into() },
        ] {
            reduce(&mut m, &e);
        }
        assert_eq!(m[1].content, "Hello");
        assert_eq!(m[1].thinking, "a");
        assert_eq!(m[1].tools, vec!["list_projects({})".to_string()]);
        assert_eq!(m[0].content, "q");
    }

    #[test]
    fn events_never_touch_a_user_message() {
        let mut m = vec![ChatMessage::new("user", "q")];
        reduce(&mut m, &Event::Token("x".into()));
        assert_eq!(m[0].content, "q");
    }

    #[test]
    fn errors_become_the_answer_or_are_appended() {
        let mut m = vec![ChatMessage::new("assistant", "")];
        reduce(&mut m, &Event::Error("down".into()));
        assert_eq!(m[0].content, "down");
        assert!(m[0].failed);
        let mut m = vec![ChatMessage::new("assistant", "partial")];
        reduce(&mut m, &Event::Error("cut".into()));
        assert!(m[0].content.starts_with("partial") && m[0].content.contains("cut"));
    }

    #[test]
    fn request_body_drops_placeholder_failed_turns_and_thinking() {
        let mut ok = ChatMessage::new("assistant", "ok");
        ok.thinking = "secret scratchpad".into();
        let mut bad = ChatMessage::new("assistant", "bad");
        bad.failed = true;
        let body = request_body(
            &[ChatMessage::new("user", "first"), bad, ok, ChatMessage::new("user", "second"), ChatMessage::new("assistant", "")],
            80,
            true,
        );
        let contents: Vec<&str> = body["messages"].as_array().unwrap().iter().map(|m| m["content"].as_str().unwrap()).collect();
        assert_eq!(contents, ["first", "ok", "second"]);
        assert!(!body.to_string().contains("secret scratchpad"));
        assert_eq!(body["slider"], 80);
    }

    #[test]
    fn history_is_bounded_to_the_newest_turns() {
        let many: Vec<ChatMessage> = (1..=50)
            .map(|i| ChatMessage::new(if i % 2 == 1 { "user" } else { "assistant" }, &format!("m{i}")))
            .collect();
        let body = request_body(&many, 50, true);
        let msgs = body["messages"].as_array().unwrap();
        assert_eq!(msgs.len(), MAX_HISTORY);
        assert_eq!(msgs.last().unwrap()["content"], "m50");
    }

    #[test]
    fn slider_labels_match_the_gateway_cut_points() {
        let got: Vec<&str> = [0u8, 33, 34, 66, 67, 100, 255].iter().map(|s| profile_label(*s)).collect();
        assert_eq!(got, ["Fast", "Fast", "Balanced", "Balanced", "Deep", "Deep", "Deep"]);
        assert_eq!(request_body(&[ChatMessage::new("user", "x")], 255, false)["slider"], 100);
    }

    #[test]
    fn addresses_are_normalised_or_refused() {
        assert_eq!(normalize_url(" 100.1.2.3:8090/ ").as_deref(), Some("http://100.1.2.3:8090"));
        assert_eq!(normalize_url("https://x.example/").as_deref(), Some("https://x.example"));
        for bad in ["", "   ", "http://", "http://:8090", "a b"] {
            assert_eq!(normalize_url(bad), None, "{bad:?}");
        }
    }

    #[test]
    fn events_from_an_abandoned_run_are_ignored() {
        let mut ui = AgentUi::default();
        ui.messages = vec![ChatMessage::new("user", "q"), ChatMessage::new("assistant", "")];
        ui.run = 5;
        ui.busy = true;
        let _ = update(&mut ui, AgentMsg::Event(4, Event::Token("stale".into())));
        assert_eq!(ui.messages[1].content, "");
        let _ = update(&mut ui, AgentMsg::Event(5, Event::Token("live".into())));
        assert_eq!(ui.messages[1].content, "live");
        let _ = update(&mut ui, AgentMsg::Event(5, Event::Finished));
        assert!(!ui.busy);
    }

    #[test]
    fn stop_makes_everything_in_flight_stale() {
        let mut ui = AgentUi::default();
        ui.messages = vec![ChatMessage::new("assistant", "")];
        ui.run = 1;
        ui.busy = true;
        let _ = update(&mut ui, AgentMsg::Stop);
        assert!(!ui.busy);
        let _ = update(&mut ui, AgentMsg::Event(1, Event::Token("late".into())));
        assert_eq!(ui.messages[0].content, "");
    }
}
