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
  damage 12, radius marker 0,35 m, toleransi sudut 0,03 rad, range 25 m),
  HP/skor/ronde/timer 120 detik, respawn, rematch, disconnect.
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
