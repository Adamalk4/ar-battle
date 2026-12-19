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
  created.config?.damage_per_hit === 12 && created.config?.fire_cooldown_ms === 450,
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

const state = await host.waitFor("state", 8000);
check("state broadcast 10Hz after countdown",
  state.players?.length === 2 && state.time_left_ms > 110_000,
  `time_left_ms=${state.time_left_ms}`);

// --- Fire: hit, cooldown, miss ---------------------------------------------
host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const hit = await host.waitFor("hit_confirmed");
await guest.waitFor("hit_confirmed");
check("host fire hits guest 100 -> 88",
  hit.shooter === "P1" && hit.target === "P2" && hit.damage === 12 && hit.target_health === 88);

host.send({ type: "fire", origin: [0, 1.5, 0], direction: [0, 0, -1] });
const cooldown = await host.waitFor("hit_rejected");
check("immediate refire -> cooldown", cooldown.reason === "cooldown");

await sleep(550);
host.send({ type: "fire", origin: [0, 1.5, 0], direction: [1, 0, 0] });
const miss = await host.waitFor("hit_rejected");
check("sideways fire -> miss", miss.reason === "miss");

guest.send({ type: "fire", origin: [0, 1.5, -6], direction: [0, 0, 1] });
const guestHit = await guest.waitFor("hit_confirmed");
check("guest fire hits host 100 -> 88",
  guestHit.shooter === "P2" && guestHit.target_health === 88);

// --- Rematch + disconnect ---------------------------------------------------
host.send({ type: "rematch_request" });
guest.send({ type: "rematch_request" });
const reset = await host.waitFor("rematch_state", 8000, (m) => m.reset === true);
check("rematch both vote -> reset to lobby", reset.reset === true);

guest.close();
const left = await host.waitFor("player_left");
check("guest disconnect -> player_left P2", left.player_id === "P2");
host.close();

console.log(failures === 0 ? "\nALL PASS" : `\n${failures} FAILURE(S)`);
process.exit(failures === 0 ? 0 : 1);
