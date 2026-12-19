# Configuration

Everything you can tune, where it lives, and how.

---

## Build configuration

### `local.properties` (git-ignored)

```properties
sdk.dir=/path/to/Android/sdk
# Optional override; without it the production Cloudflare default is used.
# arbattle.serverUrl=ws://10.0.2.2:9001/ws
```

- `sdk.dir` — written by Android Studio automatically.
- `arbattle.serverUrl` — default WebSocket endpoint used when the lobby field is blank.
  Consumed by `app/build.gradle.kts` as `BuildConfig.DEFAULT_SERVER_URL`.

| Target | URL |
|--------|-----|
| **Production (default)** | `wss://ar-battle-server.adamalk4.workers.dev/ws` |
| Android emulator → host PC | `ws://10.0.2.2:9001/ws` |
| Physical device, same Wi-Fi | `ws://<pc-lan-ip>:9001/ws` |
| Local backend on the phone itself | `ws://127.0.0.1:9001/ws` |

### Gradle / SDK versions

`app/build.gradle.kts`:

| Setting | Value | Notes |
|---------|-------|-------|
| `compileSdk` / `targetSdk` | 35 | |
| `minSdk` | 24 | Android 7.0 |
| AGP | 8.7.3 | declared in root `build.gradle.kts` |
| Kotlin | 2.0.21 | |
| Gradle | 8.9 | via wrapper |
| ARCore | `com.google.ar:core:1.46.0` | optional at runtime |
| CameraX | 1.4.1 | |

### Build variants

- `debug` — `applicationIdSuffix ".debug"`, no minification.
- `release` — minify + resource shrinking, **signed with the debug key by default** so
  `assembleRelease` produces an installable APK. Replace `signingConfig` with a real keystore
  before any public release (see "Signing" below).

---

## Orientation & the 16:9 play area

The gameplay orientation is **landscape**, chosen so the 16:9 camera feed fills the width while
the player holds the phone like a controller.

- `AndroidManifest.xml` → `android:screenOrientation="sensorLandscape"`.
  `sensorLandscape` (not a fixed `landscape`) allows both left- and right-handed grips without
  forcing an extra rotation — important because every degree of device rotation feeds the AR pose.
- CameraX targets `1280×720` (16:9) in `CameraManager`.
- The ARCore projection matrix is derived from the camera intrinsics plus the display geometry
  pushed by `DisplayRotationHelper`, so the virtual overlay stays registered to the real world
  regardless of the screen's exact aspect ratio.

### What "16:9" means here

On a 16:9 screen the feed fills it exactly. On taller screens (19.5:9, 20:9) the view **fills
the screen** rather than letterboxing — ARCore simply uses the wider viewport. This is the
default because it maximises the usable play area.

### Forcing an exact 16:9 letterboxed play area

If you need a strictly 16:9 rendering region (e.g. for recording or consistent framing), wrap the
camera + GL surfaces in a container that enforces the ratio:

1. Replace the root `FrameLayout` with a custom `FrameLayout` that overrides `onMeasure` to clamp
   the child's height to `width * 9 / 16` (and centre it), drawing black bars elsewhere.
2. Report the clamped size to `DisplayRotationHelper.onSurfaceChanged` so ARCore's display
   geometry matches the letterboxed region, not the full screen.
3. Keep `sensorLandscape`.

This is intentionally **not** the default: letterboxing wastes screen real estate on modern
tall phones, and ARCore already handles aspect correctly.

---

## Match rules

Two sources, server wins:

- **Client defaults:** `app/.../game/GameConfig.kt` (`GameConfig.DEFAULT`).
- **Server values:** `backend/src/model.rs` (`MatchConfig::default`), sent to clients in
  `room_created`, `joined`, and `match_start`.

When connected, the client applies the server's `config` and ignores its own defaults. Tune the
server to change rules for everyone.

| Rule | Field | Default |
|------|-------|---------|
| Starting health | `max_health` | 100 |
| Damage per hit (legacy alias of body damage) | `damage_per_hit` | 18 |
| Body damage | `body_damage` | 18 |
| Headshot damage | `headshot_damage` | 36 |
| Magazine size | `mag_size` | 12 |
| Reload time | `reload_ms` | 1600 |
| Damage cap (anti-cheat) | `max_allowed_damage` | 50 |
| Fire cooldown | `fire_cooldown_ms` | 450 |
| Match duration | `match_duration_sec` | 120 |
| Respawn | `respawn_enabled` | true |
| Respawn delay | `respawn_delay_ms` | 2500 |
| Weapon range | `weapon_range_m` | 25 |
| Marker radius | `player_marker_radius_m` | 0.45 |
| Hit aim tolerance | `hit_angular_tolerance_rad` | 0.055 |
| Score per hit (legacy, unused: score is kills) | `score_per_hit` | 100 |
| Score per win (legacy, unused) | `score_per_win` | 500 |
| Max players (FFA) | `max_players` | 8 |

### Weapons — `config.weapons`

| Weapon | Body | Head | Cooldown | Mag | Reload | Range | Falloff from |
|--------|------|------|----------|-----|--------|-------|--------------|
| `pistol` | 18 | 36 | 450 ms | 12 | 1600 ms | 25 m | 12 m |
| `smg` | 10 | 20 | 150 ms | 30 | 2000 ms | 20 m | 8 m |
| `sniper` | 55 | 110 | 1500 ms | 5 | 2600 ms | 40 m | 30 m |

Falloff is linear from full damage at the falloff start to 60% at max range.

### Loot — `config.loot`

| Rule | Field | Default |
|------|-------|---------|
| Active loot points | `count` | 4 |
| Loot respawn | `respawn_ms` | 25000 |
| Pickup range (horizontal) | `pickup_range_m` | 8 |
| Pickup aim tolerance | `pickup_angle_rad` | 0.35 |
| Medkit heal | `medkit_heal` | 40 |

---

## Client feature flags — `app/.../core/AppConfig.kt`

| Flag | Default | Effect |
|------|---------|--------|
| `ENABLE_ARCORE` | `true` | `false` forces camera-only mode (useful while iterating on UI/networking without ARCore). |
| `POSE_BROADCAST_HZ` | 10 | How often the local pose is sent to the server. |
| `WEAPON_RANGE_M` | 25 | Client-side range clamp (server re-checks). |
| `PLAYER_MARKER_RADIUS_M` | 0.35 | Marker hit radius. |
| `TARGET_SPAWN_RADIUS_M` | 12 | Virtual target spawn distance. |
| `MAX_RECONNECT_ATTEMPTS` | 3 | WebSocket reconnect policy. |
| `RECONNECT_BASE_DELAY_MS` | 1000 | Exponential backoff base. |
| `SOCKET_TIMEOUT_MS` | 8000 | Connect/write timeout. |
| `ENABLE_DEBUG_LOGS` | `BuildConfig.DEBUG` | Verbose logging on/off. |

---

## Signing a release APK

1. Generate a keystore:
   ```bash
   keytool -genkey -v -keystore arbattle.jks -alias arbattle \
     -keyalg RSA -keysize 2048 -validity 10000
   ```
2. Create `keystore.properties` (git-ignored) with `storeFile`, `storePassword`, `keyAlias`,
   `keyPassword`.
3. In `app/build.gradle.kts`, load it and set `signingConfigs` + `buildTypes.release.signingConfig`.
4. Never commit the keystore or its password (enforced by `.gitignore`).

---

## Logging

All logs use the tag `ARBattle` with a `[scope]` prefix:

```bash
adb logcat -s ARBattle
```

Scopes include `MainActivity`, `ARSession`, `ARTracking`, `Renderer`, `Camera`, `MP` (multiplayer),
`WS` (websocket), `Match`, `Game`.