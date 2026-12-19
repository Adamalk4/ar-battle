/**
 * AR Battle — authoritative multiplayer match server on Cloudflare Workers.
 *
 * Port of the Rust/Axum server in ../backend. The wire protocol is identical:
 * Android and web clients connect to /ws and speak the same JSON messages.
 *
 * Architecture
 * ------------
 * Clients only reveal the room code in their first WebSocket message
 * (create_room / join_room), after the socket is already open, so the Worker
 * cannot route the upgrade request straight to a per-room Durable Object.
 * Instead:
 *
 *   - `Hub`  — one hibernatable Durable Object that owns every socket.
 *              Per-socket identity {connId, roomCode, playerId} lives in the
 *              WebSocket attachment, so it survives hibernation.
 *   - `Room` — one Durable Object per room, addressed with
 *              idFromName(roomCode). Owns all match state and rules, exactly
 *              like backend/src/state.rs. Room state is persisted to DO
 *              storage on every meaningful mutation so hibernation/eviction
 *              cannot lose a live match; pose updates stay in memory only
 *              (they arrive ~10-20x/s and the match tick keeps the object
 *              awake while playing).
 *
 * Room handlers return outbound messages; the Hub delivers them to sockets.
 * The match tick (countdown -> 10 Hz state broadcast) runs in the Room and
 * pushes through the Hub via RPC. An alarm at countdown/match end is the
 * recovery path if the object is evicted mid-match.
 */

import { DurableObject } from "cloudflare:workers";

export interface Env {
  ROOM: DurableObjectNamespace<Room>;
  HUB: DurableObjectNamespace<Hub>;
  ASSETS: Fetcher;
}

// ---------------------------------------------------------------------------
// Match config — mirrors backend/src/model.rs MatchConfig::default() exactly.
// Field names are the wire contract with the clients.
// ---------------------------------------------------------------------------

const CONFIG = {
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
} as const;

const COUNTDOWN_MS = 3_000;
const TICK_MS = 100;
const ROOM_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

type Vec3 = [number, number, number];
type Phase = "lobby" | "countdown" | "playing" | "ended";

interface Player {
  id: string;
  name: string;
  ready: boolean;
  health: number;
  score: number;
  position: Vec3;
  yaw: number;
  down: boolean;
  connected: boolean;
  lastShotAt: number;
  respawnAt: number | null;
  connId: string;
}

interface RoomState {
  initialized: boolean;
  code: string;
  phase: Phase;
  round: number;
  timeLeftMs: number;
  countdownEndsAt: number | null;
  matchEndsAt: number | null;
  host: Player | null;
  guest: Player | null;
  hostYaw: number | null;
  hostPos: Vec3 | null;
  guestYaw: number | null;
  guestPos: Vec3 | null;
  arenaSynced: boolean;
  rematchVotes: Record<string, boolean>;
}

interface Outbound {
  connId: string;
  /** Pre-serialized JSON frame (RPC-serializable). */
  message: string;
}

function out(connId: string, message: Record<string, unknown>): Outbound {
  return { connId, message: JSON.stringify(message) };
}

function freshRoom(code: string): RoomState {
  return {
    initialized: true,
    code,
    phase: "lobby",
    round: 0,
    timeLeftMs: CONFIG.match_duration_sec * 1000,
    countdownEndsAt: null,
    matchEndsAt: null,
    host: null,
    guest: null,
    hostYaw: null,
    hostPos: null,
    guestYaw: null,
    guestPos: null,
    arenaSynced: false,
    rematchVotes: {},
  };
}

function newPlayer(id: string, name: string, connId: string): Player {
  return {
    id,
    name,
    ready: false,
    health: CONFIG.max_health,
    score: 0,
    position: [0, 0, 0],
    yaw: 0,
    down: false,
    connected: true,
    lastShotAt: Date.now() - 60_000,
    respawnAt: null,
    connId,
  };
}

function playerJson(p: Player): Record<string, unknown> {
  return {
    id: p.id,
    name: p.name,
    health: p.health,
    score: p.score,
    ready: p.ready,
    connected: p.connected,
    pos: [p.position[0], p.position[1], p.position[2]],
    yaw: p.yaw,
    down: p.down,
  };
}

function resetForRound(p: Player): void {
  p.health = CONFIG.max_health;
  p.score = 0;
  p.ready = false;
  p.down = false;
  p.respawnAt = null;
}

function readVec3(value: unknown): Vec3 {
  if (Array.isArray(value) && value.length >= 3) {
    return [
      typeof value[0] === "number" ? value[0] : 0,
      typeof value[1] === "number" ? value[1] : 0,
      typeof value[2] === "number" ? value[2] : 0,
    ];
  }
  return [0, 0, 0];
}

// ---------------------------------------------------------------------------
// Hit detection — port of backend/src/hit.rs.
// ---------------------------------------------------------------------------

function sub(a: Vec3, b: Vec3): Vec3 {
  return [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
}
function dot(a: Vec3, b: Vec3): number {
  return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
}
function length(a: Vec3): number {
  return Math.sqrt(dot(a, a));
}
function normalize(a: Vec3): Vec3 {
  const len = length(a);
  if (len < 1e-5) return [0, 0, -1];
  return [a[0] / len, a[1] / len, a[2] / len];
}

function rayIntersectSphere(
  origin: Vec3,
  direction: Vec3,
  center: Vec3,
  radius: number,
): number | null {
  const toCenter = sub(center, origin);
  const projection = dot(toCenter, direction);
  if (projection < 0) return null;
  const perpendicularSq = dot(toCenter, toCenter) - projection * projection;
  const radiusSq = radius * radius;
  if (perpendicularSq > radiusSq) return null;
  const offset = Math.sqrt(Math.max(0, radiusSq - perpendicularSq));
  return Math.max(0, projection - offset);
}

function rayHitsSphere(
  origin: Vec3,
  direction: Vec3,
  center: Vec3,
  radius: number,
  maxRange: number,
  angularTolerance: number,
): boolean {
  const toCenter = sub(center, origin);
  const distance = length(toCenter);
  if (distance > maxRange) return false;
  const forward = normalize(direction);
  const toward = normalize(toCenter);
  const cosAngle = Math.min(1, Math.max(-1, dot(forward, toward)));
  const angle = Math.acos(cosAngle);
  if (angle <= angularTolerance) return true;
  const hit = rayIntersectSphere(origin, forward, center, radius);
  return hit !== null && hit <= maxRange;
}

// ---------------------------------------------------------------------------
// Room — one Durable Object per room code. All game rules live here.
// ---------------------------------------------------------------------------

export class Room extends DurableObject<Env> {
  private state: RoomState | null = null;
  private tickTimer: ReturnType<typeof setInterval> | null = null;
  private countdownTimer: ReturnType<typeof setTimeout> | null = null;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      this.state = (await ctx.storage.get<RoomState>("room")) ?? null;
      // Recover a live match after eviction/hibernation.
      if (this.state?.phase === "countdown" || this.state?.phase === "playing") {
        this.scheduleMatch();
      }
    });
  }

  private async persist(): Promise<void> {
    if (this.state) {
      await this.ctx.storage.put("room", this.state);
    }
  }

  private players(): Player[] {
    if (!this.state) return [];
    return [this.state.host, this.state.guest].filter(
      (p): p is Player => p !== null,
    );
  }

  private slot(id: string): Player | null {
    if (!this.state) return null;
    if (this.state.host?.id === id) return this.state.host;
    if (this.state.guest?.id === id) return this.state.guest;
    return null;
  }

  private broadcast(message: Record<string, unknown>): Outbound[] {
    return this.players().map((p) => out(p.connId, message));
  }

  private sendTo(playerId: string, message: Record<string, unknown>): Outbound[] {
    const p = this.slot(playerId);
    return p ? [out(p.connId, message)] : [];
  }

  /** Claim this object as a fresh room. Returns null on code collision. */
  async claimRoom(
    code: string,
    connId: string,
    name: string,
  ): Promise<Outbound[] | null> {
    if (this.state?.initialized) return null;
    this.state = freshRoom(code);
    this.state.host = newPlayer("P1", name, connId);
    await this.persist();
    return [
      out(connId, {
          type: "room_created",
          room: code,
          player_id: "P1",
          config: CONFIG,
        }),
    ];
  }

  async joinRoom(
    code: string,
    connId: string,
    name: string,
  ): Promise<{ ok: boolean; outbound: Outbound[] }> {
    if (!this.state?.initialized) {
      return {
        ok: false,
        outbound: [
          out(connId, {
              type: "error",
              code: "room_not_found",
              message: `No room with code ${code}`,
            }),
        ],
      };
    }
    const room = this.state;
    if (room.host && room.guest) {
      return {
        ok: false,
        outbound: [
          out(connId, {
              type: "error",
              code: "room_full",
              message: "That room already has two players.",
            }),
        ],
      };
    }
    // Mirrors the Rust server: the joiner always takes the guest slot.
    room.guest = newPlayer("P2", name, connId);
    await this.persist();
    const outbound: Outbound[] = [
      ...this.sendTo("P1", {
        type: "player_joined",
        player_id: "P2",
        name,
      }),
      out(connId, {
          type: "joined",
          room: code,
          player_id: "P2",
          role: "guest",
          config: CONFIG,
          players: this.players().map(playerJson),
        }),
    ];
    return { ok: true, outbound };
  }

  async leaveRoom(playerId: string): Promise<Outbound[]> {
    const room = this.state;
    if (!room?.initialized) return [];
    if (room.host?.id === playerId) room.host = null;
    else if (room.guest?.id === playerId) room.guest = null;

    if (this.players().length === 0) {
      this.stopTimers();
      this.state = null;
      await this.ctx.storage.deleteAll();
      return [];
    }

    const wasLive = room.phase === "playing" || room.phase === "countdown";
    let outbound = this.broadcast({
      type: "player_left",
      player_id: playerId,
    });
    if (wasLive) {
      const winner = room.host ? "P1" : "P2";
      outbound = outbound.concat(this.finishMatch(winner, "opponent_left"));
    }
    await this.persist();
    return outbound;
  }

  /** Route one in-room client message. create/join are handled by the Hub. */
  async handleMessage(
    playerId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state;
    if (!room?.initialized) return [];
    switch (msg.type) {
      case "ready":
        return this.handleReady(playerId, msg.value === true);
      case "sync_arena":
        return this.handleSyncArena(msg);
      case "start_match":
        return this.handleStartMatch(playerId);
      case "pose":
        this.handlePose(playerId, msg);
        return [];
      case "fire":
        return this.handleFire(playerId, msg);
      case "pickup":
        // Pickups are not server-authoritative yet (same as Rust server).
        return [];
      case "rematch_request":
        return this.handleRematch(playerId);
      case "ping":
        return this.sendTo(playerId, { type: "pong" });
      default:
        return [];
    }
  }

  private async handleReady(
    playerId: string,
    ready: boolean,
  ): Promise<Outbound[]> {
    const slot = this.slot(playerId);
    if (slot) slot.ready = ready;
    await this.persist();
    return this.broadcast({
      type: "ready_state",
      player_id: playerId,
      ready,
    });
  }

  private async handleSyncArena(
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    const role = typeof msg.role === "string" ? msg.role : "guest";
    const yaw = typeof msg.yaw === "number" ? msg.yaw : 0;
    const pos = readVec3(msg.pos);
    if (role === "host") {
      room.hostYaw = yaw;
      room.hostPos = pos;
    } else {
      room.guestYaw = yaw;
      room.guestPos = pos;
    }
    await this.persist();
    if (
      room.hostYaw !== null &&
      room.hostPos !== null &&
      room.guestYaw !== null &&
      room.guestPos !== null
    ) {
      room.arenaSynced = true;
      await this.persist();
      return this.broadcast({
        type: "arena_sync",
        host_yaw: room.hostYaw,
        host_pos: room.hostPos,
        guest_yaw: room.guestYaw,
        guest_pos: room.guestPos,
      });
    }
    return [];
  }

  private async handleStartMatch(playerId: string): Promise<Outbound[]> {
    const room = this.state!;
    if (!room.host || !room.guest) {
      return this.sendTo(playerId, {
        type: "error",
        code: "not_enough_players",
        message: "Two players are required to start.",
      });
    }
    if (!room.host.ready || !room.guest.ready) {
      return this.broadcast({
        type: "error",
        code: "not_ready",
        message: "Both players must be ready.",
      });
    }
    if (!room.arenaSynced) {
      return this.broadcast({
        type: "error",
        code: "arena_not_synced",
        message: "Both players must sync the arena first.",
      });
    }

    for (const p of this.players()) resetForRound(p);
    room.phase = "countdown";
    room.round += 1;
    room.timeLeftMs = CONFIG.match_duration_sec * 1000;
    room.rematchVotes = {};
    const now = Date.now();
    room.countdownEndsAt = now + COUNTDOWN_MS;
    room.matchEndsAt = room.countdownEndsAt + room.timeLeftMs;
    await this.persist();
    await this.ctx.storage.setAlarm(room.countdownEndsAt);
    this.scheduleMatch();
    return this.broadcast({
      type: "match_start",
      starts_in_ms: COUNTDOWN_MS,
      round: room.round,
      config: CONFIG,
    });
  }

  private handlePose(playerId: string, msg: Record<string, unknown>): void {
    const slot = this.slot(playerId);
    if (!slot) return;
    slot.position = readVec3(msg.pos);
    slot.yaw = typeof msg.yaw === "number" ? msg.yaw : 0;
    // Not persisted: pose arrives ~10-20x/s and the match tick keeps this
    // object awake while playing.
  }

  private async handleFire(
    shooterId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    const reject = (reason: string): Outbound[] =>
      this.sendTo(shooterId, { type: "hit_rejected", reason });

    if (room.phase !== "playing") return reject("match_not_live");

    const shooter = this.slot(shooterId);
    if (!shooter || shooter.down || shooter.health <= 0) {
      return reject("shooter_down");
    }

    const now = Date.now();
    if (now - shooter.lastShotAt < CONFIG.fire_cooldown_ms) {
      return reject("cooldown");
    }
    shooter.lastShotAt = now;

    const opponent =
      room.host?.id === shooterId ? room.guest : room.host;
    if (!opponent) {
      await this.persist();
      return reject("no_opponent");
    }
    if (opponent.down) {
      await this.persist();
      return reject("target_down");
    }

    const hit = rayHitsSphere(
      readVec3(msg.origin),
      readVec3(msg.direction),
      opponent.position,
      CONFIG.player_marker_radius_m,
      CONFIG.weapon_range_m,
      CONFIG.hit_angular_tolerance_rad,
    );
    if (!hit) {
      await this.persist();
      return reject("miss");
    }

    const damage = Math.min(CONFIG.damage_per_hit, CONFIG.max_allowed_damage);
    shooter.score += CONFIG.score_per_hit;
    opponent.health = Math.max(0, opponent.health - damage);
    const targetKilled = opponent.health <= 0;
    if (targetKilled && CONFIG.respawn_enabled) {
      opponent.down = true;
      opponent.respawnAt = now + CONFIG.respawn_delay_ms;
    }

    let outbound = this.broadcast({
      type: "hit_confirmed",
      shooter: shooterId,
      target: opponent.id,
      damage,
      target_health: opponent.health,
    });
    if (targetKilled && !CONFIG.respawn_enabled) {
      outbound = outbound.concat(this.finishMatch(shooterId, "health_zero"));
    }
    await this.persist();
    return outbound;
  }

  private async handleRematch(playerId: string): Promise<Outbound[]> {
    const room = this.state!;
    room.rematchVotes[playerId] = true;
    let outbound = this.broadcast({
      type: "rematch_state",
      votes: { ...room.rematchVotes },
    });
    const count = this.players().length;
    const allVoted =
      count >= 2 &&
      Object.keys(room.rematchVotes).length >= count &&
      Object.values(room.rematchVotes).every((v) => v);
    if (allVoted) {
      this.stopTimers();
      room.phase = "lobby";
      room.rematchVotes = {};
      room.arenaSynced = false;
      room.hostYaw = null;
      room.guestYaw = null;
      room.hostPos = null;
      room.guestPos = null;
      room.countdownEndsAt = null;
      room.matchEndsAt = null;
      for (const p of this.players()) resetForRound(p);
      outbound = outbound.concat(
        this.broadcast({ type: "rematch_state", votes: {}, reset: true }),
      );
    }
    await this.persist();
    return outbound;
  }

  // ------------------------------------------------------------- match tick

  private stopTimers(): void {
    if (this.tickTimer !== null) {
      clearInterval(this.tickTimer);
      this.tickTimer = null;
    }
    if (this.countdownTimer !== null) {
      clearTimeout(this.countdownTimer);
      this.countdownTimer = null;
    }
  }

  private scheduleMatch(): void {
    const room = this.state;
    if (!room) return;
    if (room.phase === "countdown") {
      const wait = Math.max(0, (room.countdownEndsAt ?? Date.now()) - Date.now());
      if (this.countdownTimer !== null) clearTimeout(this.countdownTimer);
      this.countdownTimer = setTimeout(() => {
        void this.beginPlaying();
      }, wait);
    } else if (room.phase === "playing") {
      this.startTick();
    }
  }

  private async beginPlaying(): Promise<void> {
    const room = this.state;
    if (!room || room.phase !== "countdown") return;
    room.phase = "playing";
    if (room.matchEndsAt !== null) {
      await this.ctx.storage.setAlarm(room.matchEndsAt);
    }
    await this.persist();
    this.startTick();
  }

  private startTick(): void {
    if (this.tickTimer !== null) return;
    this.tickTimer = setInterval(() => {
      void this.tick();
    }, TICK_MS);
  }

  private async tick(): Promise<void> {
    const room = this.state;
    if (!room || room.phase !== "playing") {
      this.stopTimers();
      return;
    }
    const now = Date.now();
    let changed = false;
    for (const p of this.players()) {
      if (p.down && p.respawnAt !== null && now >= p.respawnAt) {
        p.health = CONFIG.max_health;
        p.down = false;
        p.respawnAt = null;
        changed = true;
      }
    }
    room.timeLeftMs =
      room.matchEndsAt !== null ? room.matchEndsAt - now : room.timeLeftMs - TICK_MS;
    if (room.timeLeftMs <= 0) {
      const outbound = this.finishMatch(null, "time_up");
      await this.persist();
      await this.deliverMessages(outbound);
      return;
    }
    if (changed) await this.persist();
    await this.deliverMessages(
      this.broadcast({
        type: "state",
        time_left_ms: room.timeLeftMs,
        players: this.players().map(playerJson),
      }),
    );
  }

  /** Recovery path if the object was evicted during countdown/match. */
  async alarm(): Promise<void> {
    const room = this.state;
    if (!room) return;
    const now = Date.now();
    if (room.phase === "countdown" && room.countdownEndsAt !== null && now >= room.countdownEndsAt) {
      await this.beginPlaying();
    } else if (room.phase === "playing") {
      if (room.matchEndsAt !== null && now >= room.matchEndsAt) {
        const outbound = this.finishMatch(null, "time_up");
        await this.persist();
        await this.deliverMessages(outbound);
      } else {
        this.startTick();
      }
    }
  }

  private async deliverMessages(outbound: Outbound[]): Promise<void> {
    if (outbound.length === 0) return;
    const hub = this.env.HUB.get(this.env.HUB.idFromName("lobby"));
    await hub.deliverMessages(outbound);
  }

  private finishMatch(
    winnerId: string | null,
    reason: string,
  ): Outbound[] {
    const room = this.state!;
    this.stopTimers();
    room.phase = "ended";
    room.countdownEndsAt = null;
    room.matchEndsAt = null;

    let resolved = winnerId;
    if (resolved === null && room.host && room.guest) {
      if (room.host.health !== room.guest.health) {
        resolved = room.host.health > room.guest.health ? "P1" : "P2";
      } else if (room.host.score !== room.guest.score) {
        resolved = room.host.score > room.guest.score ? "P1" : "P2";
      }
    }
    if (resolved !== null) {
      const winner = this.slot(resolved);
      if (winner) winner.score += CONFIG.score_per_win;
    }
    const scores: Record<string, number> = {};
    for (const p of this.players()) scores[p.id] = p.score;
    return this.broadcast({
      type: "match_end",
      winner_id: resolved,
      reason,
      scores,
    });
  }
}

// ---------------------------------------------------------------------------
// Hub — owns every socket (hibernatable), routes messages to Room objects.
// ---------------------------------------------------------------------------

interface Attachment {
  connId: string;
  roomCode: string | null;
  playerId: string | null;
}

export class Hub extends DurableObject<Env> {
  async fetch(request: Request): Promise<Response> {
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return new Response("expected websocket upgrade", { status: 426 });
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    const attachment: Attachment = {
      connId: crypto.randomUUID(),
      roomCode: null,
      playerId: null,
    };
    server.serializeAttachment(attachment);
    this.ctx.acceptWebSocket(server);
    return new Response(null, { status: 101, webSocket: client });
  }

  /** Push messages to sockets by connection id (called by Room objects). */
  async deliverMessages(outbound: Outbound[]): Promise<void> {
    if (outbound.length === 0) return;
    const byConn = new Map<string, WebSocket>();
    for (const ws of this.ctx.getWebSockets()) {
      const att = ws.deserializeAttachment() as Attachment | null;
      if (att) byConn.set(att.connId, ws);
    }
    for (const { connId, message } of outbound) {
      const ws = byConn.get(connId);
      if (!ws) continue;
      try {
        ws.send(message);
      } catch {
        // Socket already gone; close handler will clean up the slot.
      }
    }
  }

  private roomStub(code: string): DurableObjectStub<Room> {
    return this.env.ROOM.get(this.env.ROOM.idFromName(code));
  }

  async webSocketMessage(
    ws: WebSocket,
    raw: string | ArrayBuffer,
  ): Promise<void> {
    if (typeof raw !== "string") return; // binary frames are not protocol
    let msg: Record<string, unknown>;
    try {
      const parsed: unknown = JSON.parse(raw);
      if (typeof parsed !== "object" || parsed === null) return;
      msg = parsed as Record<string, unknown>;
    } catch {
      return; // malformed frame: ignore, same as Rust server
    }

    const att = ws.deserializeAttachment() as Attachment;
    const name = typeof msg.name === "string" ? msg.name : "Player";

    if (msg.type === "create_room") {
      for (let attempt = 0; attempt < 50; attempt++) {
        const code = generateRoomCode();
        const outbound = await this.roomStub(code).claimRoom(code, att.connId, name);
        if (outbound !== null) {
          att.roomCode = code;
          att.playerId = "P1";
          ws.serializeAttachment(att);
          await this.deliverMessages(outbound);
          return;
        }
      }
      await this.deliverMessages([
        out(att.connId, {
            type: "error",
            code: "server_error",
            message: "Could not allocate a room code, try again.",
          }),
      ]);
      return;
    }

    if (msg.type === "join_room") {
      const code =
        typeof msg.room === "string" ? msg.room.trim().toUpperCase() : "";
      if (code.length === 0) {
        await this.deliverMessages([
          out(att.connId, {
              type: "error",
              code: "bad_request",
              message: "missing room code",
            }),
        ]);
        return;
      }
      const result = await this.roomStub(code).joinRoom(code, att.connId, name);
      if (result.ok) {
        att.roomCode = code;
        att.playerId = "P2";
        ws.serializeAttachment(att);
      }
      await this.deliverMessages(result.outbound);
      return;
    }

    if (msg.type === "leave") {
      if (att.roomCode && att.playerId) {
        const outbound = await this.roomStub(att.roomCode).leaveRoom(att.playerId);
        await this.deliverMessages(outbound);
      }
      return;
    }

    if (att.roomCode && att.playerId) {
      const outbound = await this.roomStub(att.roomCode ).handleMessage(
        att.playerId,
        msg,
      );
      await this.deliverMessages(outbound);
    }
    // Messages before create/join are ignored, same as Rust server
    // (ping included: Rust only answers pong inside a room).
  }

  async webSocketClose(ws: WebSocket): Promise<void> {
    const att = ws.deserializeAttachment() as Attachment | null;
    if (att?.roomCode && att.playerId) {
      const outbound = await this.roomStub(att.roomCode).leaveRoom(att.playerId);
      await this.deliverMessages(outbound);
    }
  }

  async webSocketError(ws: WebSocket): Promise<void> {
    // Close handler performs cleanup; nothing extra to do here.
    void ws;
  }
}

function generateRoomCode(): string {
  const bytes = new Uint8Array(4);
  crypto.getRandomValues(bytes);
  let code = "";
  for (const b of bytes) {
    code += ROOM_CODE_ALPHABET[b % ROOM_CODE_ALPHABET.length];
  }
  return code;
}

// ---------------------------------------------------------------------------
// Worker entry: /health, /ws -> Hub, everything else -> static web client.
// ---------------------------------------------------------------------------

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname === "/health") {
      return new Response("ok", {
        headers: { "content-type": "text/plain; charset=utf-8" },
      });
    }
    if (url.pathname === "/ws") {
      const hub = env.HUB.get(env.HUB.idFromName("lobby"));
      return hub.fetch(request);
    }
    return env.ASSETS.fetch(request);
  },
} satisfies ExportedHandler<Env>;
