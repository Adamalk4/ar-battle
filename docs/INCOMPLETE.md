# What is incomplete (and why)

This project is a **foundation**, not a finished game. Everything below is either not built,
partially built, or deliberately deferred. Nothing here is faked or papered over — if a feature
isn't authoritative or doesn't work, it's listed.

---

## Not server-authoritative yet

### Virtual health pickups
- **Status:** client-side only.
- The client spawns pickups (`GameManager.spawnTargets`) and removes them locally on proximity.
- The server **ignores** `pickup` messages (it logs them). It does not know pickup positions, so it
  cannot validate collection or apply the heal.
- **To finish:** the server should own pickup spawning (deterministic from the room seed), include
  them in `state`, validate `pickup` messages against distance, and apply `pickup_heal_amount`.

### Hit prediction rollback
- **Status:** mostly moot online, implemented for offline.
- Online, the client does **not** pre-credit score; it waits for `hit_confirmed`. So there's nothing
  to roll back. `ScoreSystem.rollBackPredictedHit` exists for the offline-practice → online
  transition but is not exercised in the normal online path.
- If you add client-side predicted scoring online, wire `hit_rejected` to the rollback.

---

## Not implemented

### Persistence (PostgreSQL)
- **Status:** schema only (`backend/schema.sql`), no code.
- The server keeps all rooms/matches in memory; restarting loses everything.
- **To finish:** add `sqlx` (features `postgres`, `runtime-tokio`, `uuid`), a repository module, and
  write `match_end` rows + `match_events` audit rows. The schema already models matches,
  participants, and a per-hit audit log for anti-cheat review.

### Matchmaking
- **Status:** not built. Rooms are join-by-code only.
- **To finish:** a queue endpoint, MMR/rating, and automatic room assignment. The room registry is
  the natural place to hang this.

### Accounts / leaderboards / names
- **Status:** not built. Players send a display name (currently `"Player"`); there are no accounts.
- The `players` table in the schema is ready for persistent profiles.

### ARCore Cloud Anchors
- **Status:** not used. Arena alignment is the yaw-only calibration described in AR-TRACKING.md.
- **Why:** Cloud Anchors need a Google Cloud project + API key, blocking offline/local dev.
- **To finish:** see the upgrade path in `AR-TRACKING.md` §5.

### True cross-device world alignment beyond yaw
- **Status:** yaw-only; pitch/roll/scale uncorrected; no drift correction.
- **Consequence:** steep phone angles offset the enemy marker vertically; long matches drift.
- **To finish:** Cloud Anchors, or a periodic re-sync, or IMU-assisted pitch/roll alignment.

### Real-player detection
- **Status:** deliberately absent. ARCore does not detect humans, and the game must not pretend it
  does. The opponent is a virtual marker positioned from server state. This is a **safety**
  decision, not a gap to close.

### Surface placement / plane rendering
- **Status:** disabled (`PlaneFindingMode.DISABLED`).
- The game places virtual objects by arena math, not by scanning real surfaces. If you want
  "place a target on that table", re-enable planes and use `Frame.hitTest`.

### iOS
- **Status:** not built. Android only.

### TLS / production deployment
- **Status:** plain `ws://`. No TLS, no reverse-proxy config, no horizontal scaling.
- See `BACKEND.md` → Deployment notes.

---

## Partially built / rough edges

- **Room-code length** is 4 characters. Fine for friends; consider longer codes or rate limiting for
  public lobbies.
- **Idle rooms** are not garbage-collected. Add a reaper using `Room.created_at` if needed.
- **Player names** are a fixed `"Player"`; there's no name input in the lobby yet.
- **Reconnect mid-match** reconnects the socket but does not rejoin the in-progress match state
  cleanly; a player who disconnects mid-match currently causes the match to end
  (`opponent_left`). Proper reconnection tokens are future work.
- **Sound & haptics** are absent. The `earshot`/`real-sound` skills can add SFX later.
- **Settings screen** (rules, sensitivity, quality) is not built; everything is via config files.

---

## Deliberate design choices (not gaps)

These look like omissions but are intentional:

1. **No real-body targeting.** Virtual markers only. The camera is a background, never a weapon
   system aimed at people.
2. **CameraX *or* ARCore, never both.** They can't share the sensor; the app picks one mode.
3. **Yaw-only arena sync by default.** Works on two plain devices with zero cloud setup; the
   Cloud Anchor upgrade is documented, not required.
4. **JSON protocol.** Small and human-diffable; easier to keep client/server in sync than a binary
   schema at this stage.
5. **Debug-key-signed release APK.** So `assembleRelease` is installable out of the box for testing;
   replace before publishing.

---

## Suggested next steps (in order of value)

1. Server-authoritative pickups (closes the biggest correctness gap).
2. Persistent match history via the existing schema.
3. Proper mid-match reconnection.
4. Cloud Anchors for drift-free alignment.
5. Matchmaking + accounts.
6. Sound/haptics and a settings screen.