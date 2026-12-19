//! Read-only tools the model may call. Nothing here writes, executes model-supplied commands,
//! or leaves the configured roots. Write and shell tools are deliberately absent.

use serde_json::{json, Value};
use std::path::{Component, Path, PathBuf};

/// Tool output is prefill cost: the framework CPU measured ~22 tok/s prompt processing, so every
/// 4 KB returned costs about 45 s before the model can answer. Keep results small.
const MAX_FILE_BYTES: usize = 6 * 1024;
const MAX_NOTES_BYTES: usize = 3 * 1024;
const MAX_SEARCH_BYTES: usize = 3 * 1024;

pub struct Toolbox {
    pub roots: Vec<PathBuf>,
    pub usage_url: String,
    pub http: reqwest::Client,
}

/// The tool list sent to the model in OpenAI function-calling form.
pub fn schemas() -> Value {
    json!([
      {"type":"function","function":{"name":"list_projects","description":"List the ecosystem's projects (directories under the configured roots).","parameters":{"type":"object","properties":{},"required":[]}}},
      {"type":"function","function":{"name":"project_notes","description":"Read a project's AGENTS.md (purpose, structure, hard-won lessons).","parameters":{"type":"object","properties":{"project":{"type":"string","description":"Project directory name, e.g. synapsix"}},"required":["project"]}}},
      {"type":"function","function":{"name":"repo_search","description":"Search file contents with ripgrep. Returns matching lines as path:line:text.","parameters":{"type":"object","properties":{"pattern":{"type":"string"},"project":{"type":"string","description":"Limit to one project (optional)"}},"required":["pattern"]}}},
      {"type":"function","function":{"name":"read_file","description":"Read a text file (first 6 KB). Path is absolute or relative to the first root.","parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}},
      {"type":"function","function":{"name":"fleet_usage","description":"Current Cursor request counter, z.ai and Gemini quota, and the workstation's memory.","parameters":{"type":"object","properties":{},"required":[]}}}
    ])
}

/// Resolve `requested` to a real path inside one of `roots`, or say why not.
/// Lexical `..` is refused first, then symlinks are resolved, so neither can escape a root.
pub fn resolve_in_roots(roots: &[PathBuf], requested: &str) -> Result<PathBuf, String> {
    let p = Path::new(requested);
    if p.components().any(|c| matches!(c, Component::ParentDir)) {
        return Err("path may not contain ..".into());
    }
    let first = roots.first().ok_or("no roots configured")?;
    let joined = if p.is_absolute() { p.to_path_buf() } else { first.join(p) };
    let real = joined.canonicalize().map_err(|e| format!("cannot open {requested}: {e}"))?;
    for r in roots {
        if let Ok(rr) = r.canonicalize() {
            if real.starts_with(&rr) {
                return Ok(real);
            }
        }
    }
    Err("path is outside the allowed roots".into())
}

/// Project directory names must be a single plain component.
pub fn valid_project_name(name: &str) -> bool {
    !name.is_empty() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')
}

fn clip(mut s: String, max: usize) -> String {
    if s.len() > max {
        let mut cut = max;
        while !s.is_char_boundary(cut) {
            cut -= 1;
        }
        s.truncate(cut);
        s.push_str("\n[truncated]");
    }
    s
}

impl Toolbox {
    pub async fn call(&self, name: &str, args: &Value) -> String {
        let s = |k: &str| args.get(k).and_then(Value::as_str).unwrap_or("").to_string();
        match name {
            "list_projects" => self.list_projects(),
            "project_notes" => self.project_notes(&s("project")),
            "repo_search" => self.repo_search(&s("pattern"), &s("project")).await,
            "read_file" => self.read_file(&s("path")),
            "fleet_usage" => self.fleet_usage().await,
            other => format!("error: unknown tool {other}"),
        }
    }

    fn list_projects(&self) -> String {
        let mut names = Vec::new();
        for root in &self.roots {
            if let Ok(rd) = std::fs::read_dir(root) {
                for e in rd.flatten() {
                    let n = e.file_name().to_string_lossy().to_string();
                    if e.path().is_dir() && !n.starts_with('.') {
                        names.push(n);
                    }
                }
            }
        }
        names.sort();
        names.dedup();
        names.join("\n")
    }

    fn project_notes(&self, project: &str) -> String {
        if !valid_project_name(project) {
            return "error: invalid project name".into();
        }
        for root in &self.roots {
            let f = root.join(project).join("AGENTS.md");
            if let Ok(text) = std::fs::read_to_string(&f) {
                return clip(text, MAX_NOTES_BYTES);
            }
        }
        format!("error: no AGENTS.md for project {project}")
    }

    fn read_file(&self, path: &str) -> String {
        match resolve_in_roots(&self.roots, path) {
            Err(e) => format!("error: {e}"),
            Ok(p) => match std::fs::read(&p) {
                Err(e) => format!("error: {e}"),
                Ok(bytes) => clip(String::from_utf8_lossy(&bytes).to_string(), MAX_FILE_BYTES),
            },
        }
    }

    async fn repo_search(&self, pattern: &str, project: &str) -> String {
        if pattern.is_empty() {
            return "error: empty pattern".into();
        }
        let mut dirs = Vec::new();
        if project.is_empty() {
            dirs.extend(self.roots.iter().cloned());
        } else if valid_project_name(project) {
            for r in &self.roots {
                let d = r.join(project);
                if d.is_dir() {
                    dirs.push(d);
                }
            }
        }
        if dirs.is_empty() {
            return "error: no such project".into();
        }
        let mut cmd = tokio::process::Command::new("rg");
        cmd.args(["-n", "--no-heading", "--max-count", "2", "--max-columns", "200", "--max-filesize", "1M"])
            .args(["-g", "!target", "-g", "!node_modules", "-g", "!.git", "-g", "!zig-cache", "-g", "!.zig-cache"])
            .arg("-e")
            .arg(pattern)
            .arg("--")
            .args(&dirs)
            .kill_on_drop(true);
        match tokio::time::timeout(std::time::Duration::from_secs(20), cmd.output()).await {
            Err(_) => "error: search timed out".into(),
            Ok(Err(e)) => format!("error: {e}"),
            Ok(Ok(out)) => {
                let t = String::from_utf8_lossy(&out.stdout).to_string();
                if t.is_empty() { "no matches".into() } else { clip(t, MAX_SEARCH_BYTES) }
            }
        }
    }

    async fn fleet_usage(&self) -> String {
        let url = format!("{}/api/snapshot", self.usage_url.trim_end_matches('/'));
        let v: Value = match self.http.get(&url).timeout(std::time::Duration::from_secs(5)).send().await {
            Ok(r) => match r.json().await { Ok(v) => v, Err(e) => return format!("error: {e}") },
            Err(e) => return format!("error: usage dashboard unreachable: {e}"),
        };
        let pick = |p: &str| v.pointer(p).cloned().unwrap_or(Value::Null);
        json!({
            "cursor_used": pick("/cursor/used"), "cursor_limit": pick("/cursor/limit"), "cursor_resets_at": pick("/cursor/resets_at"),
            "zai": pick("/zai"), "host": pick("/host"),
        }).to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("local-agent-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(&d).unwrap();
        d
    }

    #[test]
    fn dotdot_is_refused_even_if_it_would_stay_inside() {
        let root = tmp("dd");
        assert!(resolve_in_roots(&[root.clone()], "a/../b").is_err());
    }

    #[test]
    fn a_symlink_out_of_the_root_is_refused() {
        let root = tmp("sym");
        let outside = tmp("sym-out");
        std::fs::write(outside.join("secret"), "x").unwrap();
        std::os::unix::fs::symlink(&outside, root.join("link")).unwrap();
        assert!(resolve_in_roots(&[root.clone()], "link/secret").is_err());
    }

    #[test]
    fn a_file_inside_the_root_resolves_relative_and_absolute() {
        let root = tmp("ok");
        std::fs::write(root.join("f.txt"), "hi").unwrap();
        assert!(resolve_in_roots(&[root.clone()], "f.txt").is_ok());
        assert!(resolve_in_roots(&[root.clone()], root.join("f.txt").to_str().unwrap()).is_ok());
        assert!(resolve_in_roots(&[root.clone()], "/etc/passwd").is_err());
    }

    #[test]
    fn project_names_cannot_traverse() {
        assert!(valid_project_name("synapsix"));
        for bad in ["", ".", "..", "a/b", "../x", "a\\b"] {
            assert!(!valid_project_name(bad), "{bad}");
        }
    }

    #[test]
    fn clip_never_splits_a_character() {
        let s = "é".repeat(100);
        let c = clip(s, 51);
        assert!(c.ends_with("[truncated]"));
        assert!(c.is_char_boundary(c.len()));
    }
}

#[cfg(test)]
mod size_tests {
    use super::*;

    #[tokio::test]
    async fn tool_output_stays_within_the_prefill_budget() {
        let root = std::env::temp_dir().join(format!("local-agent-size-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("big")).unwrap();
        std::fs::write(root.join("big/AGENTS.md"), "x".repeat(100_000)).unwrap();
        std::fs::write(root.join("big/f.txt"), "y".repeat(100_000)).unwrap();
        let tb = Toolbox { roots: vec![root], usage_url: String::new(), http: reqwest::Client::new() };
        let notes = tb.call("project_notes", &json!({"project":"big"})).await;
        let file = tb.call("read_file", &json!({"path":"big/f.txt"})).await;
        assert!(notes.len() <= MAX_NOTES_BYTES + 16, "notes were {}", notes.len());
        assert!(file.len() <= MAX_FILE_BYTES + 16, "file was {}", file.len());
        assert!(notes.ends_with("[truncated]"));
    }
}
