// Firebase Cloud Messaging (HTTP v1) med OAuth-token från tjänstekontot.
// JWT signeras med RS256 i WebCrypto; token cachas i D1 (kv 'oauth') i cirka 55 minuter.

const SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const TOKEN_URL = 'https://oauth2.googleapis.com/token';

const b64url = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const b64urlJson = (o) => b64url(new TextEncoder().encode(JSON.stringify(o)));

function pemToDer(pem) {
  const b64 = pem.replace(/-----[^-]+-----/g, '').replace(/\s+/g, '');
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out.buffer;
}

export function serviceAccount(env) {
  if (!env.FCM_SERVICE_ACCOUNT) throw new Error('FCM_SERVICE_ACCOUNT saknas (wrangler secret put FCM_SERVICE_ACCOUNT)');
  return JSON.parse(env.FCM_SERVICE_ACCOUNT);
}

/** Hämta en OAuth-token, från D1 om den är giltig minst 5 minuter till. budget.use() räknar anropen. */
export async function accessToken(env, budget) {
  const now = Math.floor(Date.now() / 1000);
  budget.use();
  const row = await env.DB.prepare("SELECT v, exp FROM kv WHERE k = 'oauth'").first();
  if (row && row.exp - now > 300) return row.v;

  const sa = serviceAccount(env);
  const header = { alg: 'RS256', typ: 'JWT' };
  const claims = { iss: sa.client_email, scope: SCOPE, aud: TOKEN_URL, iat: now, exp: now + 3600 };
  const unsigned = `${b64urlJson(header)}.${b64urlJson(claims)}`;
  const key = await crypto.subtle.importKey('pkcs8', pemToDer(sa.private_key), { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  const sig = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, new TextEncoder().encode(unsigned));
  const jwt = `${unsigned}.${b64url(sig)}`;

  budget.use();
  const r = await fetch(TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: `grant_type=${encodeURIComponent('urn:ietf:params:oauth:grant-type:jwt-bearer')}&assertion=${jwt}`,
  });
  const j = await r.json();
  if (!r.ok || !j.access_token) throw new Error(`OAuth misslyckades: ${r.status} ${j.error || ''}`);
  // Spara i cirka 55 minuter (Google ger 60)
  const exp = now + Math.min(j.expires_in || 3600, 3600) - 300;
  budget.use();
  await env.DB.prepare("INSERT INTO kv (k, v, exp) VALUES ('oauth', ?1, ?2) ON CONFLICT(k) DO UPDATE SET v = ?1, exp = ?2")
    .bind(j.access_token, exp + 300).run();
  return j.access_token;
}

/**
 * Skicka ett datameddelande till ett ämne ({ topic }) eller en enhet ({ token }).
 * Data måste vara strängar. Returnerar { ok, status, unregistered }.
 */
export async function send(env, oauth, target, data, budget) {
  const sa = serviceAccount(env);
  const strData = Object.fromEntries(Object.entries(data).filter(([, v]) => v != null).map(([k, v]) => [k, String(v)]));
  budget.use();
  const r = await fetch(`https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${oauth}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({ message: { ...target, data: strData, android: { priority: 'HIGH', ttl: '3600s' } } }),
  });
  if (r.ok) return { ok: true, status: r.status };
  const t = await r.text();
  // Avinstallerad app eller ogiltig token: enheten ska tas bort
  const unregistered = r.status === 404 || /UNREGISTERED|not a valid FCM registration token/i.test(t);
  console.log('FCM-fel', r.status, t.slice(0, 300));
  return { ok: false, status: r.status, unregistered };
}
