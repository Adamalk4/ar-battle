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
    /// Legacy alias of `body_damage`, kept for older clients.
    pub damage_per_hit: i32,
    pub body_damage: i32,
    pub headshot_damage: i32,
    pub mag_size: i32,
    pub reload_ms: u64,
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
    /// Safety valve: damage above this is clamped (covers sniper headshot 110).
    pub max_allowed_damage: i32,
    pub max_players: usize,
    pub weapons: WeaponsConfig,
    pub loot: LootConfig,
}

/// Per-weapon stats, sent to clients in `config.weapons`.
#[derive(Debug, Clone, Copy, Serialize)]
pub struct WeaponConfig {
    pub body_damage: i32,
    pub headshot_damage: i32,
    pub cooldown_ms: u64,
    pub mag_size: i32,
    pub reload_ms: u64,
    pub range_m: f32,
    pub falloff_start_m: f32,
}

#[derive(Debug, Clone, Copy, Serialize)]
pub struct WeaponsConfig {
    pub pistol: WeaponConfig,
    pub smg: WeaponConfig,
    pub sniper: WeaponConfig,
}

impl WeaponsConfig {
    pub fn get(&self, id: &str) -> Option<WeaponConfig> {
        match id {
            "pistol" => Some(self.pistol),
            "smg" => Some(self.smg),
            "sniper" => Some(self.sniper),
            _ => None,
        }
    }
}

pub fn is_weapon_id(id: &str) -> bool {
    matches!(id, "pistol" | "smg" | "sniper")
}

#[derive(Debug, Clone, Copy, Serialize)]
pub struct LootConfig {
    pub count: usize,
    pub respawn_ms: u64,
    pub pickup_range_m: f32,
    pub pickup_angle_rad: f32,
    pub medkit_heal: i32,
}

/// One loot drop on the arena floor.
#[derive(Debug, Clone)]
pub struct LootItem {
    pub id: String,
    pub kind: String,
    pub position: Vec3,
    pub active: bool,
    pub respawn_at: Option<Instant>,
}

pub const LOOT_CYCLE: [&str; 4] = ["medkit", "ammo", "weapon_smg", "weapon_sniper"];

/// Four loot points on the floor, 3 m from arena centre (cardinal).
pub fn loot_point(index: usize) -> Vec3 {
    let angle = index as f32 * std::f32::consts::FRAC_PI_2;
    [3.0 * angle.sin(), 0.2, 3.0 * angle.cos()]
}

pub fn fresh_loot() -> Vec<LootItem> {
    LOOT_CYCLE
        .iter()
        .enumerate()
        .map(|(i, kind)| LootItem {
            id: format!("loot-{}", i + 1),
            kind: kind.to_string(),
            position: loot_point(i),
            active: true,
            respawn_at: None,
        })
        .collect()
}

pub fn next_loot_type(kind: &str) -> &'static str {
    let idx = LOOT_CYCLE.iter().position(|k| *k == kind).unwrap_or(0);
    LOOT_CYCLE[(idx + 1) % LOOT_CYCLE.len()]
}

/// Eight spawn points on a 6 m circle, y=1.5, facing the centre.
pub fn spawn_point(index: usize) -> Vec3 {
    let angle = index as f32 * std::f32::consts::FRAC_PI_4;
    [6.0 * angle.sin(), 1.5, 6.0 * angle.cos()]
}

pub fn spawn_yaw(index: usize) -> f32 {
    let [x, _, z] = spawn_point(index);
    x.atan2(z)
}

/// Forward vector for a yaw (yaw 0 faces -Z, PI faces +Z).
pub fn aim_from_yaw(yaw: f32) -> Vec3 {
    [-yaw.sin(), 0.0, -yaw.cos()]
}

impl Default for MatchConfig {
    fn default() -> Self {
        Self {
            max_health: 100,
            damage_per_hit: 18,
            body_damage: 18,
            headshot_damage: 36,
            mag_size: 12,
            reload_ms: 1_600,
            fire_cooldown_ms: 450,
            match_duration_sec: 120,
            respawn_enabled: true,
            respawn_delay_ms: 2_500,
            weapon_range_m: 25.0,
            player_marker_radius_m: 0.45,
            health_pickup_count: 3,
            pickup_heal_amount: 25,
            score_per_hit: 100,
            score_per_win: 500,
            hit_angular_tolerance_rad: 0.055,
            max_allowed_damage: 110,
            max_players: 8,
            weapons: WeaponsConfig {
                pistol: WeaponConfig {
                    body_damage: 18, headshot_damage: 36, cooldown_ms: 450,
                    mag_size: 12, reload_ms: 1_600, range_m: 25.0, falloff_start_m: 12.0,
                },
                smg: WeaponConfig {
                    body_damage: 10, headshot_damage: 20, cooldown_ms: 150,
                    mag_size: 30, reload_ms: 2_000, range_m: 20.0, falloff_start_m: 8.0,
                },
                sniper: WeaponConfig {
                    body_damage: 55, headshot_damage: 110, cooldown_ms: 1_500,
                    mag_size: 5, reload_ms: 2_600, range_m: 40.0, falloff_start_m: 30.0,
                },
            },
            loot: LootConfig {
                count: 4,
                respawn_ms: 25_000,
                pickup_range_m: 8.0,
                pickup_angle_rad: 0.35,
                medkit_heal: 40,
            },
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
    /// Score is kills (+1 per kill).
    pub score: i32,
    pub kills: i32,
    pub deaths: i32,
    pub weapon: String,
    /// Position in **arena space**, published by the client's pose broadcast.
    pub position: Vec3,
    pub yaw: f32,
    pub aim: Vec3,
    pub spawn_index: usize,
    pub sync_pos: Option<Vec3>,
    pub sync_yaw: Option<f32>,
    /// Recent pickup attempt times, for the 5/s pickup cap.
    pub pickup_times: Vec<Instant>,
    pub down: bool,
    pub connected: bool,
    /// Rounds left in the magazine (server-authoritative).
    pub ammo: i32,
    /// When the current reload completes (None when not reloading).
    pub reload_ends_at: Option<Instant>,
    /// Last shot timestamp, for server-side cooldown enforcement.
    pub last_shot: Instant,
    /// When a downed player respawns (None when not waiting).
    pub respawn_at: Option<Instant>,
    /// Last accepted pose time, for the ~30/s pose spam cap.
    pub last_pose_at: Option<Instant>,
    /// Channel used to push messages to this player's WebSocket.
    pub tx: UnboundedSender<String>,
}

impl PlayerSlot {
    pub fn new(
        id: &str,
        name: String,
        config: &MatchConfig,
        tx: UnboundedSender<String>,
        spawn_index: usize,
    ) -> Self {
        Self {
            id: id.to_string(),
            name,
            ready: false,
            health: config.max_health,
            score: 0,
            kills: 0,
            deaths: 0,
            weapon: "pistol".to_string(),
            position: spawn_point(spawn_index),
            yaw: spawn_yaw(spawn_index),
            aim: aim_from_yaw(spawn_yaw(spawn_index)),
            spawn_index,
            sync_pos: None,
            sync_yaw: None,
            pickup_times: Vec::new(),
            down: false,
            connected: true,
            ammo: config.weapons.pistol.mag_size,
            reload_ends_at: None,
            last_shot: Instant::now() - Duration::from_secs(60),
            respawn_at: None,
            last_pose_at: None,
            tx,
        }
    }

    /// Serialises this slot into the `players` array of a `state` message.
    pub fn to_json(&self, is_host: bool) -> serde_json::Value {
        let pos = [self.position[0], self.position[1], self.position[2]];
        serde_json::json!({
            "id": self.id,
            "name": self.name,
            "health": self.health,
            "hp": self.health,
            "score": self.score,
            "kills": self.kills,
            "deaths": self.deaths,
            "ready": self.ready,
            // players[0] is the host; clients follow host migration via this.
            "is_host": is_host,
            "connected": self.connected,
            "pos": pos,
            "position": pos,
            "yaw": self.yaw,
            "aim": self.aim,
            "down": self.down,
            "alive": !self.down && self.health > 0,
            "weapon": self.weapon,
            "spawn_position": spawn_point(self.spawn_index),
            "ammo": self.ammo,
            "reloading": self.is_reloading(),
        })
    }

    /// Match-start reset: keeps the lobby-selected weapon.
    pub fn reset_for_match(&mut self, config: &MatchConfig) {
        self.health = config.max_health;
        self.score = 0;
        self.kills = 0;
        self.deaths = 0;
        self.ready = false;
        self.down = false;
        self.respawn_at = None;
        self.ammo = config
            .weapons
            .get(&self.weapon)
            .map(|w| w.mag_size)
            .unwrap_or(config.mag_size);
        self.reload_ends_at = None;
        self.position = spawn_point(self.spawn_index);
        self.yaw = spawn_yaw(self.spawn_index);
        self.aim = aim_from_yaw(self.yaw);
    }

    /// Rematch reset back to lobby defaults (pistol, full mag).
    pub fn reset_for_rematch(&mut self, config: &MatchConfig) {
        self.weapon = "pistol".to_string();
        self.reset_for_match(config);
    }

    pub fn is_reloading(&self) -> bool {
        self.reload_ends_at.map(|at| Instant::now() < at).unwrap_or(false)
    }

    /// Refills the magazine if the reload time has elapsed.
    /// Returns true when a reload completed.
    pub fn complete_reload_if_due(&mut self, config: &MatchConfig) -> bool {
        match self.reload_ends_at {
            Some(at) if Instant::now() >= at => {
                self.reload_ends_at = None;
                self.ammo = config
                    .weapons
                    .get(&self.weapon)
                    .map(|w| w.mag_size)
                    .unwrap_or(config.mag_size);
                true
            }
            _ => false,
        }
    }
}

/// An FFA room for up to `config.max_players` (8) players.
/// `players[0]` is the host; array order is join order.
pub struct Room {
    pub code: String,
    pub players: Vec<PlayerSlot>,
    pub loot: Vec<LootItem>,
    pub config: MatchConfig,
    pub phase: MatchPhase,
    pub round: u32,
    pub time_left_ms: i64,
    /// Wall-clock match end; time_left_ms is derived from this each tick
    /// (no decrement drift).
    pub match_ends_at: Option<Instant>,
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
            players: Vec::new(),
            loot: Vec::new(),
            config,
            phase: MatchPhase::Lobby,
            // Starts at 0; the first `start_match` increments it to round 1.
            round: 0,
            time_left_ms,
            match_ends_at: None,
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
        self.players.len() >= self.config.max_players
    }

    pub fn player_count(&self) -> usize {
        self.players.len()
    }

    /// Returns a mutable reference to the slot with the given id.
    pub fn slot_mut(&mut self, id: &str) -> Option<&mut PlayerSlot> {
        self.players.iter_mut().find(|p| p.id == id)
    }

    /// Returns an immutable reference to the slot with the given id.
    pub fn slot(&self, id: &str) -> Option<&PlayerSlot> {
        self.players.iter().find(|p| p.id == id)
    }

    /// At least two players and everyone ready (auto-start condition).
    pub fn all_ready(&self) -> bool {
        self.players.len() >= 2 && self.players.iter().all(|p| p.ready)
    }

    /// Sends a raw JSON string to every connected player in the room.
    pub fn broadcast(&self, message: serde_json::Value) {
        let text = message.to_string();
        for slot in &self.players {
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

/// Trims, strips control characters, caps at 24 chars; empty becomes
/// "Player". Mirrors sanitizeName in cloudflare/src/index.ts.
pub fn sanitize_name(name: &str) -> String {
    let cleaned: String = name
        .chars()
        .filter(|c| !c.is_control())
        .take(24)
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        "Player".to_string()
    } else {
        trimmed.to_string()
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