// Detection verification harness (client side only).
//
// Part 1 executes the REAL web/index.html <script> under a DOM stub and
// drives renderScene() with simulated match states (virtual markers only).
// Part 2 replicate-checks the Android formulas copied verbatim from
// GameManager.kt / OpponentOverlayView.kt (Kotlin itself is not executed;
// parent builds/installs/screenshots for on-device proof).
//
// Run: node tools/detection-harness.js   (exit 1 on any failure)
"use strict";
const fs = require("fs");
const vm = require("vm");
const path = require("path");

let pass = 0, fail = 0;
function check(name, cond, extra) {
  if (cond) { pass++; console.log("  ok  " + name); }
  else { fail++; console.log("FAIL  " + name + (extra ? "  [" + extra + "]" : "")); }
}

// ---------------------------------------------------------------- DOM stub
class El {
  constructor(tag) {
    this.tagName = tag; this.children = []; this.style = {}; this.dataset = {};
    this._text = ""; this.value = ""; this.disabled = false; this._classes = new Set();
    this.style.setProperty = (k, v) => { this.style[k] = v; };
    const self = this;
    this.classList = {
      add: (...c) => c.forEach(x => self._classes.add(x)),
      remove: (...c) => c.forEach(x => self._classes.delete(x)),
      toggle: (c, force) => { if (force === undefined) force = !self._classes.has(c);
        if (force) self._classes.add(c); else self._classes.delete(c); return force; },
      contains: c => self._classes.has(c),
    };
  }
  set className(v) { this._classes = new Set(String(v).split(/\s+/).filter(Boolean)); }
  get className() { return [...this._classes].join(" "); }
  set textContent(v) { this._text = String(v); this.children = []; }
  get textContent() { return this._text + this.children.map(c => c.textContent).join(""); }
  append(...kids) { kids.forEach(k => this.appendChild(k)); }
  appendChild(k) { this.children.push(k); return k; }
  addEventListener() {}
  querySelectorAll() { return []; }
  querySelector() { return new El("div"); }
  closest() { return null; }
  setAttribute() {}
}

const html = fs.readFileSync(path.join(__dirname, "..", "web", "index.html"), "utf8");
const script = html.match(/<script>([\s\S]*)<\/script>/)[1];

const byId = new Map();
const sandbox = {
  console, URLSearchParams, performance, setTimeout, clearTimeout, setInterval, clearInterval,
  location: { search: "", protocol: "http:", host: "test.local" },
  innerWidth: 1280, innerHeight: 800,
  navigator: {},
  screen: { orientation: { angle: 0 } },
  document: {
    hidden: false, body: new El("body"),
    getElementById: id => { if (!byId.has(id)) byId.set(id, new El("div")); return byId.get(id); },
    createElement: tag => new El(tag),
    addEventListener() {},
  },
  addEventListener() {},
  requestAnimationFrame() {},           // capture only; harness drives frames
  WebSocket: { OPEN: 1 },
};
sandbox.window = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
// Expose the script's internals for state simulation (same code, no edits).
const apiSrc = `;globalThis.__api = {
  els, pools, players, notePlayer, sanitizeLoot, renderScene, project, mergeConfig,
  get phase(){return phase}, set phase(v){phase=v},
  get roomMode(){return roomMode}, set roomMode(v){roomMode=v},
  get myTeam(){return myTeam}, set myTeam(v){myTeam=v},
  get myId(){return myId}, set myId(v){myId=v},
  get arenaSynced(){return arenaSynced}, set arenaSynced(v){arenaSynced=v},
  get spawnPosition(){return spawnPosition}, set spawnPosition(v){spawnPosition=v},
  get lootItems(){return lootItems}, set lootItems(v){lootItems=v},
  get forward(){return forward}, set forward(v){forward=v},
  get useSensor(){return useSensor}, set useSensor(v){useSensor=v},
  get currentWeapon(){return currentWeapon}, set currentWeapon(v){currentWeapon=v},
  get tf(){return tf}, set tf(v){tf=v},
  get myHealth(){return myHealth}, set myHealth(v){myHealth=v},
};`;
vm.runInContext(script + apiSrc, sandbox, { filename: "web/index.html<script>" });
const A = sandbox.__api;
const DEG = Math.PI / 180;

// Forward for yaw (Android convention: 0 = -Z, decreases turning right) + pitch.
const fwd = (yawDeg, pitchDeg) => {
  const y = yawDeg * DEG, p = pitchDeg * DEG;
  return [-Math.sin(y) * Math.cos(p), Math.sin(p), -Math.cos(y) * Math.cos(p)];
};
// Arena pos at bearing (deg right of ahead), elevation, distance from eye [0,1.5,0].
const at = (rightDeg, elevDeg, dist) => {
  const y = -rightDeg * DEG, p = elevDeg * DEG;
  return [-Math.sin(y) * Math.cos(p) * dist, 1.5 + Math.sin(p) * dist,
          -Math.cos(y) * Math.cos(p) * dist];
};

function reset() {
  A.players.clear();
  A.phase = "playing"; A.roomMode = "ffa"; A.myTeam = null; A.myId = "me";
  A.arenaSynced = true; A.spawnPosition = [0, 1.5, 0];
  A.tf = { yaw: 0, t: [0, 0, 0] };
  A.lootItems = []; A.currentWeapon = "pistol"; A.myHealth = 100;
  A.useSensor = true;                    // freeze aim; harness sets forward
  A.forward = fwd(0, 0);
  A.notePlayer({ id: "me", name: "Me", health: 100, connected: true, pos: [0, 1.5, 0] });
}
function frame() { A.renderScene(performance.now()); }
const cross = () => A.els.cross.classList;
const arrowShown = () => A.els.arrow.style.display === "block";
const arrowText = () => A.els.arrow.textContent;
const ambilShown = () => A.els.pickupBtn.style.display === "block";
const oppSlots = () => A.pools.oppPool.filter(s => s.root.style.display === "block");
const lootSlots = () => A.pools.lootPool.filter(s => s.root.style.display === "block");
const addPlayer = (id, pos, extra) => A.notePlayer(Object.assign(
  { id, name: id, health: 64, connected: true, pos }, extra || {}));

console.log("== WEB: real script under DOM stub ==");

// 1. Enemy dead center -> red crosshair, marker with name + HP bar, no arrow.
reset(); addPlayer("Bima", [0, 1.5, -6]); frame();
check("enemy center: crosshair red", cross().contains("on-target"));
check("enemy center: marker shown", oppSlots().length === 1);
check("enemy center: tag name+dist", oppSlots()[0].tag.textContent.includes("Bima") &&
  oppSlots()[0].tag.textContent.includes("6m"), oppSlots()[0].tag.textContent);
check("enemy center: HP bar 64%", oppSlots()[0].hpFill.style.width === "64%");
check("enemy center: no arrow", !arrowShown());

// 2. Enemy behind -> not red, no marker, arrow says behind.
reset(); addPlayer("Bima", [0, 1.5, 6]); frame();
check("enemy behind: not red", !cross().contains("on-target"));
check("enemy behind: no marker", oppSlots().length === 0);
check("enemy behind: arrow 'belakang'", arrowShown() && arrowText().includes("belakang"), arrowText());

// 3. Enemy off-screen right / left -> arrow direction correct.
reset(); addPlayer("Bima", at(71, 0, 6.3)); frame();
check("enemy right off-screen: arrow kanan", arrowShown() && arrowText().includes("kanan"), arrowText());
check("enemy right off-screen: not red", !cross().contains("on-target"));
reset(); addPlayer("Bima", at(-71, 0, 6.3)); frame();
check("enemy left off-screen: arrow kiri", arrowShown() && arrowText().includes("kiri"), arrowText());

// 4. Enemy at screen edge (30 deg right, hfov/2 = 31) -> marker at right edge.
reset(); addPlayer("Bima", at(30, 0, 6)); frame();
check("enemy at edge inside: marker shown", oppSlots().length === 1);
check("enemy at edge inside: x near right edge",
  parseFloat(oppSlots()[0].root.style.left) > 0.9 * 1280, oppSlots()[0].root.style.left);
check("enemy at edge inside: no arrow", !arrowShown());

// 5. Enemy just outside edge (33 deg) -> arrow, no marker.
reset(); addPlayer("Bima", at(33, 0, 6)); frame();
check("enemy just outside edge: arrow kanan", arrowShown() && arrowText().includes("kanan"), arrowText());
check("enemy just outside edge: no marker", oppSlots().length === 0);

// 6/7. Enemy above / below vertical FOV (25 deg, vfov/2 = 20) -> arrow, not invisible.
reset(); addPlayer("Bima", at(0, 25, 6)); frame();
check("enemy above FOV: arrow atas", arrowShown() && arrowText().includes("atas"), arrowText());
check("enemy above FOV: no off-screen marker", oppSlots().length === 0);
reset(); addPlayer("Bima", at(0, -25, 6)); frame();
check("enemy below FOV: arrow bawah", arrowShown() && arrowText().includes("bawah"), arrowText());
check("enemy below FOV: no off-screen marker", oppSlots().length === 0);

// 8. Enemy right AND above -> horizontal direction wins (turn right first).
reset(); addPlayer("Bima", at(60, 25, 6)); frame();
check("enemy right+above: arrow kanan (not atas)",
  arrowShown() && arrowText().includes("kanan"), arrowText());

// 9. Teammate center in VS -> not red, blue friendly marker with HP number.
reset(); A.roomMode = "vs"; A.myTeam = "A";
A.notePlayer({ id: "me", team: "A" });
addPlayer("Sari", [0, 1.5, -6], { team: "A" }); frame();
check("teammate center VS: not red", !cross().contains("on-target"));
check("teammate center VS: blue crosshair (Android parity)", cross().contains("on-teammate"));
check("teammate center VS: friendly marker + HP",
  oppSlots().length === 1 && oppSlots()[0].root.className.includes("friendly") &&
  oppSlots()[0].tag.textContent.includes("HP 64"), oppSlots()[0] && oppSlots()[0].tag.textContent);
check("teammate center VS: no arrow", !arrowShown());

// 10. Enemy center in VS (other team) -> red, enemy marker.
reset(); A.roomMode = "vs"; A.myTeam = "A"; A.notePlayer({ id: "me", team: "A" });
addPlayer("Raka", [0, 1.5, -6], { team: "B" }); frame();
check("enemy center VS: red", cross().contains("on-target"));
check("enemy center VS: enemy marker", oppSlots()[0].root.className.includes("enemy"));

// 11. Teammate off-screen in VS -> no arrow (arrows are enemies only).
reset(); A.roomMode = "vs"; A.myTeam = "A"; A.notePlayer({ id: "me", team: "A" });
addPlayer("Sari", [0, 1.5, 6], { team: "A" }); frame();
check("teammate behind VS: no arrow", !arrowShown());

// 12. Dead enemy center (down, and health=0) -> not red, no marker, no arrow.
reset(); addPlayer("Bima", [0, 1.5, -6], { health: 0, down: true }); frame();
check("dead enemy center: not red", !cross().contains("on-target"));
check("dead enemy center: no marker/arrow", oppSlots().length === 0 && !arrowShown());
reset(); addPlayer("Bima", [0, 1.5, -6], { health: 0, down: false }); frame();
check("health=0 enemy center: not red, no marker",
  !cross().contains("on-target") && oppSlots().length === 0);

// 13. Disconnected enemy center -> not targeted.
reset(); addPlayer("Bima", [0, 1.5, -6], { connected: false }); frame();
check("disconnected enemy: not red, no marker",
  !cross().contains("on-target") && oppSlots().length === 0);

// 14. Countdown phase: enemy center -> marker may show, crosshair not red.
reset(); A.phase = "countdown"; addPlayer("Bima", [0, 1.5, -6]); frame();
check("countdown enemy center: not red", !cross().contains("on-target"));

// 15. Aim cone includes marker angular radius (Android/server formula):
// angle 0.10 rad at 6 m <= 0.055 + asin(0.6/6) = 0.155 -> red.
reset(); addPlayer("Bima", at(0.10 / DEG, 0, 6)); frame();
check("enemy at 0.10 rad/6m: red (tolerance+angular radius)", cross().contains("on-target"));
// angle 0.20 rad at 6 m > cone -> not red.
reset(); addPlayer("Bima", at(0.20 / DEG, 0, 6)); frame();
check("enemy at 0.20 rad/6m: not red", !cross().contains("on-target"));

// 16. Weapon range gates crosshair: pistol 25 m, smg 20 m, sniper 40 m.
reset(); addPlayer("Bima", [0, 1.5, -30]); frame();
check("enemy 30m pistol: not red (out of range)", !cross().contains("on-target"));
reset(); A.currentWeapon = "sniper"; addPlayer("Bima", [0, 1.5, -30]); frame();
check("enemy 30m sniper: red (in range)", cross().contains("on-target"));
reset(); A.currentWeapon = "smg"; addPlayer("Bima", [0, 1.5, -22]); frame();
check("enemy 22m smg: not red (out of range)", !cross().contains("on-target"));

// 17. Loot center, aiming down (FFA) -> AMBIL + green crosshair, marker shown.
reset();
A.lootItems = A.sanitizeLoot([{ id: "l1", type: "medkit", position: [0, 0.2, -3] }]);
A.forward = fwd(0, Math.atan2(-1.3, 3) / DEG); frame();
check("loot aim-down FFA: AMBIL shown", ambilShown() &&
  A.els.pickupBtn.textContent.includes("MEDKIT"), A.els.pickupBtn.textContent);
check("loot aim-down FFA: crosshair green not red",
  cross().contains("on-loot") && !cross().contains("on-target"));
check("loot aim-down FFA: loot marker shown", lootSlots().length === 1);

// 18. Loot behind -> no AMBIL.
reset();
A.lootItems = A.sanitizeLoot([{ id: "l1", type: "medkit", position: [0, 0.2, 3] }]);
A.forward = fwd(0, -23); frame();
check("loot behind: no AMBIL", !ambilShown());

// 19. Loot near crosshair but aim level (not looking down) -> no AMBIL.
reset();
A.lootItems = A.sanitizeLoot([{ id: "l1", type: "medkit", position: [0, 1.05, -4] }]);
A.forward = fwd(0, 0); frame();
check("loot level aim (not down): no AMBIL", !ambilShown());

// 20. Loot in VS -> never AMBIL / marker, even aiming down at it.
reset(); A.roomMode = "vs"; A.myTeam = "A"; A.notePlayer({ id: "me", team: "A" });
A.lootItems = A.sanitizeLoot([{ id: "l1", type: "medkit", position: [0, 0.2, -3] }]);
A.forward = fwd(0, Math.atan2(-1.3, 3) / DEG); frame();
check("loot VS: no AMBIL, no loot marker", !ambilShown() && lootSlots().length === 0);

// 21. Loot too far (>8 m) aiming down at it -> no AMBIL.
reset();
A.lootItems = A.sanitizeLoot([{ id: "l1", type: "ammo", position: [0, 0.2, -9] }]);
A.forward = fwd(0, Math.atan2(-1.3, 9) / DEG); frame();
check("loot 9m aim-down: no AMBIL", !ambilShown());

// 21b. Arrow picks nearest off-screen ENEMY, skipping a nearer teammate.
reset(); A.roomMode = "vs"; A.myTeam = "A"; A.notePlayer({ id: "me", team: "A" });
addPlayer("Sari", [0, 1.5, 3], { team: "A" });
addPlayer("Raka", [0, 1.5, 7], { team: "B" }); frame();
check("arrow skips nearer teammate, points at enemy",
  arrowShown() && arrowText().includes("Raka"), arrowText());

// 21c. Enemy on-screen center + another behind: red AND behind arrow.
reset(); addPlayer("Bima", [0, 1.5, -6]); addPlayer("Raka", [0, 1.5, 6]); frame();
check("center enemy red + behind enemy arrow",
  cross().contains("on-target") && arrowShown() && arrowText().includes("Raka"), arrowText());

// 22. Server config aliases actually reach detection
// (hit_angular_tolerance_rad / player_marker_radius_m / weapon_range_m).
reset();
A.mergeConfig({ hit_angular_tolerance_rad: 0.2, player_marker_radius_m: 0.9, weapon_range_m: 10 });
addPlayer("Bima", at(0.25 / DEG, 0, 6)); frame();
check("config alias tolerance+radius: 0.25 rad/6m red", cross().contains("on-target"));
reset(); addPlayer("Bima", [0, 1.5, -15]); frame();   // weapon_range_m=10 still merged
check("config alias weapon_range_m=10: 15m not red", !cross().contains("on-target"));
A.mergeConfig({ hit_angular_tolerance_rad: 0.055, player_marker_radius_m: 0.6, weapon_range_m: 25 });

// 23. Projection sanity: center projects to screen center; right enemy x > center.
reset();
const pc = A.project([0, 1.5, -6]), pr = A.project([3, 1.5, -6]), pl = A.project([-3, 1.5, -6]);
check("project center = screen center", Math.abs(pc.x - 640) < 1 && Math.abs(pc.y - 400) < 1);
check("project right enemy x>center, left x<center", pr.x > 640 && pl.x < 640);

// ------------------------------------------------ Android formula replica
// Verbatim translations (Kotlin -> JS) of the detection formulas in
// GameManager.isAimOn / lootAimTarget / computeProjection + overlay arrow.
// This checks the math, not the Kotlin compile (parent builds on device).
console.log("== ANDROID: verbatim formula replica (GameManager.kt) ==");
const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));
// isAimOn: angle <= hitAngularToleranceRad + asin(markerRadius / distance),
// distance in (0.01, weaponRange]; dead/disconnected filtered by caller here.
function androidAimOn(angle, distance, rangeM) {
  if (distance < 0.01 || distance > rangeM) return false;
  const angularRadius = Math.asin(clamp(0.6 / distance, 0, 1));
  return angle <= 0.055 + angularRadius;
}
check("android cone 0.10 rad/6m pistol: on", androidAimOn(0.10, 6, 25));
check("android cone 0.20 rad/6m pistol: off", !androidAimOn(0.20, 6, 25));
check("android cone center 30m pistol: off (range)", !androidAimOn(0, 30, 25));
check("android cone center 30m sniper: on (range 40)", androidAimOn(0, 30, 40));
check("android cone center 22m smg: off (range 20)", !androidAimOn(0, 22, 20));

// computeProjection pinhole: focal=(W/2)/tan(65/2 deg); x=cx+right/camZ*focal;
// y=cy-up/camZ*focal; onScreen: camZ>=0.3 and center within [0,W]x[0,H].
function androidProject(right, up, camZ, W, H) {
  const focal = (W / 2) / Math.tan(65 / 2 * DEG);
  if (camZ < 0.3) return { x: W / 2, y: H / 2, onScreen: false };
  const x = W / 2 + right / camZ * focal, y = H / 2 - up / camZ * focal;
  return { x, y, onScreen: x >= 0 && x <= W && y >= 0 && y <= H };
}
const W = 2400, H = 1080;
let p = androidProject(0, 0, 6, W, H);
check("android project center on-screen center", p.onScreen && p.x === W / 2 && p.y === H / 2);
p = androidProject(3, 0, 6, W, H);   // ~26.6 deg right, inside 32.5 half-fov
check("android project right-of-center x>cx on-screen", p.onScreen && p.x > W / 2);
p = androidProject(4.5, 0, 6, W, H); // ~36.9 deg right, outside
check("android project far right off-screen", !p.onScreen && p.x > W);
p = androidProject(0, -3, 6, W, H);  // below aim, outside vertical fov
check("android project below off-screen (y>H)", !p.onScreen && p.y > H);
p = androidProject(0, 0, -6, W, H);  // behind
check("android project behind off-screen", !p.onScreen);

// Arrow direction: front hemisphere uses projected offset (right, -up);
// behind uses bearing (positive = left): (-sin(bearing), -cos(bearing)).
function androidArrowDir(right, up, camZ, bearing) {
  let ux, uy;
  if (camZ >= 0.3) { ux = right; uy = -up; }
  else { ux = -Math.sin(bearing); uy = -Math.cos(bearing); }
  const len = Math.hypot(ux, uy) || 1;
  return [ux / len, uy / len];
}
let d = androidArrowDir(0, -3, 6, 0);        // enemy below screen
check("android arrow below: points down", d[1] > 0.99, d.join(","));
d = androidArrowDir(0, 3, 6, 0);             // enemy above screen
check("android arrow above: points up", d[1] < -0.99, d.join(","));
d = androidArrowDir(4.5, 0, 6, -0.64);       // enemy right edge
check("android arrow right: points right", d[0] > 0.99, d.join(","));
d = androidArrowDir(-4.5, 0, 6, 0.64);       // enemy left edge
check("android arrow left: points left", d[0] < -0.99, d.join(","));
d = androidArrowDir(0, 0, -6, Math.PI);      // directly behind
check("android arrow behind: points down (turn around)", d[1] > 0.99, d.join(","));
d = androidArrowDir(-4, 0, -4, 2.36);        // behind-left
check("android arrow behind-left: down-left", d[0] < -0.6 && d[1] > 0.6, d.join(","));

// lootAimTarget: angle<=0.18, dist<=8, forward.y<=-0.03 (looking down-ish), FFA+playing.
function androidLoot(angle, dist, forwardY, isVs) {
  if (isVs) return false;
  if (forwardY > -0.03) return false;
  return dist >= 0.01 && dist <= 8 && angle <= 0.18;
}
check("android loot aim-down center: AMBIL", androidLoot(0, 3.3, -0.4, false));
check("android loot level aim: no AMBIL", !androidLoot(0.11, 4, 0, false));
check("android loot behind (angle~pi): no AMBIL", !androidLoot(3.0, 3.3, -0.4, false));
check("android loot VS: no AMBIL", !androidLoot(0, 3.3, -0.4, true));
check("android loot 9m: no AMBIL", !androidLoot(0, 9, -0.14, false));

console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
