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
  server_version: "0.3.1",
  max_health: 100,
  // Phase 1 real-FPS tuning. damage_per_hit is kept as the legacy alias of
  // body_damage so older clients reading it get the body-shot value.
  damage_per_hit: 18,
  body_damage: 18,
  headshot_damage: 36,
  mag_size: 12,
  reload_ms: 1600,
  fire_cooldown_ms: 450,
  match_duration_sec: 120,
  respawn_enabled: true,
  respawn_delay_ms: 2_500,
  weapon_range_m: 25.0,
  player_marker_radius_m: 0.6,
  // Joystick movement (v0.3.1): players run inside a 9 m arena circle;
  // server caps pose speed at 4 m/s (clients run at 3.2 m/s).
  arena_radius_m: 9,
  max_move_speed_mps: 4,
  move_speed_mps: 3.2,
  health_pickup_count: 3,
  pickup_heal_amount: 25,
  score_per_hit: 100,
  score_per_win: 500,
  hit_angular_tolerance_rad: 0.055,
  // Safety clamp; must cover the sniper headshot (110).
  max_allowed_damage: 110,
  max_players: 8,
  weapons: {
    pistol: {
      body_damage: 18, headshot_damage: 36, cooldown_ms: 450,
      mag_size: 12, reload_ms: 1600, range_m: 25, falloff_start_m: 12,
    },
    smg: {
      body_damage: 10, headshot_damage: 20, cooldown_ms: 150,
      mag_size: 30, reload_ms: 2000, range_m: 20, falloff_start_m: 8,
    },
    sniper: {
      body_damage: 55, headshot_damage: 110, cooldown_ms: 1500,
      mag_size: 5, reload_ms: 2600, range_m: 40, falloff_start_m: 30,
    },
  },
  loot: {
    count: 4,
    respawn_ms: 25_000,
    pickup_range_m: 8,
    pickup_angle_rad: 0.35,
    medkit_heal: 40,
  },
  vs: {
    rounds_to_win: 4,
    round_duration_sec: 100,
    buy_ms: 15_000,
    start_money: 800,
    kill_reward: 300,
    win_reward: 1400,
    loss_reward: 900,
    prices: { smg: 1200, sniper: 2000, medkit: 300, armor: 600, ammo: 200 },
    armor_pool: 50,
    medkit_heal: 50,
    max_team: 4,
    max_medkits: 3,
  },
} as const;

type Mode = "ffa" | "vs";
type Team = "A" | "B";
type BuyItem = keyof typeof CONFIG.vs.prices;

function isBuyItem(value: unknown): value is BuyItem {
  return (
    value === "smg" ||
    value === "sniper" ||
    value === "medkit" ||
    value === "armor" ||
    value === "ammo"
  );
}

type WeaponId = keyof typeof CONFIG.weapons;
type WeaponStats = (typeof CONFIG.weapons)[WeaponId];
const WEAPONS: Record<WeaponId, WeaponStats> = CONFIG.weapons;

function isWeaponId(value: unknown): value is WeaponId {
  return value === "pistol" || value === "smg" || value === "sniper";
}

type LootType = "medkit" | "ammo" | "weapon_smg" | "weapon_sniper";
const LOOT_CYCLE: LootType[] = ["medkit", "ammo", "weapon_smg", "weapon_sniper"];

interface LootItem {
  id: string;
  type: LootType;
  position: Vec3;
  active: boolean;
  respawnAt: number | null;
}

/** Four loot points on the floor, 3 m from arena centre (cardinal). */
function lootPoint(index: number): Vec3 {
  const angle = (index * Math.PI) / 2;
  return [3 * Math.sin(angle), 0.2, 3 * Math.cos(angle)];
}

function freshLoot(): LootItem[] {
  return LOOT_CYCLE.map((type, i) => ({
    id: `loot-${i + 1}`,
    type,
    position: lootPoint(i),
    active: true,
    respawnAt: null,
  }));
}

function nextLootType(type: LootType): LootType {
  return LOOT_CYCLE[(LOOT_CYCLE.indexOf(type) + 1) % LOOT_CYCLE.length];
}

/**
 * Eight spawn points on a 6 m circle, y=1.5, facing the centre.
 * Join order fills ring slots opposite-first (SPAWN_ORDER) so the first
 * two players spawn facing each other across the arena — P1 at
 * [0, 1.5, 6], P2 at [0, 1.5, -6] — instead of 45 degrees apart with
 * the opponent marker offscreen. Later joiners fill the remaining
 * cardinal points, then the diagonals.
 */
const SPAWN_ORDER = [0, 4, 2, 6, 1, 5, 3, 7];

function spawnPoint(index: number): Vec3 {
  const slot = SPAWN_ORDER[index % SPAWN_ORDER.length];
  const angle = (slot * Math.PI) / 4;
  // Snap sin/cos epsilon at the cardinal points to an exact 0 so spawns
  // serialise as e.g. [0, 1.5, -6], not [7.3e-16, 1.5, -6].
  const snap = (v: number): number => (Math.abs(v) < 1e-9 ? 0 : v);
  return [snap(6 * Math.sin(angle)), 1.5, snap(6 * Math.cos(angle))];
}

function spawnYaw(index: number): number {
  const [x, , z] = spawnPoint(index);
  return Math.atan2(x, z);
}

/** VS spawn z slots by slot-in-team; A at x=-6 facing +X, B at x=+6 facing -X. */
const VS_SPAWN_Z = [-4.5, -1.5, 1.5, 4.5];

function vsSpawnPoint(team: Team, slotInTeam: number): Vec3 {
  const z = VS_SPAWN_Z[Math.min(Math.max(slotInTeam, 0), VS_SPAWN_Z.length - 1)];
  return [team === "A" ? -6 : 6, 1.5, z];
}

function vsSpawnYaw(team: Team): number {
  // aimFromYaw(yaw) = [-sin(yaw), -cos(yaw)]: A aims +X, B aims -X.
  return team === "A" ? -Math.PI / 2 : Math.PI / 2;
}

/** Forward vector for a yaw (yaw 0 faces -Z, PI faces +Z). */
function aimFromYaw(yaw: number): Vec3 {
  return [-Math.sin(yaw), 0, -Math.cos(yaw)];
}

const COUNTDOWN_MS = 3_000;
const TICK_MS = 100;
const ROOM_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

type Vec3 = [number, number, number];
type Phase = "lobby" | "buy" | "countdown" | "playing" | "ended";

interface Player {
  id: string;
  name: string;
  ready: boolean;
  health: number;
  /** Score is kills (+1 per kill). */
  score: number;
  kills: number;
  deaths: number;
  weapon: WeaponId;
  position: Vec3;
  yaw: number;
  aim: Vec3;
  spawnIndex: number;
  down: boolean;
  connected: boolean;
  /** Rounds left in the magazine (server-authoritative). */
  ammo: number;
  /** Epoch ms when the current reload completes; null when not reloading. */
  reloadEndsAt: number | null;
  lastShotAt: number;
  respawnAt: number | null;
  syncPos: Vec3 | null;
  syncYaw: number | null;
  /** Last accepted pose time (ms) for the anti-teleport speed cap. */
  lastPoseAt?: number | null;
  /** After a server teleport (spawn/respawn/round reset), pose positions
   * are ignored until this time so a stale client pose cannot drag the
   * player back; yaw/aim still update. */
  poseGraceUntil?: number | null;
  connId: string;
  /** VS team; null in FFA. */
  team: Team | null;
  /** VS slot within the team (0-3, lowest free on join/switch); null in FFA. */
  teamSlot: number | null;
  money: number;
  armor: number;
  medkits: number;
  buyDone: boolean;
}

interface RoomState {
  initialized: boolean;
  code: string;
  mode: Mode;
  phase: Phase;
  round: number;
  teamScore: { A: number; B: number };
  buyEndsAt: number | null;
  timeLeftMs: number;
  countdownEndsAt: number | null;
  matchEndsAt: number | null;
  /** Join order; players[0] is the host. Max CONFIG.max_players. */
  players: Player[];
  loot: LootItem[];
  hostYaw: number | null;
  hostPos: Vec3 | null;
  guestYaw: number | null;
  guestPos: Vec3 | null;
  arenaSynced: boolean;
  rematchVotes: Record<string, boolean>;
  lastActivityAt: number;
}

interface Outbound {
  connId: string;
  /** Pre-serialized JSON frame (RPC-serializable). */
  message: string;
}

function out(connId: string, message: Record<string, unknown>): Outbound {
  return { connId, message: JSON.stringify(message) };
}

function freshRoom(code: string, mode: Mode = "ffa"): RoomState {
  return {
    initialized: true,
    code,
    mode,
    phase: "lobby",
    round: 0,
    teamScore: { A: 0, B: 0 },
    buyEndsAt: null,
    timeLeftMs:
      (mode === "vs"
        ? CONFIG.vs.round_duration_sec
        : CONFIG.match_duration_sec) * 1000,
    countdownEndsAt: null,
    matchEndsAt: null,
    players: [],
    loot: [],
    hostYaw: null,
    hostPos: null,
    guestYaw: null,
    guestPos: null,
    arenaSynced: false,
    rematchVotes: {},
    lastActivityAt: Date.now(),
  };
}

function isStaleRoom(room: RoomState): boolean {
  return (
    (room.phase === "lobby" || room.phase === "ended") &&
    Date.now() - (room.lastActivityAt ?? Date.now()) > STALE_ROOM_MS
  );
}

function newPlayer(
  id: string,
  name: string,
  connId: string,
  spawnIndex: number,
): Player {
  return {
    id,
    name,
    ready: false,
    health: CONFIG.max_health,
    score: 0,
    kills: 0,
    deaths: 0,
    weapon: "pistol",
    position: spawnPoint(spawnIndex),
    yaw: spawnYaw(spawnIndex),
    aim: aimFromYaw(spawnYaw(spawnIndex)),
    spawnIndex,
    down: false,
    connected: true,
    ammo: WEAPONS.pistol.mag_size,
    reloadEndsAt: null,
    lastShotAt: Date.now() - 60_000,
    respawnAt: null,
    syncPos: null,
    syncYaw: null,
    lastPoseAt: null,
    poseGraceUntil: null,
    connId,
    team: null,
    teamSlot: null,
    money: 0,
    armor: 0,
    medkits: 0,
    buyDone: false,
  };
}

/**
 * Slot of a player within their VS team (0-based). Persistent per player
 * (assigned lowest-free on join/switch) so existing teammates keep their
 * spawn when someone switches or leaves; falls back to team order for
 * rooms persisted before teamSlot existed.
 */
function slotInTeam(room: RoomState, player: Player): number {
  if (!player.team) return 0;
  if (
    typeof player.teamSlot === "number" &&
    player.teamSlot >= 0 &&
    player.teamSlot < VS_SPAWN_Z.length
  ) {
    return player.teamSlot;
  }
  const idx = room.players
    .filter((p) => p.team === player.team)
    .findIndex((p) => p.id === player.id);
  return idx >= 0 ? idx : 0;
}

/** Lowest unoccupied VS slot in a team (optionally ignoring one player). */
function lowestFreeTeamSlot(
  room: RoomState,
  team: Team,
  excludeId?: string,
): number {
  const used = new Set(
    room.players
      .filter((p) => p.team === team && p.id !== excludeId)
      .map((p) => slotInTeam(room, p)),
  );
  let slot = 0;
  while (used.has(slot) && slot < VS_SPAWN_Z.length - 1) slot++;
  return slot;
}

/** Current spawn point for a player (VS team spawn or FFA ring spawn). */
function spawnPositionFor(room: RoomState | null, p: Player): Vec3 {
  if (room?.mode === "vs" && p.team) {
    return vsSpawnPoint(p.team, slotInTeam(room, p));
  }
  return spawnPoint(p.spawnIndex ?? 0);
}

function spawnYawFor(room: RoomState | null, p: Player): number {
  if (room?.mode === "vs" && p.team) return vsSpawnYaw(p.team);
  return spawnYaw(p.spawnIndex ?? 0);
}

/** Teleport a player to their spawn, facing the arena/opposing team. */
function applySpawn(room: RoomState | null, p: Player): void {
  p.position = spawnPositionFor(room, p);
  p.yaw = spawnYawFor(room, p);
  p.aim = aimFromYaw(p.yaw);
  p.lastPoseAt = Date.now();
  p.poseGraceUntil = Date.now() + POSE_GRACE_MS;
}

/** Grace after a server teleport where pose positions are ignored. */
const POSE_GRACE_MS = 800;

/**
 * Clamp a claimed pose position into the arena: horizontal radius
 * CONFIG.arena_radius_m from centre, eye height 0.8-2.2 m. Spawns (6 m
 * ring / VS x=+-6,z=+-4.5 => r=7.5) and loot (3 m) stay inside.
 */
function clampToArena(pos: Vec3): Vec3 {
  const r = Math.hypot(pos[0], pos[2]);
  const max = CONFIG.arena_radius_m;
  const scale = r > max ? max / r : 1;
  return [
    pos[0] * scale,
    Math.min(2.2, Math.max(0.8, pos[1])),
    pos[2] * scale,
  ];
}

function playerJson(
  p: Player,
  index = -1,
  room: RoomState | null = null,
): Record<string, unknown> {
  const pos: Vec3 = [p.position[0], p.position[1], p.position[2]];
  return {
    id: p.id,
    name: p.name,
    health: p.health,
    hp: p.health,
    score: p.score,
    kills: p.kills ?? 0,
    deaths: p.deaths ?? 0,
    ready: p.ready,
    // players[0] is the host; clients need this to follow host migration.
    is_host: index === 0,
    connected: p.connected,
    pos,
    position: pos,
    yaw: p.yaw,
    aim: p.aim ?? aimFromYaw(p.yaw),
    down: p.down,
    alive: !p.down && p.health > 0,
    weapon: p.weapon ?? "pistol",
    spawn_position: spawnPositionFor(room, p),
    // Yaw facing the arena/opposing team from spawn; clients use it to
    // auto-face the opponent when aligning to the arena transform.
    spawn_yaw: spawnYawFor(room, p),
    // ?? guards rooms persisted before Phase 1 (no ammo fields stored).
    ammo: p.ammo ?? WEAPONS[p.weapon ?? "pistol"].mag_size,
    reloading: p.reloadEndsAt != null && Date.now() < p.reloadEndsAt,
    team: room?.mode === "vs" ? (p.team ?? null) : null,
    money: p.money ?? 0,
    armor: p.armor ?? 0,
    medkits: p.medkits ?? 0,
    buy_done: p.buyDone ?? false,
  };
}

/** Match-start reset: keeps the lobby-selected weapon (FFA). */
function resetForMatch(p: Player, room: RoomState | null = null): void {
  p.health = CONFIG.max_health;
  p.score = 0;
  p.kills = 0;
  p.deaths = 0;
  p.ready = false;
  p.down = false;
  p.respawnAt = null;
  p.buyDone = false;
  p.ammo = WEAPONS[p.weapon].mag_size;
  p.reloadEndsAt = null;
  applySpawn(room, p);
}

/** Rematch reset back to lobby defaults (pistol, full mag). */
function resetForRematch(p: Player, room: RoomState | null = null): void {
  p.weapon = "pistol";
  if (room?.mode === "vs") {
    // Teams stay; economy/armor/medkits reset (team_score/round reset by
    // the caller, which owns the room).
    p.money = 0;
    p.armor = 0;
    p.medkits = 0;
  }
  resetForMatch(p, room);
}

const MAX_COORD_M = 100;
const MAX_MESSAGE_BYTES = 16_384;
const MAX_NAME_CHARS = 24;
/** Rooms idle longer than this (lobby/ended) are treated as abandoned. */
const STALE_ROOM_MS = 6 * 60 * 60 * 1000;

function clampCoord(n: number): number {
  return Math.min(MAX_COORD_M, Math.max(-MAX_COORD_M, n));
}

/**
 * Parses a client [x,y,z]. Returns null for anything non-finite (NaN,
 * Infinity, null, strings) so callers can ignore/reject the message instead
 * of letting NaN into health/state. Finite extremes are clamped: arena
 * space is metres around the origin, so 100 m is generous headroom.
 */
function readVec3(value: unknown): Vec3 | null {
  if (!Array.isArray(value) || value.length < 3) return null;
  const out: Vec3 = [0, 0, 0];
  for (let i = 0; i < 3; i++) {
    const n = value[i];
    if (typeof n !== "number" || !Number.isFinite(n)) return null;
    out[i] = clampCoord(n);
  }
  return out;
}

/** Finite yaw wrapped to [-PI, PI]; non-finite becomes 0. */
function readYaw(value: unknown): number {
  if (typeof value !== "number" || !Number.isFinite(value)) return 0;
  return Math.atan2(Math.sin(value), Math.cos(value));
}

/** Trims, strips control characters, caps length; empty becomes "Player". */
function sanitizeName(value: unknown): string {
  if (typeof value !== "string") return "Player";
  const cleaned = [...value.replace(/[\u0000-\u001F\u007F]/g, "")]
    .slice(0, MAX_NAME_CHARS)
    .join("")
    .trim();
  return cleaned.length > 0 ? cleaned : "Player";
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

/** Vertical offset (m) above target centre that counts as a headshot. */
const HEADSHOT_OFFSET_M = 0.22;

/**
 * Headshot + damage for a shot already confirmed as a hit.
 * Headshot: the ray's closest point to the target centre sits more than
 * 0.22 m above it. Falloff: full damage to the weapon's falloff_start_m,
 * then linear to 60% at its range_m. Mirrors backend/src/hit.rs exactly.
 */
function shotDamage(
  origin: Vec3,
  direction: Vec3,
  targetPos: Vec3,
  weapon: WeaponStats,
): { headshot: boolean; damage: number } {
  const aim = normalize(direction);
  const toTarget = sub(targetPos, origin);
  const distance = length(toTarget);
  const t = dot(toTarget, aim);
  const closestY = origin[1] + aim[1] * t;
  const headshot = closestY - targetPos[1] > HEADSHOT_OFFSET_M;
  const base = headshot ? weapon.headshot_damage : weapon.body_damage;
  // Full damage to falloff_start_m, then linear to 60% at range_m.
  const factor =
    distance <= weapon.falloff_start_m
      ? 1
      : Math.max(
          0.6,
          1 -
            (0.4 * (distance - weapon.falloff_start_m)) /
              (weapon.range_m - weapon.falloff_start_m),
        );
  const damage = Math.min(
    CONFIG.max_allowed_damage,
    Math.max(1, Math.round(base * factor)),
  );
  return { headshot, damage };
}

// ---------------------------------------------------------------------------
// Room — one Durable Object per room code. All game rules live here.
// ---------------------------------------------------------------------------

export class Room extends DurableObject<Env> {
  private state: RoomState | null = null;
  private tickTimer: ReturnType<typeof setInterval> | null = null;
  private countdownTimer: ReturnType<typeof setTimeout> | null = null;
  private reloadTimers = new Map<string, ReturnType<typeof setTimeout>>();
  /** In-memory per-player message timestamps (1 s windows) for spam caps. */
  private poseTimes = new Map<string, number[]>();
  private pickupTimes = new Map<string, number[]>();
  private msgTimes = new Map<string, number[]>();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      this.state = (await ctx.storage.get<RoomState>("room")) ?? null;
      if (this.state) this.normalizeLoadedState();
      // Re-arm reload timers (reloadEndsAt is persisted, so a reload
      // survives hibernation). Loot respawns are timestamps checked on
      // tick, so they need no timer and cannot leak.
      for (const p of this.players()) {
        if (p.reloadEndsAt !== null) this.scheduleReloadTimer(p.id);
      }
      // Recover a live match after eviction/hibernation.
      if (
        this.state?.phase === "buy" ||
        this.state?.phase === "countdown" ||
        this.state?.phase === "playing"
      ) {
        this.scheduleMatch();
      }
    });
  }

  /** Migrates rooms persisted by older builds (host/guest, no weapon/loot). */
  private normalizeLoadedState(): void {
    const room = this.state!;
    room.lastActivityAt ??= Date.now();
    room.loot ??= [];
    // VS fields: rooms persisted before Mode VS are FFA with empty economy.
    room.mode = room.mode === "vs" ? "vs" : "ffa";
    room.teamScore ??= { A: 0, B: 0 };
    room.teamScore.A ??= 0;
    room.teamScore.B ??= 0;
    room.buyEndsAt ??= null;
    room.round ??= 0;
    const legacy = room as unknown as {
      host?: Player | null;
      guest?: Player | null;
    };
    if (!Array.isArray(room.players)) {
      room.players = [legacy.host, legacy.guest].filter(
        (p): p is Player => p != null,
      );
    }
    delete legacy.host;
    delete legacy.guest;
    room.players.forEach((p, i) => {
      p.ammo ??= WEAPONS.pistol.mag_size;
      p.reloadEndsAt ??= null;
      p.weapon = isWeaponId(p.weapon) ? p.weapon : "pistol";
      p.kills ??= 0;
      p.deaths ??= 0;
      p.spawnIndex ??= i;
      p.aim ??= aimFromYaw(p.yaw ?? 0);
      p.syncPos ??= null;
      p.syncYaw ??= null;
      p.team = p.team === "A" || p.team === "B" ? p.team : null;
      p.money ??= 0;
      p.armor ??= 0;
      p.medkits ??= 0;
      p.buyDone ??= false;
    });
    if (room.mode === "vs") {
      // A VS room persisted without teams (should not happen): balance.
      for (const p of room.players) {
        if (!p.team) p.team = this.smallerTeam();
      }
      // Assign persistent slots where missing/duplicated.
      const used: Record<Team, Set<number>> = { A: new Set(), B: new Set() };
      for (const p of room.players) {
        if (
          typeof p.teamSlot !== "number" ||
          p.teamSlot < 0 ||
          p.teamSlot >= VS_SPAWN_Z.length ||
          used[p.team!].has(p.teamSlot)
        ) {
          p.teamSlot = lowestFreeTeamSlot(room, p.team!, p.id);
          // lowestFreeTeamSlot reads other players' slots, which may
          // still be unset; avoid collisions with already-fixed slots.
          while (used[p.team!].has(p.teamSlot)) p.teamSlot++;
        }
        used[p.team!].add(p.teamSlot);
      }
    }
  }

  /** Sliding-window cap: true when this message may proceed. */
  private allowMessage(
    bucket: Map<string, number[]>,
    playerId: string,
    limitPerSec: number,
  ): boolean {
    const now = Date.now();
    const times = (bucket.get(playerId) ?? []).filter((t) => now - t < 1000);
    if (times.length >= limitPerSec) {
      bucket.set(playerId, times);
      return false;
    }
    times.push(now);
    bucket.set(playerId, times);
    return true;
  }

  private async persist(): Promise<void> {
    if (this.state) {
      await this.ctx.storage.put("room", this.state);
    }
  }

  private players(): Player[] {
    return this.state?.players ?? [];
  }

  private slot(id: string): Player | null {
    return this.players().find((p) => p.id === id) ?? null;
  }

  private playersJson(): Record<string, unknown>[] {
    return this.players().map((p, i) => playerJson(p, i, this.state));
  }

  private teamCount(team: Team): number {
    return this.players().filter((p) => p.team === team).length;
  }

  /** Smaller VS team (tie -> A), for auto-balance on join. */
  private smallerTeam(): Team {
    return this.teamCount("B") < this.teamCount("A") ? "B" : "A";
  }

  private teamScoreJson(): { A: number; B: number } {
    const s = this.state?.teamScore ?? { A: 0, B: 0 };
    return { A: s.A ?? 0, B: s.B ?? 0 };
  }

  private broadcast(message: Record<string, unknown>): Outbound[] {
    return this.players().map((p) => out(p.connId, message));
  }

  private sendTo(playerId: string, message: Record<string, unknown>): Outbound[] {
    const p = this.slot(playerId);
    return p ? [out(p.connId, message)] : [];
  }

  private stateMessage(): Record<string, unknown> {
    this.completeDueReloads();
    const room = this.state!;
    const now = Date.now();
    // Derive timers from their end timestamps so state never drifts.
    const timeLeftMs =
      room.phase === "playing" && room.matchEndsAt !== null
        ? Math.max(0, room.matchEndsAt - now)
        : room.timeLeftMs;
    return {
      type: "state",
      mode: room.mode ?? "ffa",
      phase: room.phase,
      round: room.round ?? 0,
      team_score: this.teamScoreJson(),
      buy_time_left_ms:
        room.phase === "buy" && room.buyEndsAt !== null
          ? Math.max(0, room.buyEndsAt - now)
          : 0,
      time_left_ms: timeLeftMs,
      players: this.playersJson(),
      loot:
        room.mode === "vs"
          ? []
          : (room.loot ?? [])
              .filter((l) => l.active)
              .map((l) => ({ id: l.id, type: l.type, position: l.position })),
    };
  }

  /**
   * Refill any magazine whose reload time has elapsed. Returns true when a
   * reload completed, so callers can broadcast the fresh state. Checked on
   * fire/reload/state so completion never depends on the tick alone.
   */
  private completeDueReloads(now = Date.now()): boolean {
    let completed = false;
    for (const p of this.players()) {
      if (p.reloadEndsAt != null && now >= p.reloadEndsAt) {
        p.reloadEndsAt = null;
        p.ammo = WEAPONS[p.weapon].mag_size;
        completed = true;
      }
    }
    return completed;
  }

  /**
   * Timer that broadcasts state the moment a reload completes, even outside
   * the playing tick (reload is allowed any time in the room). The match
   * alarm is left alone: it belongs to countdown/match end. If the object
   * hibernates first, reloadEndsAt is persisted and the constructor re-arms
   * this timer; fire/reload/state also complete due reloads on contact.
   */
  private scheduleReloadTimer(playerId: string): void {
    const existing = this.reloadTimers.get(playerId);
    if (existing !== undefined) clearTimeout(existing);
    const p = this.slot(playerId);
    if (!p || p.reloadEndsAt == null) return;
    const wait = Math.max(0, p.reloadEndsAt - Date.now());
    this.reloadTimers.set(
      playerId,
      setTimeout(() => {
        this.reloadTimers.delete(playerId);
        void this.onReloadTimer(playerId);
      }, wait),
    );
  }

  private async onReloadTimer(playerId: string): Promise<void> {
    const p = this.slot(playerId);
    if (!p || p.reloadEndsAt == null) return; // reset/respawn cancelled it
    if (Date.now() < p.reloadEndsAt) {
      this.scheduleReloadTimer(playerId); // a newer reload superseded this one
      return;
    }
    if (this.completeDueReloads()) {
      await this.persist();
      await this.deliverMessages(this.broadcast(this.stateMessage()));
    }
  }

  private clearAllTimers(): void {
    this.stopTimers();
    for (const t of this.reloadTimers.values()) clearTimeout(t);
    this.reloadTimers.clear();
    this.poseTimes.clear();
    this.pickupTimes.clear();
    this.msgTimes.clear();
  }

  /** Claim this object as a fresh room. Returns null on code collision. */
  async claimRoom(
    code: string,
    connId: string,
    name: string,
    mode: Mode = "ffa",
  ): Promise<Outbound[] | null> {
    // Code collision with a live room: caller retries another code. A room
    // abandoned in lobby/ended for hours is reclaimed instead of leaking
    // its storage (and the code) forever.
    if (this.state?.initialized && !isStaleRoom(this.state)) return null;
    if (this.state?.initialized) {
      this.clearAllTimers();
      await this.ctx.storage.deleteAlarm();
    }
    this.state = freshRoom(code, mode);
    const host = newPlayer("P1", name, connId, 0);
    host.team = mode === "vs" ? "A" : null;
    host.teamSlot = mode === "vs" ? 0 : null;
    this.state.players = [host];
    applySpawn(this.state, host);
    await this.persist();
    return [
      out(connId, {
          type: "room_created",
          room: code,
          mode,
          team: host.team,
          player_id: "P1",
          spawn_position: spawnPositionFor(this.state, host),
          spawn_yaw: spawnYawFor(this.state, host),
          config: CONFIG,
          players: this.playersJson(),
        }),
    ];
  }

  async joinRoom(
    code: string,
    connId: string,
    name: string,
  ): Promise<{ ok: boolean; errorCode?: string; playerId?: string; outbound: Outbound[] }> {
    if (this.state?.initialized && isStaleRoom(this.state)) {
      this.clearAllTimers();
      this.state = null;
      await this.ctx.storage.deleteAlarm();
      await this.ctx.storage.deleteAll();
    }
    if (!this.state?.initialized) {
      return {
        ok: false,
        errorCode: "room_not_found",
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
    // Joining a live match is refused (in_progress), even with free slots:
    // spawns/loot/standings are fixed at match start. Lobby and ended
    // (pre-rematch) rooms accept joiners up to the 8-player cap.
    if (
      room.phase === "buy" ||
      room.phase === "countdown" ||
      room.phase === "playing"
    ) {
      return {
        ok: false,
        errorCode: "in_progress",
        outbound: [
          out(connId, {
              type: "error",
              code: "in_progress",
              message: "That match is already in progress.",
            }),
        ],
      };
    }
    if (room.players.length >= CONFIG.max_players) {
      return {
        ok: false,
        errorCode: "room_full",
        outbound: [
          out(connId, {
              type: "error",
              code: "room_full",
              message: "That room already has eight players.",
            }),
        ],
      };
    }
    // Lowest free slot number determines id and spawn point.
    const used = new Set(room.players.map((p) => p.spawnIndex));
    let spawnIndex = 0;
    while (used.has(spawnIndex)) spawnIndex++;
    const playerId = `P${spawnIndex + 1}`;
    const joiner = newPlayer(playerId, name, connId, spawnIndex);
    // VS: auto-balance to the smaller team (tie -> A), max 4 per team.
    // The 8-player room cap above already bounds this: the smaller team
    // can hold at most 3 when total < 8... except a switched 4/2 room,
    // where the smaller team (2) still has room.
    joiner.team = room.mode === "vs" ? this.smallerTeam() : null;
    joiner.teamSlot = joiner.team
      ? lowestFreeTeamSlot(room, joiner.team)
      : null;
    const existing = [...room.players];
    room.players.push(joiner);
    applySpawn(room, joiner);
    room.lastActivityAt = Date.now();
    await this.persist();
    const outbound: Outbound[] = [
      ...existing.map((p) =>
        out(p.connId, {
          type: "player_joined",
          player_id: playerId,
          name,
          team: joiner.team,
        }),
      ),
      out(connId, {
          type: "joined",
          room: code,
          mode: room.mode ?? "ffa",
          team: joiner.team,
          player_id: playerId,
          role: spawnIndex === 0 ? "host" : "guest",
          spawn_position: spawnPositionFor(room, joiner),
          spawn_yaw: spawnYawFor(room, joiner),
          config: CONFIG,
          players: this.playersJson(),
        }),
      ...this.broadcast(this.stateMessage()),
    ];
    return { ok: true, playerId, outbound };
  }

  async leaveRoom(playerId: string): Promise<Outbound[]> {
    const room = this.state;
    if (!room?.initialized) return [];
    room.players = room.players.filter((p) => p.id !== playerId);
    delete room.rematchVotes[playerId];

    if (room.players.length === 0) {
      this.clearAllTimers();
      this.state = null;
      await this.ctx.storage.deleteAlarm();
      await this.ctx.storage.deleteAll();
      return [];
    }

    const wasLive =
      room.phase === "buy" ||
      room.phase === "playing" ||
      room.phase === "countdown";
    let outbound = this.broadcast({
      type: "player_left",
      player_id: playerId,
    });
    if (room.mode === "vs" && wasLive) {
      const countA = this.teamCount("A");
      const countB = this.teamCount("B");
      if (countA === 0 || countB === 0) {
        // A team emptied mid-match: the other team wins immediately.
        outbound = outbound.concat(
          this.finishVsMatch(countA === 0 ? "B" : "A", "opponent_left"),
        );
        await this.persist();
        return outbound;
      }
      if (room.phase === "playing") {
        // Remaining teammates may all be down: that is a round wipe.
        const aliveA = room.players.some(
          (p) => p.team === "A" && !p.down && p.health > 0,
        );
        const aliveB = room.players.some(
          (p) => p.team === "B" && !p.down && p.health > 0,
        );
        if (!aliveA || !aliveB) {
          outbound = outbound.concat(
            await this.endRound(aliveA ? "A" : "B", "opponent_left"),
          );
          await this.persist();
          return outbound;
        }
      }
      outbound = outbound.concat(this.broadcast(this.stateMessage()));
      if (
        room.phase === "buy" &&
        room.players.every((p) => !p.connected || p.buyDone)
      ) {
        // The leaver was the only one still shopping.
        outbound = outbound.concat(await this.beginVsCountdown());
      }
    } else if (wasLive && room.players.length === 1) {
      // FFA continues while at least two players remain; the last player
      // standing wins when everyone else leaves.
      outbound = outbound.concat(
        this.finishMatch(room.players[0].id, "opponent_left"),
      );
    } else {
      outbound = outbound.concat(this.broadcast(this.stateMessage()));
      // A departure can leave everyone remaining ready.
      outbound = outbound.concat(await this.maybeAutoStart());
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
    // Spam caps (excess dropped silently): pose ~30/s, pickup 5/s,
    // everything else 20/s per player. Legit clients pose at 10-20 Hz and
    // fire at most every weapon cooldown, so this only bites abusive
    // clients. Note the inbound message already counted against quota;
    // this bounds DO work and broadcast amplification per message.
    if (msg.type === "pose") {
      if (!this.allowMessage(this.poseTimes, playerId, 30)) return [];
    } else if (msg.type === "pickup") {
      if (!this.allowMessage(this.pickupTimes, playerId, 5)) {
        return this.sendTo(playerId, {
          type: "pickup_result",
          ok: false,
          loot_id: typeof msg.loot_id === "string" ? msg.loot_id : null,
          reason: "rate_limited",
        });
      }
    } else if (!this.allowMessage(this.msgTimes, playerId, 20)) {
      return [];
    }
    room.lastActivityAt = Date.now();
    switch (msg.type) {
      case "ready":
        return this.handleReady(playerId, msg.value === true);
      case "sync_arena":
        return this.handleSyncArena(playerId, msg);
      case "start_match":
        return this.handleStartMatch(playerId);
      case "pose":
        this.handlePose(playerId, msg);
        return [];
      case "fire":
        return this.handleFire(playerId, msg);
      case "reload":
        return this.handleReload(playerId);
      case "select_weapon":
        return this.handleSelectWeapon(playerId, msg);
      case "pickup":
        return this.handlePickup(playerId, msg);
      case "switch_team":
        return this.handleSwitchTeam(playerId, msg);
      case "buy":
        return this.handleBuy(playerId, msg);
      case "buy_done":
        return this.handleBuyDone(playerId);
      case "use_medkit":
        return this.handleUseMedkit(playerId);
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
    let outbound = this.broadcast({
      type: "ready_state",
      player_id: playerId,
      ready,
    }).concat(this.broadcast(this.stateMessage()));
    outbound = outbound.concat(await this.maybeAutoStart());
    return outbound;
  }

  private async handleSyncArena(
    playerId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    const pos = readVec3(msg.pos);
    if (pos === null) return []; // non-finite pose: ignore, keep last good
    const yaw = readYaw(msg.yaw);
    const slot = this.slot(playerId);
    if (slot) {
      slot.syncPos = pos;
      slot.syncYaw = yaw;
    }
    // Legacy host/guest sync gate: host is the first player, guest the
    // second. Later joiners sync for their own alignment but do not gate
    // the start (their poses still arrive via pose/state).
    const [host, guest] = room.players;
    if (host && playerId === host.id) {
      room.hostYaw = yaw;
      room.hostPos = pos;
    } else if (guest && playerId === guest.id) {
      room.guestYaw = yaw;
      room.guestPos = pos;
    }
    await this.persist();
    // Broadcast on EVERY sync once both host+guest poses are present,
    // not just the first: a bad first sync (e.g. iPad heading glitch)
    // must be correctable by syncing again, including mid-match.
    if (
      room.hostYaw !== null &&
      room.hostPos !== null &&
      room.guestYaw !== null &&
      room.guestPos !== null
    ) {
      room.arenaSynced = true;
      await this.persist();
      let outbound = this.broadcast({
        type: "arena_sync",
        host_yaw: room.hostYaw,
        host_pos: room.hostPos,
        guest_yaw: room.guestYaw,
        guest_pos: room.guestPos,
        players: room.players
          .filter((p) => p.syncPos !== null)
          .map((p) => ({ id: p.id, pos: p.syncPos, yaw: p.syncYaw })),
      });
      outbound = outbound.concat(await this.maybeAutoStart());
      return outbound;
    }
    return [];
  }

  /** Auto-start: lobby, at least 2 players, everyone ready, arena synced. */
  private async maybeAutoStart(): Promise<Outbound[]> {
    const room = this.state!;
    if (
      room.phase !== "lobby" ||
      room.players.length < 2 ||
      !room.arenaSynced ||
      !room.players.every((p) => p.ready)
    ) {
      return [];
    }
    // VS also needs at least one player per team.
    if (
      room.mode === "vs" &&
      (this.teamCount("A") === 0 || this.teamCount("B") === 0)
    ) {
      return [];
    }
    return this.startMatch();
  }

  private async handleStartMatch(playerId: string): Promise<Outbound[]> {
    const room = this.state!;
    if (
      room.phase === "buy" ||
      room.phase === "countdown" ||
      room.phase === "playing"
    ) {
      return []; // already starting/started (e.g. auto-start beat the tap)
    }
    if (room.players.length < 2) {
      return this.sendTo(playerId, {
        type: "error",
        code: "not_enough_players",
        message: "Two players are required to start.",
      });
    }
    if (
      room.mode === "vs" &&
      (this.teamCount("A") === 0 || this.teamCount("B") === 0)
    ) {
      return this.sendTo(playerId, {
        type: "error",
        code: "team_empty",
        message: "Each team needs at least one player to start.",
      });
    }
    // The host may force-start with >=2 players even if not everyone is
    // ready; anyone else must wait for the all-ready auto-start.
    const isHost = room.players[0]?.id === playerId;
    if (!isHost && !room.players.every((p) => p.ready)) {
      return this.sendTo(playerId, {
        type: "error",
        code: "not_host",
        message: "Only the host can start before everyone is ready.",
      });
    }
    if (!room.arenaSynced) {
      return this.broadcast({
        type: "error",
        code: "arena_not_synced",
        message: "Both players must sync the arena first.",
      });
    }
    return this.startMatch();
  }

  private async startMatch(): Promise<Outbound[]> {
    const room = this.state!;
    if (room.mode === "vs") return this.startVsMatch();
    for (const p of room.players) resetForMatch(p, room);
    room.loot = freshLoot();
    room.phase = "countdown";
    room.round += 1;
    room.buyEndsAt = null;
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
      mode: "ffa",
      starts_in_ms: COUNTDOWN_MS,
      round: room.round,
      team_score: this.teamScoreJson(),
      config: CONFIG,
    }).concat(this.broadcast(this.stateMessage()));
  }

  /** VS match start: economy reset, straight into the round-1 buy phase. */
  private async startVsMatch(): Promise<Outbound[]> {
    const room = this.state!;
    room.teamScore = { A: 0, B: 0 };
    room.round = 1;
    room.loot = [];
    room.rematchVotes = {};
    for (const p of room.players) {
      p.weapon = "pistol";
      p.money = CONFIG.vs.start_money;
      p.armor = 0;
      p.medkits = 0;
      resetForMatch(p, room); // hp/score/kills/deaths/buyDone/spawn/ammo
    }
    return this.enterBuyPhase();
  }

  /**
   * Enter (or re-enter, between rounds) the VS buy phase. Caller has
   * already reset players for the round; this arms timers and broadcasts
   * buy_phase + state. No match_start until the countdown begins.
   */
  private async enterBuyPhase(): Promise<Outbound[]> {
    const room = this.state!;
    room.phase = "buy";
    room.buyEndsAt = Date.now() + CONFIG.vs.buy_ms;
    room.countdownEndsAt = null;
    room.matchEndsAt = null;
    room.timeLeftMs = CONFIG.vs.round_duration_sec * 1000;
    await this.persist();
    await this.ctx.storage.setAlarm(room.buyEndsAt);
    this.scheduleMatch();
    return this.broadcast({
      type: "buy_phase",
      mode: "vs",
      round: room.round,
      ends_in_ms: CONFIG.vs.buy_ms,
      team_score: this.teamScoreJson(),
    }).concat(this.broadcast(this.stateMessage()));
  }

  /** Buy phase over (all buy_done or timer): 3 s countdown, then playing. */
  private async beginVsCountdown(): Promise<Outbound[]> {
    const room = this.state!;
    if (room.phase !== "buy") return [];
    room.phase = "countdown";
    room.buyEndsAt = null;
    room.timeLeftMs = CONFIG.vs.round_duration_sec * 1000;
    const now = Date.now();
    room.countdownEndsAt = now + COUNTDOWN_MS;
    room.matchEndsAt = room.countdownEndsAt + room.timeLeftMs;
    await this.persist();
    await this.ctx.storage.setAlarm(room.countdownEndsAt);
    this.scheduleMatch();
    return this.broadcast({
      type: "match_start",
      mode: "vs",
      starts_in_ms: COUNTDOWN_MS,
      round: room.round,
      team_score: this.teamScoreJson(),
      config: CONFIG,
    }).concat(this.broadcast(this.stateMessage()));
  }

  private async handleSwitchTeam(
    playerId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    const fail = (code: string, message: string): Outbound[] =>
      this.sendTo(playerId, { type: "error", code, message });
    if (msg.team !== "A" && msg.team !== "B") {
      return fail("invalid_team", 'Team must be "A" or "B".');
    }
    const target = msg.team as Team;
    if (room.mode !== "vs" || room.phase !== "lobby") {
      return fail("team_locked", "Teams can only be changed in the lobby.");
    }
    const slot = this.slot(playerId);
    if (!slot) return [];
    if (slot.team === target) {
      return this.broadcast(this.stateMessage());
    }
    if (this.teamCount(target) >= CONFIG.vs.max_team) {
      return fail("team_full", "That team already has four players.");
    }
    slot.teamSlot = lowestFreeTeamSlot(room, target, slot.id);
    slot.team = target;
    // Only the switcher moves: teammates keep their persistent slots.
    applySpawn(room, slot);
    await this.persist();
    return this.broadcast(this.stateMessage());
  }

  private async handleBuy(
    playerId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    const slot = this.slot(playerId);
    if (!slot) return [];
    const item = isBuyItem(msg.item) ? msg.item : null;
    const result = (ok: boolean, reason?: string): Outbound[] =>
      this.sendTo(playerId, {
        type: "buy_result",
        ok,
        item: item ?? (typeof msg.item === "string" ? msg.item : null),
        ...(reason ? { reason } : {}),
        money: slot.money ?? 0,
        weapon: slot.weapon,
        armor: slot.armor ?? 0,
        medkits: slot.medkits ?? 0,
        ammo: slot.ammo ?? WEAPONS[slot.weapon].mag_size,
      });
    if (item === null) return result(false, "invalid_item");
    if (room.mode !== "vs" || room.phase !== "buy") {
      return result(false, "not_buy_phase");
    }
    if (slot.down || slot.health <= 0) return result(false, "player_down");
    if (item === "medkit" && (slot.medkits ?? 0) >= CONFIG.vs.max_medkits) {
      return result(false, "medkit_full");
    }
    if (item === "armor" && (slot.armor ?? 0) >= CONFIG.vs.armor_pool) {
      return result(false, "armor_full");
    }
    if (
      item === "ammo" &&
      (slot.ammo ?? WEAPONS[slot.weapon].mag_size) >=
        WEAPONS[slot.weapon].mag_size
    ) {
      return result(false, "ammo_full");
    }
    const price = CONFIG.vs.prices[item];
    if ((slot.money ?? 0) < price) {
      return result(false, "insufficient_funds");
    }
    slot.money -= price;
    if (item === "smg" || item === "sniper") {
      slot.weapon = item;
      slot.ammo = WEAPONS[item].mag_size;
      slot.reloadEndsAt = null;
    } else if (item === "medkit") {
      slot.medkits = (slot.medkits ?? 0) + 1;
    } else if (item === "armor") {
      slot.armor = CONFIG.vs.armor_pool;
    } else {
      slot.ammo = WEAPONS[slot.weapon].mag_size;
      slot.reloadEndsAt = null;
    }
    await this.persist();
    return result(true).concat(this.broadcast(this.stateMessage()));
  }

  private async handleBuyDone(playerId: string): Promise<Outbound[]> {
    const room = this.state!;
    if (room.mode !== "vs" || room.phase !== "buy") return [];
    const slot = this.slot(playerId);
    if (!slot) return [];
    slot.buyDone = true;
    await this.persist();
    let outbound = this.broadcast(this.stateMessage());
    if (room.players.every((p) => !p.connected || p.buyDone)) {
      outbound = outbound.concat(await this.beginVsCountdown());
    }
    return outbound;
  }

  private async handleUseMedkit(playerId: string): Promise<Outbound[]> {
    const room = this.state!;
    const slot = this.slot(playerId);
    if (!slot) return [];
    const result = (ok: boolean, reason?: string): Outbound[] =>
      this.sendTo(playerId, {
        type: "medkit_result",
        ok,
        ...(reason ? { reason } : {}),
        hp: slot.health,
        medkits: slot.medkits ?? 0,
      });
    if (
      room.mode !== "vs" ||
      (room.phase !== "playing" && room.phase !== "buy")
    ) {
      return result(false, "not_live");
    }
    if (slot.down || slot.health <= 0) return result(false, "player_down");
    if ((slot.medkits ?? 0) <= 0) return result(false, "no_medkit");
    if (slot.health >= CONFIG.max_health) return result(false, "full_hp");
    slot.medkits -= 1;
    slot.health = Math.min(
      CONFIG.max_health,
      slot.health + CONFIG.vs.medkit_heal,
    );
    await this.persist();
    return result(true).concat(this.broadcast(this.stateMessage()));
  }

  private handlePose(playerId: string, msg: Record<string, unknown>): void {
    const slot = this.slot(playerId);
    if (!slot) return;
    const pos = readVec3(msg.pos);
    if (pos === null) return; // non-finite pose: ignore, keep last good
    const now = Date.now();
    // Movement validation (joystick running): clamp into the arena, then
    // cap the step by elapsed time so a pose claim cannot teleport.
    // Legit clients run at 3.2 m/s and pose at ~10 Hz (0.32 m steps);
    // the cap is 4 m/s + 0.15 m slack per pose for jitter, with the
    // elapsed-time credit capped at 0.2 s so idling cannot bank a
    // teleport.
    const desired = clampToArena(pos);
    if (now < (slot.poseGraceUntil ?? 0)) {
      // Just teleported by the server (spawn/respawn/round): keep the
      // spawn position until the client adopts it from state.
    } else {
      const dtSec = Math.min(
        0.2,
        Math.max(0, (now - (slot.lastPoseAt ?? now)) / 1000),
      );
      const maxStep = CONFIG.max_move_speed_mps * dtSec + 0.15;
      const dx = desired[0] - slot.position[0];
      const dz = desired[2] - slot.position[2];
      const step = Math.hypot(dx, dz);
      if (step <= maxStep) {
        slot.position = desired;
      } else {
        const k = maxStep / step;
        slot.position = clampToArena([
          slot.position[0] + dx * k,
          desired[1],
          slot.position[2] + dz * k,
        ]);
      }
    }
    slot.lastPoseAt = now;
    slot.yaw = readYaw(msg.yaw);
    const aim = readVec3(msg.aim ?? msg.direction);
    slot.aim = aim !== null ? normalize(aim) : aimFromYaw(slot.yaw);
    // Not persisted: pose arrives ~10-20x/s and the match tick keeps this
    // object awake while playing.
  }

  private async handleSelectWeapon(
    playerId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    if (room.mode === "vs") {
      // VS loadout comes from the buy phase, never lobby selection.
      return this.sendTo(playerId, {
        type: "error",
        code: "weapon_locked",
        message: "In VS mode weapons are bought during the buy phase.",
      });
    }
    if (!isWeaponId(msg.weapon)) {
      return this.sendTo(playerId, {
        type: "error",
        code: "invalid_weapon",
        message: "Unknown weapon.",
      });
    }
    if (room.phase === "countdown" || room.phase === "playing") {
      return this.sendTo(playerId, {
        type: "error",
        code: "weapon_locked",
        message: "Weapons can only be changed in the lobby (or via loot).",
      });
    }
    const slot = this.slot(playerId);
    if (!slot) return [];
    slot.weapon = msg.weapon;
    slot.ammo = WEAPONS[msg.weapon].mag_size;
    slot.reloadEndsAt = null;
    await this.persist();
    return this.broadcast(this.stateMessage());
  }

  /**
   * Start a reload. Allowed any time the player is in the room (lobby too)
   * when the magazine is not full and no reload is already running; other
   * cases are a silent no-op. On start, an immediate `state` broadcast shows
   * reloading:true; completion broadcasts `state` again with ammo refilled
   * (see scheduleReloadTimer / completeDueReloads). Clients animate from
   * those two state messages — there is no separate reload_state message.
   * Duration/magazine come from the player's active weapon.
   */
  private async handleReload(playerId: string): Promise<Outbound[]> {
    const p = this.slot(playerId);
    if (!p) return [];
    const weapon = WEAPONS[p.weapon];
    const completed = this.completeDueReloads();
    if (p.reloadEndsAt != null || (p.ammo ?? weapon.mag_size) >= weapon.mag_size) {
      if (!completed) return [];
      await this.persist();
      return this.broadcast(this.stateMessage());
    }
    p.reloadEndsAt = Date.now() + weapon.reload_ms;
    this.scheduleReloadTimer(playerId);
    await this.persist();
    return this.broadcast(this.stateMessage());
  }

  private async handleFire(
    shooterId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    // shooter/shooter_ammo identify whose magazine the HUD should show;
    // read at reject time so an accepted-but-missed shot reports the
    // post-spend count and an unspent rejection the unchanged count.
    const reject = (reason: string): Outbound[] => {
      const s = this.slot(shooterId);
      return this.sendTo(shooterId, {
        type: "hit_rejected",
        reason,
        shooter: shooterId,
        shooter_ammo: s?.ammo ?? WEAPONS[s?.weapon ?? "pistol"].mag_size,
      });
    };

    if (room.phase !== "playing") return reject("match_not_live");

    const shooter = this.slot(shooterId);
    if (!shooter || shooter.down || shooter.health <= 0) {
      return reject("shooter_down");
    }

    // Non-finite origin/direction (NaN/Infinity/null) can never hit and
    // must not reach the damage math. Rejected as a miss, spending no
    // ammo and starting no cooldown.
    const rawOrigin = readVec3(msg.origin);
    const direction = readVec3(msg.direction);
    if (rawOrigin === null || direction === null) return reject("miss");
    // Anti-teleport clamp: a shot origin far from the shooter's last pose
    // is pulled back to that pose instead of trusting the claim.
    const origin =
      length(sub(rawOrigin, shooter.position)) > 3
        ? shooter.position
        : rawOrigin;

    // A reload that elapsed since the last tick completes before the shot
    // is judged; the fresh state rides along ahead of the shot result.
    const now = Date.now();
    const prefix = this.completeDueReloads(now)
      ? this.broadcast(this.stateMessage())
      : [];

    const weapon = WEAPONS[shooter.weapon];
    // Magazine state outranks cooldown: an empty/reloading gun reports why
    // it cannot fire even inside the cooldown window.
    if (shooter.reloadEndsAt != null) {
      await this.persist();
      return prefix.concat(reject("reloading"));
    }
    shooter.ammo ??= weapon.mag_size;
    if (shooter.ammo <= 0) {
      await this.persist();
      return prefix.concat(reject("empty"));
    }

    if (now - shooter.lastShotAt < weapon.cooldown_ms) {
      await this.persist();
      return prefix.concat(reject("cooldown"));
    }
    shooter.lastShotAt = now;

    const isVs = room.mode === "vs";
    // Opponents gate the shot (no_opponent / target_down). The shot
    // itself is judged against the nearest living player in the cone,
    // teammates included (see below). FFA: every other player counts.
    const opponents = room.players.filter(
      (p) => p.id !== shooterId && (!isVs || p.team !== shooter.team),
    );
    if (opponents.length === 0) {
      await this.persist();
      return prefix.concat(reject("no_opponent"));
    }
    const aliveOpponents = opponents.filter((p) => !p.down && p.health > 0);
    if (aliveOpponents.length === 0) {
      await this.persist();
      return prefix.concat(reject("target_down"));
    }

    // Accepted shot: hit or miss, one round is spent.
    shooter.ammo -= 1;

    const nearestHit = (candidates: Player[]): Player | null => {
      let best: Player | null = null;
      let bestDistance = Infinity;
      for (const candidate of candidates) {
        const hit = rayHitsSphere(
          origin,
          direction,
          candidate.position,
          CONFIG.player_marker_radius_m,
          weapon.range_m,
          CONFIG.hit_angular_tolerance_rad,
        );
        if (!hit) continue;
        const distance = length(sub(candidate.position, origin));
        if (distance < bestDistance) {
          best = candidate;
          bestDistance = distance;
        }
      }
      return best;
    };

    // The nearest living player inside tolerance+radius decides the
    // shot (virtual markers only). VS: a teammate nearest in the cone
    // blocks it — friendly_fire, ammo spent and cooldown applies (both
    // already recorded), no damage to anyone, even with an enemy
    // directly behind them. FFA: the nearest opponent is hit and
    // anyone farther along the same ray is untouched.
    const candidates = isVs
      ? room.players.filter(
          (p) => p.id !== shooterId && !p.down && p.health > 0,
        )
      : aliveOpponents;
    const target = nearestHit(candidates);
    if (target === null) {
      await this.persist();
      return prefix.concat(reject("miss"));
    }
    if (isVs && target.team === shooter.team) {
      await this.persist();
      return prefix.concat(reject("friendly_fire"));
    }

    const { headshot, damage } = shotDamage(origin, direction, target.position, weapon);
    // Armor absorbs first (VS; FFA armor is always 0).
    const armorDamage = Math.min(target.armor ?? 0, damage);
    const hpDamage = damage - armorDamage;
    target.armor = (target.armor ?? 0) - armorDamage;
    target.health = Math.max(0, target.health - hpDamage);
    const killed = target.health <= 0;
    if (killed) {
      shooter.kills += 1;
      shooter.score = shooter.kills;
      target.deaths += 1;
      target.down = true;
      if (isVs) {
        // No respawn in VS: down stays down until the next round, and
        // the dead player's weapon/armor are lost then (round reset).
        target.respawnAt = null;
        shooter.money = (shooter.money ?? 0) + CONFIG.vs.kill_reward;
      } else {
        target.respawnAt = now + CONFIG.respawn_delay_ms;
      }
    }

    let outbound = prefix.concat(
      this.broadcast({
        type: "hit_confirmed",
        shooter: shooterId,
        shooter_ammo: shooter.ammo,
        target: target.id,
        target_id: target.id,
        damage,
        armor_damage: armorDamage,
        hp_damage: hpDamage,
        target_armor: target.armor,
        headshot,
        killed,
        target_health: target.health,
      }),
    );
    if (
      isVs &&
      killed &&
      shooter.team &&
      !room.players.some(
        (p) => p.team !== shooter.team && !p.down && p.health > 0,
      )
    ) {
      // Team wipe: round ends right after the killing hit is broadcast.
      outbound = outbound.concat(
        await this.endRound(shooter.team, "team_wipe"),
      );
    }
    await this.persist();
    return outbound;
  }

  private async handlePickup(
    playerId: string,
    msg: Record<string, unknown>,
  ): Promise<Outbound[]> {
    const room = this.state!;
    const lootId = typeof msg.loot_id === "string" ? msg.loot_id : null;
    const fail = (reason: string): Outbound[] =>
      this.sendTo(playerId, {
        type: "pickup_result",
        ok: false,
        loot_id: lootId,
        reason,
      });

    if (room.mode === "vs") return fail("no_loot"); // VS has no loot
    if (room.phase !== "playing") return fail("match_not_live");
    const player = this.slot(playerId);
    if (!player || player.down || player.health <= 0) return fail("player_down");
    const loot = (room.loot ?? []).find((l) => l.id === lootId && l.active);
    if (!loot) return fail("loot_not_found");

    const dx = loot.position[0] - player.position[0];
    const dz = loot.position[2] - player.position[2];
    if (Math.hypot(dx, dz) > CONFIG.loot.pickup_range_m) return fail("too_far");

    // Aim check is deliberately loose (0.35 rad): the player points the
    // phone down at the loot. Aim comes from the last pose.
    const toLoot = sub(loot.position, player.position);
    const toLootLen = length(toLoot);
    if (toLootLen > 0.01) {
      const cosAngle = Math.min(
        1,
        Math.max(-1, dot(normalize(player.aim), normalize(toLoot))),
      );
      if (Math.acos(cosAngle) > CONFIG.loot.pickup_angle_rad) {
        return fail("not_aiming");
      }
    }

    if (loot.type === "medkit" && player.health >= CONFIG.max_health) {
      return fail("full_hp"); // loot stays for someone who needs it
    }

    const effect = loot.type;
    if (effect === "medkit") {
      player.health = Math.min(
        CONFIG.max_health,
        player.health + CONFIG.loot.medkit_heal,
      );
    } else if (effect === "ammo") {
      player.ammo = WEAPONS[player.weapon].mag_size;
      player.reloadEndsAt = null;
    } else {
      player.weapon = effect === "weapon_smg" ? "smg" : "sniper";
      player.ammo = WEAPONS[player.weapon].mag_size;
      player.reloadEndsAt = null;
    }
    loot.active = false;
    loot.respawnAt = Date.now() + CONFIG.loot.respawn_ms;
    loot.type = nextLootType(loot.type);
    await this.persist();
    return this.sendTo(playerId, {
      type: "pickup_result",
      ok: true,
      loot_id: loot.id,
      effect,
      hp: player.health,
      weapon: player.weapon,
      ammo: player.ammo,
    }).concat(this.broadcast(this.stateMessage()));
  }

  private async handleRematch(playerId: string): Promise<Outbound[]> {
    const room = this.state!;
    room.rematchVotes[playerId] = true;
    let outbound = this.broadcast({
      type: "rematch_state",
      votes: { ...room.rematchVotes },
    });
    const count = room.players.length;
    const allVoted =
      count >= 2 &&
      room.players.every((p) => room.rematchVotes[p.id] === true);
    if (allVoted) {
      this.stopTimers();
      void this.ctx.storage.deleteAlarm();
      room.phase = "lobby";
      room.rematchVotes = {};
      room.arenaSynced = false;
      room.hostYaw = null;
      room.guestYaw = null;
      room.hostPos = null;
      room.guestPos = null;
      room.countdownEndsAt = null;
      room.matchEndsAt = null;
      room.buyEndsAt = null;
      room.loot = [];
      if (room.mode === "vs") {
        // Teams stay; score/economy reset (per-player in resetForRematch).
        room.teamScore = { A: 0, B: 0 };
        room.round = 0;
        room.timeLeftMs = CONFIG.vs.round_duration_sec * 1000;
      } else {
        room.timeLeftMs = CONFIG.match_duration_sec * 1000;
      }
      for (const p of room.players) resetForRematch(p, room);
      outbound = outbound
        .concat(this.broadcast({ type: "rematch_state", votes: {}, reset: true }))
        .concat(this.broadcast(this.stateMessage()));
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
    } else if (room.phase === "playing" || room.phase === "buy") {
      // Buy phase also ticks at 10 Hz (buy_time_left_ms) and the tick
      // fires the countdown when the buy timer expires.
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
    await this.deliverMessages(this.broadcast(this.stateMessage()));
  }

  private startTick(): void {
    if (this.tickTimer !== null) return;
    this.tickTimer = setInterval(() => {
      void this.tick();
    }, TICK_MS);
  }

  /** Spawn point farthest from living opponents (tie: lowest index). */
  private respawnSpawnIndex(player: Player): number {
    const living = this.players().filter(
      (p) => p.id !== player.id && !p.down && p.health > 0,
    );
    if (living.length === 0) return player.spawnIndex;
    let best = player.spawnIndex;
    let bestScore = -Infinity;
    for (let i = 0; i < CONFIG.max_players; i++) {
      const point = spawnPoint(i);
      const nearest = Math.min(
        ...living.map((p) => length(sub(point, p.position))),
      );
      if (nearest > bestScore) {
        bestScore = nearest;
        best = i;
      }
    }
    return best;
  }

  private async tick(): Promise<void> {
    const room = this.state;
    if (room?.phase === "countdown") {
      // Buy-phase tick idles through the countdown (the countdown timer
      // owns the transition); stopping timers here would cancel it.
      return;
    }
    if (!room || (room.phase !== "playing" && room.phase !== "buy")) {
      this.stopTimers();
      return;
    }
    const now = Date.now();
    if (room.phase === "buy") {
      if (room.buyEndsAt !== null && now >= room.buyEndsAt) {
        const outbound = await this.beginVsCountdown();
        await this.deliverMessages(outbound);
        return;
      }
      if (this.completeDueReloads(now)) await this.persist();
      await this.deliverMessages(this.broadcast(this.stateMessage()));
      return;
    }
    let changed = this.completeDueReloads(now);
    for (const p of room.players) {
      if (p.down && p.respawnAt !== null && now >= p.respawnAt) {
        p.health = CONFIG.max_health;
        p.down = false;
        p.respawnAt = null;
        p.ammo = WEAPONS[p.weapon].mag_size;
        p.reloadEndsAt = null;
        p.spawnIndex = this.respawnSpawnIndex(p);
        p.position = spawnPoint(p.spawnIndex);
        p.yaw = spawnYaw(p.spawnIndex);
        p.aim = aimFromYaw(p.yaw);
        p.lastPoseAt = now;
        p.poseGraceUntil = now + POSE_GRACE_MS;
        changed = true;
      }
    }
    for (const loot of room.loot ?? []) {
      if (!loot.active && loot.respawnAt !== null && now >= loot.respawnAt) {
        loot.active = true;
        loot.respawnAt = null;
        changed = true;
      }
    }
    // Time left always derives from the match-end timestamp (no drift).
    room.timeLeftMs =
      room.matchEndsAt !== null ? room.matchEndsAt - now : room.timeLeftMs - TICK_MS;
    if (room.timeLeftMs <= 0) {
      const outbound =
        room.mode === "vs"
          ? await this.endRound(this.roundTimerWinner(), "time_up")
          : this.finishMatch(null, "time_up");
      await this.persist();
      await this.deliverMessages(outbound);
      return;
    }
    if (changed) await this.persist();
    await this.deliverMessages(this.broadcast(this.stateMessage()));
  }

  /**
   * VS round-timer winner: more alive wins; tie -> higher total hp of
   * living players; still tied -> null (no point, both get loss reward).
   */
  private roundTimerWinner(): Team | null {
    const room = this.state!;
    const alive = (team: Team) =>
      room.players.filter((p) => p.team === team && !p.down && p.health > 0);
    const a = alive("A");
    const b = alive("B");
    if (a.length !== b.length) return a.length > b.length ? "A" : "B";
    const hpA = a.reduce((sum, p) => sum + p.health, 0);
    const hpB = b.reduce((sum, p) => sum + p.health, 0);
    if (hpA !== hpB) return hpA > hpB ? "A" : "B";
    return null;
  }

  /** Recovery path if the object was evicted during buy/countdown/match. */
  async alarm(): Promise<void> {
    const room = this.state;
    if (!room) return;
    const now = Date.now();
    if (room.phase === "buy") {
      if (room.buyEndsAt !== null && now >= room.buyEndsAt) {
        await this.deliverMessages(await this.beginVsCountdown());
      } else {
        this.scheduleMatch();
      }
    } else if (room.phase === "countdown") {
      if (room.countdownEndsAt !== null && now >= room.countdownEndsAt) {
        await this.beginPlaying();
      } else {
        this.scheduleMatch();
      }
    } else if (room.phase === "playing") {
      if (room.matchEndsAt !== null && now >= room.matchEndsAt) {
        const outbound =
          room.mode === "vs"
            ? await this.endRound(this.roundTimerWinner(), "time_up")
            : this.finishMatch(null, "time_up");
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

  private standingsJson(): {
    standings: { id: string; score: number; kills: number; deaths: number }[];
    scores: Record<string, number>;
  } {
    const room = this.state!;
    const standings = room.players
      .map((p, order) => ({ p, order }))
      .sort(
        (a, b) =>
          b.p.kills - a.p.kills ||
          a.p.deaths - b.p.deaths ||
          a.order - b.order,
      )
      .map(({ p }) => ({
        id: p.id,
        score: p.score,
        kills: p.kills,
        deaths: p.deaths,
      }));
    const scores: Record<string, number> = {};
    for (const p of room.players) scores[p.id] = p.score;
    return { standings, scores };
  }

  /**
   * VS round end: update team score + money rewards first, broadcast
   * round_end, then either match_end (score reached rounds_to_win) or
   * the next round's buy phase. Survivors keep weapon+armor; the dead
   * restart on pistol with no armor. Money and medkits persist.
   */
  private async endRound(
    winnerTeam: Team | null,
    reason: "team_wipe" | "time_up" | "opponent_left",
  ): Promise<Outbound[]> {
    const room = this.state!;
    if (winnerTeam) room.teamScore[winnerTeam] += 1;
    for (const p of room.players) {
      const reward =
        winnerTeam !== null && p.team === winnerTeam
          ? CONFIG.vs.win_reward
          : CONFIG.vs.loss_reward; // losers and ties both get loss reward
      p.money = (p.money ?? 0) + reward;
    }
    const roundEnd = this.broadcast({
      type: "round_end",
      mode: "vs",
      winner_team: winnerTeam,
      reason,
      round: room.round,
      team_score: this.teamScoreJson(),
    });
    if (
      winnerTeam !== null &&
      room.teamScore[winnerTeam] >= CONFIG.vs.rounds_to_win
    ) {
      return roundEnd.concat(this.finishVsMatch(winnerTeam, "rounds"));
    }
    // Next round: reset combat state, keep economy/medkits.
    const survivors = new Set(
      room.players
        .filter((p) => !p.down && p.health > 0)
        .map((p) => p.id),
    );
    room.round += 1;
    room.loot = [];
    for (const p of room.players) {
      if (!survivors.has(p.id)) {
        p.weapon = "pistol";
        p.armor = 0;
      }
      p.health = CONFIG.max_health;
      p.down = false;
      p.respawnAt = null;
      p.buyDone = false;
      p.ready = false;
      p.ammo = WEAPONS[p.weapon].mag_size;
      p.reloadEndsAt = null;
      applySpawn(room, p);
    }
    return roundEnd.concat(await this.enterBuyPhase());
  }

  /** VS match end (rounds won or opponent team emptied). */
  private finishVsMatch(winnerTeam: Team, reason: string): Outbound[] {
    const room = this.state!;
    this.stopTimers();
    void this.ctx.storage.deleteAlarm();
    room.phase = "ended";
    room.buyEndsAt = null;
    room.countdownEndsAt = null;
    room.matchEndsAt = null;
    const { standings, scores } = this.standingsJson();
    return this.broadcast({
      type: "match_end",
      mode: "vs",
      winner_team: winnerTeam,
      winner_id: null,
      reason,
      team_score: this.teamScoreJson(),
      scores,
      standings,
    }).concat(this.broadcast(this.stateMessage()));
  }

  private finishMatch(
    winnerId: string | null,
    reason: string,
  ): Outbound[] {
    const room = this.state!;
    this.stopTimers();
    // Match-end alarm no longer needed; reload timers (<=2.6 s) are left
    // to finish so a reload completing after match end still broadcasts.
    void this.ctx.storage.deleteAlarm();
    room.phase = "ended";
    room.buyEndsAt = null;
    room.countdownEndsAt = null;
    room.matchEndsAt = null;

    // Winner: most kills; tie -> fewer deaths; tie -> earlier join order
    // (players array order, host first). An explicit winner (last player
    // standing) overrides standings.
    const { standings, scores } = this.standingsJson();
    const resolved = winnerId ?? standings[0]?.id ?? null;
    return this.broadcast({
      type: "match_end",
      mode: "ffa",
      winner_team: null,
      winner_id: resolved,
      reason,
      team_score: this.teamScoreJson(),
      scores,
      standings,
    }).concat(this.broadcast(this.stateMessage()));
  }
}


// ---------------------------------------------------------------------------
// Hub — owns every socket (hibernatable), routes messages to Room objects.
// ---------------------------------------------------------------------------

interface Attachment {
  connId: string;
  roomCode: string | null;
  playerId: string | null;
  /** Failed join_room attempts in the current window (code guessing cap). */
  joinFailCount: number;
  joinFailWindowStart: number;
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
      joinFailCount: 0,
      joinFailWindowStart: 0,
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
    const att = ws.deserializeAttachment() as Attachment;
    // Attachments written before the join rate limit lack the counters.
    att.joinFailCount ??= 0;
    att.joinFailWindowStart ??= 0;

    if (raw.length > MAX_MESSAGE_BYTES) {
      await this.deliverMessages([
        out(att.connId, {
            type: "error",
            code: "message_too_large",
            message: "Message exceeds the 16 KB limit.",
          }),
      ]);
      return;
    }
    let msg: Record<string, unknown>;
    try {
      const parsed: unknown = JSON.parse(raw);
      if (typeof parsed !== "object" || parsed === null) throw new Error("not an object");
      msg = parsed as Record<string, unknown>;
    } catch {
      await this.deliverMessages([
        out(att.connId, {
            type: "error",
            code: "bad_message",
            message: "Malformed JSON message.",
          }),
      ]);
      return;
    }

    const name = sanitizeName(msg.name);

    if (
      (msg.type === "create_room" || msg.type === "join_room") &&
      att.roomCode !== null
    ) {
      // One socket, one room: a second create/join would orphan the first
      // room's slot (leaked room, stranded opponent).
      await this.deliverMessages([
        out(att.connId, {
            type: "error",
            code: "already_in_room",
            message: "Leave the current room before creating or joining another.",
          }),
      ]);
      return;
    }

    if (msg.type === "create_room") {
      for (let attempt = 0; attempt < 50; attempt++) {
        const code = generateRoomCode();
        const mode: Mode = msg.mode === "vs" ? "vs" : "ffa";
        const outbound = await this.roomStub(code).claimRoom(code, att.connId, name, mode);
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
      // Code-guessing cap: 10 failed joins per minute per socket, then
      // joins are refused until the window rolls over. Successful joins
      // reset the counter, so legitimate players are not locked out.
      const now = Date.now();
      if (now - att.joinFailWindowStart > 60_000) {
        att.joinFailCount = 0;
        att.joinFailWindowStart = now;
      }
      if (att.joinFailCount >= 10) {
        ws.serializeAttachment(att);
        await this.deliverMessages([
          out(att.connId, {
              type: "error",
              code: "rate_limited",
              message: "Too many failed join attempts; wait a minute and retry.",
            }),
        ]);
        return;
      }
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
        att.playerId = result.playerId ?? "P2";
        att.joinFailCount = 0;
        ws.serializeAttachment(att);
      } else if (result.errorCode === "room_not_found") {
        att.joinFailCount += 1;
        ws.serializeAttachment(att);
      }
      await this.deliverMessages(result.outbound);
      return;
    }

    if (msg.type === "leave") {
      if (att.roomCode && att.playerId) {
        const outbound = await this.roomStub(att.roomCode).leaveRoom(att.playerId);
        att.roomCode = null;
        att.playerId = null;
        ws.serializeAttachment(att);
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

const NO_CACHE_PATHS = new Set([
  "/",
  "/index.html",
  "/download",
  "/download.html",
  "/ar-battle.apk",
]);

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
    // HTML/APK must revalidate on every load (no-cache): a stale cached
    // web client or APK after a deploy caused version skew in playtests.
    // Pass the original request through untouched — Static Assets
    // html_handling maps /download -> web/download.html itself, and
    // rewriting to /download.html here would 307 back to /download
    // (redirect loop). Only the response header is added; status and
    // other headers are preserved.
    if (NO_CACHE_PATHS.has(url.pathname)) {
      const response = await env.ASSETS.fetch(request);
      const wrapped = new Response(response.body, response);
      wrapped.headers.set("Cache-Control", "no-cache");
      return wrapped;
    }
    return env.ASSETS.fetch(request);
  },
} satisfies ExportedHandler<Env>;
