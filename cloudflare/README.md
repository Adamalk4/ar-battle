# AR Battle di Cloudflare Workers

> **Status: LIVE (produksi).** https://ar-battle-server.adamalk4.workers.dev
> — `/health` ok, e2e publik dua klien 19/19 lulus (2026-12-19).
> Android default-nya `wss://ar-battle-server.adamalk4.workers.dev/ws`,
> iPad/browser buka URL https-nya. Render minta kartu dan trial Railway
> Adam sudah habis, jadi Cloudflare ini yang dipakai; server Rust LAN di
> `../backend` cuma cadangan lokal.

Server game AR Battle versi Cloudflare: Worker + Durable Objects, jalan di
Workers Free plan, tanpa kartu, tanpa VPS, laptop nggak perlu nyala.
Protokolnya sama persis dengan server Rust di `../backend`, jadi app Android
dan web client (iPad/browser) bisa nyambung tanpa berubah cara mainnya.

## Arsitektur

- **`Room`** — satu Durable Object per room, dialamatkan pakai
  `idFromName(kodeRoom)`. Semua aturan game ada di sini: create/join room,
  sync arena, ready, countdown, pose, validasi tembakan (cooldown 450 ms,
  damage badan 18 / headshot 36, radius marker 0,45 m, toleransi sudut
  0,055 rad, range 25 m), magasin 12 peluru + reload 1600 ms
  server-authoritative, HP/skor/ronde/timer 120 detik, respawn, rematch,
  disconnect.
  State room disimpan di storage Durable Object tiap ada perubahan penting,
  jadi match nggak hilang kalau object-nya sempat hibernasi/evict.
- **`Hub`** — satu Durable Object hibernatable yang megang semua socket.
  Perlu ada karena client baru ngasih tahu kode room di pesan pertama
  (`create_room`/`join_room`) setelah socket kebuka, jadi Worker nggak bisa
  langsung ngarahin koneksi ke object room-nya. Identitas per socket
  (`connId`, kode room, player id) disimpan di attachment WebSocket, aman
  dari hibernasi. Hub nerusin pesan ke `Room` yang benar, dan `Room`
  ngirim balik lewat Hub.
- **Web client** diserve dari folder `../web` pakai Workers Static Assets.
  `GET /` halaman game, `GET /health` -> `ok`, `GET /ws` WebSocket.
  Karena satu origin, web client otomatis pakai `wss://<host>/ws` dan
  kamera Safari aman (HTTPS beneran).

## Protokol senjata (Phase 1)

- **Damage**: badan 18, headshot 36. Headshot kalau titik terdekat ray ke
  pusat target > 0,22 m di atas pusat target. Falloff jarak: penuh sampai
  12 m, lalu turun linear ke 60% di 25 m (`damage = max(1, round(base *
  (1 - 0,4*(jarak-12)/13)))` untuk jarak > 12 m).
- **`hit_confirmed`** sekarang bawa `damage` (int, sesudah falloff) dan
  `headshot` (bool), di samping field lama `shooter`/`target`/`target_health`,
  plus `shooter_ammo` (sisa magasin penembak sesudah tembakan). Semua
  `hit_rejected` juga bawa `shooter` + `shooter_ammo` (sesudah peluru
  kepakai kalau tembakannya diterima, utuh kalau ditolak sebelum nembak)
  biar HUD client nggak salah nunjukin magasin siapa.
- **Magasin**: 12 peluru, reload 1600 ms, dipegang server per pemain. Tiap
  tembakan yang diterima (kena atau miss) makan 1 peluru. Nembak pas
  magasin kosong -> `hit_rejected` reason `empty`; nembak pas lagi reload
  -> reason `reloading`. Dua-duanya dicek sebelum cooldown.
- **Reload**: client kirim `{type:"reload"}`. Boleh kapan aja selama di
  dalam room (lobby juga boleh) asal magasin belum penuh dan lagi nggak
  reload; selain itu diabaikan diam-diam. Nggak ada pesan `reload_state`
  terpisah: server broadcast `state` langsung pas reload mulai
  (`players[].reloading: true`) dan pas selesai 1,6 detik kemudian
  (`ammo: 12, reloading: false`), di luar tick 10 Hz biasa. Peluru reset
  ke 12 pas match mulai, respawn, dan rematch. `ammo`/`reloading` ikut
  disimpan di storage Durable Object, jadi reload selamat dari hibernasi.
- **`state`**: tiap entri `players[]` sekarang punya `ammo` (int) dan
  `reloading` (bool).
- **`config`** (di `room_created`/`joined`/`match_start`): nilai lama
  diperbarui (`damage_per_hit: 18` = alias damage badan,
  `player_marker_radius_m: 0.45`, `hit_angular_tolerance_rad: 0.055`) dan
  ada field baru `mag_size: 12`, `reload_ms: 1600`, `body_damage: 18`,
  `headshot_damage: 36`, dan `server_version: "0.3.0"` (client bisa
  deteksi client cache lama lawan server baru).

## FFA 8 pemain, senjata, loot (Phase 2)

- **Room maks 8 pemain** (`config.max_players`). Pemain ke-9 ->
  `error room_full`. Join pas match lagi jalan (countdown/playing) ->
  `error in_progress`, walau slot masih kosong. Join di lobby/ended boleh.
- **Spawn**: 8 titik melingkar radius 6 m dari pusat arena, y=1,5,
  menghadap pusat. Urutan join ngisi slot ring **berhadapan duluan**
  (`SPAWN_ORDER = [0,4,2,6,1,5,3,7]`): P1 di `[0,1.5,6]`, P2 di
  `[0,1.5,-6]` saling berhadapan, lalu titik kardinal lain, baru
  diagonal. `room_created`/`joined` bawa `spawn_position` +
  `spawn_yaw` pemain itu (yaw menghadap arena/tim lawan dari spawn,
  buat client auto-face lawan pas align arena), dan tiap
  `state.players[]` juga bawa `spawn_yaw`. Origin tembakan yang >3 m
  dari pose terakhir penembak di-clamp balik ke pose itu
  (anti-teleport kasar).
- **Re-sync arena**: `arena_sync` di-broadcast **tiap** `sync_arena`
  begitu pose host+pemain kedua dua-duanya ada, bukan cuma sekali —
  sync pertama yang jelek (mis. heading iPad glitch) bisa dibenerin
  dengan sync ulang, termasuk tengah match.
- **Lobby/start**: `state` broadcast tiap roster/ready berubah. Match
  auto-start kalau >=2 pemain, semua ready, dan arena sudah sync
  (host+pemain kedua). Host boleh `{type:"start_match"}` kalau >=2
  walau belum semua ready; non-host ditolak `not_host` kalau belum
  semua ready.
- **Skor**: +1 per kill (`score` = `kills`), `deaths` dicatat. Respawn
  2,5 dtk di spawn point paling jauh dari lawan hidup. Pemenang timer
  habis: kills terbanyak -> deaths lebih sedikit -> urutan join (host
  duluan). `match_end` bawa `winner_id`, `scores` semua pemain, dan
  `standings`. Pemain keluar tengah match: match lanjut kalau sisa
  >=2; sisa 1 -> `match_end` reason `opponent_left`. Rematch (semua
  vote) reset skor/hp/ammo/loot/senjata ke pistol, balik lobby.
- **Fire FFA**: target = lawan hidup terdekat yang masuk tolerance+
  radius senjata aktif. `hit_confirmed` tambah `target_id` dan
  `killed` (bool). `state.players[]`: `id,name,pos/position,yaw,aim,
  health/hp,score,kills,deaths,alive,weapon,ammo,reloading,ready,
  `is_host,spawn_position,spawn_yaw (is_host = players[0], client
  ngikutin ini buat host migration; spawn_position berubah pas
  respawn, client wajib adopsi spawn sendiri dari state)`.
- **Senjata** (`config.weapons`): pistol 18/36 cd450 mag12 reload1600
  range25 falloff>12; smg 10/20 cd150 mag30 reload2000 range20
  falloff>8; sniper 55/110 cd1500 mag5 reload2600 range40 falloff>30
  (falloff linear ke 60% di range maks). Client
  `{type:"select_weapon",weapon:"pistol"|"smg"|"sniper"}` cuma di
  lobby/ended (live -> `error weapon_locked`, nama ngawur ->
  `invalid_weapon`); ganti senjata = mag penuh. Default pistol.
- **Loot**: 4 titik di lantai radius 3 m dari pusat (y=0,2), id
  `loot-1..4`, tipe awal medkit/ammo/weapon_smg/weapon_sniper, respawn
  25 dtk setelah diambil dengan tipe rotasi berikutnya. `state.loot`:
  `[{id,type,position}]` yang aktif saja; state di-broadcast juga pas
  loot berubah. Pickup `{type:"pickup",loot_id}` divalidasi server:
  match live, pemain hidup, loot ada, jarak horizontal <=8 m, sudut
  aim ke loot <=0,35 rad. Medkit +40 HP (cap 100; HP penuh ditolak
  `full_hp`, loot tetap ada), ammo = mag penuh + batal reload,
  weapon_* = ganti senjata + mag penuh. Balasan `pickup_result`
  `{ok,loot_id,effect?,hp,weapon,ammo}` atau `{ok:false,reason}`
  (`match_not_live`/`player_down`/`loot_not_found`/`too_far`/
  `not_aiming`/`full_hp`/`rate_limited`, maks 5 attempt/dtk).
- **Validasi/anti-spam** (audit): angka non-finite di pose/fire/sync
  ditolak/diabaikan, koordinat finite ekstrem di-clamp ±100 m, nama
  di-trim + cap 24 char + strip karakter kontrol (kosong -> "Player"),
  pesan >16 KB ditolak `message_too_large`, JSON rusak `bad_message`,
  double create/join satu socket `already_in_room`, 10x gagal join
  kode salah/menit/socket -> `rate_limited`, pose maks ~30/dtk dan
  pesan lain 20/dtk per pemain (kelebihan di-drop diam-diam), room
  kosong dibersihkan dari storage + alarm/timer berhenti, room lobby
  nganggur >6 jam dianggap ditinggal dan bisa di-reclaim.

## Mode VS (tim, ekonomi, buy phase)

Mode kedua di samping FFA: dua tim (A/B, maks 4 per tim, room tetap maks
8), ronde-ronde pendek, yang duluan menang **4 ronde** menang match.
Semua angka ada di `config.vs` (`rounds_to_win: 4`,
`round_duration_sec: 100`, `buy_ms: 15000`, `start_money: 800`,
`kill_reward: 300`, `win_reward: 1400`, `loss_reward: 900`,
`prices: {smg: 1200, sniper: 2000, medkit: 300, armor: 600, ammo: 200}`,
`armor_pool: 50`, `medkit_heal: 50`, `max_team: 4`, `max_medkits: 3`).

- **Buat/join room**: `create_room` boleh bawa `mode: "ffa" | "vs"`
  (default `ffa`, nilai ngawur dianggap `ffa`). `room_created`/`joined`/
  `state`/`match_start` bawa `mode`. Di VS, host masuk tim A, joiner
  auto-balance ke tim yang lebih kecil (seri -> A). `player_joined` bawa
  `team`. `state.players[]` tambah `team` (`"A"`/`"B"`, `null` di FFA),
  `money`, `armor`, `medkits`, `buy_done`; `state` tambah `round`,
  `team_score: {A, B}`, `buy_time_left_ms` (0 di luar buy phase), dan
  `loot: []` selalu di VS (nggak ada loot).
- **Spawn VS**: tim A di x=-6, tim B di x=+6, z per slot tim
  `[-4.5, -1.5, 1.5, 4.5]`, y=1,5, saling berhadapan (A menghadap +X,
  yaw=-PI/2; B menghadap -X, yaw=PI/2). Slot persisten per pemain
  (slot bebas terendah pas join/switch), jadi rekan setim nggak pindah
  spawn gara-gara ada yang switch/keluar. `spawn_position` +
  `spawn_yaw` (A `-PI/2`, B `PI/2`) di `room_created`/`joined`/`state`
  ngikutin spawn VS ini.
- **Ganti tim**: `{type:"switch_team", team:"A"|"B"}` cuma di lobby,
  tim tujuan harus <4. Error: `invalid_team`, `team_full`,
  `team_locked` (bukan lobby / bukan VS). Sukses -> broadcast `state`.
- **Start**: minimal 2 pemain dan minimal 1 per tim
  (`not_enough_players` / `team_empty`). Host force-start, auto-start
  semua ready, dan gate sync arena sama kayak FFA. Start VS ngereset
  skor tim 0-0, `round: 1`, semua `money: 800`, `armor: 0`,
  `medkits: 0`, senjata pistol, HP penuh, kill/death/score 0, lalu
  masuk **buy phase** 15 detik: broadcast `buy_phase`
  `{round, ends_in_ms: 15000, team_score, mode: "vs"}` + `state`.
  Belum ada `match_start`.
- **Buy**: `{type:"buy", item:"smg"|"sniper"|"medkit"|"armor"|"ammo"}`
  cuma pas buy phase dan pemain hidup. Senjata ganti senjata aktif
  (mag penuh), medkit +1 (maks 3), armor jadi 50, ammo isi mag penuh.
  Balasan ke pembeli `buy_result`
  `{ok, item, reason?, money, weapon, armor, medkits, ammo}`; sukses
  juga broadcast `state`. Reason gagal: `not_buy_phase`,
  `insufficient_funds`, `invalid_item`, `medkit_full`, `armor_full`
  (armor sudah 50), `ammo_full` (mag sudah penuh), `player_down`.
  `{type:"buy_done"}` nandain selesai belanja; semua pemain connected
  done (atau timer 15 detik habis) -> countdown 3 detik: broadcast
  `match_start` `{starts_in_ms: 3000, round, mode, team_score, config}`
  + `state`, lalu `playing` dengan timer ronde 100 detik
  (`time_left_ms` di `state`). Buy phase tick `state` 10 Hz dengan
  `buy_time_left_ms`.
- **Tembak VS**: target cuma musuh yang hidup. Nggak ada musuh kena
  tapi rekan setim hidup masuk cone/range -> `hit_rejected` reason
  `friendly_fire` (peluru tetap kepakai, cooldown tetap jalan, nggak
  ada damage). Armor nyerap duluan:
  `armor_damage = min(armor, damage)`, `hp_damage = damage -
  armor_damage`; `hit_confirmed` tambah `armor_damage`, `hp_damage`,
  `target_armor` (`damage` tetap total). Kill: pembunuh `money += 300`,
  yang mati **nggak respawn** (down sampai ronde berikut, senjata dan
  armornya hilang di ronde berikut).
- **Medkit**: `{type:"use_medkit"}` kalau `medkits > 0`, HP < 100,
  hidup, dan phase `playing`/`buy`: `medkits -= 1`,
  `hp = min(100, hp + 50)`, balasan `medkit_result {ok, hp, medkits}`
  + broadcast `state`. Gagal: `no_medkit` / `full_hp` / `player_down` /
  `not_live`.
- **Akhir ronde**: satu tim habis (wipe) atau timer 100 detik habis.
  Timer habis: yang hidup lebih banyak menang; seri -> total HP pemain
  hidup lebih tinggi menang; masih seri -> `winner_team: null`, nggak
  ada poin. Skor dan reward diupdate dulu (menang +1400, kalah +900,
  seri dua-duanya +900), baru broadcast `round_end`
  `{winner_team, reason: "team_wipe"|"time_up"|"opponent_left", round,
  team_score}`. Skor tim nyampe 4 -> `match_end`
  `{winner_team, winner_id: null, reason: "rounds", team_score, scores,
  standings, mode: "vs"}`, phase `ended`. Belum nyampe -> ronde
  berikutnya buy phase 15 detik: HP penuh, down reset, ammo penuh,
  `buy_done` reset, posisi balik spawn tim; yang **selamat** (hidup di
  akhir ronde) mempertahankan senjata + armor, yang mati balik pistol
  + armor 0; `money` dan `medkits` tetap. Broadcast `buy_phase` +
  `state`.
- **Keluar tengah VS** (buy/countdown/playing): kalau satu tim jadi
  kosong, tim lain langsung menang match (`match_end` reason
  `opponent_left`, `winner_team` tim yang tersisa). Di lobby/ended
  normal aja. FFA nggak berubah.
- **Rematch VS**: balik lobby, tim tetap, `money`/`armor`/`medkits` 0,
  senjata pistol, `team_score` 0-0, `round` 0.
  `select_weapon` di VS selalu `error weapon_locked` (loadout dari buy
  phase), `pickup` di VS selalu `pickup_result {ok: false, reason:
  "no_loot"}`.
- **Anti-spam/hibernasi**: `buy`/`switch_team`/`use_medkit`/`buy_done`
  ikut bucket pesan umum 20/dtk per pemain. Field VS ikut disimpan di
  storage Durable Object; alarm + tick nge-recover buy/countdown/
  playing setelah evict, dan room lama sebelum Mode VS dimigrasi ke
  default FFA (`mode: "ffa"`, `team: null`, `money: 0`, dst).

## Limit free tier yang relevan

- 100.000 request/hari (Workers + Durable Objects). Pesan WebSocket masuk
  dihitung 20:1, jadi pose broadcast dua pemain masih jauh di bawah limit
  buat sesi main bareng teman.
- Durasi Durable Object 13.000 GB-detik/hari. Socket idle hibernasi dan
  nggak makan durasi; yang makan cuma pas match jalan (tick 10 Hz).
- Kalau limit harian habis, operasi gagal sampai reset 00:00 UTC, bukan
  nagih. Nggak ada overage berbayar di free plan.
- Room cuma hidup selama ada pemainnya. Dua-duanya keluar = room dihapus,
  kode bisa dipakai lagi.

## Jalanin lokal

Butuh Node 22+ (di laptop Adam ada di `~/Development-Tools/node/bin`).

```bash
cd cloudflare
npm install
npm run dev          # wrangler dev di http://127.0.0.1:8787
npm run typecheck
BASE_URL=http://127.0.0.1:8787 npm test   # e2e dua klien WebSocket
```

## Deploy (sekali setup)

Deploy butuh login Cloudflare sekali, di-approve Adam sendiri:

```bash
cd cloudflare
npx wrangler login   # buka URL yang muncul, approve di HP/browser
npm run deploy
```

URL live-nya https://ar-battle-server.adamalk4.workers.dev. Cek:

```bash
curl https://ar-battle-server.adamalk4.workers.dev/health   # -> ok
BASE_URL=https://ar-battle-server.adamalk4.workers.dev npm test
```

Update berikutnya tinggal `npm run deploy` lagi dari folder ini.

## Cara main

- **iPad / browser teman**: buka https://ar-battle-server.adamalk4.workers.dev
  di Safari/Chrome, putar landscape, izinkan kamera + gerak, Share -> Add to
  Home Screen biar kayak app. Field server biarin, udah otomatis same-origin.
- **Android**: field server udah default
  `wss://ar-battle-server.adamalk4.workers.dev/ws`, tinggal Create/Join room.
  Bisa satu room lawan pemain web dari mana aja, nggak harus satu Wi-Fi.
- Alur main sama: Create Room -> kasih kode 4 huruf -> lawan Join ->
  arahin kamera ke titik fisik yang sama -> Sync Arena -> Ready berdua ->
  Start Match -> bidik + FIRE.

## Rollback / cadangan lokal

Server Rust di `../backend` tetap utuh dan jadi cadangan: jalanin di laptop
(`ARBATTLE_PORT=9001 cargo run --release`), Android pakai
`ws://<IP-LAN-laptop>:9001/ws`, web lewat tunnel HTTPS seperti sebelumnya.
Kalau deploy Cloudflare bermasalah, balik ke cara lama itu tanpa ubah client.
