#!/usr/bin/env node
// Sätter en ny PIN på en profil (när någon glömt sin). Den gamla PIN:en går inte att ta fram –
// servern sparar bara en HMAC med SESSION_SECRET – så profilen får en ny. Inställningarna ligger kvar,
// spärren efter för många felförsök tas bort, och inloggade enheter förblir inloggade.
//
//   npm run reset-pin -- <profilnamn> [ny PIN]     utan PIN slumpas sex siffror
//   npm run reset-pin -- --list                     visa alla profiler
//   Flagga --env <fil>: läs miljövariablerna därifrån (standard: .env.production.local)
//
// Kräver BLOB_READ_WRITE_TOKEN och SESSION_SECRET från Vercel-projektet, t.ex.:
//   vercel env pull .env.production.local --environment=production
import crypto from 'node:crypto';
import fs from 'node:fs';

const args = process.argv.slice(2);
const flag = (name) => {
  const i = args.indexOf(name);
  if (i < 0) return undefined;
  const v = args[i + 1];
  args.splice(i, 2);
  return v;
};
const envFile = flag('--env') ?? '.env.production.local';
const list = args.includes('--list');
if (list) args.splice(args.indexOf('--list'), 1);

// Enkel läsning av .env-filen (variabler som redan är satta vinner)
if (fs.existsSync(envFile)) {
  for (const line of fs.readFileSync(envFile, 'utf8').split('\n')) {
    const m = line.match(/^\s*([A-Z0-9_]+)\s*=\s*(.*)\s*$/);
    if (!m || process.env[m[1]] !== undefined) continue;
    process.env[m[1]] = m[2].replace(/^(['"])(.*)\1$/, '$2');
  }
}

const die = (msg) => { console.error(msg); process.exit(1); };
if (!process.env.BLOB_READ_WRITE_TOKEN) die(`BLOB_READ_WRITE_TOKEN saknas. Hämta Vercels variabler först:\n  vercel env pull ${envFile} --environment=production`);
if (!list && (process.env.SESSION_SECRET || '').length < 16) {
  die(`SESSION_SECRET saknas i ${envFile}. Är den "Sensitive" i Vercel hämtas den inte med vercel env pull –\nkopiera då värdet själv till filen (SESSION_SECRET=...).`);
}

const { readJson, writeJson } = await import('../lib/store.js');
const { slug, validPin, hashPin } = await import('../lib/league.js');

if (list) {
  const { list: listBlobs } = await import('@vercel/blob');
  const names = [];
  let cursor;
  do {
    const r = await listBlobs({ prefix: 'profiles/', cursor });
    names.push(...r.blobs.map((b) => b.pathname.replace(/^profiles\/|\.json$/g, '')));
    cursor = r.hasMore ? r.cursor : undefined;
  } while (cursor);
  console.log(names.length ? names.sort().join('\n') : 'Inga profiler.');
  process.exit(0);
}

const [name, given] = args;
if (!name) die('Användning: npm run reset-pin -- <profilnamn> [ny PIN]   (eller --list)');
const s = slug(name);
const pin = given ?? String(crypto.randomInt(0, 1_000_000)).padStart(6, '0');
if (!validPin(pin)) die('PIN ska vara 4–8 siffror.');

const path = `profiles/${s}.json`;
const p = await readJson(path);
if (!p) die(`Hittade ingen profil "${s}". Visa alla med: npm run reset-pin -- --list`);

p.pin = hashPin('profile', s, pin);
p.fails = 0;
delete p.lockedUntil;
p.updatedAt = new Date().toISOString();
await writeJson(path, p);

console.log(`Ny PIN för ${p.name} (${s}): ${pin}`);
