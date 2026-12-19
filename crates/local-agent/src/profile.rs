//! The speed/depth slider: one number from 0 to 100 becomes concrete generation settings.
//!
//! The tradeoff is thinking, not model size (there is one model on this box). Thinking makes
//! answers better on hard questions and several times slower, so the slider turns it on only
//! when depth is asked for, and gives deeper settings more room and more tool rounds.

use serde::Serialize;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Profile {
    pub name: &'static str,
    pub thinking: bool,
    pub max_tokens: u32,
    pub max_tool_rounds: u32,
    pub temperature: f32,
}

pub const FAST: Profile = Profile { name: "fast", thinking: false, max_tokens: 700, max_tool_rounds: 2, temperature: 0.3 };
pub const BALANCED: Profile = Profile { name: "balanced", thinking: false, max_tokens: 1800, max_tool_rounds: 4, temperature: 0.5 };
pub const DEEP: Profile = Profile { name: "deep", thinking: true, max_tokens: 5000, max_tool_rounds: 6, temperature: 0.6 };

/// Anything outside 0..=100 is clamped, so a bad client value cannot select nothing.
pub fn from_slider(slider: i64) -> Profile {
    match slider.clamp(0, 100) {
        0..=33 => FAST,
        34..=66 => BALANCED,
        _ => DEEP,
    }
}

pub fn all() -> [Profile; 3] {
    [FAST, BALANCED, DEEP]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn boundaries_pick_the_expected_profile() {
        assert_eq!(from_slider(0).name, "fast");
        assert_eq!(from_slider(33).name, "fast");
        assert_eq!(from_slider(34).name, "balanced");
        assert_eq!(from_slider(66).name, "balanced");
        assert_eq!(from_slider(67).name, "deep");
        assert_eq!(from_slider(100).name, "deep");
    }

    #[test]
    fn out_of_range_is_clamped_not_rejected() {
        assert_eq!(from_slider(-50).name, "fast");
        assert_eq!(from_slider(9999).name, "deep");
    }

    #[test]
    fn only_the_deep_profile_thinks() {
        assert!(!FAST.thinking && !BALANCED.thinking && DEEP.thinking);
    }
}
