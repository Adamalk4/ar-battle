//! Core domain model: match configuration, player slots and rooms.
//!
//! Field names here are the **wire contract** with the Android client. They must match
//! `com.arbattle.game.net.Protocol.readConfig` and the `state`/`hit_confirmed` builders
//! exactly. Rename a field here and the client silently falls back to its default.

use serde::Serialize;
use std::collections::HashMap;
use std::time::{Duration, Instant};
use tokio::sync::mpsc::UnboundedSender;

use crate::hit::Vec3;

/// Match rules. Server-authoritative: clients receive these in `room_created`, `joined`
/// and `match_start` and must not override them.
#[derive(Debug, Clone, Serialize)]
pub struct MatchConfig {
    pub max_health: i32,
    pub damage_per_hit: i32,
    pub fire_cooldown_ms: u64,
    pub match_duration_sec: u32,
    pub respawn_enabled: bool,
    pub respawn_delay_ms: u64,
    pub weapon_range_m: f32,
    pub player_marker_radius_m: f32,
    pub health_pickup_count: u32,
    pub pickup_heal_amount: i32,
    pub score_per_hit: i32,
    pub score_per_win: i32,
    pub hit_angular_tolerance_rad: f32,
    /// Safety valve: damage above this is clamped, so a tampered client cannot one-shot.
    pub max_allowed_damage: i32,
}

impl Default for MatchConfig {
    fn default() -> Self {
        Self {
            max_health: 100,
            damage_per_hit: 12,
            fire_cooldown_ms: 450,
            match_duration_sec: 120,
            respawn_enabled: true,
            respawn_delay_ms: 2_500,
            weapon_range_m: 25.0,
            player_marker_radius_m: 0.35,
            health_pickup_count: 3,
            pickup_heal_amount: 25,
            score_per_hit: 100,
            score_per_win: 500,
            hit_angular_tolerance_rad: 0.03,
            max_allowed_damage: 50,
        }
    }
}

impl MatchConfig {
    pub fn duration(&self) -> Duration {
        Duration::from_secs(self.match_duration_sec as u64)
    }
}

/// Lifecycle of a room's match.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MatchPhase {
    Lobby,
    Countdown,
    Playing,
    Ended,
}



/// One participant in a room.
pub struct PlayerSlot {
    pub id: String,
    pub name: String,
    pub ready: bool,
    pub health: i32,
    pub score: i32,
    /// Position in **arena space**, published by the client's pose broadcast.
    pub position: Vec3,
    pub yaw: f32,
    pub down: bool,
    pub connected: bool,
    /// Last shot timestamp, for server-side cooldown enforcement.
    pub last_shot: Instant,
    /// When a downed player respawns (None when not waiting).
    pub respawn_at: Option<Instant>,
    /// Channel used to push messages to this player's WebSocket.
    pub tx: UnboundedSender<String>,
}

impl PlayerSlot {
    pub fn new(id: &str, name: String, config: &MatchConfig, tx: UnboundedSender<String>) -> Self {
        Self {
            id: id.to_string(),
            name,
            ready: false,
            health: config.max_health,
            score: 0,
            position: [0.0, 0.0, 0.0],
            yaw: 0.0,
            down: false,
            connected: true,
            last_shot: Instant::now() - Duration::from_secs(60),
            respawn_at: None,
            tx,
        }
    }

    /// Serialises this slot into the `players` array of a `state` message.
    pub fn to_json(&self) -> serde_json::Value {
        serde_json::json!({
            "id": self.id,
            "name": self.name,
            "health": self.health,
            "score": self.score,
            "ready": self.ready,
            "connected": self.connected,
            "pos": [self.position[0], self.position[1], self.position[2]],
            "yaw": self.yaw,
            "down": self.down,
        })
    }

    pub fn reset_for_round(&mut self, config: &MatchConfig) {
        self.health = config.max_health;
        self.score = 0;
        self.ready = false;
        self.down = false;
        self.respawn_at = None;
    }
}

/// A 1v1 room. Both slots are optional until players join.
pub struct Room {
    pub code: String,
    pub host: Option<PlayerSlot>,
    pub guest: Option<PlayerSlot>,
    pub config: MatchConfig,
    pub phase: MatchPhase,
    pub round: u32,
    pub time_left_ms: i64,
    /// Arena sync poses, filled by `sync_arena` from each device.
    pub host_yaw: Option<f32>,
    pub host_pos: Option<Vec3>,
    pub guest_yaw: Option<f32>,
    pub guest_pos: Option<Vec3>,
    /// True once both sync poses have been received and broadcast.
    pub arena_synced: bool,
    /// Rematch votes keyed by player id.
    pub rematch_votes: HashMap<String, bool>,
    /// Room creation time. Reserved for future idle-room expiry/cleanup.
    #[allow(dead_code)]
    pub created_at: Instant,
}

impl Room {
    pub fn new(code: String, config: MatchConfig) -> Self {
        let time_left_ms = config.match_duration_sec as i64 * 1000;
        Self {
            code,
            host: None,
            guest: None,
            config,
            phase: MatchPhase::Lobby,
            // Starts at 0; the first `start_match` increments it to round 1.
            round: 0,
            time_left_ms,
            host_yaw: None,
            host_pos: None,
            guest_yaw: None,
            guest_pos: None,
            arena_synced: false,
            rematch_votes: HashMap::new(),
            created_at: Instant::now(),
        }
    }

    pub fn is_full(&self) -> bool {
        self.host.is_some() && self.guest.is_some()
    }

    pub fn player_count(&self) -> usize {
        self.host.is_some() as usize + self.guest.is_some() as usize
    }

    /// Returns a mutable reference to the slot with the given id.
    pub fn slot_mut(&mut self, id: &str) -> Option<&mut PlayerSlot> {
        if let Some(host) = &mut self.host {
            if host.id == id {
                return Some(host);
            }
        }
        if let Some(guest) = &mut self.guest {
            if guest.id == id {
                return Some(guest);
            }
        }
        None
    }

    /// Returns an immutable reference to the slot with the given id.
    pub fn slot(&self, id: &str) -> Option<&PlayerSlot> {
        if let Some(host) = &self.host {
            if host.id == id {
                return Some(host);
            }
        }
        if let Some(guest) = &self.guest {
            if guest.id == id {
                return Some(guest);
            }
        }
        None
    }

    /// Both players present and ready.
    pub fn both_ready(&self) -> bool {
        self.host.as_ref().map(|h| h.ready).unwrap_or(false)
            && self.guest.as_ref().map(|g| g.ready).unwrap_or(false)
    }

    /// Sends a raw JSON string to every connected player in the room.
    pub fn broadcast(&self, message: serde_json::Value) {
        let text = message.to_string();
        for slot in self.host.iter().chain(self.guest.iter()) {
            let _ = slot.tx.send(text.clone());
        }
    }

    /// Sends a raw JSON string to one player.
    pub fn send_to(&self, id: &str, message: serde_json::Value) {
        if let Some(slot) = self.slot(id) {
            let _ = slot.tx.send(message.to_string());
        }
    }
}

/// Generates a short, unambiguous room code (no I/O/0/O to avoid confusion).
pub fn generate_room_code() -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let mut code = String::with_capacity(4);
    for _ in 0..4 {
        let idx = rand::random::<u8>() as usize % ALPHABET.len();
        code.push(ALPHABET[idx] as char);
    }
    code
}