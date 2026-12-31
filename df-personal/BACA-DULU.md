# my.2026.dfwrapped.id

Halaman wrapped pribadi. Login lewat Mini App Telegram; server mengecek tanda tangan Telegram lalu cuma mengirim data milik ID itu.
Folder ini tidak berisi data warga. Data warga ada di file terpisah `d1.sql` dan `foto.sql` (privat, jangan masuk git atau `public/`).

## Pasang (sekali)
1. `npx wrangler login`, pilih akun Cloudflare yang memegang dfwrapped.id
2. `npx wrangler d1 create dfwrapped-personal` dan `npx wrangler d1 create dfwrapped-foto`, salin dua `database_id` ke `wrangler.jsonc`
3. `npx wrangler d1 execute dfwrapped-personal --remote --file=/lokasi/d1.sql`
   `npx wrangler d1 execute dfwrapped-foto --remote --file=/lokasi/foto.sql` (paling lama, tunggu sampai selesai)
4. `npx wrangler secret put BOT_TOKEN` (tempel token dari BotFather di sini saja, jangan di chat)
5. `npx wrangler secret put WEBHOOK_SECRET` (bebas, huruf dan angka, misal hasil `openssl rand -hex 24`)
6. isi username bot (tanpa @) di `public/index.html`: `<meta name="df-bot" content="...">`
7. `npx wrangler deploy`
8. webhook, supaya bot membalas /start:
   `curl "https://api.telegram.org/bot<TOKEN>/setWebhook" -d url=https://my.2026.dfwrapped.id/bot -d secret_token=<WEBHOOK_SECRET>`

## Cek setelah tayang
- buka dari bot dengan akun yang aktif di DF: harus muncul wrapped akun itu
- buka dengan akun yang tidak pernah di DF: harus diarahkan ke 2026.dfwrapped.id
- buka my.2026.dfwrapped.id di browser biasa: harus cuma muncul tombol ke Telegram

## Ganti data
Jalankan langkah 3 lagi dengan `d1.sql` baru. Tabel lama diganti, halaman tidak perlu di-deploy ulang.

## Isi folder
- `public/` halaman, `src/worker.js` server, `wrangler.jsonc` pengaturan
- `alat/paket.py` membuat `d1.sql` dari data T3, `alat/pratinjau.py` membuat pratinjau, `alat/uji-login.mjs` tes login
