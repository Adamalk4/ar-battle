# Backend — Rust + Axum authoritative server

The server owns match truth. Clients send **intent**; the server decides outcomes and pushes
authoritative state back. This document covers running it, the full WebSocket protocol, and
deployment notes.

---

## Running

```bash
cd backend
cargo run --release                 # binds 0.0.0.0:9001
ARBATTLE_PORT=9002 cargo run        # custom port
RUST_LOG=debug cargo run            # verbose logs
```

Health probe:

```bash
curl http://localhost:9001/health   # -> ok
```

### Pointing the Android app at it

- **Android emulator → host machine:** `ws://10.0.2.2:9001/ws`
- **Physical device on the same LAN:** `ws://<pc-ip>:9001/ws`
- Set it in the lobby's *Match server* field, or as the build default via
  `local.properties` → `arbattle.serverUrl=...`.

For a physical device the PC must be reachable on the LAN and the server must bind `0.0.0.0`
(it does by default). Allow the port through the firewall if needed.

---

## Architecture

```
src/
├── main.rs     # bootstrap: router, /ws, /health, port binding
├── model.rs    # MatchConfig, PlayerSlot, Room, MatchPhase  (the wire contract)
├── state.rs    # AppState: rooms registry, message handling, match tick loop
├── ws.rs       # WebSocket transport (split socket, route to state)
├── hit.rs      # authoritative ray-sphere hit detection (unit-tested)
└── (test/e2e.js)  # end-to-end smoke test using two real WebSocket clients
```

Concurrency: one `Arc<RwLock<HashMap<code, Room>>>`. Handlers take the lock, mutate, and push
replies through per-player unbounded channels. No `await` is held across the lock.

---

## WebSocket protocol

Transport: JSON text frames, discriminated by a `type` field. Mirrored on the client by
`app/.../net/Protocol.kt`. **If you change a field name here, change it there too** — the
client silently falls back to defaults otherwise.

### Client → server

| `type` | Fields | Purpose |
|--------|--------|---------|
| `create_room` | `name` | Create a room; sender becomes host `P1`. |
| `join_room` | `room`, `name` | Join by code; sender becomes guest `P2`. |
| `ready` | `value` (bool) | Toggle readiness. |
| `sync_arena` | `role` (`host`/`guest`), `yaw`, `pos[3]` | Report camera pose for arena alignment. |
| `start_match` | — | Host starts the round (requires both ready + synced). |
| `pose` | `pos[3]`, `yaw`, `ts` | High-frequency (10 Hz) position in **arena space**. |
| `fire` | `origin[3]`, `direction[3]`, `ts` | Shot **intent** in arena space. Never a result. |
| `reload` | — | Start a magazine reload (any time in the room; no-op if full/already reloading). |
| `select_weapon` | `weapon` (`pistol`/`smg`/`sniper`) | Lobby-only weapon change; full magazine. Live -> `weapon_locked`, unknown -> `invalid_weapon`. |
| `pickup` | `loot_id` | Pick up loot (validated: live, alive, <=8 m horizontal, aim within 0.35 rad). |
| `pickup` | `id` | Pickup collection (not yet authoritative — see INCOMPLETE.md). |
| `rematch_request` | — | Vote for a rematch. |
| `leave` | — | Explicit leave. |
| `ping` | `ts` | Keep-alive. |

### Server → client

| `type` | Fields | Purpose |
|--------|--------|---------|
| `room_created` | `room`, `player_id`, `spawn_position`, `config`, `players[]` | Room created; send to host. |
| `joined` | `room`, `player_id`, `role`, `spawn_position`, `config`, `players[]` | Full roster; send to joiner. |
| `pickup_result` | `ok`, `loot_id`, `effect?`, `hp`, `weapon`, `ammo` / `reason` | Pickup outcome; send to picker, plus `state` broadcast on success. |
| `player_joined` | `player_id`, `name` | Opponent arrived. |
| `player_left` | `player_id` | Opponent left. |
| `ready_state` | `player_id`, `ready` | Readiness change (broadcast). |
| `arena_sync` | `host_yaw`, `host_pos`, `guest_yaw`, `guest_pos` | Both sync poses; clients derive the transform. |
| `match_start` | `starts_in_ms`, `round`, `config` | Round beginning (3 s countdown). |
| `state` | `phase`, `time_left_ms`, `players[]`, `loot[]` | Authoritative snapshot at 10 Hz, plus immediate broadcasts on roster/ready/weapon/loot/reload changes. |
| `hit_confirmed` | `shooter`, `target`, `target_id`, `damage`, `headshot`, `killed`, `target_health` | Validated hit (broadcast). `damage` is after distance falloff. |
| `hit_rejected` | `reason` | Shot not applied (`cooldown`/`miss`/`empty`/`reloading`/`target_down`/…). |
| `match_end` | `winner_id`, `reason`, `scores{}`, `standings[]` | Round over. Winner: most kills, then fewer deaths, then join order. |
| `rematch_state` | `votes{}`, `reset?` | Rematch votes; `reset:true` returns to lobby. |
| `error` | `code`, `message` | Recoverable error. |
| `pong` | — | Keep-alive reply. |

### `config` object

Sent in `room_created`, `joined`, `match_start`. Fields: `max_health`, `damage_per_hit`
(legacy alias of `body_damage`), `body_damage`, `headshot_damage`, `mag_size`, `reload_ms`,
`fire_cooldown_ms`, `match_duration_sec`, `respawn_enabled`, `respawn_delay_ms`,
`weapon_range_m`, `player_marker_radius_m`, `health_pickup_count`, `pickup_heal_amount`,
`score_per_hit`, `score_per_win`, `hit_angular_tolerance_rad`, `max_allowed_damage`.
Phase 1 values: body 18 / headshot 36, mag 12, reload 1600 ms, cooldown 450 ms,
range 25 m, marker radius 0.45 m, angular tolerance 0.055 rad.
Phase 2 adds `max_players` (8), `weapons` (`pistol`/`smg`/`sniper`, each with
`body_damage`, `headshot_damage`, `cooldown_ms`, `mag_size`, `reload_ms`,
`range_m`, `falloff_start_m`) and `loot` (`count`, `respawn_ms`,
`pickup_range_m`, `pickup_angle_rad`, `medkit_heal`). Top-level damage/mag/
reload fields mirror the pistol for older clients.

### `players[]` entry (in `state` / `joined`)

`id`, `name`, `health`/`hp`, `score` (= kills), `kills`, `deaths`, `ready`,
`connected`, `pos[3]`/`position[3]`, `yaw`, `aim[3]`, `down`, `alive`, `weapon`,
`spawn_position[3]`, `ammo` (int, rounds left), `reloading` (bool).
`state.loot[]` entries: `id`, `type` (`medkit`/`ammo`/`weapon_smg`/
`weapon_sniper`), `position[3]` — active loot only.

---

## Authoritative rules enforced server-side

- **Phase gating** — `fire` is only accepted while `phase == playing`.
- **Cooldown** — `fire_cooldown_ms` between shots per player; violations get `hit_rejected: cooldown`.
- **Range & geometry** — the server re-runs `ray_hits_sphere` (same maths as the client) against
  the enemy's server-side position. Out-of-range or off-target shots get `hit_rejected: miss`.
- **Damage** — body 18 / headshot 36. A hit is a headshot when the ray's closest point to
  the target centre is > 0.22 m above it. Distance falloff: full to 12 m, then linear to
  60% at 25 m; `damage = max(1, round(base * factor))`, clamped to `max_allowed_damage`.
- **Magazine** — 12 rounds, 1600 ms reload, server-authoritative per player. Every accepted
  shot (hit or miss) spends one round; firing empty/reloading is rejected with
  `hit_rejected: empty` / `reloading` (checked before cooldown). `{type:"reload"}` starts a
  reload any time in the room when not full and not already reloading. There is no separate
  reload message: the server broadcasts `state` immediately on reload start
  (`reloading: true`) and on completion (`ammo: 12, reloading: false`), on top of the 10 Hz
  tick. Ammo resets to 12 on match start, respawn and rematch.
- **Health/score** — only the server mutates them; clients receive results, never set them.
- **Match clock** — a per-room tick loop decrements the timer and emits `match_end` at zero.
- **Respawn** — when enabled, a downed player recovers after `respawn_delay_ms`.
- **Start gating** — auto-start at >=2 players when everyone is ready and the arena is
  synced (host + second player); the host may force-start at >=2 regardless of ready.
- **FFA** — up to 8 players on a 6 m spawn ring facing centre; joining a live match is
  refused (`in_progress`), a 9th lobby player gets `room_full`. Fire targets the nearest
  living opponent in tolerance+radius; +1 score per kill, deaths tracked, respawn after
  2.5 s at the spawn farthest from living opponents. Leaving mid-match continues the match
  while >=2 remain; the last remaining player wins. Rematch (all vote) resets
  score/hp/ammo/loot/weapon (pistol) back to the lobby.
- **Weapons** — pistol 18/36 cd450 mag12 reload1600 range25 falloff>12; SMG 10/20 cd150
  mag30 reload2000 range20 falloff>8; sniper 55/110 cd1500 mag5 reload2600 range40
  falloff>30 (linear to 60% at max range). `select_weapon` is lobby-only.
- **Loot** — 4 floor points 3 m from centre, types rotate
  medkit -> ammo -> weapon_smg -> weapon_sniper, respawn 25 s after pickup. Pickup is
  server-validated (live, alive, <=8 m horizontal, aim <=0.35 rad, 5 attempts/s);
  medkit +40 HP capped (full HP -> `full_hp`, loot stays), ammo refills and cancels
  reload, weapon loot swaps weapon with a full mag.
- **Input hardening** — non-finite pose/fire/sync numbers rejected/ignored, finite
  extremes clamped to ±100 m, shot origin >3 m from the shooter's pose clamped back to
  it, names trimmed/capped at 24 chars with control characters stripped, messages
  >16 KB refused, malformed JSON answered with `bad_message`, one room per socket
  (`already_in_room`), 10 failed joins/min/socket -> `rate_limited`, pose capped
  ~30/s and other messages 20/s per player (excess dropped).

A malicious client can spam `fire`, but it cannot increase its own score or reduce the enemy's
health except by landing geometrically valid shots within cooldown and range.

---

## Testing

```bash
cargo test          # unit tests: hit, headshot/falloff, weapons, loot, spawns, winner (23 tests)
```

End-to-end (requires a running server):

```bash
ARBATTLE_PORT=9011 ./target/release/ar-battle-server &
node test/e2e.js ws://127.0.0.1:9011/ws
```

`test/e2e.js` simulates two clients and asserts: room create/join, ready, arena sync, match
start, hit confirmation (damage 18, health 100 -> 82, headshot flag), cooldown rejection,
miss rejection, and the 10 Hz state broadcast including `ammo`/`reloading`. The Cloudflare
e2e (`cloudflare/test/e2e.mjs`) covers headshot, empty-mag, reload, input hardening,
4-player FFA, weapons, loot, kill credit/respawn, room_full at 9 and host force-start.

> The client and server hit-detection implementations must stay in sync. If you change
> `hit.rs`, mirror the change in `app/.../math/Ray.kt`, or players will see "hit" feedback the
> server rejects.

---

## Deployment notes

- **State is in-memory.** Restarting the server drops all rooms/matches. Fine for development
  and small sessions; use the PostgreSQL schema (`schema.sql`) for durability (see INCOMPLETE.md).
- **No TLS yet.** For internet deployment, terminate TLS at a reverse proxy (Caddy/nginx) and use
  `wss://`. The OkHttp client supports `wss://` out of the box.
- **Single instance.** The in-memory registry does not shard across processes. For horizontal
  scale, move room state to Redis/Postgres and route by room code.
- **Room codes** are 4 characters from an unambiguous alphabet (no `I/O/0/1`). Collision is
  retried on creation. For public lobbies, consider longer codes or rate limiting.
- **Idle rooms** are not garbage-collected yet; add a reaper task using `Room.created_at` if
  rooms should expire.

---

## Configuration

Match defaults live in `src/model.rs` (`MatchConfig::default`). To expose them as environment
variables or a config file, read them in `main.rs` and pass into `AppState::new`.