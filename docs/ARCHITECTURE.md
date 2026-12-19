# Architecture

AR Battle is split into an **Android client** and an **authoritative Rust server**. The
client renders and predicts; the server decides. This document explains the modules, the
threading model, and how data flows through the system.

---

## 1. High-level data flow

```
            ┌────────────────────────── Android device ──────────────────────────┐
            │                                                                    │
 ARCore ───▶│ ARTrackingManager ──(pose snapshot)──▶ GameManager ──fire intent──▶│──▶ MultiplayerManager
 camera     │      (GL thread)                      (main thread)                 │       │
            │          │                                     │                   │       │ WebSocket
            │          ▼                                     ▼                   │       ▼
            │  ArSceneRenderer ◀────SceneModel──────── MatchManager ◀───────────┼─── WebSocketClient
            │   (GL thread)     (volatile hand-off)      (main thread)           │
            │          │                                                          │
            │          ▼                                                          │
            │   BackgroundRenderer + OverlayRenderer (GLES3)                      │
            └────────────────────────────────────────────────────────────────────┘
                                                                  │
                                                                  ▼
                                                    Rust/Axum server (authoritative)
```

Two threads matter on the client:

- **Render thread** — owns all OpenGL/ARCore objects. Runs `ArSceneRenderer.onDrawFrame`.
- **Main thread** — owns gameplay state, UI, and networking. Runs `GameManager`,
  `MatchManager`, `MultiplayerManager`.

They never share mutable ARCore objects. The only bridge is `SceneModel`, a set of
`@Volatile` fields holding immutable data. See §4.

---

## 2. Module responsibilities

### `ar/`
| Class | Responsibility |
|-------|----------------|
| `ARSessionManager` | Creates/resumes/pauses/closes the ARCore `Session`. Configures it (planes and light estimation disabled for performance). Maps every ARCore failure to a `CreateResult.Failure` instead of throwing. |
| `ARTrackingManager` | Copies the camera pose into an immutable `PoseSnapshot` per frame so gameplay can read it safely. Owns the ARCore **anchor pool** for static virtual objects. |
| `ArAvailability` | Classifies whether ARCore can run: `AVAILABLE`, `INSTALL_REQUIRED`, `UNSUPPORTED`. Drives the camera-mode decision. |
| `DisplayRotationHelper` | Keeps `Session.setDisplayGeometry` in sync with the real display rotation (including 180° flips, which do not fire `onSurfaceChanged`). |

### `camera/`
| Class | Responsibility |
|-------|----------------|
| `CameraManager` | CameraX rear-camera preview for **camera-only mode**. Binds to the activity lifecycle; unbinds when ARCore takes the sensor. Never blocks the UI thread. |

> **CameraX and ARCore cannot run at once** — both need exclusive camera access. The app
> picks exactly one mode based on `ArAvailability` and keeps the other stopped.

### `render/`
| Class | Responsibility |
|-------|----------------|
| `BackgroundRenderer` | Draws the ARCore camera feed as a full-screen OES texture quad. Uses `Frame.transformCoordinates2d` so the feed stays correctly oriented in landscape. |
| `OverlayRenderer` | Batched renderer for all virtual geometry (markers, pickups, beams) as oriented billboards with radial falloff. One draw call per frame, pre-allocated buffers, no per-frame GC pressure. |
| `ArSceneRenderer` | The `GLSurfaceView.Renderer` loop: update session → draw background → draw overlay. |
| `SceneModel` | Thread-safe main-thread → render-thread hand-off (see §4). |
| `GlUtil` | Shader compile/link + buffer helpers with `glGetError` logging (never throws on the render thread). |

### `game/`
| Class | Responsibility |
|-------|----------------|
| `GameManager` | Local gameplay: firing, hit prediction, target spawning, keeping `SceneModel` in sync with `MatchState`. Implements `PoseSource`. |
| `MatchManager` | Reduces server messages into `MatchState`; runs the local countdown. Only *mirrors* server decisions. |
| `HitSystem` | Local ray-sphere prediction + fire cooldown. Produces **predictions only**. |
| `ScoreSystem` | Score bookkeeping; the server's authoritative score overwrites local predictions. |
| `MatchState` / `PlayerState` / `GameConfig` | Data models. |

### `net/`
| Class | Responsibility |
|-------|----------------|
| `WebSocketClient` | OkHttp WebSocket wrapper: connect, bounded reconnect, inbound `SharedFlow`. |
| `MultiplayerManager` | Translates `Protocol` ⇄ `MatchManager`; broadcasts pose at 10 Hz; exposes connection/room state as flows. |
| `Protocol` | The wire contract (JSON). Mirrored by `backend/src/model.rs` + `state.rs`. |

### `ui/`
| Class | Responsibility |
|-------|----------------|
| `UIController` | All view code. Reads `MatchState`, forwards user intent through a `Listener`. |

### `MainActivity`
A **thin coordinator**: builds the managers, wires lifecycle, forwards UI events. It
contains no gameplay, AR or view logic. This is deliberate — a "god activity" is the most
common way AR projects become unmaintainable.

---

## 3. Threading model

| Data | Writer | Reader | Safety mechanism |
|------|--------|--------|------------------|
| Camera pose | GL thread (`ARTrackingManager.onFrameUpdated`) | Main thread | Copied into immutable `PoseSnapshot` under a lock |
| ARCore `Frame`/`Camera`/`Anchor` | GL thread only | GL thread only | Never leaves the render thread |
| `SceneModel` fields | Main thread | GL thread | `@Volatile` + wholesale immutable-list replacement |
| `MatchState` | Main thread (`MatchManager`) | Main thread (UI) | `StateFlow` |
| WebSocket frames | OkHttp reader thread | Main thread | `SharedFlow` collected on main |

**Rule:** ARCore objects (`Frame`, `Camera`, `Pose`, `Anchor`) are only valid during the
frame they were produced. `ARTrackingManager` extracts plain values (`Vector3`, `Float`)
before anything crosses threads.

---

## 4. The `SceneModel` hand-off

The render thread needs to draw what the main thread decided, but must not call into
gameplay code (that would couple thread lifetimes and risk deadlocks). `SceneModel` is a
one-way mailbox:

```kotlin
class SceneModel {
    @Volatile var arenaTransform: ArenaTransform
    @Volatile var enemyArenaPosition: Vector3?
    @Volatile var targets: List<VirtualTarget>   // replaced wholesale, never mutated in place
    @Volatile var beams: List<Beam>
    ...
}
```

- The main thread **replaces** lists with new immutable ones (`beams = beams + newBeam`).
- The render thread reads the volatile reference once per frame and iterates.
- No locks, no tearing, no blocking. A reader always sees a consistent snapshot.

This is why beams are pruned in the renderer (it owns expiry) and published back only when
the list actually shrank.

---

## 5. Server authority

The server (`backend/`) is the single source of truth for:

- **Health & score** — clients send `fire` *intent*, never results.
- **Hit validation** — the server re-runs the ray-sphere test (`hit.rs`) against the
  enemy's server-side position, with its own cooldown, magazine/reload
  and range checks. FFA up to 8 players with server-side weapons
  (pistol/SMG/sniper), loot, kill score and respawns (see docs/BACKEND.md).
- **Match clock & outcome** — a per-room tick loop broadcasts `state` at 10 Hz and emits
  `match_end`.
- **Room lifecycle** — create/join/ready/rematch/leave.

A tampered client can send `fire` with any origin/direction, but it cannot increase its own
score or reduce the enemy's health except by landing a geometrically valid shot within the
cooldown and range limits. Damage is additionally clamped by `max_allowed_damage`.

---

## 6. Why these choices

- **GLES3 over a 3D engine:** the overlay is a handful of billboards; a full engine would
  add tens of MB of RAM and startup cost for no benefit on mid-range devices.
- **CameraX fallback:** guarantees the app is usable (and testable) on devices without
  ARCore, instead of refusing to install.
- **Arena transform instead of Cloud Anchors:** Cloud Anchors need a Google Cloud project
  and the API enabled, which blocks local development. The yaw-only sync works offline on
  two plain devices. The upgrade path is documented in `AR-TRACKING.md`.
- **JSON over a binary protocol:** the protocol is small and human-diffable; keeping it in
  one Kotlin file and mirroring it in Rust makes client/server drift easy to spot.