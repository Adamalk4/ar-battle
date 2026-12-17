# Performance — targeting mid-range Android

The app is built to stay smooth and lightweight on mid-range hardware. This document lists the
decisions that matter and how to profile further.

---

## Design decisions that keep it fast

### Rendering

- **OpenGL ES 3.0 directly, no 3D engine.** The overlay is a handful of billboards; a full engine
  would add tens of MB of RAM and noticeable startup cost for zero benefit.
- **One draw call per frame for the overlay.** All virtual geometry (markers, pickups, beams) is
  packed into a single pre-allocated vertex buffer (`OverlayRenderer`) and submitted with one
  `glDrawArrays`. No per-quad state changes.
- **No per-frame allocations on the render thread.** `OverlayRenderer` reuses a fixed upload
  buffer; `SceneModel` hands over immutable lists by volatile reference. This avoids GC spikes
  that show up as frame hitches.
- **Bounded geometry.** `MAX_QUADS = 192` per frame and `MAX_BEAMS = 24`; excess is dropped rather
  than grown, so a pathological frame can't blow up memory or draw time.
- **No texture assets.** Markers and beams are procedural radial-falloff quads, so there's nothing
  to load, bind, or cache.
- **Depth buffer but no culling.** Markers are billboards; back-face culling would hide them.

### Camera & AR

- **CameraX and ARCore never run simultaneously.** Only one owns the sensor at a time, avoiding the
  cost and instability of fighting for the camera.
- **ARCore planes and light estimation disabled** (`ARSessionManager.configure`). This game renders
  only virtual markers over the feed, so plane detection and lighting would burn CPU/RAM for
  nothing. This is one of the biggest single wins on low-end devices.
- **Camera target resolution 1280×720.** Enough for a stable AR background without the bandwidth of
  1080p on mid-range sensors.
- **Pose snapshot copying.** ARCore `Frame`/`Camera`/`Pose` objects are only valid for one frame, so
  `ARTrackingManager` copies plain values into an immutable snapshot. This prevents accidental
  retention of heavy ARCore objects across threads.

### Memory

- `largeHeap="false"` — the app is designed to fit a normal heap.
- Managers are activity-scoped, not singletons, so an ARCore session is never leaked across
  activity recreation.
- `SceneModel` replaces lists wholesale instead of mutating, so old lists become garbage promptly
  instead of being retained and grown.

### Networking

- **10 Hz pose broadcast** — enough for smooth enemy tracking at a fraction of the bandwidth of
  per-frame updates.
- **10 Hz authoritative state** from the server, interpolated by rendering the latest snapshot.
- **OkHttp WebSocket with ping keep-alive** (15 s) to hold NAT bindings without extra traffic.

---

## Profiling

### Frame rate & GPU

```bash
# GPU rendering profile (barsperframe / jank)
adb shell dumpsys gfxinfo com.arbattle.game.debug framestats
# Live FPS via the GPU rendering profile in Developer Options
```

Enable **Developer options → Profile GPU rendering** to see on-screen bars. Target: consistent
16 ms or less per frame.

### Memory

```bash
adb shell dumpsys meminfo com.arbattle.game.debug
```

Watch `Graphics` and `GL` surfaces. The ARCore camera texture and the overlay VBO are the main
GPU-side allocations; both are fixed-size.

### ARCore tracking health

The app logs tracking state under the `ARTracking` scope. Persistent `PAUSED`/`STOPPED` or a
repeated failure reason usually means insufficient light or too-fast movement.

### Battery / thermal

AR + camera + GPU is a heavy combination. For long sessions, consider:
- reducing `POSE_BROADCAST_HZ`,
- lowering the CameraX target resolution,
- capping the render mode to `RENDERMODE_WHEN_DIRTY` when the match is idle (not default, since
  AR needs continuous frames).

---

## Known costs (and why they're acceptable)

| Cost | Why | Mitigation already in place |
|------|-----|------------------------------|
| Continuous GL rendering | ARCore needs a frame per camera frame | Fixed small draw call count |
| Camera + ARCore pipeline | Core to the concept | Planes/lighting disabled; 720p target |
| WebSocket at 10 Hz ×2 directions | Multiplayer feel | Tiny JSON payloads; keep-alive ping |

---

## Further optimisations (not yet done)

- **Instance rendering** if marker counts grow well beyond the current batch cap.
- **Frame pacing** via `Choreographer` / `FramePacing` for smoother variance on 90 Hz panels.
- **Adaptive resolution** — drop the camera target when thermal throttling is detected.
- **Render only when visible** — pause GL when the app is backgrounded (already handled by the
  activity lifecycle, but worth verifying on each OEM skin).