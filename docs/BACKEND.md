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
| `pickup` | `id` | Pickup collection (not yet authoritative — see INCOMPLETE.md). |
| `rematch_request` | — | Vote for a rematch. |
| `leave` | — | Explicit leave. |
| `ping` | `ts` | Keep-alive. |

### Server → client

| `type` | Fields | Purpose |
|--------|--------|---------|
| `room_created` | `room`, `player_id`, `config` | Room created; send to host. |
| `joined` | `room`, `player_id`, `role`, `config`, `players[]` | Full roster; send to guest. |
| `player_joined` | `player_id`, `name` | Opponent arrived. |
| `player_left` | `player_id` | Opponent left. |
| `ready_state` | `player_id`, `ready` | Readiness change (broadcast). |
| `arena_sync` | `host_yaw`, `host_pos`, `guest_yaw`, `guest_pos` | Both sync poses; clients derive the transform. |
| `match_start` | `starts_in_ms`, `round`, `config` | Round beginning (3 s countdown). |
| `state` | `time_left_ms`, `players[]` | Authoritative snapshot at 10 Hz. |
| `hit_confirmed` | `shooter`, `target`, `damage`, `target_health` | Validated hit (broadcast). |
| `hit_rejected` | `reason` | Shot not applied (`cooldown`/`miss`/`target_down`/…). |
| `match_end` | `winner_id`, `reason`, `scores{}` | Round over. |
| `rematch_state` | `votes{}`, `reset?` | Rematch votes; `reset:true` returns to lobby. |
| `error` | `code`, `message` | Recoverable error. |
| `pong` | — | Keep-alive reply. |

### `config` object

Sent in `room_created`, `joined`, `match_start`. Fields: `max_health`, `damage_per_hit`,
`fire_cooldown_ms`, `match_duration_sec`, `respawn_enabled`, `respawn_delay_ms`,
`weapon_range_m`, `player_marker_radius_m`, `health_pickup_count`, `pickup_heal_amount`,
`score_per_hit`, `score_per_win`, `hit_angular_tolerance_rad`, `max_allowed_damage`.

### `players[]` entry (in `state` / `joined`)

`id`, `name`, `health`, `score`, `ready`, `connected`, `pos[3]`, `yaw`, `down`.

---

## Authoritative rules enforced server-side

- **Phase gating** — `fire` is only accepted while `phase == playing`.
- **Cooldown** — `fire_cooldown_ms` between shots per player; violations get `hit_rejected: cooldown`.
- **Range & geometry** — the server re-runs `ray_hits_sphere` (same maths as the client) against
  the enemy's server-side position. Out-of-range or off-target shots get `hit_rejected: miss`.
- **Damage clamp** — `damage = min(damage_per_hit, max_allowed_damage)`, so a tampered client
  cannot one-shot.
- **Health/score** — only the server mutates them; clients receive results, never set them.
- **Match clock** — a per-room tick loop decrements the timer and emits `match_end` at zero.
- **Respawn** — when enabled, a downed player recovers after `respawn_delay_ms`.
- **Start gating** — `start_match` requires two players, both ready, and a completed arena sync.

A malicious client can spam `fire`, but it cannot increase its own score or reduce the enemy's
health except by landing geometrically valid shots within cooldown and range.

---

## Testing

```bash
cargo test          # unit tests for hit detection (7 tests)
```

End-to-end (requires a running server):

```bash
ARBATTLE_PORT=9011 ./target/release/ar-battle-server &
node test/e2e.js ws://127.0.0.1:9011/ws
```

`test/e2e.js` simulates two clients and asserts: room create/join, ready, arena sync, match
start, hit confirmation (damage + health reduction), cooldown rejection, miss rejection, and the
10 Hz state broadcast. All 14 checks should pass.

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