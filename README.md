# AR Battle

**Native Android 1v1 augmented-reality laser-tag arena.**

Two players hold their phones, walk around a safe real-world space, and duel using
virtual markers overlaid on the live rear-camera feed. Movement and aiming are physical —
rotate and step to aim — with a single on-screen **FIRE** button. A Rust + Axum server is
authoritative for health, score, hit validation and the match clock.

```
┌─────────────────────────────────────────────────────────────┐
│  Android app (Kotlin)          Rust server (Axum WebSocket) │
│  ─ CameraX preview             ─ authoritative match state  │
│  ─ ARCore world tracking       ─ shot validation            │
│  ─ GLES3 overlay renderer      ─ 10 Hz state broadcast      │
│  ─ WebSocket client            ─ room / rematch lifecycle   │
└─────────────────────────────────────────────────────────────┘
```

---

## Mode VS (team versus, Clash Squad style)

Host memilih **FFA** (8 pemain, loot di tanah) atau **VS** saat membuat room.
Mode VS: **4v4** (Tim A biru vs Tim B merah), auto-balance saat join, bisa pindah
tim di lobby, friendly fire mati, spawn berhadapan. Menang ronde dengan
menghabisi tim lawan (tidak ada respawn di dalam ronde; yang gugur menunggu
ronde berikutnya) atau unggul jumlah pemain hidup/HP saat timer ronde (100
detik) habis — seri tidak dapat poin. **Pertama sampai 4 ronde menang** jadi
juara match.

**Buy system** (menggantikan loot tanah di VS): buy phase 15 detik sebelum
tiap ronde (skip kalau semua pencet SIAP). Mulai $800, kill +$300, menang
ronde +$1400, kalah +$900, seri +$900 dua-duanya. Harga: SMG $1200, Sniper
$2000, Medkit $300 (+50 HP, maks 3, tombol HEAL), Armor $600 (pool 50
menyerap damage duluan), Ammo $200 (isi magasin). Pistol gratis tiap ronde;
senjata beli hilang kalau mati, yang selamat mempertahankan senjata + armor;
uang dan medkit terbawa antar ronde. Semua divalidasi server (Cloudflare
Durable Objects produksi + Rust fallback, protokol sama).

---

## What works today (verified) vs. what is planned

Being explicit here, because a game foundation is only useful if you know its edges.

### ✅ Implemented and compiling

| Area | Status |
|------|--------|
| CameraX rear-camera preview, lifecycle-bound | ✅ |
| ARCore session, camera pose, tracking-state monitoring | ✅ |
| GLES3 renderer: camera background + virtual overlay | ✅ |
| Virtual markers / pickups / laser beams (no textures needed) | ✅ |
| Local hit prediction + fire cooldown | ✅ |
| Arena-frame synchronisation between two devices | ✅ |
| WebSocket client with reconnect + pose broadcast | ✅ |
| Rust/Axum authoritative server (rooms, hits, timer, rematch) | ✅ builds + unit-tested |
| Camera-only fallback on devices without ARCore | ✅ |
| Landscape 16:9 gameplay orientation | ✅ |

### ⚠️ Partial / by design

- **Cross-device AR alignment is yaw-only.** Both players point at the same physical spot
  and tap *Sync arena*; pitch/roll and scale are not corrected. Details and the upgrade
  path (ARCore Cloud Anchors) are in [`docs/AR-TRACKING.md`](docs/AR-TRACKING.md).
- **Virtual health pickups are not server-authoritative yet.** The client removes them
  locally; the server ignores `pickup` messages for now. See
  [`docs/INCOMPLETE.md`](docs/INCOMPLETE.md).
- **PostgreSQL persistence is not wired up.** The schema exists
  ([`backend/schema.sql`](backend/schema.sql)); the server keeps state in memory.

### ❌ Not implemented (deliberately, and not faked)

- No real-person detection. ARCore does **not** identify humans; the opponent is a virtual
  marker positioned from server state. The camera is never treated as a weapon targeting
  real people.
- No matchmaking queue, accounts, leaderboards, or cloud anchors.
- No iOS build.

---

## Tech stack

- **Android:** Kotlin, CameraX, Google ARCore, OpenGL ES 3.0, OkHttp WebSocket, coroutines
- **Backend:** Rust, Axum (WebSocket), Tokio, serde
- **Database (planned):** PostgreSQL — schema provided, not yet connected
- **Not used:** Unity, Unreal, Flutter, React Native, any web wrapper

---

## Project layout

```
AR Battle/
├── app/                          # Android application module
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/arbattle/game/
│       │   ├── MainActivity.kt          # thin coordinator only
│       │   ├── ARBattleApplication.kt
│       │   ├── ar/                      # ARCore: session, tracking, availability
│       │   ├── camera/                  # CameraX preview
│       │   ├── game/                    # MatchManager, GameManager, HitSystem, ScoreSystem
│       │   ├── math/                    # Vector3, Quaternion, Ray, ArenaTransform
│       │   ├── net/                     # WebSocketClient, MultiplayerManager, Protocol
│       │   ├── permission/              # runtime camera permission
│       │   ├── render/                  # GLES3 background + overlay renderers
│       │   └── ui/                      # UIController (all view code)
│       └── res/
├── backend/                      # Rust + Axum authoritative server
│   ├── src/{main,model,state,ws,hit}.rs
│   └── schema.sql                # planned PostgreSQL schema
├── docs/                         # deep-dive documentation
└── local.properties.example
```

Responsibilities are separated on purpose: `MainActivity` wires managers together and
contains no gameplay, AR or view logic. See
[`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

---

## Prerequisites

- **Android Studio** (Koala or newer) **or** JDK 17+ and the Android SDK (API 35)
- A physical Android device with:
  - Android 7.0+ (minSdk 24)
  - a rear camera
  - **Google Play Services for AR** installed, for full AR mode
    (the app still installs and runs in camera-only mode without it)
- **Rust** (stable) to build/run the backend
- Two devices for a real 1v1 match

---

## Setup

### 1. Open in Android Studio

Open the project root. Android Studio will sync Gradle and create `local.properties`.
If it does not, copy the example and point it at your SDK:

```bash
cp local.properties.example local.properties
# edit sdk.dir=...
```

### 2. Set the server URL (optional)

The lobby has a **Match server** field. Defaults come from `local.properties`:

```properties
# Android emulator reaching your PC:
arbattle.serverUrl=ws://10.0.2.2:9001/ws
# Physical device on the same Wi-Fi as your PC:
arbattle.serverUrl=ws://192.168.1.20:9001/ws
```

### 3. Run the backend

```bash
cd backend
cargo run --release
# ARBattle_PORT=9002 cargo run   # optional: change port
```

You should see `AR Battle server listening`. Check with:

```bash
curl http://localhost:9001/health   # -> ok
```

### 4. Build the APK

**Android Studio:** *Build → Build Bundle(s)/APK(s) → Build APK(s)*.

**Command line:**

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Release APK (signed with the debug key by default — replace before any real release):

```bash
./gradlew :app:assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

### 5. Install on a device

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Grant the camera permission when prompted.

---

## Playing a match

1. **Start the server** on one machine both phones can reach.
2. **Player A** opens the app → enters the server URL → **Create room**. A 4-character
   room code appears.
3. **Player B** opens the app → enters the same URL + the room code → **Join room**.
4. Both players point their phone at the **same physical spot** (a wall corner works) and
   each taps **Sync arena**. This aligns the two AR coordinate frames.
5. Both tap **Ready**. **Start match** becomes enabled.
6. Countdown → gameplay. Rotate/step to aim, tap **FIRE** (or volume-down) to shoot.
7. First to drain the opponent's health wins, or the highest health/score when the timer
   expires. **Rematch** returns both players to the lobby.

> **Safety:** play in a clear, obstacle-free area. The game asks you to move physically;
> keep awareness of your real surroundings. Virtual markers are the only targets.

---

## Configuration

### Orientation & 16:9

The activity is locked to `sensorLandscape` and the camera targets a 16:9 resolution
(1280×720), so the feed fills the width in landscape. On devices with a taller aspect
ratio (19.5:9, 20:9) the view fills the screen rather than letterboxing. To force an exact
16:9 play area with black bars, see [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md).

### Match rules

Defaults live in `app/.../game/GameConfig.kt` (client) and
`backend/src/model.rs` (server). The **server wins**: it sends `config` in `room_created`,
`joined` and `match_start`. Tunables include health, damage, fire cooldown, match duration,
respawn behaviour, weapon range and marker radius.

### Feature flags

`app/.../core/AppConfig.kt`:
- `ENABLE_ARCORE` — set `false` to force camera-only mode while iterating on UI/networking.
- `POSE_BROADCAST_HZ`, `WEAPON_RANGE_M`, `PLAYER_MARKER_RADIUS_M`, reconnect policy.

---

## Testing

```bash
# Backend unit tests (hit-detection math)
cd backend && cargo test

# Android lint + unit tests
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug
```

The hit-detection maths is unit-tested on the server
(`backend/src/hit.rs`) and must stay in sync with `app/.../math/Ray.kt`. If they diverge,
players will see "hit" feedback the server rejects.

---

## Documentation

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — modules, threading model, data flow
- [`docs/AR-TRACKING.md`](docs/AR-TRACKING.md) — ARCore setup, arena sync, limitations, Cloud Anchor upgrade path
- [`docs/BACKEND.md`](docs/BACKEND.md) — protocol reference, running/deploying the server
- [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md) — build config, 16:9, flags
- [`docs/PERFORMANCE.md`](docs/PERFORMANCE.md) — mid-range device optimisations
- [`docs/INCOMPLETE.md`](docs/INCOMPLETE.md) — what is not done, and why

---

## License

MIT (see `LICENSE`). ARCore and CameraX are governed by their own licenses.
## Download / distribusi ke teman

Halaman resmi: **https://ar-battle-server.adamalk4.workers.dev/download**
(tombol APK Android + opsi main di browser + QR). APK dihost sebagai static
asset Cloudflare dari `web/ar-battle.apk` (±8,4 MB, di bawah batas 25 MiB/file
Workers Static Assets). APK-nya build debug buat main bareng teman, bukan
Play Store — halaman download sudah menjelaskan izin "sumber tidak dikenal".

Proses rilis APK baru:
1. Naikkan `versionCode`/`versionName` di `app/build.gradle.kts`.
2. `./gradlew assembleDebug`
3. `cp app/build/outputs/apk/debug/app-debug.apk web/ar-battle.apk`
   (file ini gitignored — binary tidak masuk repo, tapi ikut ter-deploy).
4. Update versi + tanggal di `web/download.html`.
5. `cd cloudflare && npm run deploy`, lalu verifikasi
   `curl -I https://ar-battle-server.adamalk4.workers.dev/ar-battle.apk`
   balas 200 dengan ukuran yang benar.
