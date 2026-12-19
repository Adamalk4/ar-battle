#!/usr/bin/env node
/**
 * End-to-end multiplayer smoke test for the AR Battle server.
 *
 * Simulates two Android clients over real WebSockets and asserts the authoritative
 * behaviour: room create/join, ready, arena sync, match start, hit confirmation,
 * cooldown rejection, miss rejection, and the 10 Hz state broadcast.
 *
 * Usage:
 *   node test/e2e.js [ws://host:port/ws]
 * The server must already be running (default ws://127.0.0.1:9011/ws).
 */
const WebSocket = require('ws');

const URL = process.argv[2] || 'ws://127.0.0.1:9011/ws';

function makeClient(name) {
  const ws = new WebSocket(URL);
  const pending = []; // received but not yet consumed
  const waiters = []; // { type, resolve, reject, timer }

  ws.on('message', (data) => {
    const msg = JSON.parse(data.toString());
    const wi = waiters.findIndex((w) => w.type === msg.type);
    if (wi >= 0) {
      const w = waiters.splice(wi, 1)[0];
      clearTimeout(w.timer);
      w.resolve(msg);
      return;
    }
    pending.push(msg);
  });

  const open = new Promise((resolve, reject) => {
    ws.on('open', resolve);
    ws.on('error', reject);
  });

  return {
    name,
    ws,
    open,
    send: (obj) => ws.send(JSON.stringify(obj)),
    close: () => ws.close(),

    /** Resolves with the next message of `type`, waiting up to timeoutMs. */
    next(type, timeoutMs = 8000) {
      const pi = pending.findIndex((m) => m.type === type);
      if (pi >= 0) return Promise.resolve(pending.splice(pi, 1)[0]);

      return new Promise((resolve, reject) => {
        const waiter = {
          type,
          resolve,
          reject,
          timer: setTimeout(() => {
            const wi = waiters.indexOf(waiter);
            if (wi >= 0) waiters.splice(wi, 1);
            reject(new Error(`${name}: timeout waiting for "${type}"`));
          }, timeoutMs),
        };
        waiters.push(waiter);
      });
    },
  };
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let failures = 0;
function check(label, cond, extra = '') {
  const ok = !!cond;
  if (!ok) failures++;
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${label}${extra ? '  (' + extra + ')' : ''}`);
}

(async () => {
  console.log(`Connecting two clients to ${URL}\n`);
  const A = makeClient('Alice');
  const B = makeClient('Bob');
  await Promise.all([A.open, B.open]);

  // 1. Create room
  A.send({ type: 'create_room', name: 'Alice' });
  const created = await A.next('room_created');
  const code = created.room;
  check('create_room -> room_created', created.type === 'room_created' && code && code.length === 4, `code=${code}`);
  check('creator is P1', created.player_id === 'P1');

  // 2. Join room
  B.send({ type: 'join_room', room: code, name: 'Bob' });
  const joined = await B.next('joined');
  const joinedToHost = await A.next('player_joined');
  check('join_room -> joined (guest)', joined.type === 'joined' && joined.player_id === 'P2' && joined.role === 'guest');
  check('host notified player_joined', joinedToHost.player_id === 'P2');

  // 3. Both ready
  A.send({ type: 'ready', value: true });
  B.send({ type: 'ready', value: true });
  const readyA = await A.next('ready_state');
  await B.next('ready_state');
  check('ready_state broadcast', readyA.ready === true);

  // 4. Arena sync
  A.send({ type: 'sync_arena', role: 'host', yaw: 0, pos: [0, 0, 0] });
  B.send({ type: 'sync_arena', role: 'guest', yaw: 0, pos: [1, 0, 0] });
  const sync = await A.next('arena_sync');
  check('arena_sync broadcast', sync.type === 'arena_sync' && Array.isArray(sync.host_pos));

  // 5. Bob publishes a pose 5 m in front of Alice (along -Z)
  B.send({ type: 'pose', pos: [0, 0, -5], yaw: 0, ts: Date.now() });
  await sleep(150);

  // 6. Start match
  A.send({ type: 'start_match' });
  const start = await A.next('match_start');
  check('match_start received', start.type === 'match_start' && start.round >= 1, `round=${start.round}`);

  // Poses during countdown: Alice at origin, Bob 5 m in front.
  A.send({ type: 'pose', pos: [0, 0, 0], yaw: 0, aim: [0, 0, -1], ts: Date.now() });
  B.send({ type: 'pose', pos: [0, 0, -5], yaw: Math.PI, aim: [0, 0, 1], ts: Date.now() });

  // 7. Wait out the 3 s countdown so the match is live
  await sleep(3600);

  // 8. Alice fires straight at Bob -> hit_confirmed
  A.send({ type: 'fire', origin: [0, 0, 0], direction: [0, 0, -1], ts: Date.now() });
  const hit = await A.next('hit_confirmed', 5000);
  check('fire -> hit_confirmed', hit.type === 'hit_confirmed');
  check('hit target is P2', hit.target === 'P2');
  check('body damage 18, not headshot', hit.damage === 18 && hit.headshot === false, `damage=${hit.damage}`);
  check('target health 100 -> 82', hit.target_health === 82, `health=${hit.target_health}`);

  // 9. Cooldown: fire again immediately -> rejected
  A.send({ type: 'fire', origin: [0, 0, 0], direction: [0, 0, -1], ts: Date.now() });
  const cooldown = await A.next('hit_rejected', 5000);
  check('immediate re-fire rejected (cooldown)', cooldown.reason === 'cooldown', `reason=${cooldown.reason}`);

  // 10. Miss: fire away from Bob (after cooldown elapses) -> rejected
  await sleep(600);
  A.send({ type: 'fire', origin: [0, 0, 0], direction: [0, 1, 0], ts: Date.now() });
  const miss = await A.next('hit_rejected', 5000);
  check('shot away from target rejected (miss)', miss.reason === 'miss', `reason=${miss.reason}`);

  // 11. Authoritative state broadcast is flowing (skip lobby/countdown
  // snapshots queued earlier; wait for a live one after the two shots).
  let state = await A.next('state', 3000);
  while (!(state.phase === 'playing' && state.players?.find((pl) => pl.id === 'P1')?.ammo === 10)) {
    state = await A.next('state', 3000);
  }
  check(
    'state broadcast with 2 players + ammo',
    state.type === 'state' && Array.isArray(state.players) && state.players.length === 2 &&
      state.players.find((pl) => pl.id === 'P1')?.ammo === 10 &&
      state.players.every((pl) => pl.reloading === false),
    `ammo=${state.players?.map((pl) => pl.ammo)}`
  );

  console.log(`\n${failures === 0 ? 'ALL CHECKS PASSED' : failures + ' CHECK(S) FAILED'}`);
  A.close();
  B.close();
  process.exit(failures === 0 ? 0 : 1);
})().catch((err) => {
  console.error('E2E ERROR:', err.message);
  process.exit(2);
});