//! Authoritative match state and message handling.
//!
//! This module is the single source of truth for a match. Clients send *intent*
//! (`fire`, `pose`, `ready`, …); this module decides the outcome and pushes the result
//! back. Nothing a client claims about its own health, score or hits is trusted.
//!
//! FFA for up to 8 players (score is kills, weapons/loot are server-side)
//! plus Mode VS: two teams, buy phase economy, first to 4 rounds. Both
//! mirror cloudflare/src/index.ts exactly.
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
    /// `mode` is "vs" for Mode VS; anything else is FFA.
    pub async fn create_room(&self, ctx: &mut ConnContext, name: String, mode: String, tx: UnboundedSender<String>) {
        let name = sanitize_name(&name);
        let code = self.allocate_room_code().await;
        let mut room = Room::new(code.clone(), self.config.clone(), &mode);
        let mut host = PlayerSlot::new("P1", name, &room.config, tx.clone(), 0);
        if room.is_vs() {
            host.team = Some("A".to_string());
            host.apply_vs_spawn(0);
        }
        let spawn_position = host.spawn_pos;
        let spawn_yaw = host.current_spawn_yaw();
        let team = host.team.clone();
        room.players.push(host);

        let players: Vec<Value> = room.players.iter().enumerate().map(|(i, s)| s.to_json(i == 0)).collect();
        let message = json!({
            "type": "room_created",
            "room": code.clone(),
            "mode": room.mode,
            "player_id": "P1",
            "team": team,
            "spawn_position": spawn_position,
            "spawn_yaw": spawn_yaw,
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

        if room.is_live() {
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
        // Mode VS: auto-balance onto the smaller team (tie goes to A).
        let team: Option<String> = if room.is_vs() {
            Some(smaller_team(room).to_string())
        } else {
            None
        };
        for slot in &room.players {
            let _ = slot.tx.send(json!({
                "type": "player_joined",
                "player_id": player_id,
                "name": name,
                "team": team,
            }).to_string());
        }
        let mut slot = PlayerSlot::new(
            &player_id,
            name,
            &room.config,
            tx.clone(),
            spawn_index,
        );
        slot.team = team.clone();
        room.players.push(slot);
        if room.is_vs() {
            // Lobby/ended only here (live joins are refused above), so
            // re-slotting everyone's team spawn is safe.
            room.refresh_vs_spawns();
        }
        let spawn_position = room.slot(&player_id).map(|s| s.spawn_pos).unwrap_or([0.0; 3]);
        let spawn_yaw = room.slot(&player_id).map(|s| s.current_spawn_yaw()).unwrap_or(0.0);

        let players: Vec<Value> = room.players.iter().enumerate().map(|(i, s)| s.to_json(i == 0)).collect();
        let _ = tx.send(json!({
            "type": "joined",
            "room": code.clone(),
            "mode": room.mode,
            "player_id": player_id,
            "team": team,
            "role": if spawn_index == 0 { "host" } else { "guest" },
            "spawn_position": spawn_position,
            "spawn_yaw": spawn_yaw,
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

            let was_live = room.is_live();
            let was_playing = room.phase == MatchPhase::Playing;
            room.broadcast(json!({
                "type": "player_left",
                "player_id": player_id,
            }));

            if room.is_vs() && was_live && (room.team_count("A") == 0 || room.team_count("B") == 0) {
                // A whole team left mid-match: the other team wins outright.
                let winner_team = if room.team_count("A") == 0 { "B" } else { "A" };
                finish_vs_match(room, Some(winner_team), "opponent_left");
            } else if room.is_vs()
                && was_playing
                && (room.team_alive_count("A") == 0 || room.team_alive_count("B") == 0)
            {
                // The leaver was their team's last living player (dead
                // teammates remain): the round goes to the other team.
                let winner_team = if room.team_alive_count("A") == 0 { "B" } else { "A" };
                end_round(room, Some(winner_team), "opponent_left");
                // The match tick keeps running through the buy phase; make
                // sure one exists even if it somehow already exited.
                started = room.is_live();
            } else if was_live && room.player_count() == 1 {
                // FFA continues while at least two remain; last one standing wins.
                let winner = room.players[0].id.clone();
                finish_match(room, Some(&winner), "opponent_left");
            } else if room.is_vs()
                && room.phase == MatchPhase::Buy
                && !room.players.is_empty()
                && room.players.iter().all(|p| p.buy_done)
            {
                // The leaver was the only one still buying.
                begin_vs_countdown(room);
                started = true;
            } else {
                if room.is_vs() && !was_live {
                    room.refresh_vs_spawns();
                }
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
            "switch_team" => self.handle_switch_team(ctx, &msg).await,
            "buy" => self.handle_buy(ctx, &msg).await,
            "buy_done" => self.handle_buy_done(ctx).await,
            "use_medkit" => self.handle_use_medkit(ctx).await,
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

    /// Mode VS lobby team switch. Errors: invalid_team / team_locked /
    /// team_full; success broadcasts state.
    async fn handle_switch_team(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let team = msg.get("team").and_then(Value::as_str).unwrap_or("").to_string();
        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };
        match switch_team(room, &pid, &team) {
            Ok(()) => broadcast_state(room),
            Err(code_err) => {
                let message = match code_err {
                    "team_full" => "That team already has four players.",
                    "team_locked" => "Teams can only be changed in the lobby.",
                    _ => "Unknown team.",
                };
                room.send_to(&pid, json!({
                    "type": "error", "code": code_err, "message": message,
                }));
            }
        }
    }

    /// Mode VS buy-phase purchase. Always answered with `buy_result`;
    /// a successful buy also broadcasts state.
    async fn handle_buy(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let item = msg.get("item").and_then(Value::as_str).unwrap_or("").to_string();
        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };
        let result = apply_buy(room, &pid, &item);
        let ok = result.get("ok").and_then(Value::as_bool).unwrap_or(false);
        room.send_to(&pid, result);
        if ok {
            broadcast_state(room);
        }
    }

    /// Mode VS: marks the player done buying; when everyone is done the
    /// countdown starts early instead of waiting out the buy timer.
    async fn handle_buy_done(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let started = {
            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { return };
            if !room.is_vs() || room.phase != MatchPhase::Buy {
                return;
            }
            if let Some(slot) = room.slot_mut(&pid) {
                slot.buy_done = true;
            }
            if !room.players.is_empty() && room.players.iter().all(|p| p.buy_done) {
                begin_vs_countdown(room);
            } else {
                broadcast_state(room);
            }
            true
        };
        if started {
            self.ensure_match_task(code).await;
        }
    }

    /// Mode VS medkit use (buy or playing phase). Answered with
    /// `medkit_result`; success also broadcasts state.
    async fn handle_use_medkit(&self, ctx: &mut ConnContext) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };
        let result = apply_use_medkit(room, &pid);
        let ok = result.get("ok").and_then(Value::as_bool).unwrap_or(false);
        room.send_to(&pid, result);
        if ok {
            broadcast_state(room);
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
            // Broadcast on EVERY sync once both host+guest poses are
            // present, not just the first: a bad first sync (e.g. iPad
            // heading glitch) must be correctable by syncing again,
            // including mid-match.
            if let (Some(hy), Some(hp), Some(gy), Some(gp)) =
                (room.host_yaw, room.host_pos, room.guest_yaw, room.guest_pos)
            {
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
            if room.is_live() {
                return; // already starting/started (auto-start beat the tap)
            }
            if room.player_count() < 2 {
                room.send_to(&pid, json!({
                    "type": "error", "code": "not_enough_players",
                    "message": "Two players are required to start.",
                }));
                return;
            }
            if room.is_vs() && (room.team_count("A") == 0 || room.team_count("B") == 0) {
                room.send_to(&pid, json!({
                    "type": "error", "code": "team_empty",
                    "message": "Each team needs at least one player to start.",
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
            let cfg = room.config.clone();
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
                // Movement validation (joystick running), mirroring the
                // Cloudflare server: clamp into the arena, cap the step
                // by elapsed time (4 m/s + 0.15 m slack, 0.2 s credit cap),
                // positions during the post-teleport grace window.
                let desired = PlayerSlot::clamp_to_arena(pos, cfg.arena_radius_m);
                let in_grace = slot
                    .pose_grace_until
                    .map(|until| now < until)
                    .unwrap_or(false);
                if !in_grace {
                    let dt = slot
                        .last_pose_at
                        .map(|at| now.duration_since(at).as_secs_f32().min(0.2))
                        .unwrap_or(0.0);
                    let max_step = cfg.max_move_speed_mps * dt + 0.15;
                    let dx = desired[0] - slot.position[0];
                    let dz = desired[2] - slot.position[2];
                    let step = (dx * dx + dz * dz).sqrt();
                    slot.position = if step <= max_step {
                        desired
                    } else {
                        let k = max_step / step;
                        PlayerSlot::clamp_to_arena(
                            [
                                slot.position[0] + dx * k,
                                desired[1],
                                slot.position[2] + dz * k,
                            ],
                            cfg.arena_radius_m,
                        )
                    };
                }
                slot.last_pose_at = Some(now);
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
        if room.is_vs() {
            // Mode VS weapons come from the buy phase, never the lobby.
            room.send_to(&pid, json!({
                "type": "error", "code": "weapon_locked",
                "message": "Weapons are bought during the buy phase in Mode VS.",
            }));
            return;
        }
        if !is_weapon_id(weapon) {
            room.send_to(&pid, json!({
                "type": "error", "code": "invalid_weapon",
                "message": "Unknown weapon.",
            }));
            return;
        }
        if room.is_live() {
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

        // shooter/shooter_ammo identify whose magazine the HUD should
        // show; read at reject time so an accepted-but-missed shot
        // reports the post-spend count and an unspent rejection the
        // unchanged count.
        let reject = |room: &Room, reason: &str| {
            let shooter_ammo = room
                .slot(&shooter_id)
                .map(|s| s.ammo)
                .unwrap_or(room.config.weapons.pistol.mag_size);
            room.send_to(&shooter_id, json!({
                "type": "hit_rejected",
                "reason": reason,
                "shooter": shooter_id,
                "shooter_ammo": shooter_ammo,
            }));
        };

        if room.phase != MatchPhase::Playing {
            reject(room, "match_not_live");
            return;
        }

        let shooter_down = room.slot(&shooter_id).map(|s| s.down || s.health <= 0).unwrap_or(true);
        if shooter_down {
            reject(room, "shooter_down");
            return;
        }

        // Non-finite origin/direction can never hit and must not reach the
        // damage math. Rejected as a miss, spending no ammo/cooldown.
        let (Some(raw_origin), Some(direction)) = (raw_origin, direction) else {
            reject(room, "miss");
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
            reject(room, "reloading");
            return;
        }
        if ammo <= 0 {
            reject(room, "empty");
            return;
        }

        // Per-weapon cooldown enforcement.
        let now = Instant::now();
        let too_soon = room
            .slot(&shooter_id)
            .map(|s| now.duration_since(s.last_shot).as_millis() < weapon.cooldown_ms as u128)
            .unwrap_or(false);
        if too_soon {
            reject(room, "cooldown");
            return;
        }
        if let Some(shooter) = room.slot_mut(&shooter_id) {
            shooter.last_shot = now;
        }

        // (id, position, alive, is_teammate). In FFA nobody is a teammate.
        let shooter_team = room.slot(&shooter_id).and_then(|s| s.team.clone());
        let opponents: Vec<(String, Vec3, bool, bool)> = room
            .players
            .iter()
            .filter(|p| p.id != shooter_id)
            .map(|p| {
                let teammate = room.is_vs()
                    && shooter_team.is_some()
                    && p.team == shooter_team;
                (p.id.clone(), p.position, !p.down && p.health > 0, teammate)
            })
            .collect();
        let enemies: Vec<&(String, Vec3, bool, bool)> =
            opponents.iter().filter(|(_, _, _, teammate)| !teammate).collect();
        if enemies.is_empty() {
            reject(room, "no_opponent");
            return;
        }
        if enemies.iter().all(|(_, _, alive, _)| !alive) {
            reject(room, "target_down");
            return;
        }

        // Accepted shot: hit or miss, one round is spent.
        if let Some(shooter) = room.slot_mut(&shooter_id) {
            shooter.ammo -= 1;
        }

        // The nearest living player inside tolerance+radius decides the
        // shot (virtual markers only). Mode VS: a teammate nearest in
        // the cone blocks it — friendly_fire, ammo already spent, no
        // damage to anyone, even with an enemy directly behind them.
        // FFA nobody is a teammate, so the nearest opponent is hit and
        // anyone farther along the same ray is untouched.
        let mut target: Option<(String, Vec3, bool)> = None;
        let mut target_distance = f32::INFINITY;
        for (id, pos, alive, teammate) in &opponents {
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
                target = Some((id.clone(), *pos, *teammate));
            }
        }
        let Some((target_id, target_pos, target_is_teammate)) = target else {
            reject(room, "miss");
            return;
        };
        if target_is_teammate {
            reject(room, "friendly_fire");
            return;
        }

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

        let is_vs = room.is_vs();
        let mut target_health = 0;
        let mut target_armor = 0;
        let mut armor_damage = 0;
        let mut hp_damage = damage;
        let mut killed = false;
        if let Some(victim) = room.slot_mut(&target_id) {
            // Armor absorbs first (Mode VS; FFA armor is always 0).
            let (ad, hd) = victim.apply_damage(damage);
            armor_damage = ad;
            hp_damage = hd;
            target_health = victim.health;
            target_armor = victim.armor;
            if victim.health <= 0 {
                killed = true;
                victim.deaths += 1;
                victim.down = true;
                // No respawn in Mode VS: dead until the next round.
                victim.respawn_at = if is_vs {
                    None
                } else {
                    Some(now + Duration::from_millis(cfg.respawn_delay_ms))
                };
            }
        }
        if killed {
            if let Some(shooter) = room.slot_mut(&shooter_id) {
                shooter.kills += 1;
                shooter.score = shooter.kills;
                if is_vs {
                    shooter.money += cfg.vs.kill_reward;
                }
            }
        }

        let shooter_ammo = room.slot(&shooter_id).map(|s| s.ammo).unwrap_or(0);
        room.broadcast(json!({
            "type": "hit_confirmed",
            "shooter": shooter_id,
            "shooter_ammo": shooter_ammo,
            "target": target_id,
            "target_id": target_id,
            "damage": damage,
            "armor_damage": armor_damage,
            "hp_damage": hp_damage,
            "headshot": headshot,
            "killed": killed,
            "target_health": target_health,
            "target_armor": target_armor,
        }));

        // Mode VS team wipe ends the round (and maybe the match).
        if is_vs && killed {
            let winner_team = if room.team_alive_count("A") == 0 {
                Some("B")
            } else if room.team_alive_count("B") == 0 {
                Some("A")
            } else {
                None
            };
            if let Some(winner_team) = winner_team {
                end_round(room, Some(winner_team), "team_wipe");
            }
        }
    }

    async fn handle_pickup(&self, ctx: &mut ConnContext, msg: &Value) {
        let (Some(code), Some(pid)) = (ctx.room_code.clone(), ctx.player_id.clone()) else { return };
        let loot_id = msg.get("loot_id").and_then(Value::as_str).map(str::to_string);

        let mut rooms = self.rooms.write().await;
        let Some(room) = rooms.get_mut(&code) else { return };
        let cfg = room.config.clone();

        // Mode VS has no ground loot; items come from the buy phase.
        if room.is_vs() {
            room.send_to(&pid, json!({
                "type": "pickup_result",
                "ok": false,
                "loot_id": loot_id,
                "reason": "no_loot",
            }));
            return;
        }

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
            room.buy_ends_at = None;
            room.countdown_ends_at = None;
            room.rematch_votes.clear();
            room.arena_synced = false;
            room.host_yaw = None;
            room.host_pos = None;
            room.guest_yaw = None;
            room.guest_pos = None;
            room.loot = Vec::new();
            // Mode VS rematch: teams stay, score/round/economy reset
            // (money/armor/medkits zeroed by reset_for_rematch).
            room.team_score_a = 0;
            room.team_score_b = 0;
            if room.is_vs() {
                room.round = 0;
            }
            room.time_left_ms = if room.is_vs() {
                room.config.vs.round_duration_sec as i64 * 1000
            } else {
                room.config.duration().as_millis() as i64
            };
            let cfg = room.config.clone();
            for slot in &mut room.players {
                slot.reset_for_rematch(&cfg);
            }
            if room.is_vs() {
                room.refresh_vs_spawns();
            }
            room.broadcast(json!({ "type": "rematch_state", "votes": {}, "reset": true }));
            broadcast_state(room);
            tracing::info!(room = %code, "rematch confirmed, back to lobby");
        }
    }

    // ------------------------------------------------------------------ match loop

    /// Ticks a live match. FFA: countdown -> playing -> timer/respawn/
    /// loot -> end. Mode VS cycles buy -> countdown -> playing per round
    /// until a team reaches rounds_to_win; the same task runs throughout.
    async fn run_match(&self, code: String) {
        let mut interval = tokio::time::interval(Duration::from_millis(100));
        loop {
            interval.tick().await;

            let mut rooms = self.rooms.write().await;
            let Some(room) = rooms.get_mut(&code) else { break };
            if !room.is_live() {
                break;
            }

            let cfg = room.config.clone();
            let now = Instant::now();
            let reloads_done = complete_due_reloads(room, &cfg);

            match room.phase {
                MatchPhase::Buy => {
                    // Broadcast state every tick so buy_time_left_ms counts
                    // down on clients; expiry starts the countdown.
                    if room.buy_ends_at.map(|at| now >= at).unwrap_or(true) {
                        begin_vs_countdown(room);
                    } else {
                        broadcast_state(room);
                    }
                }
                MatchPhase::Countdown => {
                    if room.countdown_ends_at.map(|at| now >= at).unwrap_or(true) {
                        room.phase = MatchPhase::Playing;
                        room.countdown_ends_at = None;
                        broadcast_state(room);
                    } else if reloads_done {
                        broadcast_state(room);
                    }
                }
                MatchPhase::Playing => {
                    if !room.is_vs() {
                        // Respawns at the spawn point farthest from living
                        // opponents. (No respawn in Mode VS.)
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
                                slot.apply_ffa_spawn(spawn_index);
                            }
                        }

                        // Loot respawns (timestamps only; nothing leaks on
                        // room close). Mode VS has no loot.
                        for loot in &mut room.loot {
                            if !loot.active && loot.respawn_at.map(|at| now >= at).unwrap_or(false) {
                                loot.active = true;
                                loot.respawn_at = None;
                            }
                        }
                    }

                    // Timer derived from the match-end timestamp (no
                    // decrement drift).
                    room.time_left_ms = match room.match_ends_at {
                        Some(ends) => ends
                            .checked_duration_since(now)
                            .map(|d| d.as_millis() as i64)
                            .unwrap_or(0),
                        None => room.time_left_ms - 100,
                    };
                    if room.time_left_ms <= 0 {
                        if room.is_vs() {
                            let winner = vs_timer_winner(room);
                            end_round(room, winner.as_deref(), "time_up");
                            if room.phase == MatchPhase::Ended {
                                break;
                            }
                            // Otherwise the next round's buy phase is live
                            // and this task keeps ticking it.
                        } else {
                            finish_match(room, None, "time_up");
                            break;
                        }
                    } else {
                        broadcast_state(room);
                    }
                }
                MatchPhase::Lobby | MatchPhase::Ended => break,
            }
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
/// Mode VS also needs at least one player per team.
/// Caller holds the lock; returns true when the match started.
fn maybe_auto_start(room: &mut Room) -> bool {
    if room.phase != MatchPhase::Lobby || !room.arena_synced || !room.all_ready() {
        return false;
    }
    if room.is_vs() && (room.team_count("A") == 0 || room.team_count("B") == 0) {
        return false;
    }
    start_match(room);
    true
}

/// Smaller Mode VS team for auto-balance; ties go to A.
fn smaller_team(room: &Room) -> &'static str {
    if room.team_count("B") < room.team_count("A") {
        "B"
    } else {
        "A"
    }
}

/// Mode VS lobby team switch. On success the player's team and every
/// team spawn are updated; the caller broadcasts state.
fn switch_team(room: &mut Room, player_id: &str, team: &str) -> Result<(), &'static str> {
    if !room.is_vs() || (team != "A" && team != "B") {
        return Err("invalid_team");
    }
    if room.phase != MatchPhase::Lobby {
        return Err("team_locked");
    }
    let already = room.slot(player_id).and_then(|s| s.team.as_deref()) == Some(team);
    if !already && room.team_count(team) >= room.config.vs.max_team {
        return Err("team_full");
    }
    if let Some(slot) = room.slot_mut(player_id) {
        slot.team = Some(team.to_string());
    }
    room.refresh_vs_spawns();
    Ok(())
}

/// Starts a match. FFA: resets everyone, spawns loot, enters countdown.
/// Mode VS: resets scores/economy and enters round 1's buy phase.
/// Caller holds the lock.
fn start_match(room: &mut Room) {
    if room.is_vs() {
        start_vs_match(room);
        return;
    }
    let cfg = room.config.clone();
    for slot in &mut room.players {
        slot.reset_for_match(&cfg);
    }
    room.loot = fresh_loot();
    room.phase = MatchPhase::Countdown;
    room.round += 1;
    room.time_left_ms = cfg.duration().as_millis() as i64;
    room.countdown_ends_at = Some(Instant::now() + Duration::from_millis(3_000));
    room.match_ends_at = Some(Instant::now() + Duration::from_millis(3_000) + cfg.duration());
    room.rematch_votes.clear();
    room.broadcast(json!({
        "type": "match_start",
        "starts_in_ms": 3_000,
        "round": room.round,
        "mode": room.mode,
        "team_score": room.team_score_json(),
        "config": cfg,
    }));
    broadcast_state(room);
}

/// Mode VS match start: scores 0, round 1, start money, pistol, full HP,
/// no loot, buy phase. Broadcasts `buy_phase` + state.
fn start_vs_match(room: &mut Room) {
    let cfg = room.config.clone();
    room.team_score_a = 0;
    room.team_score_b = 0;
    room.round = 1;
    room.loot = Vec::new();
    room.rematch_votes.clear();
    for slot in &mut room.players {
        slot.reset_for_match(&cfg);
        slot.weapon = "pistol".to_string();
        slot.ammo = cfg.weapons.pistol.mag_size;
        slot.money = cfg.vs.start_money;
        slot.armor = 0;
        slot.medkits = 0;
        slot.buy_done = false;
    }
    room.refresh_vs_spawns();
    enter_buy_phase(room);
}

/// Enters (or re-enters) the Mode VS buy phase for the current round and
/// broadcasts `buy_phase` + state.
fn enter_buy_phase(room: &mut Room) {
    let cfg = room.config.clone();
    room.phase = MatchPhase::Buy;
    room.buy_ends_at = Some(Instant::now() + Duration::from_millis(cfg.vs.buy_ms));
    room.countdown_ends_at = None;
    room.match_ends_at = None;
    room.time_left_ms = cfg.vs.round_duration_sec as i64 * 1000;
    room.broadcast(json!({
        "type": "buy_phase",
        "round": room.round,
        "ends_in_ms": cfg.vs.buy_ms,
        "team_score": room.team_score_json(),
        "mode": room.mode,
    }));
    broadcast_state(room);
}

/// Buy phase over (timer or everyone buy_done): 3 s countdown, then the
/// round's playing phase. Broadcasts `match_start` + state.
fn begin_vs_countdown(room: &mut Room) {
    let cfg = room.config.clone();
    room.phase = MatchPhase::Countdown;
    room.buy_ends_at = None;
    room.countdown_ends_at = Some(Instant::now() + Duration::from_millis(3_000));
    room.time_left_ms = cfg.vs.round_duration_sec as i64 * 1000;
    room.match_ends_at = Some(
        Instant::now()
            + Duration::from_millis(3_000)
            + Duration::from_secs(cfg.vs.round_duration_sec as u64),
    );
    room.broadcast(json!({
        "type": "match_start",
        "starts_in_ms": 3_000,
        "round": room.round,
        "mode": room.mode,
        "team_score": room.team_score_json(),
        "config": cfg,
    }));
    broadcast_state(room);
}

/// Mode VS round timer expiry: more living players wins, then higher
/// total living HP; a full tie is a draw (None, no point).
fn vs_timer_winner(room: &Room) -> Option<String> {
    let alive_a = room.team_alive_count("A");
    let alive_b = room.team_alive_count("B");
    if alive_a != alive_b {
        return Some(if alive_a > alive_b { "A" } else { "B" }.to_string());
    }
    let hp = |team: &str| -> i32 {
        room.players
            .iter()
            .filter(|p| p.team.as_deref() == Some(team) && !p.down && p.health > 0)
            .map(|p| p.health)
            .sum()
    };
    let (hp_a, hp_b) = (hp("A"), hp("B"));
    if hp_a == hp_b {
        None
    } else {
        Some(if hp_a > hp_b { "A" } else { "B" }.to_string())
    }
}

/// Ends a Mode VS round: point + rewards, `round_end`, then either the
/// match (`match_end`, first to rounds_to_win) or the next round's buy
/// phase. Survivors keep weapon+armor; the dead restart on pistol with
/// no armor. Money and medkits persist either way.
fn end_round(room: &mut Room, winner_team: Option<&str>, reason: &str) {
    let cfg = room.config.clone();
    match winner_team {
        Some("A") => room.team_score_a += 1,
        Some("B") => room.team_score_b += 1,
        _ => {}
    }
    for slot in &mut room.players {
        slot.money += match winner_team {
            Some(team) if slot.team.as_deref() == Some(team) => cfg.vs.win_reward,
            // Losers and both teams on a tie get the loss reward.
            _ => cfg.vs.loss_reward,
        };
    }
    room.broadcast(json!({
        "type": "round_end",
        "winner_team": winner_team,
        "reason": reason,
        "round": room.round,
        "team_score": room.team_score_json(),
    }));

    if let Some(team) = winner_team {
        if room.team_score(team) >= cfg.vs.rounds_to_win {
            finish_vs_match(room, Some(team), "rounds");
            return;
        }
    }

    room.round += 1;
    for slot in &mut room.players {
        let survived = !slot.down && slot.health > 0;
        if !survived {
            slot.weapon = "pistol".to_string();
            slot.armor = 0;
        }
        slot.health = cfg.max_health;
        slot.down = false;
        slot.respawn_at = None;
        slot.ready = false;
        slot.buy_done = false;
        slot.reload_ends_at = None;
        slot.ammo = cfg
            .weapons
            .get(&slot.weapon)
            .map(|w| w.mag_size)
            .unwrap_or(cfg.mag_size);
    }
    room.loot = Vec::new();
    room.refresh_vs_spawns();
    enter_buy_phase(room);
}

/// Mode VS buy validation + purchase. Returns the `buy_result` message
/// for the buyer; the caller broadcasts state on success.
fn apply_buy(room: &mut Room, player_id: &str, item: &str) -> Value {
    let cfg = room.config.clone();
    let result = |room: &Room, ok: bool, reason: Option<&str>| {
        let slot = room.slot(player_id);
        let mut msg = json!({
            "type": "buy_result",
            "ok": ok,
            "item": item,
            "money": slot.map(|s| s.money).unwrap_or(0),
            "weapon": slot.map(|s| s.weapon.clone()).unwrap_or_default(),
            "armor": slot.map(|s| s.armor).unwrap_or(0),
            "medkits": slot.map(|s| s.medkits).unwrap_or(0),
            "ammo": slot.map(|s| s.ammo).unwrap_or(0),
        });
        if let Some(reason) = reason {
            msg["reason"] = json!(reason);
        }
        msg
    };

    if !room.is_vs() || room.phase != MatchPhase::Buy {
        return result(room, false, Some("not_buy_phase"));
    }
    let Some(price) = cfg.vs.prices.get(item) else {
        return result(room, false, Some("invalid_item"));
    };
    let Some(slot) = room.slot(player_id) else {
        return result(room, false, Some("player_down"));
    };
    if slot.down || slot.health <= 0 {
        return result(room, false, Some("player_down"));
    }
    // Item rules before funds, so a full inventory reports as full even
    // when the player also could not afford another.
    let mag_size = cfg.weapons.get(&slot.weapon).map(|w| w.mag_size).unwrap_or(0);
    let rule_error = match item {
        "medkit" if slot.medkits >= cfg.vs.max_medkits => Some("medkit_full"),
        "armor" if slot.armor >= cfg.vs.armor_pool => Some("armor_full"),
        "ammo" if slot.ammo >= mag_size => Some("ammo_full"),
        _ => None,
    };
    if let Some(reason) = rule_error {
        return result(room, false, Some(reason));
    }
    if slot.money < price {
        return result(room, false, Some("insufficient_funds"));
    }

    if let Some(slot) = room.slot_mut(player_id) {
        slot.money -= price;
        match item {
            "smg" | "sniper" => {
                slot.weapon = item.to_string();
                slot.ammo = cfg.weapons.get(item).map(|w| w.mag_size).unwrap_or(0);
                slot.reload_ends_at = None;
            }
            "medkit" => slot.medkits += 1,
            "armor" => slot.armor = cfg.vs.armor_pool,
            "ammo" => {
                slot.ammo = mag_size;
                slot.reload_ends_at = None;
            }
            _ => {}
        }
    }
    result(room, true, None)
}

/// Mode VS medkit use. Returns the `medkit_result` message; the caller
/// broadcasts state on success.
fn apply_use_medkit(room: &mut Room, player_id: &str) -> Value {
    let cfg = room.config.clone();
    let result = |room: &Room, ok: bool, reason: Option<&str>| {
        let slot = room.slot(player_id);
        let mut msg = json!({
            "type": "medkit_result",
            "ok": ok,
            "hp": slot.map(|s| s.health).unwrap_or(0),
            "medkits": slot.map(|s| s.medkits).unwrap_or(0),
        });
        if let Some(reason) = reason {
            msg["reason"] = json!(reason);
        }
        msg
    };

    if !room.is_vs() || !matches!(room.phase, MatchPhase::Buy | MatchPhase::Playing) {
        return result(room, false, Some("not_live"));
    }
    let Some(slot) = room.slot(player_id) else {
        return result(room, false, Some("player_down"));
    };
    if slot.down || slot.health <= 0 {
        return result(room, false, Some("player_down"));
    }
    if slot.medkits <= 0 {
        return result(room, false, Some("no_medkit"));
    }
    if slot.health >= cfg.max_health {
        return result(room, false, Some("full_hp"));
    }
    if let Some(slot) = room.slot_mut(player_id) {
        slot.medkits -= 1;
        slot.health = (slot.health + cfg.vs.medkit_heal).min(cfg.max_health);
    }
    result(room, true, None)
}

/// Broadcasts the authoritative `state` snapshot. Caller holds the lock.
/// Also the reload start/completion and loot-change signal.
fn broadcast_state(room: &Room) {
    let players: Vec<Value> = room.players.iter().enumerate().map(|(i, s)| s.to_json(i == 0)).collect();
    // Mode VS never has ground loot.
    let loot: Vec<Value> = if room.is_vs() {
        Vec::new()
    } else {
        room.loot
            .iter()
            .filter(|l| l.active)
            .map(|l| json!({ "id": l.id, "type": l.kind, "position": l.position }))
            .collect()
    };
    let phase = match room.phase {
        MatchPhase::Lobby => "lobby",
        MatchPhase::Buy => "buy",
        MatchPhase::Countdown => "countdown",
        MatchPhase::Playing => "playing",
        MatchPhase::Ended => "ended",
    };
    let buy_time_left_ms = match room.buy_ends_at {
        Some(ends) if room.phase == MatchPhase::Buy => ends
            .checked_duration_since(Instant::now())
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0),
        _ => 0,
    };
    room.broadcast(json!({
        "type": "state",
        "mode": room.mode,
        "phase": phase,
        "round": room.round,
        "team_score": room.team_score_json(),
        "time_left_ms": room.time_left_ms,
        "buy_time_left_ms": buy_time_left_ms,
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

/// Standings (kills desc, deaths asc, join order) and per-player scores,
/// shared by the FFA and Mode VS `match_end` messages.
fn standings_and_scores(room: &Room) -> (Vec<Value>, Value) {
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
    let mut scores_map = Map::new();
    for slot in &room.players {
        scores_map.insert(slot.id.clone(), json!(slot.score));
    }
    (standings, Value::Object(scores_map))
}

/// Ends an FFA match and notifies everyone. Caller holds the lock.
fn finish_match(room: &mut Room, winner_id: Option<&str>, reason: &str) {
    room.phase = MatchPhase::Ended;
    room.match_ends_at = None;
    room.buy_ends_at = None;
    room.countdown_ends_at = None;

    let (standings, scores) = standings_and_scores(room);
    let resolved = winner_id.map(str::to_string).or_else(|| {
        resolve_winner(
            &room
                .players
                .iter()
                .map(|p| (p.id.clone(), p.kills, p.deaths))
                .collect::<Vec<_>>(),
        )
    });

    room.broadcast(json!({
        "type": "match_end",
        "mode": room.mode,
        "winner_id": resolved,
        "winner_team": Value::Null,
        "reason": reason,
        "team_score": room.team_score_json(),
        "scores": scores,
        "standings": standings,
    }));
    broadcast_state(room);
    tracing::info!(room = %room.code, winner = ?resolved, reason = %reason, "match ended");
}

/// Ends a Mode VS match (rounds won or a team left) and notifies
/// everyone. Caller holds the lock.
fn finish_vs_match(room: &mut Room, winner_team: Option<&str>, reason: &str) {
    room.phase = MatchPhase::Ended;
    room.match_ends_at = None;
    room.buy_ends_at = None;
    room.countdown_ends_at = None;

    let (standings, scores) = standings_and_scores(room);
    room.broadcast(json!({
        "type": "match_end",
        "mode": room.mode,
        "winner_team": winner_team,
        "winner_id": Value::Null,
        "reason": reason,
        "team_score": room.team_score_json(),
        "scores": scores,
        "standings": standings,
    }));
    broadcast_state(room);
    tracing::info!(room = %room.code, winner_team = ?winner_team, reason = %reason, "vs match ended");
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
        assert_eq!(cfg.server_version, "0.3.1");
        assert_eq!(cfg.body_damage, 18);
        assert_eq!(cfg.damage_per_hit, 18);
        assert_eq!(cfg.headshot_damage, 36);
        assert_eq!(cfg.mag_size, 12);
        assert_eq!(cfg.reload_ms, 1_600);
        assert_eq!(cfg.fire_cooldown_ms, 450);
        assert_eq!(cfg.weapon_range_m, 25.0);
        assert!((cfg.player_marker_radius_m - 0.6).abs() < 1e-6);
        assert!((cfg.arena_radius_m - 9.0).abs() < 1e-6);
        assert!((cfg.max_move_speed_mps - 4.0).abs() < 1e-6);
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
        // Opposite-first join order: P2 spawns across the arena from P1,
        // facing back at them, then the other cardinal points.
        assert_eq!(spawn_point(1), [0.0, 1.5, -6.0]);
        assert_eq!(spawn_point(2), [6.0, 1.5, 0.0]);
        assert_eq!(spawn_point(3), [-6.0, 1.5, 0.0]);
        assert!(spawn_yaw(0).abs() < 1e-6);
        assert!((spawn_yaw(1).abs() - std::f32::consts::PI).abs() < 1e-6);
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
        assert_eq!(json["spawn_position"], json!([0.0, 1.5, 6.0]));
        assert!(json["spawn_yaw"].as_f64().unwrap().abs() < 1e-6);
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

    // ---------------------------------------------------------- Mode VS

    /// VS room with one player per entry in `teams` ("A"/"B"), ids P1..,
    /// plus each player's message receiver.
    fn vs_room(teams: &[&str]) -> (Room, Vec<mpsc::UnboundedReceiver<String>>) {
        let cfg = MatchConfig::default();
        let mut room = Room::new("TEST".to_string(), cfg.clone(), "vs");
        let mut receivers = Vec::new();
        for (i, team) in teams.iter().enumerate() {
            let (tx, rx) = mpsc::unbounded_channel();
            receivers.push(rx);
            let mut slot = PlayerSlot::new(
                &format!("P{}", i + 1),
                format!("Player{}", i + 1),
                &cfg,
                tx,
                i,
            );
            slot.team = Some(team.to_string());
            room.players.push(slot);
        }
        room.refresh_vs_spawns();
        (room, receivers)
    }

    fn drain(rx: &mut mpsc::UnboundedReceiver<String>) -> Vec<Value> {
        let mut out = Vec::new();
        while let Ok(text) = rx.try_recv() {
            out.push(serde_json::from_str(&text).unwrap());
        }
        out
    }

    fn find_msg<'a>(msgs: &'a [Value], kind: &str) -> Option<&'a Value> {
        msgs.iter().find(|m| m["type"] == kind)
    }

    #[test]
    fn vs_config_serializes() {
        let cfg = serde_json::to_value(MatchConfig::default()).unwrap();
        let vs = &cfg["vs"];
        assert_eq!(vs["rounds_to_win"], 4);
        assert_eq!(vs["round_duration_sec"], 100);
        assert_eq!(vs["buy_ms"], 15_000);
        assert_eq!(vs["start_money"], 800);
        assert_eq!(vs["kill_reward"], 300);
        assert_eq!(vs["win_reward"], 1_400);
        assert_eq!(vs["loss_reward"], 900);
        assert_eq!(vs["prices"]["smg"], 1_200);
        assert_eq!(vs["prices"]["sniper"], 2_000);
        assert_eq!(vs["prices"]["medkit"], 300);
        assert_eq!(vs["prices"]["armor"], 600);
        assert_eq!(vs["prices"]["ammo"], 200);
        assert_eq!(vs["armor_pool"], 50);
        assert_eq!(vs["medkit_heal"], 50);
        assert_eq!(vs["max_team"], 4);
        assert_eq!(vs["max_medkits"], 3);
    }

    #[test]
    fn vs_team_balance_spawns_and_switch() {
        // Auto-balance: smaller team, tie to A.
        let (room, _) = vs_room(&["A"]);
        assert_eq!(smaller_team(&room), "B");
        let (room, _) = vs_room(&["A", "B"]);
        assert_eq!(smaller_team(&room), "A");
        let (room, _) = vs_room(&["A", "B", "B"]);
        assert_eq!(smaller_team(&room), "A");

        // Spawns face each other: A at x=-6 aiming +X, B mirrored, z by
        // slot within the team.
        let (mut room, _) = vs_room(&["A", "B", "A", "B"]);
        let p1 = room.slot("P1").unwrap();
        assert_eq!(p1.position, [-6.0, 1.5, -4.5]);
        assert!((p1.yaw + std::f32::consts::FRAC_PI_2).abs() < 1e-6);
        assert!((p1.aim[0] - 1.0).abs() < 1e-6 && p1.aim[2].abs() < 1e-6);
        let p2 = room.slot("P2").unwrap();
        assert_eq!(p2.position, [6.0, 1.5, -4.5]);
        assert!((p2.yaw - std::f32::consts::FRAC_PI_2).abs() < 1e-6);
        assert!((p2.aim[0] + 1.0).abs() < 1e-6 && p2.aim[2].abs() < 1e-6);
        assert_eq!(room.slot("P3").unwrap().position, [-6.0, 1.5, -1.5]);
        assert_eq!(room.slot("P4").unwrap().position, [6.0, 1.5, -1.5]);

        // Switch in the lobby moves the player and their spawn.
        assert!(switch_team(&mut room, "P1", "B").is_ok());
        assert_eq!(room.slot("P1").unwrap().team.as_deref(), Some("B"));
        assert_eq!(room.slot("P1").unwrap().position[0], 6.0);
        assert_eq!(switch_team(&mut room, "P1", "C"), Err("invalid_team"));
        room.phase = MatchPhase::Buy;
        assert_eq!(switch_team(&mut room, "P1", "A"), Err("team_locked"));

        // A full team refuses switchers (but not its own members).
        let (mut room, _) = vs_room(&["A", "B", "B", "B", "B"]);
        assert_eq!(switch_team(&mut room, "P1", "B"), Err("team_full"));
        assert!(switch_team(&mut room, "P2", "B").is_ok());
    }

    #[test]
    fn vs_buy_validation_and_money() {
        let (mut room, mut rxs) = vs_room(&["A", "B"]);
        // Not in the buy phase yet.
        let r = apply_buy(&mut room, "P1", "medkit");
        assert_eq!(r["ok"], false);
        assert_eq!(r["reason"], "not_buy_phase");

        start_vs_match(&mut room);
        assert_eq!(room.phase, MatchPhase::Buy);
        assert_eq!(room.round, 1);
        assert!(room.loot.is_empty());
        assert_eq!(room.slot("P1").unwrap().money, 800);
        let msgs = drain(&mut rxs[0]);
        let buy_phase = find_msg(&msgs, "buy_phase").expect("buy_phase broadcast");
        assert_eq!(buy_phase["round"], 1);
        assert_eq!(buy_phase["ends_in_ms"], 15_000);
        assert_eq!(buy_phase["mode"], "vs");
        assert_eq!(buy_phase["team_score"], json!({ "A": 0, "B": 0 }));
        let state = find_msg(&msgs, "state").expect("state broadcast");
        assert_eq!(state["mode"], "vs");
        assert_eq!(state["phase"], "buy");
        assert_eq!(state["loot"], json!([]));
        assert!(state["buy_time_left_ms"].as_i64().unwrap() > 0);
        assert_eq!(state["players"][0]["team"], "A");
        assert_eq!(state["players"][0]["money"], 800);

        let r = apply_buy(&mut room, "P1", "railgun");
        assert_eq!(r["reason"], "invalid_item");
        let r = apply_buy(&mut room, "P1", "smg");
        assert_eq!(r["reason"], "insufficient_funds");
        assert_eq!(r["money"], 800);

        let r = apply_buy(&mut room, "P1", "armor");
        assert_eq!(r["ok"], true);
        assert_eq!(r["money"], 200);
        assert_eq!(r["armor"], 50);
        let r = apply_buy(&mut room, "P1", "armor");
        assert_eq!(r["reason"], "armor_full");
        let r = apply_buy(&mut room, "P1", "medkit");
        assert_eq!(r["reason"], "insufficient_funds");

        room.slot_mut("P1").unwrap().money = 5_000;
        for _ in 0..3 {
            assert_eq!(apply_buy(&mut room, "P1", "medkit")["ok"], true);
        }
        let r = apply_buy(&mut room, "P1", "medkit");
        assert_eq!(r["reason"], "medkit_full");
        assert_eq!(r["medkits"], 3);

        // Weapon buy replaces the weapon with a full magazine.
        let r = apply_buy(&mut room, "P1", "sniper");
        assert_eq!(r["ok"], true);
        assert_eq!(r["weapon"], "sniper");
        assert_eq!(r["ammo"], 5);
        assert_eq!(r["money"], 5_000 - 900 - 2_000);

        let r = apply_buy(&mut room, "P1", "ammo");
        assert_eq!(r["reason"], "ammo_full");
        room.slot_mut("P1").unwrap().ammo = 2;
        let r = apply_buy(&mut room, "P1", "ammo");
        assert_eq!(r["ok"], true);
        assert_eq!(r["ammo"], 5);
        assert_eq!(r["money"], 5_000 - 900 - 2_000 - 200);

        room.slot_mut("P1").unwrap().down = true;
        let r = apply_buy(&mut room, "P1", "medkit");
        assert_eq!(r["reason"], "player_down");
    }

    #[test]
    fn vs_use_medkit_rules() {
        let (mut room, _) = vs_room(&["A", "B"]);
        let r = apply_use_medkit(&mut room, "P1");
        assert_eq!(r["reason"], "not_live");

        start_vs_match(&mut room);
        let r = apply_use_medkit(&mut room, "P1");
        assert_eq!(r["reason"], "no_medkit");

        let slot = room.slot_mut("P1").unwrap();
        slot.medkits = 2;
        let r = apply_use_medkit(&mut room, "P1");
        assert_eq!(r["reason"], "full_hp");

        room.slot_mut("P1").unwrap().health = 80;
        let r = apply_use_medkit(&mut room, "P1");
        assert_eq!(r["ok"], true);
        assert_eq!(r["hp"], 100); // +50 capped at max
        assert_eq!(r["medkits"], 1);

        room.phase = MatchPhase::Playing;
        let slot = room.slot_mut("P1").unwrap();
        slot.health = 40;
        let r = apply_use_medkit(&mut room, "P1");
        assert_eq!(r["hp"], 90);
        assert_eq!(r["medkits"], 0);

        let slot = room.slot_mut("P1").unwrap();
        slot.medkits = 1;
        slot.down = true;
        slot.health = 0;
        let r = apply_use_medkit(&mut room, "P1");
        assert_eq!(r["reason"], "player_down");
    }

    #[test]
    fn armor_absorbs_damage_first() {
        let (mut slot, _cfg) = slot_with_ammo(12);
        slot.armor = 50;
        assert_eq!(slot.apply_damage(18), (18, 0));
        assert_eq!((slot.armor, slot.health), (32, 100));
        assert_eq!(slot.apply_damage(40), (32, 8));
        assert_eq!((slot.armor, slot.health), (0, 92));
        assert_eq!(slot.apply_damage(200), (0, 200));
        assert_eq!(slot.health, 0);
    }

    #[test]
    fn vs_timer_winner_rules() {
        let (mut room, _) = vs_room(&["A", "A", "B", "B"]);
        // Full tie: draw.
        assert_eq!(vs_timer_winner(&room), None);
        // Alive count first.
        room.slot_mut("P4").unwrap().down = true;
        room.slot_mut("P4").unwrap().health = 0;
        assert_eq!(vs_timer_winner(&room).as_deref(), Some("A"));
        // Then total living HP.
        room.slot_mut("P2").unwrap().down = true;
        room.slot_mut("P2").unwrap().health = 0;
        room.slot_mut("P1").unwrap().health = 30;
        assert_eq!(vs_timer_winner(&room).as_deref(), Some("B"));
        room.slot_mut("P3").unwrap().health = 30;
        assert_eq!(vs_timer_winner(&room), None);
    }

    #[test]
    fn vs_round_win_rewards_and_reset() {
        let (mut room, mut rxs) = vs_room(&["A", "B"]);
        start_vs_match(&mut room);
        drain(&mut rxs[0]);

        // Round 1 ends with B wiped. A survived with SMG + armor; B died
        // holding a sniper.
        room.phase = MatchPhase::Playing;
        {
            let a = room.slot_mut("P1").unwrap();
            a.weapon = "smg".to_string();
            a.ammo = 7;
            a.armor = 30;
            a.money = 1_000;
            a.medkits = 2;
            a.health = 55;
            a.buy_done = true;
            let b = room.slot_mut("P2").unwrap();
            b.weapon = "sniper".to_string();
            b.armor = 20;
            b.money = 500;
            b.medkits = 1;
            b.health = 0;
            b.down = true;
        }
        end_round(&mut room, Some("A"), "team_wipe");

        assert_eq!(room.team_score_a, 1);
        assert_eq!(room.round, 2);
        assert_eq!(room.phase, MatchPhase::Buy);
        let a = room.slot("P1").unwrap();
        assert_eq!(a.money, 1_000 + 1_400);
        assert_eq!(a.weapon, "smg"); // survivor keeps weapon + armor
        assert_eq!(a.armor, 30);
        assert_eq!(a.ammo, 30);
        assert_eq!(a.health, 100);
        assert_eq!(a.medkits, 2);
        assert!(!a.buy_done);
        assert_eq!(a.position, [-6.0, 1.5, -4.5]);
        let b = room.slot("P2").unwrap();
        assert_eq!(b.money, 500 + 900);
        assert_eq!(b.weapon, "pistol"); // dead restart bare
        assert_eq!(b.armor, 0);
        assert_eq!(b.ammo, 12);
        assert_eq!(b.health, 100);
        assert!(!b.down);
        assert_eq!(b.medkits, 1);
        assert_eq!(b.position, [6.0, 1.5, -4.5]);

        let msgs = drain(&mut rxs[0]);
        let round_end = find_msg(&msgs, "round_end").expect("round_end");
        assert_eq!(round_end["winner_team"], "A");
        assert_eq!(round_end["reason"], "team_wipe");
        assert_eq!(round_end["round"], 1);
        assert_eq!(round_end["team_score"], json!({ "A": 1, "B": 0 }));
        let buy_phase = find_msg(&msgs, "buy_phase").expect("buy_phase");
        assert_eq!(buy_phase["round"], 2);

        // A drawn round: no point, both teams get the loss reward.
        room.phase = MatchPhase::Playing;
        end_round(&mut room, None, "time_up");
        assert_eq!(room.team_score_a, 1);
        assert_eq!(room.round, 3);
        assert_eq!(room.slot("P1").unwrap().money, 1_000 + 1_400 + 900);
        assert_eq!(room.slot("P2").unwrap().money, 500 + 900 + 900);
        let msgs = drain(&mut rxs[0]);
        let round_end = find_msg(&msgs, "round_end").expect("round_end");
        assert_eq!(round_end["winner_team"], Value::Null);
    }

    #[test]
    fn vs_match_win_at_four_rounds() {
        let (mut room, mut rxs) = vs_room(&["A", "B"]);
        start_vs_match(&mut room);
        drain(&mut rxs[0]);
        for round in 1..=4 {
            room.phase = MatchPhase::Playing;
            end_round(&mut room, Some("A"), "team_wipe");
            assert_eq!(room.team_score_a, round);
            if round < 4 {
                assert_eq!(room.phase, MatchPhase::Buy);
                assert_eq!(room.round, round as u32 + 1);
            }
        }
        assert_eq!(room.phase, MatchPhase::Ended);
        let msgs = drain(&mut rxs[0]);
        let match_end = find_msg(&msgs, "match_end").expect("match_end");
        assert_eq!(match_end["winner_team"], "A");
        assert_eq!(match_end["winner_id"], Value::Null);
        assert_eq!(match_end["reason"], "rounds");
        assert_eq!(match_end["mode"], "vs");
        assert_eq!(match_end["team_score"], json!({ "A": 4, "B": 0 }));
        assert!(match_end["scores"].is_object());
        assert!(match_end["standings"].is_array());
    }

    /// AppState holding one VS room in the playing phase, 1v1 at spawns
    /// facing each other, plus both receivers.
    async fn vs_playing_state() -> (AppState, Vec<mpsc::UnboundedReceiver<String>>) {
        let (mut room, rxs) = vs_room(&["A", "B"]);
        start_vs_match(&mut room);
        room.phase = MatchPhase::Playing;
        let state = AppState::new(MatchConfig::default());
        state.rooms.write().await.insert("TEST".to_string(), room);
        (state, rxs)
    }

    fn ctx_for(player_id: &str) -> ConnContext {
        ConnContext {
            room_code: Some("TEST".to_string()),
            player_id: Some(player_id.to_string()),
            ..ConnContext::default()
        }
    }

    #[tokio::test]
    async fn vs_friendly_fire_rejected_ammo_spent() {
        let (mut room, mut rxs) = vs_room(&["A", "A", "B"]);
        start_vs_match(&mut room);
        room.phase = MatchPhase::Playing;
        // Teammate directly in the line of fire; the only enemy is far
        // off-axis.
        room.slot_mut("P1").unwrap().position = [-6.0, 1.5, -4.5];
        room.slot_mut("P2").unwrap().position = [0.0, 1.5, -4.5];
        room.slot_mut("P3").unwrap().position = [6.0, 1.5, 4.5];
        let state = AppState::new(MatchConfig::default());
        state.rooms.write().await.insert("TEST".to_string(), room);

        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [-6.0, 1.5, -4.5],
                "direction": [1.0, 0.0, 0.0],
            }))
            .await;

        let msgs = drain(&mut rxs[0]);
        let rejected = msgs
            .iter()
            .find(|m| m["type"] == "hit_rejected")
            .expect("hit_rejected");
        assert_eq!(rejected["reason"], "friendly_fire");
        let rooms = state.rooms.read().await;
        let room = rooms.get("TEST").unwrap();
        assert_eq!(room.slot("P1").unwrap().ammo, 11); // ammo spent
        assert_eq!(room.slot("P2").unwrap().health, 100); // no damage
    }

    /// AppState holding one FFA room in the playing phase, players P1..
    /// at `positions`, fresh loot, plus each player's receiver.
    async fn ffa_playing_state(
        positions: &[[f32; 3]],
    ) -> (AppState, Vec<mpsc::UnboundedReceiver<String>>) {
        let cfg = MatchConfig::default();
        let mut room = Room::new("TEST".to_string(), cfg.clone(), "ffa");
        let mut rxs = Vec::new();
        for (i, pos) in positions.iter().enumerate() {
            let (tx, rx) = mpsc::unbounded_channel();
            rxs.push(rx);
            let mut slot = PlayerSlot::new(
                &format!("P{}", i + 1),
                format!("Player{}", i + 1),
                &cfg,
                tx,
                i,
            );
            slot.position = *pos;
            room.players.push(slot);
        }
        room.loot = fresh_loot();
        room.phase = MatchPhase::Playing;
        let state = AppState::new(cfg);
        state.rooms.write().await.insert("TEST".to_string(), room);
        (state, rxs)
    }

    // ------------------------------------------ Detection edge cases
    // Virtual markers only: positions/aim are pose claims, never any
    // real-human detection. Nearest living player in the cone decides.

    #[tokio::test]
    async fn ffa_opponent_behind_shooter_misses() {
        // Opponent directly behind the shooter; firing forward (-Z)
        // must miss even though the marker is well inside weapon range.
        let (state, mut rxs) =
            ffa_playing_state(&[[0.0, 1.5, 0.0], [0.0, 1.5, 6.0]]).await;
        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [0.0, 1.5, 0.0],
                "direction": [0.0, 0.0, -1.0],
            }))
            .await;
        let msgs = drain(&mut rxs[0]);
        let rejected = find_msg(&msgs, "hit_rejected").expect("hit_rejected");
        assert_eq!(rejected["reason"], "miss");
        assert!(find_msg(&msgs, "hit_confirmed").is_none());
        let rooms = state.rooms.read().await;
        let room = rooms.get("TEST").unwrap();
        assert_eq!(room.slot("P1").unwrap().ammo, 11); // round spent
        assert_eq!(room.slot("P2").unwrap().health, 100); // no damage
    }

    #[tokio::test]
    async fn ffa_collinear_nearest_takes_damage_farther_untouched() {
        // Two opponents on the same ray. P2 is listed first but farther
        // (9 m); P3 is nearer (4 m), so P3 alone takes the damage:
        // selection is by distance, not roster order.
        let (state, mut rxs) = ffa_playing_state(&[
            [0.0, 1.5, 0.0],
            [0.0, 1.5, -9.0],
            [0.0, 1.5, -4.0],
        ])
        .await;
        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [0.0, 1.5, 0.0],
                "direction": [0.0, 0.0, -1.0],
            }))
            .await;
        let msgs = drain(&mut rxs[0]);
        let hit = find_msg(&msgs, "hit_confirmed").expect("hit_confirmed");
        assert_eq!(hit["target_id"], "P3");
        assert_eq!(hit["damage"], 18); // 4 m: no falloff
        assert_eq!(hit["target_health"], 82);
        let rooms = state.rooms.read().await;
        let room = rooms.get("TEST").unwrap();
        assert_eq!(room.slot("P2").unwrap().health, 100); // farther untouched
        assert_eq!(room.slot("P3").unwrap().health, 82);
        assert_eq!(room.slot("P1").unwrap().ammo, 11);
    }

    #[tokio::test]
    async fn vs_teammate_in_front_blocks_shot_to_enemy() {
        // Teammate P2 collinear between shooter P1 and enemy P3: the
        // nearest player in the cone is the teammate, so the shot is
        // blocked as friendly_fire and nobody takes damage.
        let (mut room, mut rxs) = vs_room(&["A", "A", "B"]);
        start_vs_match(&mut room);
        room.phase = MatchPhase::Playing;
        room.slot_mut("P1").unwrap().position = [-6.0, 1.5, -4.5];
        room.slot_mut("P2").unwrap().position = [0.0, 1.5, -4.5];
        room.slot_mut("P3").unwrap().position = [6.0, 1.5, -4.5];
        let state = AppState::new(MatchConfig::default());
        state.rooms.write().await.insert("TEST".to_string(), room);

        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [-6.0, 1.5, -4.5],
                "direction": [1.0, 0.0, 0.0],
            }))
            .await;

        let msgs = drain(&mut rxs[0]);
        let rejected = find_msg(&msgs, "hit_rejected").expect("hit_rejected");
        assert_eq!(rejected["reason"], "friendly_fire");
        assert!(find_msg(&msgs, "hit_confirmed").is_none());
        let rooms = state.rooms.read().await;
        let room = rooms.get("TEST").unwrap();
        assert_eq!(room.slot("P1").unwrap().ammo, 11); // ammo spent
        assert_eq!(room.slot("P2").unwrap().health, 100); // teammate unhurt
        assert_eq!(room.slot("P3").unwrap().health, 100); // enemy shielded
    }

    #[tokio::test]
    async fn vs_enemy_in_front_of_teammate_still_hit() {
        // Mirror image: enemy P2 is nearest, teammate P3 behind them on
        // the same ray. The enemy takes the hit; no friendly_fire.
        let (mut room, mut rxs) = vs_room(&["A", "B", "A"]);
        start_vs_match(&mut room);
        room.phase = MatchPhase::Playing;
        room.slot_mut("P1").unwrap().position = [-6.0, 1.5, -4.5];
        room.slot_mut("P2").unwrap().position = [0.0, 1.5, -4.5];
        room.slot_mut("P3").unwrap().position = [6.0, 1.5, -4.5];
        let state = AppState::new(MatchConfig::default());
        state.rooms.write().await.insert("TEST".to_string(), room);

        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [-6.0, 1.5, -4.5],
                "direction": [1.0, 0.0, 0.0],
            }))
            .await;

        let msgs = drain(&mut rxs[0]);
        let hit = find_msg(&msgs, "hit_confirmed").expect("hit_confirmed");
        assert_eq!(hit["target_id"], "P2");
        assert_eq!(hit["damage"], 18); // 6 m: no falloff
        assert_eq!(hit["target_health"], 82);
        assert!(find_msg(&msgs, "hit_rejected").is_none());
        let rooms = state.rooms.read().await;
        let room = rooms.get("TEST").unwrap();
        assert_eq!(room.slot("P3").unwrap().health, 100);
    }

    #[tokio::test]
    async fn ffa_loot_behind_not_aiming_then_aim_down_pickup() {
        // loot-1 (medkit) sits at [0, 0.2, 3]; P1 stands 1 m away at
        // [0, 1.5, 4], inside pickup range, but aims away (+Z), so the
        // aim check is what fails and the loot stays active. Aiming
        // down at it then picks it up.
        let (state, mut rxs) =
            ffa_playing_state(&[[0.0, 1.5, 4.0], [6.0, 1.5, -6.0]]).await;
        {
            let mut rooms = state.rooms.write().await;
            let p1 = rooms.get_mut("TEST").unwrap().slot_mut("P1").unwrap();
            p1.health = 50;
            p1.aim = [0.0, 0.0, 1.0]; // facing away from the loot
        }
        let mut ctx = ctx_for("P1");
        state
            .handle_pickup(&mut ctx, &json!({
                "type": "pickup",
                "loot_id": "loot-1",
            }))
            .await;
        let msgs = drain(&mut rxs[0]);
        let result = find_msg(&msgs, "pickup_result").expect("pickup_result");
        assert_eq!(result["ok"], false);
        assert_eq!(result["reason"], "not_aiming");
        {
            let rooms = state.rooms.read().await;
            let room = rooms.get("TEST").unwrap();
            assert!(room.loot[0].active); // loot stays for a real attempt
            assert_eq!(room.slot("P1").unwrap().health, 50);
        }

        // Same spot, aim down at the loot: pickup succeeds (+40 heal).
        {
            let mut rooms = state.rooms.write().await;
            rooms.get_mut("TEST").unwrap().slot_mut("P1").unwrap().aim =
                normalize([0.0, -1.3, -1.0]);
        }
        state
            .handle_pickup(&mut ctx, &json!({
                "type": "pickup",
                "loot_id": "loot-1",
            }))
            .await;
        let msgs = drain(&mut rxs[0]);
        let result = find_msg(&msgs, "pickup_result").expect("pickup_result");
        assert_eq!(result["ok"], true);
        assert_eq!(result["effect"], "medkit");
        assert_eq!(result["hp"], 90);
        let rooms = state.rooms.read().await;
        assert!(!rooms.get("TEST").unwrap().loot[0].active);
    }

    #[tokio::test]
    async fn vs_armor_absorbs_shot() {
        let (state, mut rxs) = vs_playing_state().await;
        {
            let mut rooms = state.rooms.write().await;
            rooms.get_mut("TEST").unwrap().slot_mut("P2").unwrap().armor = 50;
        }
        drain(&mut rxs[0]);
        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [-6.0, 1.5, -4.5],
                "direction": [1.0, 0.0, 0.0],
            }))
            .await;
        let msgs = drain(&mut rxs[0]);
        let hit = find_msg(&msgs, "hit_confirmed").expect("hit_confirmed");
        assert_eq!(hit["damage"], 18);
        assert_eq!(hit["armor_damage"], 18);
        assert_eq!(hit["hp_damage"], 0);
        assert_eq!(hit["target_armor"], 32);
        assert_eq!(hit["target_health"], 100);
        assert_eq!(hit["killed"], false);
    }

    #[tokio::test]
    async fn vs_kill_reward_and_round_end() {
        let (state, mut rxs) = vs_playing_state().await;
        {
            let mut rooms = state.rooms.write().await;
            let room = rooms.get_mut("TEST").unwrap();
            room.slot_mut("P2").unwrap().health = 10;
        }
        drain(&mut rxs[0]);
        let mut ctx = ctx_for("P1");
        state
            .handle_fire(&mut ctx, &json!({
                "type": "fire",
                "origin": [-6.0, 1.5, -4.5],
                "direction": [1.0, 0.0, 0.0],
            }))
            .await;
        let msgs = drain(&mut rxs[0]);
        let hit = find_msg(&msgs, "hit_confirmed").expect("hit_confirmed");
        assert_eq!(hit["killed"], true);
        assert!(find_msg(&msgs, "round_end").is_some());
        assert!(find_msg(&msgs, "buy_phase").is_some());

        let rooms = state.rooms.read().await;
        let room = rooms.get("TEST").unwrap();
        // 800 start + 300 kill + 1400 round win.
        assert_eq!(room.slot("P1").unwrap().money, 2_500);
        // 800 start + 900 loss reward.
        assert_eq!(room.slot("P2").unwrap().money, 1_700);
        assert_eq!(room.team_score_a, 1);
        assert_eq!(room.round, 2);
        assert_eq!(room.phase, MatchPhase::Buy);
        // No respawn: P2 was reset by the round end, not respawned live.
        assert!(room.slot("P2").unwrap().respawn_at.is_none());
    }

    #[tokio::test]
    async fn vs_buy_done_starts_countdown_early() {
        let (mut room, mut rxs) = vs_room(&["A", "B"]);
        start_vs_match(&mut room);
        let state = AppState::new(MatchConfig::default());
        state.rooms.write().await.insert("TEST".to_string(), room);
        drain(&mut rxs[0]);

        let mut ctx1 = ctx_for("P1");
        state.handle_buy_done(&mut ctx1).await;
        {
            let rooms = state.rooms.read().await;
            assert_eq!(rooms.get("TEST").unwrap().phase, MatchPhase::Buy);
        }
        let mut ctx2 = ctx_for("P2");
        state.handle_buy_done(&mut ctx2).await;
        let rooms = state.rooms.read().await;
        assert_eq!(rooms.get("TEST").unwrap().phase, MatchPhase::Countdown);
        drop(rooms);
        let msgs = drain(&mut rxs[0]);
        let start = find_msg(&msgs, "match_start").expect("match_start");
        assert_eq!(start["starts_in_ms"], 3_000);
        assert_eq!(start["round"], 1);
        assert_eq!(start["mode"], "vs");
        assert_eq!(start["team_score"], json!({ "A": 0, "B": 0 }));
        assert!(start["config"]["vs"].is_object());
    }

    #[test]
    fn ffa_start_unchanged_shape() {
        let cfg = MatchConfig::default();
        let mut room = Room::new("TEST".to_string(), cfg.clone(), "ffa");
        let mut rxs = Vec::new();
        for i in 0..2 {
            let (tx, rx) = mpsc::unbounded_channel();
            rxs.push(rx);
            room.players.push(PlayerSlot::new(
                &format!("P{}", i + 1),
                "Player".to_string(),
                &cfg,
                tx,
                i,
            ));
        }
        start_match(&mut room);
        assert_eq!(room.phase, MatchPhase::Countdown);
        assert_eq!(room.loot.len(), 4);
        let msgs = drain(&mut rxs[0]);
        let start = find_msg(&msgs, "match_start").expect("match_start");
        assert_eq!(start["mode"], "ffa");
        let state = find_msg(&msgs, "state").expect("state");
        assert_eq!(state["mode"], "ffa");
        assert_eq!(state["phase"], "countdown");
        assert_eq!(state["loot"].as_array().unwrap().len(), 4);
        assert_eq!(state["players"][0]["team"], Value::Null);
        assert_eq!(state["players"][0]["money"], 0);
    }
}
