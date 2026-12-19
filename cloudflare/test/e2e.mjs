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
  created.config?.player_marker_radius_m === 0.45 &&
  created.config?.hit_angular_tolerance_rad === 0.055 &&
  created.config?.weapon_range_m === 25 && created.config?.max_players === 8 &&
  created.config?.weapons?.smg?.mag_size === 30 &&
  created.config?.weapons?.sniper?.headshot_damage === 110 &&
  created.spawn_position?.[2] === 6,
  `room=${created.room}`);
const code = created.room;

host.send({ type: "ping", ts: Date.now() });
await host.waitFor("pong");
check("ping -> pong", true);

guest.send({ type: "join_room", room: code.toLowerCase(), name: "Adek (Web)" });
const joined = await guest.waitFor("joined");
check("join_room -> joined P2 guest with roster",
  joined.player_id === "P2" && joined.role === "guest" && joined.players?.length === 2);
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
host.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 0] });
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
host.send({ type: "pose", pos: [0, 1.5, 0], yaw: 0 });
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
host.ws.send('{"type":"fire","origin":[0,1.5,0],"direction":[null,0,0]}');
const invalidFire = await host.waitFor("hit_rejected");
check("fire with null direction -> miss, nothing spent", invalidFire.reason === "miss");

// Extreme pose clamps to 100 m; non-finite pose is ignored (last good kept).
await sleep(60);
host.ws.send('{"type":"pose","pos":[1e308,1.5,0],"yaw":1e308}');
const clamped = await host.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.pos?.[0] === 100);
check("pose 1e308 clamped to 100, yaw finite",
  Number.isFinite(clamped.players.find((pl) => pl.id === "P1").yaw));
await sleep(60);
host.queue = host.queue.filter((m) => m.type !== "state");
host.ws.send('{"type":"pose","pos":[null,1.5,0],"yaw":0}');
const afterNullPose = await host.waitFor("state", 4000);
check("pose with null coord ignored, position unchanged",
  afterNullPose.players.find((pl) => pl.id === "P1").pos[0] === 100 &&
  afterNullPose.players.every((pl) => pl.pos.every(Number.isFinite) && Number.isFinite(pl.health)));
await sleep(60);
host.send({ type: "pose", pos: [0, 1.5, 0], yaw: 0 });

// Pose spam: 100 poses at once are capped server-side, server stays alive.
for (let i = 0; i < 100; i++) host.send({ type: "pose", pos: [0, 1.5, 0], yaw: 0 });
host.send({ type: "ping" });
await host.waitFor("pong");
check("100-pose spam -> server alive, pong answered", true);

// --- Fire: body hit, cooldown, miss, headshot ------------------------------
// Host ammo accounting below: body hit 12->11, cooldown reject (no round
// spent), miss 11->10, headshot 10->9, then 9 sky misses empty the mag.
host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const hit = await host.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
await guest.waitFor("hit_confirmed");
check("host body hit guest 100 -> 82, damage 18, not headshot",
  hit.target === "P2" && hit.damage === 18 && hit.headshot === false && hit.target_health === 82);

host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const cooldown = await host.waitFor("hit_rejected");
check("immediate refire -> cooldown", cooldown.reason === "cooldown");

await sleep(550);
host.send({ type: "fire", origin: [0, 1.5, 0], direction: [1, 0, 0] });
const miss = await host.waitFor("hit_rejected");
check("sideways fire -> miss (round spent)", miss.reason === "miss");

guest.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const guestHit = await guest.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("guest body hit host 100 -> 82",
  guestHit.damage === 18 && guestHit.headshot === false && guestHit.target_health === 82);

// Headshot: aim 0.3 m above guest centre at 6 m. Closest-point offset
// ~0.30 m > 0.22 headshot line; aim angle atan(0.3/6) ~ 0.050 rad is
// inside the 0.055 tolerance, so it hits for 36 (guest 82 -> 46).
await sleep(550);
host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0.3, -6] });
const headshot = await host.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("host headshot guest 82 -> 46, damage 36, headshot true",
  headshot.damage === 36 && headshot.headshot === true && headshot.target_health === 46);

const ammoState = await host.waitFor("state", 8000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.ammo === 9 &&
  m.players?.find((pl) => pl.id === "P2")?.ammo === 11);
check("state shows ammo spent (host 9, guest 11)", !!ammoState);

// --- Empty magazine + reload -------------------------------------------------
for (let i = 0; i < 9; i++) {
  await sleep(500);
  host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 1, 0] });
  const skyMiss = await host.waitFor("hit_rejected");
  if (skyMiss.reason !== "miss") check(`sky miss ${i + 1}/9`, false, skyMiss.reason);
}
check("9 sky misses emptied the magazine (12 accepted shots)", true);

host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const empty = await host.waitFor("hit_rejected");
check("13th shot -> empty", empty.reason === "empty");

host.queue = host.queue.filter((m) => m.type !== "state");
host.send({ type: "reload" });
const reloadingState = await host.waitFor("state", 4000, (m) =>
  m.players?.find((pl) => pl.id === "P1")?.reloading === true);
check("reload -> immediate state reloading:true, ammo 0",
  reloadingState.players.find((pl) => pl.id === "P1").ammo === 0);

host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const reloading = await host.waitFor("hit_rejected");
check("fire during reload -> reloading", reloading.reason === "reloading");

host.queue = host.queue.filter((m) => m.type !== "state");
const reloadedState = await host.waitFor("state", 4000, (m) => {
  const p1 = m.players?.find((pl) => pl.id === "P1");
  return p1?.ammo === 12 && p1?.reloading === false;
});
check("after 1.6s state shows ammo 12 reloading:false", !!reloadedState);

host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const afterReload = await host.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("fire works after reload, guest 46 -> 28",
  afterReload.damage === 18 && afterReload.target_health === 28);

// --- Rematch + disconnect ---------------------------------------------------
host.send({ type: "rematch_request" });
guest.send({ type: "rematch_request" });
const reset = await host.waitFor("rematch_state", 8000, (m) => m.reset === true);
check("rematch both vote -> reset to lobby", reset.reset === true);

// Round 2: health and ammo reset on rematch/match start.
host.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 0] });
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
host.send({ type: "pose", pos: [0, 1.5, 0], yaw: 0 });
guest.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI });
host.queue = host.queue.filter((m) => m.type !== "state");
const state2 = await host.waitFor("state", 8000, (m) => m.phase === "playing");
check("round 2 state: health 100, ammo 12, not reloading",
  state2.players.every((pl) => pl.health === 100 && pl.ammo === 12 && pl.reloading === false));

guest.close();
const left = await host.waitFor("player_left");
check("guest disconnect -> player_left P2", left.player_id === "P2");
host.close();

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
h3.send({ type: "sync_arena", role: "host", yaw: 0, pos: [0, 1.5, 0] });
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
check("FFA join P2/P3/P4 with distinct spawns, roster 4",
  joinedB.player_id === "P2" && joinedC.player_id === "P3" && joinedD.player_id === "P4" &&
  joinedD.players.length === 4 &&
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
B.send({ type: "sync_arena", role: "guest", yaw: 0, pos: [4.24, 1.5, 4.24] });
await A.waitFor("arena_sync");
for (const cl of [A, B, C, D]) cl.send({ type: "ready", value: true });
const startF = await A.waitFor("match_start");
check("FFA auto-start when all 4 ready (no start_match sent)", startF.round === 1);

// Combat poses during countdown.
A.send({ type: "pose", pos: [0, 1.5, 0], yaw: 0, aim: [0, 0, -1] });
B.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI, aim: [0, 0, 1] });
C.send({ type: "pose", pos: [6, 1.5, 0], yaw: 0, aim: [-1, 0, 0] });
D.send({ type: "pose", pos: [3, 1.5, -6], yaw: 0, aim: [-1, 0, 0] });
const liveF = await A.waitFor("state", 8000, (m) => m.phase === "playing");
check("FFA state: 4 players + 4 loot active",
  liveF.players.length === 4 && liveF.loot?.length === 4 &&
  liveF.loot.some((l) => l.id === "loot-1" && l.type === "medkit"));

A.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const hitF = await A.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P1");
check("A pistol hits nearest opponent B 100 -> 82, killed false",
  hitF.target_id === "P2" && hitF.damage === 18 && hitF.killed === false && hitF.target_health === 82);

A.send({ type: "select_weapon", weapon: "sniper" });
const locked = await A.waitFor("error", 8000, (m) => m.code === "weapon_locked");
check("select_weapon during match -> weapon_locked", !!locked);

// Loot: medkit at loot-1 [0,0.2,3]. D full HP -> full_hp, loot stays.
await sleep(60);
D.send({ type: "pose", pos: [0, 1.5, 4], yaw: 0, aim: [0, -1.3, -1] });
await sleep(60);
D.send({ type: "pickup", loot_id: "loot-1" });
const fullHp = await D.waitFor("pickup_result");
check("medkit at full HP -> full_hp", fullHp.ok === false && fullHp.reason === "full_hp");
D.send({ type: "pose", pos: [3, 1.5, -6], yaw: 0, aim: [-1, 0, 0] });

// B (82 HP) picks the medkit -> capped 100.
await sleep(60);
B.send({ type: "pose", pos: [0, 1.5, 4], yaw: 0, aim: [0, -1.3, -1] });
await sleep(60);
B.send({ type: "pickup", loot_id: "loot-1" });
const medkit = await B.waitFor("pickup_result");
check("B medkit pickup 82 -> 100 (cap)", medkit.ok === true && medkit.effect === "medkit" && medkit.hp === 100);
B.send({ type: "pose", pos: [0, 1.5, -6], yaw: Math.PI, aim: [0, 0, 1] });

// Invalid pickup: C teleports far away in pose, loot-2 out of range.
await sleep(60);
C.send({ type: "pose", pos: [20, 1.5, 0], yaw: 0, aim: [-1, 0, 0] });
await sleep(60);
C.send({ type: "pickup", loot_id: "loot-2" });
const tooFar = await C.waitFor("pickup_result");
check("pickup from 17m -> too_far", tooFar.ok === false && tooFar.reason === "too_far");
C.send({ type: "pose", pos: [6, 1.5, 0], yaw: 0, aim: [-1, 0, 0] });

// Weapon loot: loot-3 weapon_smg at [0,0.2,-3], A swaps pistol -> smg.
await sleep(60);
A.send({ type: "pose", pos: [0, 1.5, -2], yaw: 0, aim: [0, -1.3, -1] });
await sleep(60);
A.send({ type: "pickup", loot_id: "loot-3" });
const weaponLoot = await A.waitFor("pickup_result");
check("A weapon_smg loot -> smg ammo 30",
  weaponLoot.ok === true && weaponLoot.effect === "weapon_smg" &&
  weaponLoot.weapon === "smg" && weaponLoot.ammo === 30);
A.send({ type: "pose", pos: [0, 1.5, 0], yaw: 0, aim: [0, 0, -1] });

// SMG cooldown 150ms: B hits A twice with a short wait, ammo 30 -> 28.
B.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const smgHit = await B.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("B smg body hit A 100 -> 90 damage 10", smgHit.damage === 10 && smgHit.target_health === 90);
B.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const smgCooldown = await B.waitFor("hit_rejected");
check("smg immediate refire -> cooldown", smgCooldown.reason === "cooldown");
await sleep(220);
B.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const smgHit2 = await B.waitFor("hit_confirmed", 8000, (m) => m.shooter === "P2");
check("smg refire after 220ms hits A 90 -> 80", smgHit2.target_health === 80);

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
joiners[0].send({ type: "sync_arena", role: "guest", yaw: 0, pos: [4.24, 1.5, 4.24] });
await host9.waitFor("arena_sync");
host9.send({ type: "start_match" }); // nobody ready: host force-start
const forced = await host9.waitFor("match_start");
check("host force-start with 8 players, none ready", forced.round === 1);
host9.close();
for (const cl of joiners) cl.close();

console.log(failures === 0 ? "\nALL PASS" : `\n${failures} FAILURE(S)`);
process.exit(failures === 0 ? 0 : 1);
