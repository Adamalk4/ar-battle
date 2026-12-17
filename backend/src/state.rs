//! Authoritative match state and message handling.
//!
//! This module is the single source of truth for a match. Clients send *intent*
//! (`fire`, `pose`, `ready`, …); this module decides the outcome and pushes the result
//! back. Nothing a client claims about its own health, score or hits is trusted.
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

use crate::hit::{ray_hits_sphere, Vec3};
use crate::model::{generate_room_code, MatchConfig, MatchPhase, PlayerSlot, Room};

/// Per-connection context: which room and player slot this socket belongs to.
/// Mutated as the client creates or joins a room.
#[derive(Default, Clone)]
pub struct ConnContext {
    pub room_code: Option<String>,
    pub player_id: Option<String>,
}

/// Shared server state. Cloned into every axum handler and every match task.
///
/// The maps are behind `Arc` so `AppState` can be `Clone` (axum's `State` requires it)
/// while still sharing one logical registry between all clones.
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
        let code = self.allocate_room_code().await;
        let mut room = Room::new(code.clone(), self.config.clone());
        room.host = Some(PlayerSlot::new("P1", name, &room.config, tx.clone()));

        let message = json!({
            "type": "room_created",
            "room": code.clone(),
            "player_id": "P1",
            "config": room.config,
        });
        let _ = tx.send(message.to_string());

        self.rooms.write().await.insert(code.clone(), room);

        ctx.room_code = Some(code.clone());
        ctx.player_id = Some("P1".to_string());
        tracing::info!(room = %code, "room created");
    }

    /// Joins an existing room as guest (P2).
    pub async fn join_room(&self, ctx: &mut ConnContext, code: String, name: String, tx: UnboundedSender<String>) {
        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else {
            let _ = tx.send(json!({
                "type": "error", "code": "room_not_found",
                "message": format!("No room with code {code}"),
            }).to_string());
            return;
        };

        if room.is_full() {
            let _ = tx.send(json!({
                "type": "error", "code": "room_full",
                "message": "That room already has two players.",
            }).to_string());
            return;
        }

        room.guest = Some(PlayerSlot::new("P2", name.clone(), &room.config, tx.clone()));

        // Tell the host someone arrived (host id is always P1).
        room.send_to("P1", json!({
            "type": "player_joined",
            "player_id": "P2",
            "name": name,
        }));

        // Send the guest the full roster.
        let players: Vec<Value> = room.host.iter().chain(room.guest.iter()).map(|s| s.to_json()).collect();
        let _ = tx.send(json!({
            "type": "joined",
            "room": code.clone(),
            "player_id": "P2",
            "role": "guest",
            "config": room.config,
            "players": players,
        }).to_string());

        drop(rooms);

        ctx.room_code = Some(code.clone());
        ctx.player_id = Some("P2".to_string());
        tracing::info!(room = %code, "player joined");
    }

    /// Removes a player from their room (disconnect or explicit leave).
    pub async fn leave_room(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(player_id)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };

        if room.host.as_ref().map(|h| h.id.as_str()) == Some(player_id.as_str()) {
            room.host = None;
        } else if room.guest.as_ref().map(|g| g.id.as_str()) == Some(player_id.as_str()) {
            room.guest = None;
        }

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

        if was_live {
            let winner = if room.host.is_some() { "P1" } else { "P2" };
            finish_match(room, Some(winner), "opponent_left");
        }

        drop(rooms);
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
            "pickup" => {
                // Pickups are not server-authoritative yet (see docs/INCOMPLETE.md).
                tracing::debug!(id = ?msg.get("id"), "pickup ignored (not authoritative yet)");
            }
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
        let mut rooms = self.rooms.write().await;
        if let Some(room) = rooms.get_mut(&code) {
            if let Some(slot) = room.slot_mut(&pid) {
                slot.ready = ready;
            }
            room.broadcast(json!({
                "type": "ready_state",
                "player_id": pid,
                "ready": ready,
            }));
        }
    }

    async fn handle_sync_arena(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(_pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let role = msg.get("role").and_then(Value::as_str).unwrap_or("guest");
        let yaw = msg.get("yaw").and_then(Value::as_f64).unwrap_or(0.0) as f32;
        let pos = read_vec3(msg.get("pos"));

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };

        if role == "host" {
            room.host_yaw = Some(yaw);
            room.host_pos = Some(pos);
        } else {
            room.guest_yaw = Some(yaw);
            room.guest_pos = Some(pos);
        }

        // Broadcast only once both devices have reported.
        if let (Some(hy), Some(hp), Some(gy), Some(gp)) =
            (room.host_yaw, room.host_pos, room.guest_yaw, room.guest_pos)
        {
            room.arena_synced = true;
            room.broadcast(json!({
                "type": "arena_sync",
                "host_yaw": hy,
                "host_pos": vec_to_json(hp),
                "guest_yaw": gy,
                "guest_pos": vec_to_json(gp),
            }));
            tracing::info!(room = %code, "arena synced");
        }
    }

    async fn handle_start_match(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(_pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };

        if !room.is_full() {
            room.send_to(&ctx.player_id.clone().unwrap_or_default(), json!({
                "type": "error", "code": "not_enough_players",
                "message": "Two players are required to start.",
            }));
            return;
        }
        if !room.both_ready() {
            room.broadcast(json!({
                "type": "error", "code": "not_ready",
                "message": "Both players must be ready.",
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

        for slot in room.host.iter_mut().chain(room.guest.iter_mut()) {
            slot.reset_for_round(&room.config);
        }
        room.phase = MatchPhase::Countdown;
        room.round += 1;
        room.time_left_ms = room.config.duration().as_millis() as i64;
        room.rematch_votes.clear();

        let round = room.round;
        let config = room.config.clone();
        room.broadcast(json!({
            "type": "match_start",
            "starts_in_ms": 3_000,
            "round": round,
            "config": config,
        }));
        drop(rooms);

        // Spawn the match tick loop unless one is already running.
        let mut running = self.running.write().await;
        if running.insert(code.clone()) {
            drop(running);
            let state = self.clone();
            let task_code = code.clone();
            tokio::spawn(async move {
                state.run_match(task_code).await;
                state.running.write().await.remove(&code);
            });
        }
    }

    async fn handle_pose(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let pos = read_vec3(msg.get("pos"));
        let yaw = msg.get("yaw").and_then(Value::as_f64).unwrap_or(0.0) as f32;

        let mut rooms = self.rooms.write().await;
        if let Some(room) = rooms.get_mut(&code) {
            if let Some(slot) = room.slot_mut(&pid) {
                slot.position = pos;
                slot.yaw = yaw;
            }
        }
    }

    /// Validates a shot and, if it lands, applies damage and score.
    async fn handle_fire(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(shooter_id)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };

        let origin = read_vec3(msg.get("origin"));
        let direction = read_vec3(msg.get("direction"));

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };

        if room.phase != MatchPhase::Playing {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "match_not_live" }));
            return;
        }

        // Shooter must exist and be alive.
        let shooter_down = room.slot(&shooter_id).map(|s| s.down || s.health <= 0).unwrap_or(true);
        if shooter_down {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "shooter_down" }));
            return;
        }

        // Server-side cooldown enforcement.
        // Read the cooldown and test it with an immutable borrow first, so the mutable
        // borrow used to stamp `last_shot` does not overlap with `room.send_to`.
        let now = Instant::now();
        let cooldown_ms = room.config.fire_cooldown_ms as u128;
        let too_soon = room
            .slot(&shooter_id)
            .map(|s| now.duration_since(s.last_shot).as_millis() < cooldown_ms)
            .unwrap_or(false);
        if too_soon {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "cooldown" }));
            return;
        }
        if let Some(shooter) = room.slot_mut(&shooter_id) {
            shooter.last_shot = now;
        }

        // Identify the opponent.
        let opponent_id = match room.host.as_ref() {
            Some(h) if h.id == shooter_id => room.guest.as_ref().map(|g| g.id.clone()),
            _ => room.host.as_ref().map(|h| h.id.clone()),
        };
        let Some(opponent_id) = opponent_id else {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "no_opponent" }));
            return;
        };

        let opponent_position = room.slot(&opponent_id).map(|s| s.position).unwrap_or([0.0; 3]);
        let opponent_down = room.slot(&opponent_id).map(|s| s.down).unwrap_or(false);
        if opponent_down {
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "target_down" }));
            return;
        }

        let cfg = room.config.clone();
        let hit = ray_hits_sphere(
            origin,
            direction,
            opponent_position,
            cfg.player_marker_radius_m,
            cfg.weapon_range_m,
            cfg.hit_angular_tolerance_rad,
        );

        if !hit {
            // A miss is not an error; notify so the client can roll back any prediction.
            room.send_to(&shooter_id, json!({ "type": "hit_rejected", "reason": "miss" }));
            return;
        }

        // Confirmed hit: clamp damage, apply it, award score.
        let damage = cfg.damage_per_hit.min(cfg.max_allowed_damage);
        if let Some(shooter) = room.slot_mut(&shooter_id) {
            shooter.score += cfg.score_per_hit;
        }

        let mut target_health = 0;
        let mut target_killed = false;
        if let Some(opponent) = room.slot_mut(&opponent_id) {
            opponent.health = (opponent.health - damage).max(0);
            target_health = opponent.health;
            if opponent.health <= 0 {
                target_killed = true;
                if cfg.respawn_enabled {
                    opponent.down = true;
                    opponent.respawn_at = Some(now + Duration::from_millis(cfg.respawn_delay_ms));
                }
            }
        }

        room.broadcast(json!({
            "type": "hit_confirmed",
            "shooter": shooter_id,
            "target": opponent_id,
            "damage": damage,
            "target_health": target_health,
        }));

        // Non-respawn mode: a kill ends the match immediately.
        if target_killed && !cfg.respawn_enabled {
            finish_match(room, Some(&shooter_id), "health_zero");
        }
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

        // When everyone has voted, return to the lobby for a new round.
        let all_voted = room.player_count() >= 2
            && room.rematch_votes.len() >= room.player_count()
            && room.rematch_votes.values().all(|v| *v);

        if all_voted {
            room.phase = MatchPhase::Lobby;
            room.rematch_votes.clear();
            room.arena_synced = false;
            room.host_yaw = None;
            room.guest_yaw = None;
            room.host_pos = None;
            room.guest_pos = None;
            for slot in room.host.iter_mut().chain(room.guest.iter_mut()) {
                slot.reset_for_round(&room.config);
            }
            room.broadcast(json!({ "type": "rematch_state", "votes": {}, "reset": true }));
            tracing::info!(room = %code, "rematch confirmed, back to lobby");
        }
    }

    // ------------------------------------------------------------------ match loop

    /// Ticks a live match: countdown → playing → timer/respawn → end.
    async fn run_match(&self, code: String) {
        // Countdown phase: check, release the lock, then sleep (never sleep under a lock).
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

            // Respawns.
            for slot in room.host.iter_mut().chain(room.guest.iter_mut()) {
                if slot.down {
                    if let Some(at) = slot.respawn_at {
                        if now >= at {
                            slot.health = cfg.max_health;
                            slot.down = false;
                            slot.respawn_at = None;
                        }
                    }
                }
            }

            // Timer.
            room.time_left_ms -= 100;
            if room.time_left_ms <= 0 {
                finish_match(room, None, "time_up");
                break;
            }

            // Broadcast authoritative state at 10 Hz.
            let players: Vec<Value> = room.host.iter().chain(room.guest.iter()).map(|s| s.to_json()).collect();
            room.broadcast(json!({
                "type": "state",
                "time_left_ms": room.time_left_ms,
                "players": players,
            }));
        }
    }

    // ------------------------------------------------------------------ helpers

    async fn allocate_room_code(&self) -> String {
        loop {
            let code = generate_room_code();
            if !self.rooms.read().await.contains_key(&code) {
                return code;
            }
        }
    }
}

/// Ends the match and notifies everyone. Caller must hold the rooms write lock.
fn finish_match(room: &mut Room, winner_id: Option<&str>, reason: &str) {
    room.phase = MatchPhase::Ended;

    // If no explicit winner, decide by health then score.
    let resolved_winner = winner_id.map(str::to_string).or_else(|| {
        let host = room.host.as_ref()?;
        let guest = room.guest.as_ref()?;
        if host.health != guest.health {
            Some(if host.health > guest.health { host.id.clone() } else { guest.id.clone() })
        } else if host.score != guest.score {
            Some(if host.score > guest.score { host.id.clone() } else { guest.id.clone() })
        } else {
            None
        }
    });

    // Read the bonus before taking a mutable borrow of the room.
    let win_bonus = room.config.score_per_win;
    if let Some(wid) = &resolved_winner {
        if let Some(slot) = room.slot_mut(wid) {
            slot.score += win_bonus;
        }
    }

    let mut scores_map = Map::new();
    for slot in room.host.iter().chain(room.guest.iter()) {
        scores_map.insert(slot.id.clone(), json!(slot.score));
    }

    room.broadcast(json!({
        "type": "match_end",
        "winner_id": resolved_winner,
        "reason": reason,
        "scores": Value::Object(scores_map),
    }));

    tracing::info!(room = %room.code, winner = ?resolved_winner, reason = %reason, "match ended");
}

/// Reads a `[x, y, z]` JSON array into a Vec3, defaulting to the origin.
fn read_vec3(value: Option<&Value>) -> Vec3 {
    match value.and_then(Value::as_array) {
        Some(arr) if arr.len() >= 3 => [
            arr[0].as_f64().unwrap_or(0.0) as f32,
            arr[1].as_f64().unwrap_or(0.0) as f32,
            arr[2].as_f64().unwrap_or(0.0) as f32,
        ],
        _ => [0.0, 0.0, 0.0],
    }
}

fn vec_to_json(v: Vec3) -> Value {
    json!([v[0], v[1], v[2]])
}