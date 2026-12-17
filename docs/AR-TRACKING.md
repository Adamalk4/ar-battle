# AR tracking & the shared arena frame

This document explains how AR Battle gets two phones into one consistent 3D space, what
ARCore does and does **not** do, and how to upgrade to true shared-world anchoring.

---

## 1. What ARCore provides (and what it does not)

ARCore gives the app:

- **6-DoF camera pose** — where the phone is and which way it points, in the session's
  world coordinate system.
- **Tracking state** — `TRACKING`, `PAUSED`, `STOPPED`, plus a failure reason when tracking
  is lost.
- **Hit testing** — rays against real-world surfaces (used here only if you add surface
  placement).
- **Anchors** — persistent poses locked to the physical world.

ARCore does **not**:

- detect, recognise or localise **real people**;
- share a world coordinate system between two devices;
- tell you where another player is.

So the opponent in AR Battle is a **virtual marker**. Its position comes from the
multiplayer server, transformed into the local device's space. The camera feed is a
background; it is never interpreted as a weapon system aimed at real humans.

---

## 2. The problem: two devices, two origins

Each ARCore session starts its world origin wherever tracking happened to initialise.
Device A's `(0,0,0)` has no relationship to Device B's `(0,0,0)`. Without a shared frame:

- enemy markers would be drawn at meaningless positions;
- hit detection would be impossible;
- virtual targets would appear in different places for each player.

AR Battle solves this with a **calibration step** called *arena sync*.

---

## 3. Arena sync — how it works

### The idea

Both players point their phone at the **same physical spot** (a wall corner, a door frame,
any distinctive point) and tap **Sync arena**. At that instant each device reports its
camera pose. Because both devices are looking at the same point, the server can compute a
rigid transform between the two coordinate frames.

### The maths

Let the host device have pose `(posH, yawH)` and the guest `(posG, yawG)` at sync time.
A point `p` in guest-local space maps to the world as:

```
world = R(yawG) · p + posG
```

and the host maps world back to host-local (== arena) space as:

```
p_arena = R(yawH)⁻¹ · (world − posH)
```

Combining:

```
p_arena = R(yawH − yawG) · p_guest + R(yawH)⁻¹ · (posG − posH)
          └──── yawDelta ───┘   └──────── translation ────────┘
```

This is implemented in `app/.../math/ArenaTransform.kt`:

```kotlin
fun fromSync(hostYaw, hostPos, guestYaw, guestPos, isHost): ArenaTransform {
    if (isHost) return IDENTITY                 // arena == host frame
    val yawDelta = hostYaw - guestYaw
    val translation = (guestPos - hostPos).rotatedYaw(-hostYaw)
    return ArenaTransform(yawDelta, translation)
}
```

Both clients receive the same two poses from the server (`arena_sync` message) and derive
the **same** transform. The host uses identity; the guest applies the mapping.

### Usage

- **Sending your position:** convert local → arena before broadcasting
  (`GameManager` / `MultiplayerManager`).
- **Drawing the enemy / targets:** convert arena → local each frame
  (`ArSceneRenderer` via `SceneModel.arenaTransform`).
- **Firing:** convert the shot ray local → arena before sending to the server.

---

## 4. Known limitations (deliberate, documented)

| Limitation | Consequence | Mitigation |
|-----------|-------------|------------|
| **Yaw-only alignment** | Pitch/roll ignored. A player holding the phone at a steep angle sees the enemy marker vertically offset. | Keep the phone roughly level; sync while both devices are oriented similarly. |
| **No scale correction** | 1 m on device A = 1 m on device B (assumed). | Fine for typical room-scale play. |
| **No drift correction** | ARCore drifts between sync and gameplay. | Re-sync for matches longer than a few minutes; the lobby keeps the button live. |
| **Sync needs a common sightline** | Both devices must "see" the same spot for the poses to correspond. | Use a distinctive physical feature; re-sync if markers look wrong. |

These are **not bugs to hide** — they are the trade-off that lets the game run on two
plain devices with no cloud dependency.

---

## 5. Upgrade path: ARCore Cloud Anchors

For true shared-world anchoring (persistent, drift-corrected, pitch/roll-aware), upgrade to
**ARCore Cloud Anchors**:

1. Create a Google Cloud project and enable the **ARCore Cloud Anchor API**.
2. Add the API key and enable cloud anchor mode:
   ```kotlin
   val config = Config(session)
   config.cloudAnchorMode = Config.CloudAnchorMode.ENABLED
   session.configure(config)
   ```
3. One device **hosts** an anchor from a hit-test result:
   ```kotlin
   val anchor = session.createAnchor(hitResult.pose)
   val future = session.hostCloudAnchorAsync(anchor, /* ttl */ 24)
   // future yields a cloudAnchorId string
   ```
4. Send the `cloudAnchorId` to the other device over the WebSocket (add a message type).
5. The second device **resolves** it:
   ```kotlin
   session.resolveCloudAnchorAsync(cloudAnchorId) { resolvedAnchor, state ->
       // resolvedAnchor.pose is now in the SAME world frame as the host
   }
   ```
6. Replace the `ArenaTransform` usage with direct anchor poses — both devices then share
   one coordinate system and no calibration step is needed.

**Why it is not the default:** Cloud Anchors require a Google Cloud project, an API key,
and network round-trips, which blocks offline/local development. The yaw-only sync works
everywhere with zero setup. Both approaches coexist cleanly because gameplay only depends
on the abstract "arena space" — swapping the transform source is localized.

---

## 6. Anchors for static objects

Even within one device, ARCore's world frame drifts. To keep **static** virtual objects
(health pickups, neutral targets) visually locked to physical spots, `ARTrackingManager`
creates an ARCore **anchor** the first time each object is seen:

```kotlin
fun acquireAnchor(id, position, session, frame): Boolean {
    val pose = Pose.makeTranslation(position.x, position.y, position.z)
    anchors[id] = session.createAnchor(pose)
}
```

The renderer then prefers `anchoredPosition(id)` over the raw computed position. If anchor
creation fails (cap reached, poor tracking), it silently falls back to the computed
position — gameplay never depends on anchors succeeding.

The **enemy marker is never anchored**, because it moves.

---

## 7. Tracking-state handling

- `ARTrackingManager.onFrameUpdated` records the latest `TrackingState` and failure reason.
- When tracking is lost, `ArSceneRenderer` clears the frame to black and skips the overlay;
  the UI shows a "move your phone slowly" hint.
- Firing is blocked while tracking is lost (`GameManager.fire` checks the snapshot).
- Broken anchors are pruned so they can be recreated once tracking recovers.

---

## 8. Devices without ARCore

`ArAvailability.check()` returns `UNSUPPORTED` or `INSTALL_REQUIRED`. The app then runs in
**camera-only mode**: CameraX renders the preview, the HUD works, and local gameplay runs —
but there is no world tracking, no anchors, and multiplayer positions cannot be aligned.
This is surfaced honestly in the UI rather than pretending AR works.