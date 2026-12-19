// End-to-end protocol test against a running Worker (wrangler dev or deployed).
// Usage: BASE_URL=http://127.0.0.1:8787 node test/e2e.mjs
const BASE = process.env.BASE_URL ?? "http://127.0.0.1:8787";
const WS_URL = BASE.replace(/^http/, "ws") + "/ws";

let failures = 0;
function check(label, cond, extra = "") {
  console.log(`${cond ? "PASS" : "FAIL"} ${label}${extra ? " — " + extra : ""}`);
  if (!cond) failures++;
}

class Client {
  constructor(name) {
    this.name = name;
    this.queue = [];
    this.waiters = [];
    this.ws = new WebSocket(WS_URL);
    this.ws.addEventListener("message", (ev) => {
      const msg = JSON.parse(ev.data);
      const i = this.waiters.findIndex((w) => w.pred(msg));
      if (i >= 0) {
        const [w] = this.waiters.splice(i, 1);
        w.resolve(msg);
      } else {
        this.queue.push(msg);
      }
    });
    this.opened = new Promise((resolve, reject) => {
      this.ws.addEventListener("open", resolve, { once: true });
      this.ws.addEventListener("error", reject, { once: true });
    });
  }
  send(obj) {
    this.ws.send(JSON.stringify(obj));
  }
  waitFor(type, timeoutMs = 8000, pred = () => true) {
    const i = this.queue.findIndex((m) => m.type === type && pred(m));
    if (i >= 0) return Promise.resolve(this.queue.splice(i, 1)[0]);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(
        () => reject(new Error(`${this.name}: timeout waiting for ${type}`)),
        timeoutMs,
      );
      this.waiters.push({
        pred: (m) => m.type === type && pred(m),
        resolve: (m) => {
          clearTimeout(timer);
          resolve(m);
        },
      });
    });
  }
  close() {
    this.ws.close();
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// Joystick-era movement: the server caps pose speed at 4 m/s, so tests
// walk players between positions in 0.35 m steps every 100 ms (3.5 m/s),
// exactly like a client running with the joystick.
async function walkTo(cl, from, to, yaw = 0, aim = undefined) {
  const dist = Math.hypot(to[0] - from[0], to[2] - from[2]);
  const steps = Math.max(1, Math.ceil(dist / 0.35));
  for (let i = 1; i <= steps; i++) {
    const pos = [
      from[0] + (to[0] - from[0]) * (i / steps),
      to[1],
      from[2] + (to[2] - from[2]) * (i / steps),
    ];
    cl.send({ type: "pose", pos, yaw, ...(aim ? { aim } : {}) });
    await sleep(100);
  }
}

// --- HTTP surface -----------------------------------------------------------
const health = await fetch(`${BASE}/health`);
check("GET /health -> ok", health.status === 200 && (await health.text()) === "ok");
const page = await fetch(`${BASE}/`);
const html = await page.text();
check("GET / serves web client", page.status === 200 && html.includes("<title>AR Battle"));
const manifest = await fetch(`${BASE}/manifest.webmanifest`);
check("GET /manifest.webmanifest", manifest.status === 200);
const icon = await fetch(`${BASE}/apple-touch-icon.png`);
check("GET /apple-touch-icon.png", icon.status === 200);
const download = await fetch(`${BASE}/download`);
check("GET /download -> 200 + Cache-Control no-cache",
  download.status === 200 &&
  (download.headers.get("cache-control") ?? "").includes("no-cache"),
  `cache-control=${download.headers.get("cache-control")}`);

// --- Room lifecycle ---------------------------------------------------------
const host = new Client("host");
const guest = new Client("guest");
await Promise.all([host.opened, guest.opened]);

guest.send({ type: "join_room", room: "ZZZZ", name: "Adek (Web)" });
const notFound = await guest.waitFor("error");
check("join unknown room -> room_not_found", notFound.code === "room_not_found");

host.send({ type: "create_room", name: "Adam" });
const created = await host.waitFor("room_created");
check("create_room -> room_created P1 + code + config",
  created.player_id === "P1" && /^[A-Z2-9]{4}$/.test(created.room) &&
  created.config?.damage_per_hit === 18 && created.config?.body_damage === 18 &&
  created.config?.headshot_damage === 36 && created.config?.mag_size === 12 &&
  created.config?.reload_ms === 1600 && created.config?.fire_cooldown_ms === 450 &&
  created.config?.player_marker_radius_m === 0.6 &&
  created.config?.arena_radius_m === 9 && created.config?.max_move_speed_mps === 4 &&
  created.config?.hit_angular_tolerance_rad === 0.055 &&
  created.config?.weapon_range_m === 25 && created.config?.max_players === 8 &&
  created.config?.weapons?.smg?.mag_size === 30 &&
  created.config?.weapons?.sniper?.headshot_damage === 110 &&
  created.config?.server_version === "0.3.1" &&
  JSON.stringify(created.spawn_position) === JSON.stringify([0, 1.5, 6]) &&
  Math.abs(created.spawn_yaw) < 1e-9,
  `room=${created.room}`);
const code = created.room;

host.send({ type: "ping", ts: Date.now() });
await host.waitFor("pong");
check("ping -> pong", true);

guest.send({ type: "join_room", room: code.toLowerCase(), name: "Adek (Web)" });
const joined = await guest.waitFor("joined");
check("join_room -> joined P2 guest opposite host spawn [0,1.5,-6] + spawn_yaw PI",
  joined.player_id === "P2" && joined.role === "guest" && joined.players?.length === 2 &&
  JSON.stringify(joined.spawn_position) === JSON.stringify([0, 1.5, -6]) &&
  Math.abs(Math.abs(joined.spawn_yaw) - Math.PI) < 1e-9 &&
  Math.abs(joined.players.find((pl) => pl.id === "P1").spawn_yaw) < 1e-9 &&
  Math.abs(Math.abs(joined.players.find((pl) => pl.id === "P2").spawn_yaw) - Math.PI) < 1e-9,
  `spawn=${joined.spawn_position} spawn_yaw=${joined.spawn_yaw}`);
const playerJoined = await host.waitFor("player_joined");
check("host gets player_joined", playerJoined.player_id === "P2" && playerJoined.name === "Adek (Web)");

// Regression: one socket, one room (double create/join must not orphan slots).
host.send({ type: "create_room", name: "Adam Lagi" });
const doubleCreate = await host.waitFor("error", 8000, (m) => m.code === "already_in_room");
check("double create_room -> already_in_room", !!doubleCreate);
guest.send({ type: "join_room", room: code, name: "Adek Lagi" });
const doubleJoin = await guest.waitFor("error", 8000, (m) => m.code === "already_in_room");
check("double join_room -> already_in_room", !!doubleJoin);

// --- Sync + ready + start ---------------------------------------------------
host.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
guest.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
const sync = await host.waitFor("arena_sync");
await guest.waitFor("arena_sync");
check("arena_sync broadcast to both", sync.host_yaw === 0 && sync.guest_pos?.[2] === -6);

host.send({ type: "ready", value: true });
guest.send({ type: "ready", value: true });
await host.waitFor("ready_state", 8000, (m) => m.player_id === "P2" && m.ready === true);
check("ready_state broadcast", true);

host.send({ type: "start_match" });
const start = await host.waitFor("match_start");
await guest.waitFor("match_start");
check("match_start round 1 countdown 3000", start.round === 1 && start.starts_in_ms === 3000);

// Poses during countdown so positions are set when play begins.
host.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0 });
guest.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI });

const state = await host.waitFor("state", 8000, (m) => m.phase === "playing");
check("state broadcast 10Hz after countdown, full mags",
  state.players?.length === 2 && state.time_left_ms > 110_000 &&
  state.players.every((pl) => pl.ammo === 12 && pl.reloading === false),
  `time_left_ms=${state.time_left_ms}`);

// --- Regression: join live, malformed/oversize, invalid input, spam -------
const third = new Client("third");
await third.opened;
third.send({ type: "join_room", room: code, name: "Penyusup" });
const joinLive = await third.waitFor("error");
check("join during live match -> in_progress", joinLive.code === "in_progress");
third.close();

host.ws.send("ini bukan json {{");
const badJson = await host.waitFor("error", 8000, (m) => m.code === "bad_message");
check("malformed JSON -> bad_message error, socket stays open", !!badJson);
host.ws.send("x".repeat(20_000));
const tooLarge = await host.waitFor("error", 8000, (m) => m.code === "message_too_large");
check("oversize message -> message_too_large", !!tooLarge);
host.send({ type: "ping" });
await host.waitFor("pong");
check("ping still answered after malformed/oversize", true);

// Non-finite fire direction: rejected as miss, no ammo/cooldown spent
// (the body hit right after must land immediately with a full mag).
host.ws.send('{"type":"fire","origin":[0,1.5,6],"direction":[null,0,0]}');
const invalidFire = await host.waitFor("hit_rejected");
check("fire with null direction -> miss, nothing spent",
  invalidFire.reason === "miss" && invalidFire.shooter === "P1" &&
  invalidFire.shooter_ammo === 12);

// Extreme pose: arena clamp (9 m) + anti-teleport speed cap mean the
// player only steps a fraction of a metre toward the claim, never to it.
// Non-finite pose is ignored (last good kept).
await sleep(60);
host.ws.send('{"type":"pose","pos":[1e308,1.5,0],"yaw":1e308}');
const clamped = await host.waitFor("state", 4000, (m) =>
  (m.players?.find((pl) => pl.id === "P1")?.pos?.[0] ?? 0) > 0.05);
const clampedPos = clamped.players.find((pl) => pl.id === "P1").pos;
check("pose 1e308: arena-clamped + speed-capped step, yaw finite",
  Math.hypot(clampedPos[0], clampedPos[2]) <= 9.001 &&
  Math.hypot(clampedPos[0] - 0, clampedPos[2] - 6) < 1.5 &&
  Number.isFinite(clamped.players.find((pl) => pl.id === "P1").yaw),
  `pos=${clampedPos.map((v) => v.toFixed(2))}`);
await sleep(60);
host.queue = host.queue.filter((m) => m.type !== "state");
host.ws.send('{"type":"pose","pos":[null,1.5,0],"yaw":0}');
const afterNullPose = await host.waitFor("state", 4000);
check("pose with null coord ignored, position unchanged",
  JSON.stringify(afterNullPose.players.find((pl) => pl.id === "P1").pos) ===
    JSON.stringify(clampedPos) &&
  afterNullPose.players.every((pl) => pl.pos.every(Number.isFinite) && Number.isFinite(pl.health)));
// Walk back to spawn (speed cap applies, so step there over ~0.5 s).
for (let i = 0; i < 4; i++) {
  host.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0 });
  await sleep(130);
}

// Pose spam: 100 poses at once are capped server-side, server stays alive.
for (let i = 0; i < 100; i++) host.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0 });
host.send({ type: "ping" });
await host.waitFor("pong");
check("100-pose spam -> server alive, pong answered", true);

// --- Fire: body hit, cooldown, miss, headshot ------------------------------
// Host ammo accounting below: body hit 12->11, cooldown reject (no round
// spent), miss 11->10, headshot 10->9, then 9 sky misses empty the mag.
host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0, -1] });
const hit = await host.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
await guest.waitFor("hit_confirmed");
check("host body hit guest 100 -> 82, damage 18, not headshot, shooter_ammo 11",
  hit.target === "P2" && hit.damage === 18 && hit.headshot === false &&
  hit.target_health === 82 && hit.shooter_ammo === 11);

host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0, -1] });
const cooldown = await host.waitFor("hit_rejected");
check("immediate refire -> cooldown, shooter_ammo unchanged 11",
  cooldown.reason === "cooldown" && cooldown.shooter === "P1" &&
  cooldown.shooter_ammo === 11);

await sleep(550);
host.send({ type: "fire", origin: [0, 1.5, 6], direction: [1, 0, 0] });
const miss = await host.waitFor("hit_rejected");
check("sideways fire -> miss (round spent, shooter_ammo 10)",
  miss.reason === "miss" && miss.shooter === "P1" && miss.shooter_ammo === 10);

guest.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const guestHit = await guest.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("guest body hit host 100 -> 82, shooter_ammo 11",
  guestHit.damage === 18 && guestHit.headshot === false &&
  guestHit.target_health === 82 && guestHit.shooter_ammo === 11);

// Headshot: aim 0.3 m above guest centre at 12 m (spawn to spawn).
// Closest-point offset ~0.30 m > 0.22 headshot line; aim angle
// atan(0.3/12) ~ 0.025 rad is inside the 0.055 tolerance, and 12 m is
// exactly the pistol falloff start, so it hits for 36 (guest 82 -> 46).
await sleep(550);
host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0.3, -12] });
const headshot = await host.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("host headshot guest 82 -> 46, damage 36, headshot true, shooter_ammo 9",
  headshot.damage === 36 && headshot.headshot === true &&
  headshot.target_health === 46 && headshot.shooter_ammo === 9);

const ammoState = await host.waitFor("state", 8000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.ammo === 9 &&
  m.players?.find((pl) => pl.id === "P2")?.ammo === 11);
check("state shows ammo spent (host 9, guest 11)", !!ammoState);

// --- Empty magazine + reload -------------------------------------------------
for (let i = 0; i < 9; i++) {
  await sleep(500);
  host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 1, 0] });
  const skyMiss = await host.waitFor("hit_rejected");
  if (skyMiss.reason !== "miss" || skyMiss.shooter !== "P1" ||
      skyMiss.shooter_ammo !== 8 - i) {
    check(`sky miss ${i + 1}/9`, false,
      `${skyMiss.reason} shooter=${skyMiss.shooter} ammo=${skyMiss.shooter_ammo}`);
  }
}
check("9 sky misses emptied the magazine (12 accepted shots)", true);

host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0, -1] });
const empty = await host.waitFor("hit_rejected");
check("13th shot -> empty, shooter_ammo 0",
  empty.reason === "empty" && empty.shooter === "P1" && empty.shooter_ammo === 0);

host.queue = host.queue.filter((m) => m.type !== "state");
host.send({ type: "reload" });
const reloadingState = await host.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.reloading === true);
check("reload -> immediate state reloading:true, ammo 0",
  reloadingState.players.find((pl) => pl.id === "P1").ammo === 0);

host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0, -1] });
const reloading = await host.waitFor("hit_rejected");
check("fire during reload -> reloading, shooter_ammo 0",
  reloading.reason === "reloading" && reloading.shooter_ammo === 0);

host.queue = host.queue.filter((m) => m.type !== "state");
const reloadedState = await host.waitFor("state", 4000, (m) => {
  const p1 = m.players?.find((pl) => pl.id === "P1");
  return p1?.ammo === 12 && p1?.reloading === false;
});
check("after 1.6s state shows ammo 12 reloading:false", !!reloadedState);

host.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0, -1] });
const afterReload = await host.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("fire works after reload, guest 46 -> 28, shooter_ammo 11",
  afterReload.damage === 18 && afterReload.target_health === 28 &&
  afterReload.shooter_ammo === 11);

// --- Rematch + disconnect ---------------------------------------------------
host.send({ type: "rematch_request" });
guest.send({ type: "rematch_request" });
const reset = await host.waitFor("rematch_state", 8000, (m) => m.reset === true);
check("rematch both vote -> reset to lobby", reset.reset === true);

// Round 2: health and ammo reset on rematch/match start.
host.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
guest.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
await host.waitFor("arena_sync");
await guest.waitFor("arena_sync");
host.send({ type: "ready", value: true });
guest.send({ type: "ready", value: true });
await host.waitFor("ready_state", 8000, (m) => m.player_id === "P2" && m.ready === true);
host.send({ type: "start_match" });
const start2 = await host.waitFor("match_start");
await guest.waitFor("match_start");
check("rematch round 2 starts", start2.round === 2);
host.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0 });
guest.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI });
host.queue = host.queue.filter((m) => m.type !== "state");
const state2 = await host.waitFor("state", 8000, (m) => m.phase === "playing");
check("round 2 state: health 100, ammo 12, not reloading",
  state2.players.every((pl) => pl.health === 100 && pl.ammo === 12 && pl.reloading === false));

guest.close();
const left = await host.waitFor("player_left");
check("guest disconnect -> player_left P2", left.player_id === "P2");
host.close();


// --- iPad playtest regressions: opposite spawns, re-sync, ammo isolation,
// --- aim transform ----------------------------------------------------------
// P1 [0,1.5,6] yaw 0 and P2 [0,1.5,-6] yaw PI face each other. The guest
// (iPad) syncs with an arbitrary device heading (2.1 rad); the client
// transform tfYaw = spawn_yaw - sync_yaw must rotate the device forward
// vector onto arena +Z (toward the host) for the shot to hit.
const hPad = new Client("hPad"), gPad = new Client("gPad");
await Promise.all([hPad.opened, gPad.opened]);
hPad.send({ type: "create_room", name: "PadHost" });
const createdPad = await hPad.waitFor("room_created");
gPad.send({ type: "join_room", room: createdPad.room, name: "PadGuest" });
const joinedPad = await gPad.waitFor("joined");
await hPad.waitFor("player_joined");
check("iPad room: host/guest opposite spawns + spawn_yaw + server_version",
  JSON.stringify(createdPad.spawn_position) === JSON.stringify([0, 1.5, 6]) &&
  Math.abs(createdPad.spawn_yaw) < 1e-9 &&
  JSON.stringify(joinedPad.spawn_position) === JSON.stringify([0, 1.5, -6]) &&
  Math.abs(Math.abs(joinedPad.spawn_yaw) - Math.PI) < 1e-9 &&
  joinedPad.config?.server_version === "0.3.1",
  `guest spawn=${joinedPad.spawn_position} spawn_yaw=${joinedPad.spawn_yaw}`);

// First sync, then a re-sync with corrected headings: the second sync
// must broadcast arena_sync again (a bad first sync is not sticky).
hPad.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
gPad.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
const syncPad1 = await hPad.waitFor("arena_sync");
await gPad.waitFor("arena_sync");
check("iPad first arena_sync guest_yaw 0", syncPad1.guest_yaw === 0);
const guestSyncYaw = 2.1;
hPad.send({ type: "sync_arena", role: "host", yaw: -0.2, pos: [0, 1.5, 6] });
gPad.send({ type: "sync_arena", role: "guest", yaw: guestSyncYaw, pos: [0, 1.5, -6] });
// Each sync_arena broadcasts once both poses exist, so wait for the
// broadcast carrying both new headings, not the intermediate one.
const resyncPred = (m) =>
  Math.abs(m.host_yaw + 0.2) < 1e-9 && Math.abs(m.guest_yaw - guestSyncYaw) < 1e-9;
const resyncPad = await hPad.waitFor("arena_sync", 8000, resyncPred);
const resyncPadGuest = await gPad.waitFor("arena_sync", 8000, resyncPred);
check("re-sync broadcasts arena_sync again with new host/guest yaw to both",
  !!resyncPad && !!resyncPadGuest);

hPad.send({ type: "ready", value: true });
gPad.send({ type: "ready", value: true });
await hPad.waitFor("ready_state", 8000, (m) => m.player_id === "P2" && m.ready === true);
hPad.send({ type: "start_match" });
await hPad.waitFor("match_start");
await gPad.waitFor("match_start");
hPad.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0, aim: [0, 0, -1] });
gPad.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI, aim: [0, 0, 1] });
await hPad.waitFor("state", 8000, (m) => m.phase === "playing");

// Ammo isolation: guest fires 3 sky misses; only P2's magazine drops.
let isolationOk = true;
for (let i = 0; i < 3; i++) {
  if (i > 0) await sleep(550); // pistol cooldown 450 ms
  gPad.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 1, 0] });
  const rej = await gPad.waitFor("hit_rejected");
  if (rej.reason !== "miss" || rej.shooter !== "P2" || rej.shooter_ammo !== 11 - i) {
    isolationOk = false;
    check(`guest sky miss ${i + 1}/3`, false,
      `${rej.reason} shooter=${rej.shooter} ammo=${rej.shooter_ammo}`);
  }
}
const ammoPred = (m) =>
  m.players?.find((pl) => pl.id === "P1")?.ammo === 12 &&
  m.players?.find((pl) => pl.id === "P2")?.ammo === 9;
const isoHostState = await hPad.waitFor("state", 8000, ammoPred);
const isoGuestState = await gPad.waitFor("state", 8000, ammoPred);
check("ammo isolation: guest 3 sky misses, P1 ammo 12 / P2 ammo 9 in both states",
  isolationOk && !!isoHostState && !!isoGuestState);

// iPad aim harness: rotate the device forward (from guest sync yaw) by
// tfYaw = spawn_yaw - sync_yaw; the result must point at the host (+Z).
const forwardFromYaw = (yaw) => [-Math.sin(yaw), 0, -Math.cos(yaw)];
const rotYaw = (a, [x, y, z]) => [
  x * Math.cos(a) + z * Math.sin(a),
  y,
  -x * Math.sin(a) + z * Math.cos(a),
];
const tfYaw = joinedPad.spawn_yaw - guestSyncYaw;
const aimDir = rotYaw(tfYaw, forwardFromYaw(guestSyncYaw));
await sleep(550);
gPad.send({ type: "fire", origin: [0, 1.5, -6], direction: aimDir });
const padHit = await gPad.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("iPad aim transform: guest shot toward host hits 100 -> 82, shooter_ammo 8",
  Math.abs(aimDir[0]) < 1e-9 && Math.abs(aimDir[2] - 1) < 1e-9 &&
  padHit.target_id === "P1" && padHit.damage === 18 &&
  padHit.target_health === 82 && padHit.shooter_ammo === 8,
  `dir=${aimDir.map((v) => v.toFixed(3))}`);
await sleep(550);
gPad.send({
  type: "fire",
  origin: [0, 1.5, -6],
  direction: aimDir.map((v) => -v),
});
const padAway = await gPad.waitFor("hit_rejected");
check("iPad aim facing away (dir negated) -> miss, shooter_ammo 7",
  padAway.reason === "miss" && padAway.shooter === "P2" && padAway.shooter_ammo === 7);

// Re-sync is also allowed mid-match and broadcasts the corrected yaw.
hPad.send({ type: "sync_arena", role: "host", yaw: -0.1, pos: [0, 1.5, 6] });
gPad.send({ type: "sync_arena", role: "guest", yaw: 2.2, pos: [0, 1.5, -6] });
const midPred = (m) =>
  Math.abs(m.host_yaw + 0.1) < 1e-9 && Math.abs(m.guest_yaw - 2.2) < 1e-9;
const midResync = await hPad.waitFor("arena_sync", 8000, midPred);
const midResyncGuest = await gPad.waitFor("arena_sync", 8000, midPred);
check("mid-match re-sync broadcasts arena_sync with new yaw to both",
  !!midResync && !!midResyncGuest);
hPad.close(); gPad.close();

// --- Regression: name sanitising -------------------------------------------
const h2 = new Client("h2");
const g2 = new Client("g2");
await Promise.all([h2.opened, g2.opened]);
h2.send({ type: "create_room", name: "A".repeat(100) + "\u0001\u0002" });
const created2 = await h2.waitFor("room_created");
g2.send({ type: "join_room", room: created2.room, name: "   " });
const joined2 = await g2.waitFor("joined");
check("name capped at 24 chars, blank name defaults to Player",
  joined2.players.find((pl) => pl.id === "P1").name.length === 24 &&
  joined2.players.find((pl) => pl.id === "P2").name === "Player");
h2.close();
g2.close();

// --- Regression: join code-guessing rate limit ------------------------------
const guesser = new Client("guesser");
await guesser.opened;
let notFoundCount = 0;
for (let i = 0; i < 10; i++) {
  guesser.send({ type: "join_room", room: "ZZZZ", name: "Tebak" });
  const err = await guesser.waitFor("error");
  if (err.code === "room_not_found") notFoundCount++;
}
guesser.send({ type: "join_room", room: "ZZZZ", name: "Tebak" });
const limited = await guesser.waitFor("error");
check("10 failed joins -> 11th rate_limited",
  notFoundCount === 10 && limited.code === "rate_limited",
  `notFound=${notFoundCount} 11th=${limited.code}`);
guesser.close();

// --- Regression: host disconnect during countdown ---------------------------
const h3 = new Client("h3");
const g3 = new Client("g3");
await Promise.all([h3.opened, g3.opened]);
h3.send({ type: "create_room", name: "Host3" });
const created3 = await h3.waitFor("room_created");
g3.send({ type: "join_room", room: created3.room, name: "Guest3" });
await g3.waitFor("joined");
h3.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
g3.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
await h3.waitFor("arena_sync");
h3.send({ type: "ready", value: true });
g3.send({ type: "ready", value: true });
await h3.waitFor("ready_state", 8000, (m) => m.player_id === "P2" && m.ready === true);
h3.send({ type: "start_match" });
await g3.waitFor("match_start");
h3.close(); // disconnect inside the 3 s countdown
const leftCountdown = await g3.waitFor("player_left");
const endCountdown = await g3.waitFor("match_end");
check("host disconnect in countdown -> player_left + match_end opponent_left",
  leftCountdown.player_id === "P1" && endCountdown.winner_id === "P2" &&
  endCountdown.reason === "opponent_left");

// Leave clears the socket's room, so the same socket can create a new room.
g3.send({ type: "leave" });
await sleep(200);
g3.send({ type: "create_room", name: "Guest3 Jadi Host" });
const recreated = await g3.waitFor("room_created");
check("leave then create_room on same socket works", recreated.player_id === "P1");
g3.close();

// --- Phase 2: FFA 4 players, weapons, loot ----------------------------------
const A = new Client("A"), B = new Client("B"), C = new Client("C"), D = new Client("D");
await Promise.all([A.opened, B.opened, C.opened, D.opened]);
A.send({ type: "create_room", name: "A" });
const createdF = await A.waitFor("room_created");
B.send({ type: "join_room", room: createdF.room, name: "B" });
const joinedB = await B.waitFor("joined");
C.send({ type: "join_room", room: createdF.room, name: "C" });
const joinedC = await C.waitFor("joined");
D.send({ type: "join_room", room: createdF.room, name: "D" });
const joinedD = await D.waitFor("joined");
check("FFA join P2/P3/P4 opposite-first spawns, roster 4",
  joinedB.player_id === "P2" && joinedC.player_id === "P3" && joinedD.player_id === "P4" &&
  joinedD.players.length === 4 &&
  JSON.stringify(joinedB.spawn_position) === JSON.stringify([0, 1.5, -6]) &&
  JSON.stringify(joinedC.spawn_position) === JSON.stringify([6, 1.5, 0]) &&
  JSON.stringify(joinedD.spawn_position) === JSON.stringify([-6, 1.5, 0]) &&
  Math.abs(Math.abs(joinedB.spawn_yaw) - Math.PI) < 1e-9 &&
  new Set(joinedD.players.map((pl) => pl.spawn_position.join(","))).size === 4);

B.send({ type: "select_weapon", weapon: "railgun" });
const badWeapon = await B.waitFor("error", 8000, (m) => m.code === "invalid_weapon");
check("select unknown weapon -> invalid_weapon", !!badWeapon);
B.send({ type: "select_weapon", weapon: "smg" });
const smgState = await B.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P2")?.weapon === "smg");
check("B select smg in lobby -> weapon smg ammo 30",
  smgState.players.find((pl) => pl.id === "P2").ammo === 30);
D.send({ type: "select_weapon", weapon: "sniper" });
await D.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P4")?.weapon === "sniper");
check("D select sniper in lobby", true);

A.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
B.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
await A.waitFor("arena_sync");
for (const cl of [A, B, C, D]) cl.send({ type: "ready", value: true });
const startF = await A.waitFor("match_start");
check("FFA auto-start when all 4 ready (no start_match sent)", startF.round === 1);

// Combat poses during countdown: A/B at their opposite spawns.
A.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0, aim: [0, 0, -1] });
B.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI, aim: [0, 0, 1] });
C.send({ type: "pose", pos: [6, 1.5, 0], yaw: 0, aim: [-1, 0, 0] });
D.send({ type: "pose", pos: [-6, 1.5, 0], yaw: 0, aim: [-1, 0, 0] });
const liveF = await A.waitFor("state", 8000, (m) => m.phase === "playing");
check("FFA state: 4 players + 4 loot active",
  liveF.players.length === 4 && liveF.loot?.length === 4 &&
  liveF.loot.some((l) => l.id === "loot-1" && l.type === "medkit"));

A.send({ type: "fire", origin: [0, 1.5, 6], direction: [0, 0, -1] });
const hitF = await A.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("A pistol hits nearest opponent B 100 -> 82, killed false",
  hitF.target_id === "P2" && hitF.damage === 18 && hitF.killed === false && hitF.target_health === 82);

A.send({ type: "select_weapon", weapon: "sniper" });
const locked = await A.waitFor("error", 8000, (m) => m.code === "weapon_locked");
check("select_weapon during match -> weapon_locked", !!locked);

// Loot: medkit at loot-1 [0,0.2,3]. D runs there full HP -> full_hp.
await walkTo(D, [-6, 1.5, 0], [0, 1.5, 4], 0, [0, -1.3, -1]);
D.send({ type: "pickup", loot_id: "loot-1" });
const fullHp = await D.waitFor("pickup_result");
check("medkit at full HP -> full_hp", fullHp.ok === false && fullHp.reason === "full_hp");

// D runs to the sniper spot [3,-6] while B (82 HP) runs to the medkit.
await Promise.all([
  walkTo(D, [0, 1.5, 4], [3, 1.5, -6], 0, [-1, 0, 0]),
  walkTo(B, [0, 1.5, -6], [0, 1.5, 4], 0, [0, -1.3, -1]),
]);
B.send({ type: "pickup", loot_id: "loot-1" });
const medkit = await B.waitFor("pickup_result");
check("B medkit pickup 82 -> 100 (cap)", medkit.ok === true && medkit.effect === "medkit" && medkit.hp === 100);

// B runs back to spawn; C runs to the far wall (loot-2 at [3,0.2,0] is
// 12 m from [-9,0], outside the 8 m pickup range); A runs to loot-3.
await Promise.all([
  walkTo(B, [0, 1.5, 4], [0, 1.5, -6], Math.PI, [0, 0, 1]),
  walkTo(C, [6, 1.5, 0], [-9, 1.5, 0], 0, [1, 0, 0]),
  walkTo(A, [0, 1.5, 6], [0, 1.5, -2], 0, [0, -1.3, -1]),
]);
C.send({ type: "pickup", loot_id: "loot-2" });
const tooFar = await C.waitFor("pickup_result");
check("pickup from 12m (far wall) -> too_far", tooFar.ok === false && tooFar.reason === "too_far");

// Weapon loot: loot-3 weapon_smg at [0,0.2,-3], A swaps pistol -> smg.
A.send({ type: "pickup", loot_id: "loot-3" });
const weaponLoot = await A.waitFor("pickup_result");
check("A weapon_smg loot -> smg ammo 30",
  weaponLoot.ok === true && weaponLoot.effect === "weapon_smg" &&
  weaponLoot.weapon === "smg" && weaponLoot.ammo === 30);
await walkTo(A, [0, 1.5, -2], [0, 1.5, 6], 0, [0, 0, -1]);

// SMG cooldown 150ms: B hits A twice with a short wait, ammo 30 -> 28.
// Spawn-to-spawn is 12 m, past the SMG falloff start (8 m): factor
// 1 - 0.4*(12-8)/12 = 0.867, so each body hit deals round(10*0.867)=9.
B.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const smgHit = await B.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("B smg body hit A 100 -> 91 damage 9 (12m falloff), shooter_ammo 29",
  smgHit.damage === 9 && smgHit.target_health === 91 && smgHit.shooter_ammo === 29);
B.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const smgCooldown = await B.waitFor("hit_rejected");
check("smg immediate refire -> cooldown, shooter_ammo unchanged 29",
  smgCooldown.reason === "cooldown" && smgCooldown.shooter === "P2" &&
  smgCooldown.shooter_ammo === 29);
await sleep(220);
B.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const smgHit2 = await B.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("smg refire after 220ms hits A 91 -> 82, shooter_ammo 28",
  smgHit2.target_health === 82 && smgHit2.shooter_ammo === 28);

// Sniper headshot kill credit: D aims 0.3m above B centre from 3m.
D.send({ type: "fire", origin: [3, 1.5, -6], direction: [-3, 0.3, 0] });
const kill = await D.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P4");
check("D sniper headshot kills B, damage 110, killed true",
  kill.target_id === "P2" && kill.damage === 110 && kill.headshot === true &&
  kill.killed === true && kill.target_health === 0);
const killState = await D.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P4")?.score === 1);
const bDown = killState.players.find((pl) => pl.id === "P2");
check("kill credit: D score/kills 1, B deaths 1 alive false",
  killState.players.find((pl) => pl.id === "P4").kills === 1 &&
  bDown.deaths === 1 && bDown.alive === false);

const respawnState = await D.waitFor("state", 6000, (m) => {
  const b = m.players?.find((pl) => pl.id === "P2");
  return b?.deaths === 1 && b?.alive === true && b?.health === 100;
});
const bRespawn = respawnState.players.find((pl) => pl.id === "P2");
check("B respawns after 2.5s at a spawn point (6m ring), ammo refilled",
  Math.abs(Math.hypot(bRespawn.pos[0], bRespawn.pos[2]) - 6) < 0.01 && bRespawn.ammo === 30,
  `pos=${bRespawn.pos}`);

// Player left mid-match: match continues with 3.
C.close();
const leftF = await A.waitFor("player_left", 8000, (m) => m.player_id === "P3");
const contState = await A.waitFor("state", 4000, (m) =>
  m.phase === "playing" && m.players?.length === 3);
check("C leaves mid-match -> match continues with 3 players", !!leftF && !!contState);
D.send({ type: "fire", origin: [3, 1.5, -6], direction: [0, 1, 0] });
const stillLive = await D.waitFor("hit_rejected");
check("match still live after leave (fire judged, sky miss)", stillLive.reason === "miss");
A.close(); B.close(); D.close();

// --- Detection edge cases: behind, collinear, loot behind (FFA 3p) --------
// Virtual markers only: poses place players, fire/pickup are judged
// purely on marker geometry. P1 ammo: behind miss 12->11, collinear
// hit 11->10.
const d1 = new Client("d1"), d2 = new Client("d2"), d3 = new Client("d3");
await Promise.all([d1.opened, d2.opened, d3.opened]);
d1.send({ type: "create_room", name: "D1" });
const createdDet = await d1.waitFor("room_created");
d2.send({ type: "join_room", room: createdDet.room, name: "D2" });
await d2.waitFor("joined");
d3.send({ type: "join_room", room: createdDet.room, name: "D3" });
await d3.waitFor("joined");
d1.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
d2.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
await d1.waitFor("arena_sync");
for (const cl of [d1, d2, d3]) cl.send({ type: "ready", value: true });
await d1.waitFor("match_start");

// Opponent behind: P1 runs to centre, P2 runs behind P1, P3 off to the side.
await d1.waitFor("state", 8000, (m) => m.phase === "playing");
await Promise.all([
  walkTo(d1, [0, 1.5, 6], [0, 1.5, 0], 0, [0, 0, -1]),
  walkTo(d2, [0, 1.5, -6], [0, 1.5, 6], Math.PI, [0, 0, -1]),
]);
d3.send({ type: "pose", pos: [6, 1.5, 0], yaw: 0, aim: [-1, 0, 0] });
d1.queue = [];
const behindShotAt = Date.now();
d1.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const behindMiss = await d1.waitFor("hit_rejected");
check("opponent behind shooter: fire forward -> miss", behindMiss.reason === "miss");
const behindState = await d1.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.ammo === 11);
check("behind shot spent ammo, P2/P3 hp 100",
  behindState.players.find((pl) => pl.id === "P2").health === 100 &&
  behindState.players.find((pl) => pl.id === "P3").health === 100);

// Collinear: P2 near (4 m) and P3 far (9 m) on the same ray; only
// the nearest takes damage.
await Promise.all([
  walkTo(d2, [0, 1.5, 6], [0, 1.5, -4], Math.PI, [0, 0, 1]),
  walkTo(d3, [6, 1.5, 0], [0, 1.5, -9], Math.PI, [0, 0, 1]),
]);
await sleep(Math.max(0, 550 - (Date.now() - behindShotAt)));
d1.queue = [];
d1.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const collinearHit = await d1.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("collinear opponents: nearest P2 hit 100 -> 82, damage 18",
  collinearHit.target_id === "P2" && collinearHit.damage === 18 &&
  collinearHit.target_health === 82);
const collinearState = await d1.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.ammo === 10);
check("collinear: farther P3 untouched hp 100, ammo spent",
  collinearState.players.find((pl) => pl.id === "P3").health === 100 &&
  collinearState.players.find((pl) => pl.id === "P2").health === 82);

// Loot behind: loot-1 medkit at [0,0.2,3]; P1 stands 1 m away (well
// inside pickup range) facing away, so the aim check is what fails.
await walkTo(d1, [0, 1.5, 0], [0, 1.5, 4], 0, [0, 0, 1]);
d1.send({ type: "pickup", loot_id: "loot-1" });
const lootBehind = await d1.waitFor("pickup_result");
check("loot behind player (in range, facing away) -> not_aiming",
  lootBehind.ok === false && lootBehind.reason === "not_aiming");
d1.queue = d1.queue.filter((m) => m.type !== "state");
const lootState = await d1.waitFor("state", 4000);
check("loot-1 still active after not_aiming",
  lootState.loot?.some((l) => l.id === "loot-1" && l.type === "medkit"));
// Aim down at the same loot: aim check passes (full_hp because P1 is
// unhurt; successful aim-down medkit/weapon pickups are covered in
// the FFA scenario above).
await sleep(60);
d1.send({ type: "pose", pos: [0, 1.5, 4], yaw: 0, aim: [0, -1.3, -1] });
await sleep(60);
d1.send({ type: "pickup", loot_id: "loot-1" });
const lootAimDown = await d1.waitFor("pickup_result");
check("aim down at loot-1 passes aim check -> full_hp, loot kept",
  lootAimDown.ok === false && lootAimDown.reason === "full_hp");
d1.close(); d2.close(); d3.close();

// --- Phase 2: room_full at 9th player + host force-start --------------------
const host9 = new Client("host9");
await host9.opened;
host9.send({ type: "create_room", name: "Host9" });
const created9 = await host9.waitFor("room_created");
const joiners = [];
for (let i = 0; i < 7; i++) {
  const cl = new Client(`joiner${i}`);
  await cl.opened;
  cl.send({ type: "join_room", room: created9.room, name: `J${i}` });
  const j = await cl.waitFor("joined");
  if (j.players.length !== i + 2) check(`joiner ${i} roster`, false, `${j.players.length}`);
  joiners.push(cl);
}
const ninth = new Client("ninth");
await ninth.opened;
ninth.send({ type: "join_room", room: created9.room, name: "Kesembilan" });
const full = await ninth.waitFor("error");
check("9th player -> room_full", full.code === "room_full");
ninth.close();

host9.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
joiners[0].send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
await host9.waitFor("arena_sync");
host9.send({ type: "start_match" }); // nobody ready: host force-start
const forced = await host9.waitFor("match_start");
check("host force-start with 8 players, none ready", forced.round === 1);
host9.close();
for (const cl of joiners) cl.close();

// --- Mode VS: 2v2, buy phase, rounds to 4 -----------------------------------
const v1 = new Client("v1"), v2 = new Client("v2"), v3 = new Client("v3"), v4 = new Client("v4");
const vsClients = [v1, v2, v3, v4];
await Promise.all(vsClients.map((cl) => cl.opened));
v1.send({ type: "create_room", name: "V1", mode: "vs" });
const createdVs = await v1.waitFor("room_created");
check("VS create_room -> mode vs, team A, money 0 in lobby, VS spawn + config",
  createdVs.mode === "vs" && createdVs.team === "A" &&
  createdVs.players[0].team === "A" && createdVs.players[0].money === 0 &&
  createdVs.players[0].armor === 0 && createdVs.players[0].medkits === 0 &&
  JSON.stringify(createdVs.spawn_position) === JSON.stringify([-6, 1.5, -4.5]) &&
  Math.abs(createdVs.spawn_yaw + Math.PI / 2) < 1e-9 &&
  createdVs.config?.vs?.rounds_to_win === 4 &&
  createdVs.config?.vs?.round_duration_sec === 100 &&
  createdVs.config?.vs?.buy_ms === 15000 &&
  createdVs.config?.vs?.start_money === 800 &&
  createdVs.config?.vs?.prices?.sniper === 2000 &&
  createdVs.config?.vs?.prices?.medkit === 300 &&
  createdVs.config?.vs?.max_team === 4,
  `room=${createdVs.room}`);

const vsJoins = [
  [v2, "P2", "B", [6, 1.5, -4.5]],
  [v3, "P3", "A", [-6, 1.5, -1.5]],
  [v4, "P4", "B", [6, 1.5, -1.5]],
];
for (const [cl, pid, team, spawn] of vsJoins) {
  cl.send({ type: "join_room", room: createdVs.room, name: pid });
  const j = await cl.waitFor("joined");
  check(`VS join ${pid} auto-balance team ${team} spawn ${spawn}`,
    j.player_id === pid && j.mode === "vs" && j.team === team &&
    JSON.stringify(j.spawn_position) === JSON.stringify(spawn) &&
    Math.abs(j.spawn_yaw - (team === "A" ? -Math.PI / 2 : Math.PI / 2)) < 1e-9);
  const pj = await v1.waitFor("player_joined", 8000, (m) => m.player_id === pid);
  check(`player_joined ${pid} includes team ${team}`, pj.team === team);
}

// switch_team: invalid, success (spawn updates), switch back.
v3.send({ type: "switch_team", team: "C" });
const badTeam = await v3.waitFor("error", 8000, (m) => m.code === "invalid_team");
check("switch_team C -> invalid_team", !!badTeam);
v3.queue = [];
v3.send({ type: "switch_team", team: "B" });
const switched = await v3.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P3")?.team === "B");
check("P3 switch to B -> team B spawn [6,1.5,1.5]",
  JSON.stringify(switched.players.find((pl) => pl.id === "P3").spawn_position) ===
  JSON.stringify([6, 1.5, 1.5]));
v3.queue = [];
v3.send({ type: "switch_team", team: "A" });
const switchedBack = await v3.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P3")?.team === "A");
check("P3 switch back to A -> spawn [-6,1.5,-1.5]",
  JSON.stringify(switchedBack.players.find((pl) => pl.id === "P3").spawn_position) ===
  JSON.stringify([-6, 1.5, -1.5]));

v1.send({ type: "select_weapon", weapon: "sniper" });
const vsLocked = await v1.waitFor("error", 8000, (m) => m.code === "weapon_locked");
check("VS select_weapon in lobby -> weapon_locked", !!vsLocked);

// Arena sync gate, then host force-start (nobody ready) -> buy phase.
v1.send({ type: "sync_arena", role: "host", yaw: -Math.PI / 2, pos: [-6, 1.5, -4.5] });
v2.send({ type: "sync_arena", role: "guest", yaw: Math.PI / 2, pos: [6, 1.5, -4.5] });
await v1.waitFor("arena_sync");
v1.send({ type: "start_match" });
const buyPhase1 = await v1.waitFor("buy_phase", 8000, (m) => m.round === 1);
check("VS start -> buy_phase round 1, 15000ms, score 0-0, mode vs",
  buyPhase1.ends_in_ms === 15000 && buyPhase1.mode === "vs" &&
  buyPhase1.team_score?.A === 0 && buyPhase1.team_score?.B === 0);
const buyState1 = await v1.waitFor("state", 4000, (m) =>
  m.phase === "buy" && m.round === 1 &&
  m.players?.every((pl) => pl.money === 800));
check("buy state: mode vs, money 800 each, loot [], buy_time_left_ms ticking",
  buyState1.mode === "vs" && buyState1.loot?.length === 0 &&
  buyState1.buy_time_left_ms > 0 && buyState1.buy_time_left_ms <= 15000 &&
  buyState1.team_score?.A === 0 && buyState1.team_score?.B === 0);

// Buy: medkit ok (800 -> 500), sniper too expensive, ammo already full.
v1.send({ type: "buy", item: "medkit" });
const buyMedkit = await v1.waitFor("buy_result", 4000, (m) => m.item === "medkit");
check("buy medkit -> ok, money 500, medkits 1",
  buyMedkit.ok === true && buyMedkit.money === 500 && buyMedkit.medkits === 1);
v1.send({ type: "buy", item: "sniper" });
const buySniper = await v1.waitFor("buy_result", 4000, (m) => m.item === "sniper");
check("buy sniper with 500 -> insufficient_funds, money unchanged",
  buySniper.ok === false && buySniper.reason === "insufficient_funds" && buySniper.money === 500);
v1.send({ type: "buy", item: "ammo" });
const buyAmmo = await v1.waitFor("buy_result", 4000, (m) => m.item === "ammo");
check("buy ammo at full mag -> ammo_full",
  buyAmmo.ok === false && buyAmmo.reason === "ammo_full");
v1.send({ type: "buy", item: "railgun" });
const buyBad = await v1.waitFor("buy_result", 4000, (m) => m.item === "railgun");
check("buy railgun -> invalid_item", buyBad.ok === false && buyBad.reason === "invalid_item");
v1.send({ type: "use_medkit" });
const medkitFull = await v1.waitFor("medkit_result");
check("use_medkit at full HP -> full_hp, medkit kept",
  medkitFull.ok === false && medkitFull.reason === "full_hp" && medkitFull.medkits === 1);
v3.send({ type: "switch_team", team: "B" });
const teamLocked = await v3.waitFor("error", 8000, (m) => m.code === "team_locked");
check("switch_team during buy -> team_locked", !!teamLocked);

// Helpers for the four rounds. Positions come from the playing state;
// headshots aim 0.3 m above centre (36 dmg at ~12 m, inside tolerance).
const vsLastShotAt = new Map();
async function vsShoot(client, shooterId, origin, targetId, targetPos, headshot = true) {
  const wait = 520 - (Date.now() - (vsLastShotAt.get(shooterId) ?? 0));
  if (wait > 0) await sleep(wait);
  client.queue = [];
  vsLastShotAt.set(shooterId, Date.now());
  client.send({
    type: "fire",
    origin,
    direction: [
      targetPos[0] - origin[0],
      headshot ? 0.3 : 0,
      targetPos[2] - origin[2],
    ],
  });
  return client.waitFor("hit_confirmed", 8000, (m) => m.shooter === shooterId);
}
async function vsBuyDoneAndPlay(round) {
  for (const cl of vsClients) cl.send({ type: "buy_done" });
  const start = await v1.waitFor("match_start", 8000, (m) => m.round === round);
  check(`round ${round} match_start after all buy_done (mode vs, 3000ms)`,
    start.mode === "vs" && start.starts_in_ms === 3000 &&
    start.team_score?.A === round - 1 && start.team_score?.B === 0);
  for (const cl of vsClients) cl.queue = [];
  const live = await v1.waitFor("state", 8000, (m) =>
    m.phase === "playing" && m.round === round);
  check(`round ${round} playing: time_left ~100s, loot [], buy_time_left 0`,
    live.time_left_ms > 90_000 && live.time_left_ms <= 100_000 &&
    live.loot?.length === 0 && live.buy_time_left_ms === 0);
  return new Map(live.players.map((pl) => [pl.id, pl.pos]));
}
async function vsKillBothEnemies(round, pos) {
  for (const targetId of ["P2", "P4"]) {
    let hit = null;
    for (let i = 0; i < 3; i++) {
      hit = await vsShoot(v1, "P1", pos.get("P1"), targetId, pos.get(targetId));
    }
    check(`round ${round} P1 headshots ${targetId} x3 -> killed, damage 36`,
      hit.target_id === targetId && hit.damage === 36 &&
      hit.headshot === true && hit.killed === true && hit.target_health === 0);
  }
}

// Round 1: teammate blocks shot to enemy, friendly fire, no-loot
// pickup, then wipe team B. P1 ammo: block 12->11, friendly 11->10.
const pos1 = await vsBuyDoneAndPlay(1);
// Detection: teammate P3 poses collinear between P1 [-6,1.5,-4.5] and
// enemy P2 [6,1.5,-4.5]. Nearest player in the cone is the teammate,
// so the shot must be blocked, not pass through to the enemy.
await walkTo(v3, pos1.get("P3"), [0, 1.5, -4.5], 0, [1, 0, 0]);
v1.queue = [];
const blockShotAt = Date.now();
vsLastShotAt.set("P1", blockShotAt);
v1.send({ type: "fire", origin: pos1.get("P1"), direction: [1, 0, 0] });
const blocked = await v1.waitFor("hit_rejected");
check("VS teammate collinear in front of enemy blocks shot -> friendly_fire",
  blocked.reason === "friendly_fire");
const afterBlock = await v1.waitFor("state", 4000, (m) =>
  m.phase === "playing" && m.round === 1 &&
  m.players?.find((pl) => pl.id === "P1")?.ammo === 11);
check("blocked shot spent ammo, enemy P2 and teammate P3 hp 100",
  afterBlock.players.find((pl) => pl.id === "P2").health === 100 &&
  afterBlock.players.find((pl) => pl.id === "P3").health === 100);
// P3 runs back to spawn, then the plain friendly-fire shot at P3.
await walkTo(v3, [0, 1.5, -4.5], pos1.get("P3"), 0, [1, 0, 0]);
await sleep(Math.max(0, 550 - (Date.now() - blockShotAt)));
v1.queue = [];
vsLastShotAt.set("P1", Date.now());
v1.send({
  type: "fire",
  origin: pos1.get("P1"),
  direction: [pos1.get("P3")[0] - pos1.get("P1")[0], 0, pos1.get("P3")[2] - pos1.get("P1")[2]],
});
const friendly = await v1.waitFor("hit_rejected");
check("P1 shoots teammate P3 -> friendly_fire", friendly.reason === "friendly_fire");
const afterFriendly = await v1.waitFor("state", 4000, (m) =>
  m.phase === "playing" && m.round === 1 &&
  m.players?.find((pl) => pl.id === "P1")?.ammo === 10);
check("friendly fire spent ammo, P3 hp unchanged 100",
  afterFriendly.players.find((pl) => pl.id === "P3").health === 100);
v1.send({ type: "pickup", loot_id: "loot-1" });
const noLoot = await v1.waitFor("pickup_result");
check("VS pickup -> no_loot", noLoot.ok === false && noLoot.reason === "no_loot");
await vsKillBothEnemies(1, pos1);
const roundEnd1 = await v1.waitFor("round_end", 8000, (m) => m.round === 1);
check("round_end 1: winner A, team_wipe, score 1-0",
  roundEnd1.winner_team === "A" && roundEnd1.reason === "team_wipe" &&
  roundEnd1.team_score?.A === 1 && roundEnd1.team_score?.B === 0);
const buyPhase2 = await v1.waitFor("buy_phase", 8000, (m) => m.round === 2);
check("buy_phase round 2 after round_end", buyPhase2.ends_in_ms === 15000);
// Money: P1 500 + 2 kill rewards (600) + win 1400 = 2500; P3 800+1400;
// losers 800+900 = 1700.
const buyState2 = await v1.waitFor("state", 4000, (m) =>
  m.phase === "buy" && m.round === 2 &&
  m.players?.find((pl) => pl.id === "P1")?.money === 2500);
const moneyOf = (st, id) => st.players.find((pl) => pl.id === id).money;
check("round 2 money: P1 2500, P3 2200, losers P2/P4 1700, hp reset",
  moneyOf(buyState2, "P3") === 2200 && moneyOf(buyState2, "P2") === 1700 &&
  moneyOf(buyState2, "P4") === 1700 &&
  buyState2.players.every((pl) => pl.health === 100 && pl.alive === true));

// Rounds 2-4: same wipe each round; round 2 medkit heal, round 3 armor.
for (let round = 2; round <= 4; round++) {
  if (round === 3) {
    // P3 money: 2200 + win 1400 (round 2) = 3600; armor costs 600.
    v3.send({ type: "buy", item: "armor" });
    const buyArmor = await v3.waitFor("buy_result", 4000, (m) => m.item === "armor");
    check("P3 buys armor round 3 -> ok, armor 50, money 3000",
      buyArmor.ok === true && buyArmor.armor === 50 && buyArmor.money === 3000);
  }
  if (round === 4) {
    v1.queue = [];
    const buyState4 = await v1.waitFor("state", 4000, (m) =>
      m.phase === "buy" && m.round === 4);
    check("survivor P3 keeps armor 32 into round 4; dead P2 back to pistol/armor 0",
      buyState4.players.find((pl) => pl.id === "P3").armor === 32 &&
      buyState4.players.find((pl) => pl.id === "P2").weapon === "pistol" &&
      buyState4.players.find((pl) => pl.id === "P2").armor === 0);
  }
  const pos = await vsBuyDoneAndPlay(round);
  if (round === 2) {
    const hurt = await vsShoot(v2, "P2", pos.get("P2"), "P1", pos.get("P1"), false);
    check("round 2 P2 body-hits P1 100 -> 82 (armor_damage 0)",
      hurt.damage === 18 && hurt.armor_damage === 0 && hurt.hp_damage === 18 &&
      hurt.target_health === 82 && hurt.target_armor === 0);
    v1.queue = [];
    v1.send({ type: "use_medkit" });
    const healed = await v1.waitFor("medkit_result");
    check("use_medkit 82 -> 100 (cap), medkits 0",
      healed.ok === true && healed.hp === 100 && healed.medkits === 0);
  }
  if (round === 3) {
    const armored = await vsShoot(v2, "P2", pos.get("P2"), "P3", pos.get("P3"), false);
    check("armor absorbs hit: armor_damage 18, hp_damage 0, target_armor 32, hp 100",
      armored.damage === 18 && armored.armor_damage === 18 &&
      armored.hp_damage === 0 && armored.target_armor === 32 &&
      armored.target_health === 100);
  }
  await vsKillBothEnemies(round, pos);
  const roundEnd = await v1.waitFor("round_end", 8000, (m) => m.round === round);
  check(`round_end ${round}: winner A, score ${round}-0`,
    roundEnd.winner_team === "A" && roundEnd.reason === "team_wipe" &&
    roundEnd.team_score?.A === round && roundEnd.team_score?.B === 0);
  if (round < 4) {
    const nextBuy = await v1.waitFor("buy_phase", 8000, (m) => m.round === round + 1);
    check(`buy_phase round ${round + 1}`, nextBuy.mode === "vs");
  }
}
const vsEnd = await v1.waitFor("match_end", 8000, (m) => m.mode === "vs");
check("match_end: winner_team A, winner_id null, reason rounds, score 4-0",
  vsEnd.winner_team === "A" && vsEnd.winner_id === null &&
  vsEnd.reason === "rounds" && vsEnd.team_score?.A === 4 &&
  vsEnd.team_score?.B === 0 && vsEnd.standings?.length === 4);
for (const cl of vsClients) cl.close();

// --- Movement (v0.3.1 joystick): run, arena clamp, speed cap, big circle --
{
  const m1 = new Client("move-host");
  const m2 = new Client("move-guest");
  await Promise.all([m1.opened, m2.opened]);
  m1.send({ type: "create_room", name: "Lari" });
  const mCreated = await m1.waitFor("room_created");
  m2.send({ type: "join_room", room: mCreated.room, name: "Kejar (Web)" });
  await m2.waitFor("joined");
  m1.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 6] });
  m2.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [0, 1.5, -6] });
  await m1.waitFor("arena_sync");
  m1.send({ type: "ready", value: true });
  m2.send({ type: "ready", value: true });
  await sleep(300);
  m1.send({ type: "start_match" });
  await m1.waitFor("match_start");
  m1.send({ type: "pose", pos: [0, 1.5, 6], yaw: 0 });
  m2.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI });
  await m1.waitFor("state", 8000, (m) => m.phase === "playing");
  const posOf = (st, id) => st.players.find((pl) => pl.id === id).pos;
  const latestState = async (cl) => {
    cl.queue = cl.queue.filter((m) => m.type !== "state");
    return cl.waitFor("state", 4000);
  };
  // P2 runs toward P1: z -6 -> -3 in 10 pose steps of 0.3 m (3 m/s).
  for (let i = 1; i <= 10; i++) {
    m2.send({ type: "pose", pos: [0, 1.5, -6 + i * 0.3], yaw: Math.PI });
    await sleep(100);
  }
  let st = await latestState(m1);
  check("P2 joystick run: state pos z -6 -> ~-3 (marker follows)",
    posOf(st, "P2")[2] > -3.4 && posOf(st, "P2")[2] < -2.6,
    `P2 pos=${posOf(st, "P2").map((v) => v.toFixed(2))}`);
  // Anti-teleport: one pose claiming the far side moves P2 < 1 m.
  const before = posOf(st, "P2").slice();
  m2.send({ type: "pose", pos: [8, 1.5, 8], yaw: Math.PI });
  await sleep(150);
  st = await latestState(m1);
  const teleStep = Math.hypot(posOf(st, "P2")[0] - before[0],
    posOf(st, "P2")[2] - before[2]);
  check("anti-teleport: far pose claim steps < 1 m", teleStep < 1,
    `step=${teleStep.toFixed(2)}m`);
  // Arena clamp: keep claiming far outside; radius never exceeds 9 m and
  // P2 ends up near the wall.
  for (let i = 0; i < 30; i++) {
    m2.send({ type: "pose", pos: [50, 1.5, 50], yaw: Math.PI });
    await sleep(100);
  }
  st = await latestState(m1);
  const wallPos = posOf(st, "P2");
  const wallR = Math.hypot(wallPos[0], wallPos[2]);
  check("arena clamp: radius <= 9 m at the wall", wallR <= 9.001 && wallR > 8,
    `pos=${wallPos.map((v) => v.toFixed(2))} r=${wallR.toFixed(2)}`);
  // Big target circle: P1 shoots at P2's circle edge. Aim 0.55 m to the
  // side of P2's centre at ~12 m: inside the new 0.60 m sphere (a miss
  // under the old 0.45 m radius at sphere level; tolerance cone also
  // covers it, so this asserts the combined cone end-to-end).
  // First walk P2 back near spawn for a clean 12 m shot.
  for (let i = 0; i < 40; i++) {
    m2.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI });
    await sleep(100);
    st = await latestState(m1);
    if (Math.hypot(posOf(st, "P2")[0], posOf(st, "P2")[2] + 6) < 0.4) break;
  }
  check("P2 runs back to spawn area", Math.hypot(posOf(st, "P2")[0],
    posOf(st, "P2")[2] + 6) < 0.6, `P2 pos=${posOf(st, "P2").map((v) => v.toFixed(2))}`);
  const p2 = posOf(st, "P2");
  // Direction from P1 [0,1.5,6] to a point 0.55 m right of P2's centre.
  const aimPoint = [p2[0] + 0.55, 1.5, p2[2]];
  const dir = [aimPoint[0] - 0, 0, aimPoint[2] - 6];
  const dl = Math.hypot(dir[0], dir[2]);
  m1.send({ type: "fire", origin: [0, 1.5, 6],
    direction: [dir[0] / dl, 0, dir[2] / dl] });
  const edgeHit = await m1.waitFor("hit_confirmed", 4000,
    (m) => m.shooter === "P1").catch(() => null);
  check("edge-of-circle shot (0.55 m off centre) hits with 0.60 m radius",
    !!edgeHit && edgeHit.target === "P2" && edgeHit.headshot === false);
  // Headshot still works: aim 0.4 m above centre.
  await sleep(500);
  const hsDir = [p2[0], 0.4, p2[2] - 6];
  const hl = Math.hypot(hsDir[0], hsDir[1], hsDir[2]);
  m1.send({ type: "fire", origin: [0, 1.5, 6],
    direction: [hsDir[0] / hl, hsDir[1] / hl, hsDir[2] / hl] });
  const hsHit = await m1.waitFor("hit_confirmed", 4000,
    (m) => m.shooter === "P1").catch(() => null);
  check("headshot zone still hits (damage 36)", !!hsHit &&
    hsHit.headshot === true && hsHit.damage === 36);
  m1.close();
  m2.close();
}

console.log(failures === 0 ? "\nALL PASS" : `\n${failures} FAILURE(S)`);
process.exit(failures === 0 ? 0 : 1);
