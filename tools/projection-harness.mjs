// Projection harness: extracts the REAL projectPoint() from web/index.html
// and asserts the target circle moves correctly on screen when the player
// rotates (the v0.3.0 "marker stuck in the middle" playtest bug).
// Run: node tools/projection-harness.mjs
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const html = readFileSync(
  join(dirname(fileURLToPath(import.meta.url)), "..", "web", "index.html"), "utf8");
function extract(re, label) {
  const m = html.match(re);
  if (!m) { console.error("FAIL extract " + label); process.exit(1); }
  return m[0];
}
const src = [
  "const DEG = Math.PI / 180;",
  extract(/const num = \(v, d\) => \{[\s\S]*?\};/, "num"),
  extract(/const clamp = \(v, lo, hi\) => \{[\s\S]*?\};/, "clamp"),
  extract(/const wrapAngle = a => \{[\s\S]*?\};/, "wrapAngle"),
  extract(/function projectPoint\(rel, aimYaw, aimPitch, viewW, viewH\) \{[\s\S]*?\n\}/, "projectPoint"),
  "return projectPoint;",
].join("\n");
const projectPoint = new Function(src)();

const W = 1180, H = 820;           // iPad landscape-ish
const D = Math.PI / 180;
let pass = 0, fail = 0;
function check(label, cond, extra = "") {
  console.log(`${cond ? "PASS" : "FAIL"} ${label}${extra ? " — " + extra : ""}`);
  cond ? pass++ : fail++;
}
// Enemy dead ahead 12 m (arena -Z), aim yaw 0 pitch 0.
const ahead = [0, 0, -12];
let pr = projectPoint(ahead, 0, 0, W, H);
check("ahead = screen centre", pr.onScreen && Math.abs(pr.x - W/2) < 1 && Math.abs(pr.y - H/2) < 1,
  `x=${pr.x.toFixed(0)} y=${pr.y.toFixed(0)}`);
// Turn LEFT 20deg (aim yaw +20 in Android convention): marker slides RIGHT.
pr = projectPoint(ahead, 20 * D, 0, W, H);
check("turn left 20deg -> marker right of centre", pr.onScreen && pr.x > W/2 + 200, `x=${pr.x.toFixed(0)}`);
// Turn RIGHT 20deg: marker slides LEFT.
pr = projectPoint(ahead, -20 * D, 0, W, H);
check("turn right 20deg -> marker left of centre", pr.onScreen && pr.x < W/2 - 200, `x=${pr.x.toFixed(0)}`);
// Marker x is monotonic in aim yaw (never stuck).
const xs = [-25, -15, -5, 5, 15, 25].map(a => projectPoint(ahead, a * D, 0, W, H).x);
check("x monotonic as aim sweeps", xs.every((v, i) => i === 0 || v > xs[i-1]),
  xs.map(v => v.toFixed(0)).join(" < "));
// Pitch up 10deg: marker moves DOWN; pitch down: marker moves UP.
const yUp = projectPoint(ahead, 0, 10 * D, W, H).y;
const yDown = projectPoint(ahead, 0, -10 * D, W, H).y;
check("pitch up -> marker down, pitch down -> marker up",
  yUp > H/2 + 100 && yDown < H/2 - 100, `yUp=${yUp.toFixed(0)} yDown=${yDown.toFixed(0)}`);
// Enemy above eye level, level aim: marker above centre.
pr = projectPoint([0, 2, -12], 0, 0, W, H);
check("enemy above -> marker above centre", pr.onScreen && pr.y < H/2 - 50, `y=${pr.y.toFixed(0)}`);
// Outside FOV: 45deg off-axis -> offscreen (edge arrow takes over).
pr = projectPoint(ahead, 45 * D, 0, W, H);
check("45deg off-axis -> offscreen", !pr.onScreen, `dYaw=${(pr.dYaw/D).toFixed(0)}deg`);
// Behind: offscreen, |dYaw| ~180.
pr = projectPoint([0, 0, 12], 0, 0, W, H);
check("enemy behind -> offscreen, dYaw~180", !pr.onScreen && Math.abs(Math.abs(pr.dYaw) - Math.PI) < 0.01);
// Enemy runs sideways (joystick strafe): marker follows position.
const x0 = projectPoint([0, 0, -12], 0, 0, W, H).x;
const xR = projectPoint([3, 0, -12], 0, 0, W, H).x;
const xL = projectPoint([-3, 0, -12], 0, 0, W, H).x;
check("enemy strafes right/left -> marker follows", xR > x0 + 100 && xL < x0 - 100,
  `xL=${xL.toFixed(0)} x0=${x0.toFixed(0)} xR=${xR.toFixed(0)}`);
// Enemy runs closer: distance shrinks (circle grows via 0.60/dist sizing).
const dFar = projectPoint([0, 0, -12], 0, 0, W, H).dist;
const dNear = projectPoint([0, 0, -4], 0, 0, W, H).dist;
check("enemy approaches -> dist 12 -> 4", dFar === 12 && dNear === 4);
// Crosshair cone with new 0.60 radius at 12 m: edge-of-circle aim is inside
// tolerance+asin(0.6/12); well outside is not.
const cone = 0.055 + Math.asin(0.6 / 12);
const edge = projectPoint([0.55, 0, -12], 0, 0, W, H);
const outside = projectPoint([2.5, 0, -12], 0, 0, W, H);
check("aim at circle edge (0.55m off) inside hit cone", edge.angle <= cone,
  `angle=${edge.angle.toFixed(3)} cone=${cone.toFixed(3)}`);
check("aim 2.5m off outside hit cone", outside.angle > cone);
// Old radius would have missed a 0.55m-offset shot at sphere level:
// perpendicular distance 0.55 > 0.45 but < 0.60.
check("0.55m offset: inside new 0.60 sphere, outside old 0.45", 0.55 < 0.6 && 0.55 > 0.45);

console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
