//! The chat loop: stream from llama-server, run any tool calls it asks for, feed results back.
//!
//! The stream parser is a pure accumulator (`Turn`) so the fiddly part, OpenAI-style tool-call
//! deltas arriving in pieces, is unit-tested without a model.

use crate::profile::Profile;
use crate::tools::{schemas, Toolbox};
use futures_util::StreamExt;
use serde_json::{json, Value};

/// A status from the model server, in words a person can act on. A 503 is the normal state for
/// about two minutes after the model server restarts (it loads 21 GB), not a fault.
pub fn describe_status(code: u16) -> String {
    match code {
        503 => "The model is still loading (about 2 minutes after a restart). Try again shortly.".into(),
        c => format!("model server said HTTP {c}"),
    }
}

/// What a client sees. One JSON object per SSE `data:` line.
#[derive(Debug, Clone, PartialEq)]
pub enum Event {
    Token(String),
    Thinking(String),
    ToolCall { name: String, args: String },
    ToolResult { name: String, preview: String },
    Done { profile: &'static str },
    Error(String),
}

impl Event {
    pub fn to_json(&self) -> Value {
        match self {
            Event::Token(t) => json!({"type":"token","text":t}),
            Event::Thinking(t) => json!({"type":"thinking","text":t}),
            Event::ToolCall { name, args } => json!({"type":"tool_call","name":name,"args":args}),
            Event::ToolResult { name, preview } => json!({"type":"tool_result","name":name,"preview":preview}),
            Event::Done { profile } => json!({"type":"done","profile":profile}),
            Event::Error(e) => json!({"type":"error","message":e}),
        }
    }
}

#[derive(Debug, Default)]
pub struct Turn {
    pub content: String,
    pub calls: Vec<PendingCall>,
    pub finish: Option<String>,
}

#[derive(Debug, Default, Clone, PartialEq)]
pub struct PendingCall {
    pub id: String,
    pub name: String,
    pub args: String,
}

impl Turn {
    /// Feed one decoded `data:` payload; returns the client-visible events it produced.
    pub fn ingest(&mut self, chunk: &Value) -> Vec<Event> {
        let mut out = Vec::new();
        let Some(choice) = chunk.pointer("/choices/0") else { return out };
        if let Some(r) = choice.pointer("/delta/reasoning_content").and_then(Value::as_str) {
            if !r.is_empty() {
                out.push(Event::Thinking(r.to_string()));
            }
        }
        if let Some(c) = choice.pointer("/delta/content").and_then(Value::as_str) {
            if !c.is_empty() {
                self.content.push_str(c);
                out.push(Event::Token(c.to_string()));
            }
        }
        if let Some(tcs) = choice.pointer("/delta/tool_calls").and_then(Value::as_array) {
            for tc in tcs {
                let idx = tc.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                if idx > 32 {
                    continue; // a runaway index must not allocate unboundedly
                }
                while self.calls.len() <= idx {
                    self.calls.push(PendingCall::default());
                }
                let call = &mut self.calls[idx];
                if let Some(id) = tc.get("id").and_then(Value::as_str) {
                    call.id = id.to_string();
                }
                if let Some(n) = tc.pointer("/function/name").and_then(Value::as_str) {
                    call.name.push_str(n);
                }
                if let Some(a) = tc.pointer("/function/arguments").and_then(Value::as_str) {
                    call.args.push_str(a);
                }
            }
        }
        if let Some(f) = choice.get("finish_reason").and_then(Value::as_str) {
            self.finish = Some(f.to_string());
        }
        out
    }
}

pub struct Agent {
    pub http: reqwest::Client,
    pub llama_url: String,
    pub tools: Toolbox,
}

const SYSTEM: &str = "You are the fleet's local assistant. You can read the ecosystem's repositories and see current usage \
through tools; use them instead of guessing, and say plainly when you could not find something. You cannot change anything. \
Answer concisely.";

impl Agent {
    /// Run one user turn to completion, sending events through `tx`. Returns when done or on error.
    pub async fn run(
        &self,
        mut messages: Vec<Value>,
        profile: Profile,
        use_tools: bool,
        tx: tokio::sync::mpsc::Sender<Event>,
    ) {
        eprintln!("local-agent: chat start profile={} tools={} turns={}", profile.name, use_tools, messages.len());
        messages.insert(0, json!({"role":"system","content":SYSTEM}));
        for round in 0..=profile.max_tool_rounds {
            let allow_tools = use_tools && round < profile.max_tool_rounds;
            let mut body = json!({
                "messages": messages,
                "stream": true,
                "max_tokens": profile.max_tokens,
                "temperature": profile.temperature,
                "chat_template_kwargs": {"enable_thinking": profile.thinking},
            });
            if allow_tools {
                body["tools"] = schemas();
            }
            let resp = match self.http.post(format!("{}/v1/chat/completions", self.llama_url)).json(&body).send().await {
                Ok(r) if r.status().is_success() => r,
                Ok(r) => {
                    let msg = describe_status(r.status().as_u16());
                    eprintln!("local-agent: round {round}: {msg}");
                    let _ = tx.send(Event::Error(msg)).await;
                    return;
                }
                Err(e) => {
                    eprintln!("local-agent: round {round}: model server unreachable: {e}");
                    let _ = tx.send(Event::Error("The model server is not reachable (restarting?). Try again shortly.".into())).await;
                    return;
                }
            };
            let mut turn = Turn::default();
            let mut stream = resp.bytes_stream();
            let mut buf = String::new();
            while let Some(chunk) = stream.next().await {
                let Ok(bytes) = chunk else { break };
                buf.push_str(&String::from_utf8_lossy(&bytes));
                while let Some(pos) = buf.find('\n') {
                    let line: String = buf.drain(..=pos).collect();
                    let Some(data) = line.trim().strip_prefix("data:") else { continue };
                    let data = data.trim();
                    if data == "[DONE]" || data.is_empty() { continue }
                    if let Ok(v) = serde_json::from_str::<Value>(data) {
                        for ev in turn.ingest(&v) {
                            if tx.send(ev).await.is_err() { return } // client went away
                        }
                    }
                }
            }
            if turn.calls.is_empty() {
                eprintln!("local-agent: chat done after {} tool round(s)", round);
                let _ = tx.send(Event::Done { profile: profile.name }).await;
                return;
            }
            let tool_calls: Vec<Value> = turn.calls.iter().enumerate().map(|(i, c)| {
                let id = if c.id.is_empty() { format!("call_{round}_{i}") } else { c.id.clone() };
                json!({"id":id,"type":"function","function":{"name":c.name,"arguments":c.args}})
            }).collect();
            messages.push(json!({"role":"assistant","content":turn.content,"tool_calls":tool_calls}));
            for (i, c) in turn.calls.iter().enumerate() {
                let _ = tx.send(Event::ToolCall { name: c.name.clone(), args: c.args.clone() }).await;
                let args: Value = serde_json::from_str(&c.args).unwrap_or(Value::Null);
                let result = self.tools.call(&c.name, &args).await;
                let preview: String = result.chars().take(160).collect();
                let _ = tx.send(Event::ToolResult { name: c.name.clone(), preview }).await;
                let id = tool_calls[i]["id"].clone();
                messages.push(json!({"role":"tool","tool_call_id":id,"content":result}));
            }
        }
        eprintln!("local-agent: tool rounds exhausted");
        let _ = tx.send(Event::Error("tool rounds exhausted without an answer".into())).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn chunk(v: Value) -> Value { json!({"choices":[v]}) }

    #[test]
    fn a_loading_model_reads_as_waiting_not_failure() {
        assert!(describe_status(503).contains("loading"));
        assert_eq!(describe_status(500), "model server said HTTP 500");
    }

    #[test]
    fn text_and_thinking_stream_as_separate_events() {
        let mut t = Turn::default();
        let a = t.ingest(&chunk(json!({"delta":{"reasoning_content":"hmm"}})));
        let b = t.ingest(&chunk(json!({"delta":{"content":"Hi"}})));
        assert_eq!(a, vec![Event::Thinking("hmm".into())]);
        assert_eq!(b, vec![Event::Token("Hi".into())]);
        assert_eq!(t.content, "Hi");
    }

    #[test]
    fn a_tool_call_split_across_chunks_is_reassembled() {
        let mut t = Turn::default();
        t.ingest(&chunk(json!({"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"read_","arguments":"{\"pa"}}]}})));
        t.ingest(&chunk(json!({"delta":{"tool_calls":[{"index":0,"function":{"name":"file","arguments":"th\":\"x\"}"}}]}})));
        t.ingest(&chunk(json!({"delta":{},"finish_reason":"tool_calls"})));
        assert_eq!(t.calls, vec![PendingCall { id: "c1".into(), name: "read_file".into(), args: "{\"path\":\"x\"}".into() }]);
        assert_eq!(t.finish.as_deref(), Some("tool_calls"));
    }

    #[test]
    fn two_parallel_calls_keep_their_own_slots() {
        let mut t = Turn::default();
        t.ingest(&chunk(json!({"delta":{"tool_calls":[
            {"index":0,"id":"a","function":{"name":"list_projects","arguments":"{}"}},
            {"index":1,"id":"b","function":{"name":"fleet_usage","arguments":"{}"}}]}})));
        assert_eq!(t.calls.len(), 2);
        assert_eq!(t.calls[1].name, "fleet_usage");
    }

    #[test]
    fn a_hostile_tool_index_cannot_allocate_unboundedly() {
        let mut t = Turn::default();
        t.ingest(&chunk(json!({"delta":{"tool_calls":[{"index":4000000000u64,"function":{"name":"x"}}]}})));
        assert!(t.calls.len() <= 33);
    }

    #[test]
    fn chunks_without_choices_are_ignored() {
        let mut t = Turn::default();
        assert!(t.ingest(&json!({"usage":{}})).is_empty());
    }
}
