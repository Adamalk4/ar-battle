//! Authoritative match state and message handling.
//!
//! This module is the single source of truth for a match. Clients send *intent*
//! (`fire`, `pose`, `ready`, …); this module decides the outcome and pushes the result
//! back. Nothing a client claims about its own health, score or hits is trusted.
//!
//! FFA for up to 8 players: score is kills, weapons/loot are server-side,
//! mirroring cloudflare/src/index.ts exactly.
//!
//! Concurrency model: one `tokio::sync::RwLock<HashMap<code, Room>>`. Handlers take the
//! lock, mutate, and push replies through per-player unbounded channels. No `await` is
//! held across the lock, so the async runtime is never blocked.

use std::collections::HashSet;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::{json, Map, Value};
use tokio::sync::mpsc::UnboundedSender;
use tokio::sync::RwLock;

use crate::hit::{dot, length, normalize, ray_hits_sphere, shot_damage, sub, Vec3};
use crate::model::{
    aim_from_yaw, fresh_loot, generate_room_code, is_weapon_id, next_loot_type, sanitize_name,
    spawn_point, spawn_yaw, MatchConfig, MatchPhase, PlayerSlot, Room,
};

/// Per-connection context: which room and player slot this socket belongs to.
/// Mutated as the client creates or joins a room.
#[derive(Clone)]
pub struct ConnContext {
    pub room_code: Option<String>,
    pub player_id: Option<String>,
    /// Failed join_room attempts in the current window (code guessing cap).
    pub join_fail_count: u32,
    pub join_fail_window_start: Instant,
}

impl Default for ConnContext {
    fn default() -> Self {
        Self {
            room_code: None,
            player_id: None,
            join_fail_count: 0,
            join_fail_window_start: Instant::now(),
        }
    }
}

/// Shared server state. Cloned into every axum handler and every match task.
#[derive(Clone)]
pub struct AppState {
    pub rooms: Arc<RwLock<std::collections::HashMap<String, Room>>>,
    /// Default config applied to newly created rooms.
    pub config: MatchConfig,
    /// Room codes with a running match tick task, to avoid duplicate loops.
    running: Arc<RwLock<HashSet<String>>>,
}

impl AppState {
    pub fn new(config: MatchConfig) -> Self {
        Self {
            rooms: Arc::new(RwLock::new(std::collections::HashMap::new())),
            config,
            running: Arc::new(RwLock::new(HashSet::new())),
        }
    }

    // ------------------------------------------------------------------ room lifecycle

    /// Creates a room and registers the first player as host (P1).
    pub async fn create_room(&self, ctx: &mut ConnContext, name: String, tx: UnboundedSender<String>) {
        let name = sanitize_name(&name);
        let code = self.allocate_room_code().await;
        let mut room = Room::new(code.clone(), self.config.clone());
        room.players
            .push(PlayerSlot::new("P1", name, &room.config, tx.clone(), 0));

        let players: Vec<Value> = room.players.iter().enumerate().map(|(i, s)| s.to_json(i == 0)).collect();
        let message = json!({
            "type": "room_created",
            "room": code.clone(),
            "player_id": "P1",
            "spawn_position": spawn_point(0),
            "config": room.config,
            "players": players,
        });
        let _ = tx.send(message.to_string());

        self.rooms.write().await.insert(code.clone(), room);

        ctx.room_code = Some(code.clone());
        ctx.player_id = Some("P1".to_string());
        tracing::info!(room = %code, "room created");
    }

    /// Joins an existing room (lobby/ended, up to 8 players). Joining a live
    /// match is refused with "in_progress". Returns the error code on
    /// failure so the transport can rate limit code guessing; None on success.
    pub async fn join_room(&self, ctx: &mut ConnContext, code: String, name: String, tx: UnboundedSender<String>) -> Option<&'static str> {
        let name = sanitize_name(&name);
        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else {
            let _ = tx.send(json!({
                "type": "error", "code": "room_not_found",
                "message": format!("No room with code {code}"),
            }).to_string());
            return Some("room_not_found");
        };

        if room.phase == MatchPhase::Countdown || room.phase == MatchPhase::Playing {
            let _ = tx.send(json!({
                "type": "error", "code": "in_progress",
                "message": "That match is already in progress.",
            }).to_string());
            return Some("in_progress");
        }
        if room.is_full() {
            let _ = tx.send(json!({
                "type": "error", "code": "room_full",
                "message": "That room already has eight players.",
            }).to_string());
            return Some("room_full");
        }

        // Lowest free slot number determines id and spawn point.
        let mut spawn_index = 0;
        while room.players.iter().any(|p| p.spawn_index == spawn_index) {
            spawn_index += 1;
        }
        let player_id = format!("P{}", spawn_index + 1);
        for slot in &room.players {
            let _ = slot.tx.send(json!({
                "type": "player_joined",
                "player_id": player_id,
                "name": name,
            }).to_string());
        }
        room.players.push(PlayerSlot::new(
            &player_id,
            name,
            &room.config,
            tx.clone(),
            spawn_index,
        ));

        let players: Vec<Value> = room.players.iter().enumerate().map(|(i, s)| s.to_json(i == 0)).collect();
        let _ = tx.send(json!({
            "type": "joined",
            "room": code.clone(),
            "player_id": player_id,
            "role": if spawn_index == 0 { "host" } else { "guest" },
            "spawn_position": spawn_point(spawn_index),
            "config": room.config,
            "players": players,
        }).to_string());
        broadcast_state(room);
        drop(rooms);

        ctx.room_code = Some(code.clone());
        ctx.player_id = Some(player_id);
        tracing::info!(room = %code, "player joined");
        None
    }

    /// Removes a player from their room (disconnect or explicit leave).
    pub async fn leave_room(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(player_id)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        ctx.room_code = None;
        ctx.player_id = None;

        let mut started = false;
        {
            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { return };
            room.players.retain(|p| p.id != player_id);
            room.rematch_votes.remove(&player_id);

            if room.player_count() == 0 {
                rooms.remove(&code);
                drop(rooms);
                self.running.write().await.remove(&code);
                tracing::info!(room = %code, "room removed (empty)");
                return;
            }

            let was_live = room.phase == MatchPhase::Playing || room.phase == MatchPhase::Countdown;
            room.broadcast(json!({
                "type": "player_left",
                "player_id": player_id,
            }));

            if was_live && room.player_count() == 1 {
                // FFA continues while at least two remain; last one standing wins.
                let winner = room.players[0].id.clone();
                finish_match(room, Some(&winner), "opponent_left");
            } else {
                broadcast_state(room);
                // A departure can leave everyone remaining ready.
                started = maybe_auto_start(room);
            }
        }
        if started {
            self.ensure_match_task(code.clone()).await;
        }
        tracing::info!(room = %code, player = %player_id, "player left");
    }

    // ------------------------------------------------------------------ message dispatch

    /// Routes one inbound client message. `create_room` and `join_room` are handled by
    /// the caller (ws.rs) because they need the connection's send channel.
    pub async fn handle(&self, ctx: &mut ConnContext, msg: Value) {
        let msg_type = msg.get("type").and_then(Value::as_str).unwrap_or("");

        match msg_type {
            "ready" => self.handle_ready(ctx, msg.get("value").and_then(Value::as_bool).unwrap_or(false)).await,
            "sync_arena" => self.handle_sync_arena(ctx, &msg).await,
            "start_match" => self.handle_start_match(ctx).await,
            "pose" => self.handle_pose(ctx, &msg).await,
            "fire" => self.handle_fire(ctx, &msg).await,
            "reload" => self.handle_reload(ctx).await,
            "select_weapon" => self.handle_select_weapon(ctx, &msg).await,
            "pickup" => self.handle_pickup(ctx, &msg).await,
            "rematch_request" => self.handle_rematch(ctx).await,
            "leave" => self.leave_room(ctx).await,
            "ping" => {
                if let (Some(code), Some(pid)) = (&ctx.room_code, &ctx.player_id) {
                    self.send_pong(code, pid).await;
                }
            }
            other => tracing::debug!(kind = %other, "unknown or caller-handled message"),
        }
    }

    async fn send_pong(&self, code: &str, pid: &str) {
        let rooms = self.rooms.read().await;
        if let Some(room) = rooms.get(code) {
            room.send_to(pid, json!({ "type": "pong" }));
        }
    }

    async fn handle_ready(&self, ctx: &mut ConnContext, ready: bool) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let started = {
            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { return };
            if let Some(slot) = room.slot_mut(&pid) {
                slot.ready = ready;
            }
            room.broadcast(json!({
                "type": "ready_state",
                "player_id": pid,
                "ready": ready,
            }));
            broadcast_state(room);
            maybe_auto_start(room)
        };
        if started {
            self.ensure_match_task(code).await;
        }
    }

    async fn handle_sync_arena(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let yaw = read_yaw(msg.get("yaw"));
        let Some(pos) = read_vec3(msg.get("pos")) else { return };

        let started = {
            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { return };
            if let Some(slot) = room.slot_mut(&pid) {
                slot.sync_pos = Some(pos);
                slot.sync_yaw = Some(yaw);
            }
            // Legacy host/guest sync gate: host is the first player, guest
            // the second. Later joiners sync for their own alignment but do
            // not gate the start.
            let host_id = room.players.first().map(|p| p.id.clone());
            let guest_id = room.players.get(1).map(|p| p.id.clone());
            if host_id.as_deref() == Some(pid.as_str()) {
                room.host_yaw = Some(yaw);
                room.host_pos = Some(pos);
            } else if guest_id.as_deref() == Some(pid.as_str()) {
                room.guest_yaw = Some(yaw);
                room.guest_pos = Some(pos);
            }

            let mut started = false;
            if let (Some(hy), Some(hp), Some(gy), Some(gp)) =
                (room.host_yaw, room.host_pos, room.guest_yaw, room.guest_pos)
            {
                if !room.arena_synced {
                    room.arena_synced = true;
                    let synced: Vec<Value> = room
                        .players
                        .iter()
                        .filter(|p| p.sync_pos.is_some())
                        .map(|p| json!({ "id": p.id, "pos": p.sync_pos, "yaw": p.sync_yaw }))
                        .collect();
                    room.broadcast(json!({
                        "type": "arena_sync",
                        "host_yaw": hy,
                        "host_pos": vec_to_json(hp),
                        "guest_yaw": gy,
                        "guest_pos": vec_to_json(gp),
                        "players": synced,
                    }));
                    tracing::info!(room = %code, "arena synced");
                    started = maybe_auto_start(room);
                }
            }
            started
        };
        if started {
            self.ensure_match_task(code).await;
        }
    }

    async fn handle_start_match(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let started = {
            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { return };
            if room.phase == MatchPhase::Countdown || room.phase == MatchPhase::Playing {
                return; // already starting/started (auto-start beat the tap)
            }
            if room.player_count() < 2 {
                room.send_to(&pid, json!({
                    "type": "error", "code": "not_enough_players",
                    "message": "Two players are required to start.",
                }));
                return;
            }
            // The host may force-start with >=2 players even if not everyone
            // is ready; anyone else waits for the all-ready auto-start.
            let is_host = room.players.first().map(|p| p.id.as_str()) == Some(pid.as_str());
            if !is_host && !room.all_ready() {
                room.send_to(&pid, json!({
                    "type": "error", "code": "not_host",
                    "message": "Only the host can start before everyone is ready.",
                }));
                return;
            }
            if !room.arena_synced {
                room.broadcast(json!({
                    "type": "error", "code": "arena_not_synced",
                    "message": "Both players must sync the arena first.",
                }));
                return;
            }
            start_match(room);
            true
        };
        if started {
            self.ensure_match_task(code).await;
        }
    }

    /// Spawns the match tick loop unless one is already running.
    async fn ensure_match_task(&self, code: String) {
        let mut running = self.running.write().await;
        if running.insert(code.clone()) {
            drop(running);
            let state = self.clone();
            tokio::spawn(async move {
                state.run_match(code.clone()).await;
                state.running.write().await.remove(&code);
            });
        }
    }

    async fn handle_pose(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let Some(pos) = read_vec3(msg.get("pos")) else { return };
        let yaw = read_yaw(msg.get("yaw"));
        let aim = read_vec3(msg.get("aim").or_else(|| msg.get("direction")));

        let mut rooms = self.rooms.write().await;
        if let Some(room) = rooms.get_mut(&code) {
            if let Some(slot) = room.slot_mut(&pid) {
                // Pose spam cap ~30/s; excess dropped silently.
                let now = Instant::now();
                if slot
                    .last_pose_at
                    .map(|at| now.duration_since(at) < Duration::from_millis(33))
                    .unwrap_or(false)
                {
                    return;
                }
                slot.last_pose_at = Some(now);
                slot.position = pos;
                slot.yaw = yaw;
                slot.aim = aim.map(normalize).unwrap_or_else(|| aim_from_yaw(yaw));
            }
        }
    }

    async fn handle_select_weapon(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let weapon = msg.get("weapon").and_then(Value::as_str).unwrap_or("");
        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };
        if !is_weapon_id(weapon) {
            room.send_to(&pid, json!({
                "type": "error", "code": "invalid_weapon",
                "message": "Unknown weapon.",
            }));
            return;
        }
        if room.phase == MatchPhase::Countdown || room.phase == MatchPhase::Playing {
            room.send_to(&pid, json!({
                "type": "error", "code": "weapon_locked",
                "message": "Weapons can only be changed in the lobby (or via loot).",
            }));
            return;
        }
        let cfg = room.config.clone();
        if let Some(slot) = room.slot_mut(&pid) {
            slot.weapon = weapon.to_string();
            slot.ammo = cfg.weapons.get(weapon).map(|w| w.mag_size).unwrap_or(0);
            slot.reload_ends_at = None;
        }
        broadcast_state(room);
    }

    /// Starts a reload. Allowed any time the player is in the room (lobby
    /// too) when the magazine is not full and no reload is already running;
    /// other cases are a silent no-op. An immediate `state` broadcast shows
    /// reloading:true; a spawned timer (plus the match tick and fire/reload
    /// checks) completes it after the weapon's reload_ms and broadcasts
    /// `state` again with ammo refilled. No separate reload_state message.
    async fn handle_reload(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let reload_ms = {
            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { return };
            let cfg = room.config.clone();
            let completed = complete_due_reloads(room, &cfg);
            let Some(slot) = room.slot_mut(&pid) else { return };
            let weapon = cfg.weapons.get(&slot.weapon).unwrap_or(cfg.weapons.pistol);
            if slot.reload_ends_at.is_some() || slot.ammo >= weapon.mag_size {
                if completed {
                    broadcast_state(room);
                }
                return;
            }
            slot.reload_ends_at = Some(Instant::now() + Duration::from_millis(weapon.reload_ms));
            broadcast_state(room);
            weapon.reload_ms
        };

        // Completion timer so the refill broadcasts even outside the playing
        // tick (e.g. a lobby reload). If fire/tick completes it first, this
        // finds nothing due and stays silent.
        let state = self.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(reload_ms)).await;
            let mut rooms = state.rooms.write().await;
            if let Some(room) = rooms.get_mut(&code) {
                let cfg = room.config.clone();
                if complete_due_reloads(room, &cfg) {
                    broadcast_state(room);
                }
            }
        });
    }

    /// Validates a shot and, if it lands, applies damage and kill credit.
    async fn handle_fire(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(shooter_id)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let raw_origin = read_vec3(msg.get("origin"));
        let direction = read_vec3(msg.get("direction"));

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };

        if room.phase != MatchPhase::Playing {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "match_not_live" }));
            return;
        }

        let shooter_down = room.slot(&shooter_id).map(|s| s.down || s.health <= 0).unwrap_or(true);
        if shooter_down {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "shooter_down" }));
            return;
        }

        // Non-finite origin/direction can never hit and must not reach the
        // damage math. Rejected as a miss, spending no ammo/cooldown.
        let (Some(raw_origin), Some(direction)) = (raw_origin, direction) else {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "miss" }));
            return;
        };
        // Anti-teleport clamp: origin far from the shooter's last pose is
        // pulled back to that pose instead of trusting the claim.
        let shooter_pos = room.slot(&shooter_id).map(|s| s.position).unwrap_or([0.0; 3]);
        let origin = if length(sub(raw_origin, shooter_pos)) > 3.0 {
            shooter_pos
        } else {
            raw_origin
        };

        // A reload that elapsed since the last tick completes before the
        // shot is judged; the fresh state goes out ahead of the result.
        let cfg = room.config.clone();
        if complete_due_reloads(room, &cfg) {
            broadcast_state(room);
        }

        let weapon_id = room.slot(&shooter_id).map(|s| s.weapon.clone()).unwrap_or_default();
        let weapon = cfg.weapons.get(&weapon_id).unwrap_or(cfg.weapons.pistol);

        // Magazine state outranks cooldown.
        let (reloading, ammo) = room
            .slot(&shooter_id)
            .map(|s| (s.reload_ends_at.is_some(), s.ammo))
            .unwrap_or((false, 0));
        if reloading {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "reloading" }));
            return;
        }
        if ammo <= 0 {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "empty" }));
            return;
        }

        // Per-weapon cooldown enforcement.
        let now = Instant::now();
        let too_soon = room
            .slot(&shooter_id)
            .map(|s| now.duration_since(s.last_shot).as_millis() < weapon.cooldown_ms as u128)
            .unwrap_or(false);
        if too_soon {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "cooldown" }));
            return;
        }
        if let Some(shooter) = room.slot_mut(&shooter_id) {
            shooter.last_shot = now;
        }

        let opponents: Vec<(String, Vec3, bool)> = room
            .players
            .iter()
            .filter(|p| p.id != shooter_id)
            .map(|p| (p.id.clone(), p.position, !p.down && p.health > 0))
            .collect();
        if opponents.is_empty() {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "no_opponent" }));
            return;
        }
        if opponents.iter().all(|(_, _, alive)| !alive) {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "target_down" }));
            return;
        }

        // Accepted shot: hit or miss, one round is spent.
        if let Some(shooter) = room.slot_mut(&shooter_id) {
            shooter.ammo -= 1;
        }

        // FFA target: nearest living opponent inside tolerance+radius.
        let mut target: Option<(String, Vec3)> = None;
        let mut target_distance = f32::INFINITY;
        for (id, pos, alive) in &opponents {
            if !alive {
                continue;
            }
            if !ray_hits_sphere(
                origin,
                direction,
                *pos,
                cfg.player_marker_radius_m,
                weapon.range_m,
                cfg.hit_angular_tolerance_rad,
            ) {
                continue;
            }
            let distance = length(sub(*pos, origin));
            if distance < target_distance {
                target_distance = distance;
                target = Some((id.clone(), *pos));
            }
        }
        let Some((target_id, target_pos)) = target else {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "miss" }));
            return;
        };

        let (headshot, damage) = shot_damage(
            origin,
            direction,
            target_pos,
            weapon.body_damage,
            weapon.headshot_damage,
            weapon.falloff_start_m,
            weapon.range_m,
            cfg.max_allowed_damage,
        );

        let mut target_health = 0;
        let mut killed = false;
        if let Some(victim) = room.slot_mut(&target_id) {
            victim.health = (victim.health - damage).max(0);
            target_health = victim.health;
            if victim.health <= 0 {
                killed = true;
                victim.deaths += 1;
                victim.down = true;
                victim.respawn_at = Some(now + Duration::from_millis(cfg.respawn_delay_ms));
            }
        }
        if killed {
            if let Some(shooter) = room.slot_mut(&shooter_id) {
                shooter.kills += 1;
                shooter.score = shooter.kills;
            }
        }

        room.broadcast(json!({
            "type": "hit_confirmed",
            "shooter": shooter_id,
            "target": target_id,
            "target_id": target_id,
            "damage": damage,
            "headshot": headshot,
            "killed": killed,
            "target_health": target_health,
        }));
    }

    async fn handle_pickup(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let loot_id = msg.get("loot_id").and_then(Value::as_str).map(str::to_string);

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };
        let cfg = room.config.clone();

        // Pickup spam cap: 5 attempts/s per player.
        let now = Instant::now();
        let rate_limited = match room.slot_mut(&pid) {
            Some(slot) => {
                slot.pickup_times.retain(|t| now.duration_since(*t) < Duration::from_secs(1));
                if slot.pickup_times.len() >= 5 {
                    true
                } else {
                    slot.pickup_times.push(now);
                    false
                }
            }
            None => false,
        };
        let fail = |room: &Room, reason: &str| {
            room.send_to(&pid, json!({
                "type": "pickup_result",
                "ok": false,
                "loot_id": loot_id,
                "reason": reason,
            }));
        };
        if rate_limited {
            fail(room, "rate_limited");
            return;
        }
        if room.phase != MatchPhase::Playing {
            fail(room, "match_not_live");
            return;
        }
        let Some(player) = room.slot(&pid) else { return };
        if player.down || player.health <= 0 {
            fail(room, "player_down");
            return;
        }
        let (player_pos, player_aim, player_health) = (player.position, player.aim, player.health);

        let Some(loot_idx) = room
            .loot
            .iter()
            .position(|l| l.active && Some(&l.id) == loot_id.as_ref())
        else {
            fail(room, "loot_not_found");
            return;
        };
        let loot_pos = room.loot[loot_idx].position;
        let loot_kind = room.loot[loot_idx].kind.clone();

        let dx = loot_pos[0] - player_pos[0];
        let dz = loot_pos[2] - player_pos[2];
        if (dx * dx + dz * dz).sqrt() > cfg.loot.pickup_range_m {
            fail(room, "too_far");
            return;
        }
        // Loose aim check (0.35 rad): the player points the phone at the loot.
        let to_loot = sub(loot_pos, player_pos);
        if length(to_loot) > 0.01 {
            let cos_angle = dot(normalize(player_aim), normalize(to_loot)).clamp(-1.0, 1.0);
            if cos_angle.acos() > cfg.loot.pickup_angle_rad {
                fail(room, "not_aiming");
                return;
            }
        }
        if loot_kind == "medkit" && player_health >= cfg.max_health {
            fail(room, "full_hp");
            return;
        }

        let effect = loot_kind.clone();
        let (hp, weapon_id, ammo) = {
            let Some(player) = room.slot_mut(&pid) else { return };
            match effect.as_str() {
                "medkit" => {
                    player.health = (player.health + cfg.loot.medkit_heal).min(cfg.max_health);
                }
                "ammo" => {
                    player.ammo = cfg.weapons.get(&player.weapon).map(|w| w.mag_size).unwrap_or(0);
                    player.reload_ends_at = None;
                }
                "weapon_smg" | "weapon_sniper" => {
                    player.weapon = if effect == "weapon_smg" { "smg" } else { "sniper" }.to_string();
                    player.ammo = cfg.weapons.get(&player.weapon).map(|w| w.mag_size).unwrap_or(0);
                    player.reload_ends_at = None;
                }
                _ => {}
            }
            (player.health, player.weapon.clone(), player.ammo)
        };
        let loot = &mut room.loot[loot_idx];
        loot.active = false;
        loot.respawn_at = Some(now + Duration::from_millis(cfg.loot.respawn_ms));
        loot.kind = next_loot_type(&loot.kind).to_string();

        room.send_to(&pid, json!({
            "type": "pickup_result",
            "ok": true,
            "loot_id": loot_id,
            "effect": effect,
            "hp": hp,
            "weapon": weapon_id,
            "ammo": ammo,
        }));
        broadcast_state(room);
    }

    async fn handle_rematch(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };

        room.rematch_votes.insert(pid, true);
        let mut votes_map = Map::new();
        for (player, vote) in room.rematch_votes.iter() {
            votes_map.insert(player.clone(), json!(vote));
        }
        room.broadcast(json!({
            "type": "rematch_state",
            "votes": Value::Object(votes_map),
        }));

        let all_voted = room.player_count() >= 2
            && room.players.iter().all(|p| room.rematch_votes.get(&p.id) == Some(&true));

        if all_voted {
            room.phase = MatchPhase::Lobby;
            room.match_ends_at = None;
            room.rematch_votes.clear();
            room.arena_synced = false;
            room.host_yaw = None;
            room.host_pos = None;
            room.guest_yaw = None;
            room.guest_pos = None;
            room.loot = Vec::new();
            room.time_left_ms = room.config.duration().as_millis() as i64;
            let cfg = room.config.clone();
            for slot in &mut room.players {
                slot.reset_for_rematch(&cfg);
            }
            room.broadcast(json!({ "type": "rematch_state", "votes": {}, "reset": true }));
            broadcast_state(room);
            tracing::info!(room = %code, "rematch confirmed, back to lobby");
        }
    }

    // ------------------------------------------------------------------ match loop

    /// Ticks a live match: countdown → playing → timer/respawn/loot → end.
    async fn run_match(&self, code: String) {
        let is_counting_down = {
            let rooms = self.rooms.read().await;
            rooms.get(&code).map(|r| r.phase == MatchPhase::Countdown).unwrap_or(false)
        };
        if is_counting_down {
            tokio::time::sleep(Duration::from_millis(3_000)).await;
        }
        {
            let mut rooms = self.rooms.write().await;
            if let Some(room) = rooms.get_mut(&code) {
                if room.phase == MatchPhase::Countdown {
                    room.phase = MatchPhase::Playing;
                    broadcast_state(room);
                }
            }
        }

        let mut interval = tokio::time::interval(Duration::from_millis(100));
        loop {
            interval.tick().await;

            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { break };
            if room.phase != MatchPhase::Playing {
                break;
            }

            let cfg = room.config.clone();
            let now = Instant::now();

            complete_due_reloads(room, &cfg);

            // Respawns at the spawn point farthest from living opponents.
            let respawning: Vec<String> = room
                .players
                .iter()
                .filter(|p| p.down && p.respawn_at.map(|at| now >= at).unwrap_or(false))
                .map(|p| p.id.clone())
                .collect();
            for id in respawning {
                let spawn_index = farthest_spawn_index(room, &id);
                if let Some(slot) = room.slot_mut(&id) {
                    slot.health = cfg.max_health;
                    slot.down = false;
                    slot.respawn_at = None;
                    slot.ammo = cfg.weapons.get(&slot.weapon).map(|w| w.mag_size).unwrap_or(0);
                    slot.reload_ends_at = None;
                    slot.spawn_index = spawn_index;
                    slot.position = spawn_point(spawn_index);
                    slot.yaw = spawn_yaw(spawn_index);
                    slot.aim = aim_from_yaw(slot.yaw);
                }
            }

            // Loot respawns (timestamps only; nothing leaks on room close).
            for loot in &mut room.loot {
                if !loot.active && loot.respawn_at.map(|at| now >= at).unwrap_or(false) {
                    loot.active = true;
                    loot.respawn_at = None;
                }
            }

            // Timer derived from the match-end timestamp (no decrement drift).
            room.time_left_ms = match room.match_ends_at {
                Some(ends) => ends
                    .checked_duration_since(now)
                    .map(|d| d.as_millis() as i64)
                    .unwrap_or(0),
                None => room.time_left_ms - 100,
            };
            if room.time_left_ms <= 0 {
                finish_match(room, None, "time_up");
                break;
            }

            broadcast_state(room);
        }
    }

    async fn allocate_room_code(&self) -> String {
        loop {
            let code = generate_room_code();
            if !self.rooms.read().await.contains_key(&code) {
                return code;
            }
        }
    }
}

/// Auto-start: lobby, at least 2 players, everyone ready, arena synced.
/// Caller holds the lock; returns true when the match started.
fn maybe_auto_start(room: &mut Room) -> bool {
    if room.phase != MatchPhase::Lobby || !room.arena_synced || !room.all_ready() {
        return false;
    }
    start_match(room);
    true
}

/// Resets everyone, spawns loot, enters countdown. Caller holds the lock.
fn start_match(room: &mut Room) {
    let cfg = room.config.clone();
    for slot in &mut room.players {
        slot.reset_for_match(&cfg);
    }
    room.loot = fresh_loot();
    room.phase = MatchPhase::Countdown;
    room.round += 1;
    room.time_left_ms = cfg.duration().as_millis() as i64;
    room.match_ends_at = Some(Instant::now() + Duration::from_millis(3_000) + cfg.duration());
    room.rematch_votes.clear();
    room.broadcast(json!({
        "type": "match_start",
        "starts_in_ms": 3_000,
        "round": room.round,
        "config": cfg,
    }));
    broadcast_state(room);
}

/// Broadcasts the authoritative `state` snapshot. Caller holds the lock.
/// Also the reload start/completion and loot-change signal.
fn broadcast_state(room: &Room) {
    let players: Vec<Value> = room.players.iter().enumerate().map(|(i, s)| s.to_json(i == 0)).collect();
    let loot: Vec<Value> = room
        .loot
        .iter()
        .filter(|l| l.active)
        .map(|l| json!({ "id": l.id, "type": l.kind, "position": l.position }))
        .collect();
    let phase = match room.phase {
        MatchPhase::Lobby => "lobby",
        MatchPhase::Countdown => "countdown",
        MatchPhase::Playing => "playing",
        MatchPhase::Ended => "ended",
    };
    room.broadcast(json!({
        "type": "state",
        "phase": phase,
        "time_left_ms": room.time_left_ms,
        "players": players,
        "loot": loot,
    }));
}

/// Refills every magazine whose reload time has elapsed.
fn complete_due_reloads(room: &mut Room, cfg: &MatchConfig) -> bool {
    let mut completed = false;
    for slot in &mut room.players {
        completed |= slot.complete_reload_if_due(cfg);
    }
    completed
}

/// Spawn point farthest from living opponents (tie: lowest index).
fn farthest_spawn_index(room: &Room, player_id: &str) -> usize {
    let living: Vec<Vec3> = room
        .players
        .iter()
        .filter(|p| p.id != player_id && !p.down && p.health > 0)
        .map(|p| p.position)
        .collect();
    let own = room.slot(player_id).map(|p| p.spawn_index).unwrap_or(0);
    if living.is_empty() {
        return own;
    }
    let mut best = own;
    let mut best_score = f32::NEG_INFINITY;
    for i in 0..room.config.max_players {
        let point = spawn_point(i);
        let nearest = living
            .iter()
            .map(|pos| length(sub(point, *pos)))
            .fold(f32::INFINITY, f32::min);
        if nearest > best_score {
            best_score = nearest;
            best = i;
        }
    }
    best
}

/// Winner from (id, kills, deaths) in join order: most kills, then fewer
/// deaths, then earlier join order (host first).
fn resolve_winner(standings: &[(String, i32, i32)]) -> Option<String> {
    standings
        .iter()
        .enumerate()
        .max_by(|(ai, a), (bi, b)| {
            a.1.cmp(&b.1)
                .then_with(|| b.2.cmp(&a.2))
                .then_with(|| bi.cmp(ai))
        })
        .map(|(_, (id, _, _))| id.clone())
}

/// Ends the match and notifies everyone. Caller must hold the rooms write lock.
fn finish_match(room: &mut Room, winner_id: Option<&str>, reason: &str) {
    room.phase = MatchPhase::Ended;
    room.match_ends_at = None;

    let mut order: Vec<usize> = (0..room.players.len()).collect();
    order.sort_by(|&a, &b| {
        room.players[b]
            .kills
            .cmp(&room.players[a].kills)
            .then_with(|| room.players[a].deaths.cmp(&room.players[b].deaths))
            .then_with(|| a.cmp(&b))
    });
    let standings: Vec<Value> = order
        .iter()
        .map(|&i| {
            let p = &room.players[i];
            json!({ "id": p.id, "score": p.score, "kills": p.kills, "deaths": p.deaths })
        })
        .collect();
    let resolved = winner_id.map(str::to_string).or_else(|| {
        resolve_winner(
            &room
                .players
                .iter()
                .map(|p| (p.id.clone(), p.kills, p.deaths))
                .collect::<Vec<_>>(),
        )
    });

    let mut scores_map = Map::new();
    for slot in &room.players {
        scores_map.insert(slot.id.clone(), json!(slot.score));
    }
    room.broadcast(json!({
        "type": "match_end",
        "winner_id": resolved,
        "reason": reason,
        "scores": Value::Object(scores_map),
        "standings": standings,
    }));
    broadcast_state(room);
    tracing::info!(room = %room.code, winner = ?resolved, reason = %reason, "match ended");
}

/// Reads a `[x, y, z]` JSON array into a Vec3. None for anything
/// non-finite (NaN/Infinity/null/strings) so callers ignore/reject the
/// message; finite extremes clamp to ±100 m (arena space is metres).
fn read_vec3(value: Option<&Value>) -> Option<Vec3> {
    let arr = value.and_then(Value::as_array)?;
    if arr.len() < 3 {
        return None;
    }
    let mut out = [0.0f32; 3];
    for (i, component) in arr.iter().take(3).enumerate() {
        let n = component.as_f64()?;
        if !n.is_finite() {
            return None;
        }
        out[i] = n.clamp(-100.0, 100.0) as f32;
    }
    Some(out)
}

/// Finite yaw wrapped to [-PI, PI]; non-finite becomes 0.
fn read_yaw(value: Option<&Value>) -> f32 {
    match value.and_then(Value::as_f64) {
        Some(yaw) if yaw.is_finite() => yaw.sin().atan2(yaw.cos()) as f32,
        _ => 0.0,
    }
}

fn vec_to_json(v: Vec3) -> Value {
    json!([v[0], v[1], v[2]])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::{loot_point, LOOT_CYCLE};
    use tokio::sync::mpsc;

    fn slot_with_ammo(ammo: i32) -> (PlayerSlot, MatchConfig) {
        let cfg = MatchConfig::default();
        let (tx, _rx) = mpsc::unbounded_channel();
        let mut slot = PlayerSlot::new("P1", "Test".to_string(), &cfg, tx, 0);
        slot.ammo = ammo;
        (slot, cfg)
    }

    #[test]
    fn config_phase1_numbers() {
        let cfg = MatchConfig::default();
        assert_eq!(cfg.body_damage, 18);
        assert_eq!(cfg.damage_per_hit, 18);
        assert_eq!(cfg.headshot_damage, 36);
        assert_eq!(cfg.mag_size, 12);
        assert_eq!(cfg.reload_ms, 1_600);
        assert_eq!(cfg.fire_cooldown_ms, 450);
        assert_eq!(cfg.weapon_range_m, 25.0);
        assert!((cfg.player_marker_radius_m - 0.45).abs() < 1e-6);
        assert!((cfg.hit_angular_tolerance_rad - 0.055).abs() < 1e-6);
    }

    #[test]
    fn config_weapons_and_loot() {
        let cfg = MatchConfig::default();
        assert_eq!(cfg.max_players, 8);
        let smg = cfg.weapons.get("smg").unwrap();
        assert_eq!((smg.body_damage, smg.headshot_damage, smg.cooldown_ms, smg.mag_size, smg.reload_ms), (10, 20, 150, 30, 2_000));
        let sniper = cfg.weapons.get("sniper").unwrap();
        assert_eq!((sniper.body_damage, sniper.headshot_damage, sniper.cooldown_ms, sniper.mag_size, sniper.reload_ms), (55, 110, 1_500, 5, 2_600));
        assert!(cfg.weapons.get("railgun").is_none());
        assert_eq!(cfg.loot.respawn_ms, 25_000);
        assert_eq!(cfg.loot.medkit_heal, 40);
    }

    #[test]
    fn spawn_points_form_ring() {
        for i in 0..8 {
            let [x, y, z] = spawn_point(i);
            assert!((y - 1.5).abs() < 1e-6);
            assert!(((x * x + z * z).sqrt() - 6.0).abs() < 1e-4);
        }
        assert_eq!(spawn_point(0), [0.0, 1.5, 6.0]);
    }

    #[test]
    fn loot_fresh_and_rotation() {
        let loot = fresh_loot();
        assert_eq!(loot.len(), 4);
        assert!(loot.iter().all(|l| l.active));
        assert_eq!(loot[0].kind, "medkit");
        assert_eq!(loot[0].position, loot_point(0));
        assert_eq!(next_loot_type("medkit"), "ammo");
        assert_eq!(next_loot_type("weapon_sniper"), LOOT_CYCLE[0]);
    }

    #[test]
    fn winner_tie_breaks() {
        let s = |v: Vec<(&str, i32, i32)>| {
            v.into_iter().map(|(id, k, d)| (id.to_string(), k, d)).collect::<Vec<_>>()
        };
        assert_eq!(resolve_winner(&s(vec![("P1", 2, 0), ("P2", 3, 5)])).as_deref(), Some("P2"));
        assert_eq!(resolve_winner(&s(vec![("P1", 2, 1), ("P2", 2, 3)])).as_deref(), Some("P1"));
        assert_eq!(resolve_winner(&s(vec![("P1", 2, 1), ("P2", 2, 1)])).as_deref(), Some("P1"));
        assert_eq!(resolve_winner(&s(vec![])), None);
    }

    #[test]
    fn new_player_and_reset_have_full_mag() {
        let (mut slot, cfg) = slot_with_ammo(0);
        slot.weapon = "smg".to_string();
        slot.reload_ends_at = Some(Instant::now() + Duration::from_millis(1_600));
        slot.reset_for_match(&cfg);
        assert_eq!(slot.ammo, 30); // smg mag kept across match start
        assert!(!slot.is_reloading());
        slot.reset_for_rematch(&cfg);
        assert_eq!(slot.weapon, "pistol");
        assert_eq!(slot.ammo, 12);
        let json = slot.to_json(true);
        assert_eq!(json["ammo"], 12);
        assert_eq!(json["reloading"], false);
        assert_eq!(json["weapon"], "pistol");
        assert_eq!(json["alive"], true);
    }

    #[test]
    fn sanitize_name_caps_and_defaults() {
        assert_eq!(sanitize_name(&"A".repeat(100)), "A".repeat(24));
        assert_eq!(sanitize_name("   "), "Player");
        assert_eq!(sanitize_name(""), "Player");
        assert_eq!(sanitize_name("  Adam\u{1}\u{2}  "), "Adam");
        assert_eq!(sanitize_name("Adek (Web)"), "Adek (Web)");
    }

    #[test]
    fn read_vec3_rejects_non_finite_and_clamps() {
        assert_eq!(read_vec3(Some(&json!([1, 2, 3]))), Some([1.0, 2.0, 3.0]));
        assert_eq!(read_vec3(Some(&json!([null, 0, 0]))), None);
        assert_eq!(read_vec3(Some(&json!([1e308, 0, 0]))), Some([100.0, 0.0, 0.0]));
        assert_eq!(read_vec3(Some(&json!([0, 0]))), None);
        assert_eq!(read_vec3(None), None);
    }

    #[test]
    fn reload_completes_only_when_due() {
        let (mut slot, cfg) = slot_with_ammo(3);
        slot.reload_ends_at = Some(Instant::now() + Duration::from_millis(1_600));
        assert!(slot.is_reloading());
        assert!(!slot.complete_reload_if_due(&cfg));
        assert_eq!(slot.ammo, 3);

        slot.reload_ends_at = Some(Instant::now() - Duration::from_millis(1));
        assert!(slot.complete_reload_if_due(&cfg));
        assert_eq!(slot.ammo, 12);
        assert!(!slot.is_reloading());
        assert!(!slot.complete_reload_if_due(&cfg));
    }
}
