# Deploy server AR Battle ke Render (gratis)

> **Status: TIDAK DIPAKAI.** Pas dicoba 2026-12-19, Render minta kartu buat
> verifikasi sebelum Blueprint bisa dibuat, dan trial Railway Adam ternyata
> sudah habis. Server produksi sekarang di Cloudflare Workers:
> https://ar-battle-server.adamalk4.workers.dev (lihat `cloudflare/README.md`).
> Dokumen ini disimpan sebagai catatan/cadangan kalau suatu hari mau pindah;
> server Rust LAN di laptop tetap jadi fallback lokal.

Tujuannya: server game punya URL HTTPS/WSS permanen, jadi teman-teman bisa main
dari mana saja tanpa laptop Adam harus nyala. Web client (iPad/browser) dan
WebSocket dilayani proses yang sama, persis seperti di laptop.

Yang sudah disiapkan di repo:

- `Dockerfile` di root project (build context root, karena `web/` di-embed ke
  binary Rust lewat `include_str!`).
- `render.yaml` Blueprint: 1 web service Docker, plan **free**, region
  **singapore** (paling dekat dari Indonesia), health check `/health`.
- Server membaca env `PORT` dari Render, fallback `ARBATTLE_PORT`, fallback
  `9001` buat main LAN di laptop seperti biasa.

## Langkah deploy (sekali saja)

1. Push project ini ke repo GitHub (private juga bisa). Pastikan file-file ini
   ikut ter-commit: `Dockerfile`, `.dockerignore`, `render.yaml`, `backend/`,
   `web/`, `docs/`. File `local.properties` jangan ikut (sudah di-`.gitignore`).
2. Buka https://dashboard.render.com, daftar/login pakai akun GitHub.
3. Klik **New → Blueprint**, pilih repo AR Battle, branch `main`.
   Render membaca `render.yaml` dan membuat service `ar-battle-server`.
   - Alternatif manual: **New → Web Service** → connect repo → Runtime
     **Docker** → Dockerfile Path `./Dockerfile` → Region **Singapore** →
     Instance Type **Free** → Health Check Path `/health`.
4. Klik **Apply / Deploy** dan tunggu build selesai (build pertama Rust bisa
   beberapa menit). Kalau gagal, buka tab **Logs** di service-nya.
5. URL permanennya berbentuk `https://ar-battle-server.onrender.com`
   (kalau nama itu sudah dipakai orang, Render menambahkan akhiran acak;
   pakai URL persis yang tampil di dashboard).

## Verifikasi

- Buka `https://<nama-service>.onrender.com/health` → harus muncul `ok`.
- Buka `https://<nama-service>.onrender.com/` → halaman lobby AR Battle.

## Cara main pakai server Render

- **iPad / browser teman:** buka URL `https://<nama-service>.onrender.com`
  di Safari/Chrome, izinkan kamera + gerak, lalu Share → Add to Home Screen
  biar kayak app. Kamera jalan karena sudah HTTPS, tidak perlu tunnel lagi.
  Field server di web otomatis `wss://<nama-service>.onrender.com/ws`.
- **HP Android:** di field server URL isi
  `wss://<nama-service>.onrender.com/ws`, lalu Create/Join Room seperti biasa.
  (Nanti URL ini bisa sekalian ditanam jadi default APK biar tidak perlu ketik.)
- Semua pemain harus nyambung ke server yang sama. Kalau satu orang masih
  pakai server laptop (`ws://192.168...:9001/ws`) dan yang lain pakai Render,
  mereka tidak akan ketemu di room yang sama.

## Batasan free tier (penting)

- Service gratis **tidur setelah ±15 menit tidak ada traffic**. Orang pertama
  yang membuka setelah itu menunggu sekitar **1 menit** selagi server bangun;
  halaman bisa terasa loading lama. Itu normal, bukan error. Setelah bangun,
  main seperti biasa. Trik keepalive/ping terus-menerus tidak dipakai karena
  melanggar semangat free tier.
- Kuota free ±750 jam instance per bulan, cukup buat sesi main bareng.
- Region Singapore latency-nya paling kecil dari Indonesia, tapi tetap sedikit
  lebih tinggi daripada main LAN satu rumah. Buat game ini masih nyaman.
- Room hanya hidup di memori server. Kalau service restart/tidur, room yang
  sedang jalan hilang dan pemain harus Create Room lagi.

## Update setelah ada perubahan kode

Push commit baru ke branch `main` → Render auto-deploy (sesuai
`autoDeployTrigger: commit` di `render.yaml`). Pantau di tab **Events/Logs**.
Deploy manual juga bisa dari dashboard: **Manual Deploy → Deploy latest commit**.

## Kalau ada masalah

- **Build gagal:** cek Logs, biasanya path file yang belum ter-commit
  (terutama folder `web/`).
- **Halaman kebuka tapi tidak bisa connect:** pastikan field server di Android
  `wss://...` (bukan `ws://`), dan semua pemain di server yang sama.
- **Lama banget loading pertama kali:** itu spin-down free tier, tunggu ±1 menit
  lalu refresh.
