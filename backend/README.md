# AR Battle — match server

Authoritative 1v1 multiplayer server for AR Battle. **Rust + Axum (WebSocket) + Tokio.**

The server owns match truth: it validates every shot, enforces cooldowns and the match clock,
computes health/score, and pushes authoritative state to clients. Clients send *intent*, never
results.

```
src/
├── main.rs     # bootstrap: router, /ws, /health
├── model.rs    # MatchConfig, PlayerSlot, Room  (the wire contract)
├── state.rs    # rooms registry, message handling, match tick loop
├── ws.rs       # WebSocket transport
└── hit.rs      # authoritative ray-sphere hit detection (unit-tested)
test/
└── e2e.js      # end-to-end smoke test (two real WebSocket clients)
schema.sql      # planned PostgreSQL schema (not wired up yet)
```

## Run

```bash
cargo run --release              # 0.0.0.0:9001
ARBATTLE_PORT=9002 cargo run     # custom port
```

Health: `curl http://localhost:9001/health` → `ok`

## Test

```bash
cargo test                       # 23 unit tests (hit, weapons, loot, spawns, winner, ammo/reload)

# end-to-end (needs a running server)
ARBATTLE_PORT=9011 ./target/release/ar-battle-server &
node test/e2e.js ws://127.0.0.1:9011/ws
```

The e2e test drives two clients through create → join → ready → arena sync → start → fire and
asserts hit confirmation, cooldown rejection, miss rejection, and the 10 Hz state broadcast.

## Full documentation

See [`../docs/BACKEND.md`](../docs/BACKEND.md) for the complete WebSocket protocol, the
authoritative rules, and deployment notes.

## Status

- ✅ Builds clean, unit tests pass, e2e passes.
- ⚠️ In-memory state only (restart loses rooms). PostgreSQL schema is provided but not connected.
- ⚠️ Plain `ws://` (no TLS). Put it behind a reverse proxy for internet use.

See [`../docs/INCOMPLETE.md`](../docs/INCOMPLETE.md) for the full list of gaps.