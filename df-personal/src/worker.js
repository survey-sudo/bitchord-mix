/* my.2026.dfwrapped.id
   POST /api/me   badan: {initData}. Tanda tangan Telegram dicek, lalu ID di dalamnya jadi satu-satunya kunci.
   POST /api/foto badan: {initData, i}. Foto ke-i milik ID yang sama.
   POST /bot      webhook bot: balas /start dengan tombol Mini App.
   Selain itu: berkas publik (public/), tanpa data warga. */
const enc = new TextEncoder();
const PRIVAT = { 'Cache-Control': 'private, no-store', 'CDN-Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer', 'X-Robots-Tag': 'noindex' };
const json = (n, v) => new Response(JSON.stringify(v), { status: n, headers: { ...PRIVAT, 'Content-Type': 'application/json; charset=utf-8' } });
const hmac = async (key, msg) => new Uint8Array(await crypto.subtle.sign('HMAC', await crypto.subtle.importKey('raw', key, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']), enc.encode(msg)));
function sama(a, b) { if (a.length !== b.length) return false; let x = 0; for (let i = 0; i < a.length; i++) x |= a[i] ^ b[i]; return x === 0; }
const hex = s => /^[0-9a-f]{64}$/.test(s) ? Uint8Array.from(s.match(/../g), h => parseInt(h, 16)) : new Uint8Array();

/* https://core.telegram.org/bots/webapps#validating-data-received-via-the-mini-app */
export async function siapa(initData, token, now = Date.now(), umur = 86400) {
  if (typeof initData !== 'string' || initData.length > 8192 || !token) return null;
  const q = new URLSearchParams(initData), h = q.getAll('hash');
  if (h.length !== 1 || q.getAll('user').length !== 1 || q.getAll('auth_date').length !== 1) return null;
  q.delete('hash');
  const teks = [...q].map(([k, v]) => k + '=' + v).sort().join('\n');
  const benar = await hmac(await hmac(enc.encode('WebAppData'), token), teks);
  if (!sama(benar, hex(h[0]))) return null;
  const t = Number(q.get('auth_date')), s = now / 1000;
  if (!Number.isSafeInteger(t) || t > s + 300 || s - t > umur) return null;
  try { const u = JSON.parse(q.get('user')); return Number.isSafeInteger(u.id) && u.id > 0 && !u.is_bot ? u.id : null } catch { return null }
}

/* foto milik ID yang terverifikasi saja; permintaan cuma boleh memilih urutan 0-2 */
async function fotoku(req, env) {
  if (req.method !== 'POST') return json(405, { ok: false });
  if (Number(req.headers.get('content-length') || 0) > 10000) return json(413, { ok: false });
  let b; try { b = JSON.parse((await req.text()).slice(0, 10000)) } catch { return json(400, { ok: false }) }
  const id = await siapa(b?.initData, env.BOT_TOKEN);
  if (!id) return json(401, { ok: false });
  if (![0, 1, 2].includes(b.i)) return json(400, { ok: false });
  const r = await env.FOTO.prepare('SELECT b FROM fotoku WHERE id=?1 AND k=?2').bind(id, b.i).first();
  if (!r) return json(404, { ok: false });
  return new Response(new Uint8Array(r.b), { headers: { ...PRIVAT, 'Content-Type': 'image/webp' } });
}

async function me(req, env) {
  if (req.method !== 'POST') return json(405, { ok: false });
  if (Number(req.headers.get('content-length') || 0) > 10000) return json(413, { ok: false });
  let b; try { b = JSON.parse((await req.text()).slice(0, 10000)) } catch { return json(400, { ok: false }) }
  const id = await siapa(b?.initData, env.BOT_TOKEN);
  if (!id) return json(401, { ok: false });
  const r = await env.DB.prepare('SELECT j,f FROM warga WHERE id=?1').bind(id).first();
  if (!r) return json(404, { ok: false });
  const f = r.f ? r.f.split(',').map(Number).filter(Number.isSafeInteger).slice(0, 24) : [];
  let a = [];
  if (f.length) try {
    const { results } = await env.DB.prepare(`SELECT id,b FROM foto WHERE id IN (${f.map((_, i) => '?' + (i + 1)).join(',')})`).bind(...f).all();
    const M = new Map(results.map(x => [x.id, 'data:image/webp;base64,' + x.b])); a = f.map(i => M.get(i) || 0);
  } catch { a = [] }
  return new Response('{"m":' + r.j + ',"a":' + JSON.stringify(a) + '}', { headers: { ...PRIVAT, 'Content-Type': 'application/json; charset=utf-8' } });
}

async function bot(req, env) {
  if (req.method !== 'POST' || !env.WEBHOOK_SECRET || !sama(enc.encode(req.headers.get('X-Telegram-Bot-Api-Secret-Token') || ''), enc.encode(env.WEBHOOK_SECRET))) return json(404, { ok: false });
  let u; try { u = await req.json() } catch { return json(200, {}) }
  const m = u?.message;
  if (m?.chat?.type !== 'private') return json(200, {});
  return json(200, {
    method: 'sendMessage', chat_id: m.chat.id,
    text: 'paket df wrapped 2026 kamu udah siap.\n\nketuk tombol di bawah. isinya cuma bisa dibuka dari akun Telegram kamu sendiri.',
    reply_markup: { inline_keyboard: [[{ text: '📦 buka paketku', web_app: { url: env.SITUS } }], [{ text: 'wrapped komunitas', url: env.KOMUNITAS }]] },
  });
}

export default {
  async fetch(req, env) {
    const p = new URL(req.url).pathname;
    try {
      if (p === '/api/me') return await me(req, env);
      if (p === '/api/foto') return await fotoku(req, env);
      if (p === '/bot') return await bot(req, env);
      if (p.startsWith('/api/')) return json(404, { ok: false });
      return env.ASSETS.fetch(req);
    } catch (e) { console.error(e?.message); return json(503, { ok: false }) }
  },
};
