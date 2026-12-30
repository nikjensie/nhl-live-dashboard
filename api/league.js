import { readJson, writeJson } from '../lib/store.js';
import { query, sendJson } from '../lib/http.js';
import { parseLeaguePage, fetchLeaguePage, textTokens, parsePlayerList, statPeriod, dayFanPts, leagueScoring, weekOpponent } from '../lib/yleague.js';
import { etDate, addDays } from '../lib/nhl.js';
import { parsePaste } from '../public/roster.js';
import {
  newId, slug, validPin, hashPin, signToken, verifyToken, publicLeague, cleanRoster, applySave, MAX_FAILS, LOCK_MS,
} from '../lib/league.js';

// /api/league – ligainloggning för Matchup-vyn.
//   GET  ?id=…                                   ligan (lag och trupper, inga PIN-koder)
//   POST {action:'create', name}                 ny liga -> { id }
//   POST {action:'join', id, team, manager, pin} nytt lag i ligan -> { token }
//   POST {action:'login', id, member, pin}       logga in på befintligt lag -> { token }
//   POST {action:'save', id, me, opp}            spara min matchup (Authorization: Bearer <token>)
//   POST {action:'pin', id, pin, newPin}         byt PIN
const path = (id) => `leagues/${id}.json`;
const noStore = { 'Cache-Control': 'private, no-store' };
const validId = (id) => /^[A-Za-z0-9_-]{8,20}$/.test(String(id || ''));

// Profiler: profiles/<slug>.json = { name, slug, pin (HMAC), settings, updatedAt, fails, lockedUntil }
const ppath = (s) => `profiles/${s}.json`;
function cleanSettings(o) {
  if (!o || typeof o !== 'object') return {};
  const json = JSON.stringify(o);
  if (json.length > 20_000) throw new Error('För stora inställningar');
  return Object.fromEntries(Object.entries(o).filter(([k]) => /^rs\.[A-Za-z.]{1,30}$/.test(k)).slice(0, 40));
}
async function profile(req, res, body) {
  const { action } = body;
  if (action === 'profile-create' || action === 'profile-login') {
    const name = String(body.name || '').trim().slice(0, 30);
    const s = slug(name);
    if (s.length < 2) return sendJson(res, 400, { error: 'Ange ett namn (minst två tecken)' }, noStore);
    if (!validPin(body.pin)) return sendJson(res, 400, { error: 'PIN ska vara 4–8 siffror' }, noStore);
    const p = await readJson(ppath(s));
    if (action === 'profile-create') {
      if (p) return sendJson(res, 409, { error: 'Namnet är upptaget – logga in i stället, eller välj ett annat namn' }, noStore);
      const np = { name, slug: s, pin: hashPin('profile', s, body.pin), settings: cleanSettings(body.settings), createdAt: new Date().toISOString(), updatedAt: new Date().toISOString(), fails: 0 };
      await writeJson(ppath(s), np);
      return sendJson(res, 200, { token: signToken({ p: s }), name, settings: np.settings }, noStore);
    }
    if (!p) return sendJson(res, 404, { error: 'Hittade ingen profil med det namnet' }, noStore);
    if (p.lockedUntil && Date.now() < p.lockedUntil) {
      return sendJson(res, 429, { error: `För många felaktiga försök – vänta ${Math.ceil((p.lockedUntil - Date.now()) / 60000)} min` }, noStore);
    }
    if (hashPin('profile', s, String(body.pin)) !== p.pin) {
      p.fails = (p.fails || 0) + 1;
      if (p.fails >= MAX_FAILS) { p.lockedUntil = Date.now() + LOCK_MS; p.fails = 0; }
      await writeJson(ppath(s), p);
      return sendJson(res, 403, { error: 'Fel PIN' }, noStore);
    }
    if (p.fails || p.lockedUntil) { p.fails = 0; delete p.lockedUntil; await writeJson(ppath(s), p); }
    return sendJson(res, 200, { token: signToken({ p: s }), name: p.name, settings: p.settings || {}, avatar: p.avatar || null }, noStore);
  }
  // Resten kräver profiltoken
  const tok = verifyToken(String(req.headers.authorization || '').replace(/^Bearer\s+/i, ''));
  const p = tok?.p ? await readJson(ppath(tok.p)) : null;
  if (!p) return sendJson(res, 401, { error: 'Inte inloggad' }, noStore);
  if (action === 'profile-get') return sendJson(res, 200, { name: p.name, settings: p.settings || {}, avatar: p.avatar || null, updatedAt: p.updatedAt }, noStore);
  if (action === 'profile-avatar') {
    // Profilbild: en liten JPEG (appen skalar ned till 160×160) som data-URL, eller null för att ta bort
    const a = body.avatar;
    if (a !== null && !(typeof a === 'string' && /^data:image\/(jpeg|webp|png);base64,[A-Za-z0-9+/=]+$/.test(a) && a.length <= 60_000)) {
      return sendJson(res, 400, { error: 'Bilden kunde inte sparas (för stor eller fel format)' }, noStore);
    }
    if (a) p.avatar = a; else delete p.avatar;
    p.updatedAt = new Date().toISOString();
    await writeJson(ppath(p.slug), p);
    return sendJson(res, 200, { ok: true, avatar: p.avatar || null }, noStore);
  }
  if (action === 'profile-save') {
    p.settings = { ...(p.settings || {}), ...cleanSettings(body.settings) };
    p.updatedAt = new Date().toISOString();
    await writeJson(ppath(p.slug), p);
    return sendJson(res, 200, { ok: true, updatedAt: p.updatedAt }, noStore);
  }
  return sendJson(res, 400, { error: 'Okänd åtgärd' }, noStore);
}

async function readBody(req) {
  if (req.body && typeof req.body === 'object') return req.body;
  if (typeof req.body === 'string') return JSON.parse(req.body || '{}');
  const chunks = [];
  let size = 0;
  for await (const c of req) { size += c.length; if (size > 400_000) throw new Error('för stor'); chunks.push(c); }
  return JSON.parse(Buffer.concat(chunks).toString() || '{}');
}

export default async function handler(req, res) {
  try {
    if (req.method === 'GET' && query(req).get('yahoo')) {
      // Yahoos publika ligasida -> veckans matchups. Cachas 5 minuter på Vercels edge.
      const y = query(req).get('yahoo');
      if (!/^\d{1,9}$/.test(y)) return sendJson(res, 400, { error: 'Ogiltigt lig-ID' }, noStore);
      const top = query(req).get('top');
      if (top) {
        // Topplista: flest fantasypoäng (utespelare + målvakter), med ägare / FA / W
        if (!['today', 'season', 'l30', 'l7'].includes(top)) return sendJson(res, 400, { error: 'Ogiltig period' }, noStore);
        const avail = query(req).get('avail') ? 'A' : 'ALL';
        const base = `status=${avail}&cut_type=33&stat1=${statPeriod(top)}&myteam=0&sort=PTS&sdir=1`;
        const pages = await Promise.all([
          fetchLeaguePage(y, `players?${base}&pos=P`), fetchLeaguePage(y, `players?${base}&pos=P&count=25`),
          fetchLeaguePage(y, `players?${base}&pos=G`),
        ]);
        if (query(req).get('debug') === '1') {
          return sendJson(res, 200, pages.map((p) => ({ status: p.status, url: p.url, players: parsePlayerList(p.html, y).slice(0, 3) })), noStore);
        }
        const seen = new Set();
        const players = pages.flatMap((p) => parsePlayerList(p.html, y))
          .filter((p) => p.fp != null && !seen.has(p.id || p.name) && seen.add(p.id || p.name))
          // I dag: bara spelare som fått poäng (före matchstart står alla på 0)
          .filter((p) => top !== 'today' || p.fp !== 0)
          .sort((a, b) => b.fp - a.fp).slice(0, 50);
        if (top === 'today' && !players.length && pages[0].status === 200) {
          return sendJson(res, 200, { period: top, avail: avail === 'A', players, fetchedAt: new Date().toISOString() }, { 'Cache-Control': 'public, s-maxage=60' });
        }
        if (!players.length) return sendJson(res, 502, { error: `Hittade inga spelare (Yahoo ${pages[0].status})` }, { 'Cache-Control': 'public, s-maxage=60' });
        return sendJson(res, 200, { period: top, avail: avail === 'A', players, fetchedAt: new Date().toISOString() },
          { 'Cache-Control': top === 'today' ? 'public, s-maxage=60, stale-while-revalidate=60' : 'public, s-maxage=600, stale-while-revalidate=600' });
      }
      if (query(req).get('waivers')) {
        // Spelare på waivers (Yahoos spelarlista med status W)
        const wp = await fetchLeaguePage(y, 'players?status=W&pos=P&sort=AR&sdir=1');
        const toks = textTokens(wp.html);
        if (query(req).get('debug') === '1') {
          const i = toks.findIndex((t) => /^[A-Z]{2,4} - [A-Z]/.test(t));
          return sendJson(res, 200, { status: wp.status, url: wp.url, n: toks.length, tokens: toks.slice(Math.max(0, i - 80), i + 160) }, noStore);
        }
        const [list] = parsePaste(toks.join('\n'));
        // Waiverdatum: "W (Nov 20)" står några celler efter "NSH - LW" – i samma ordning som spelarna
        const dates = [];
        toks.forEach((t, i) => {
          if (!/^[A-Z]{2,4}\s*-\s*[A-Z]{1,2}(,[A-Z]{1,2})*$/.test(t)) return;
          const w = toks.slice(i + 1, i + 6).map((x) => /^W \((.+)\)$/.exec(x)).find(Boolean);
          dates.push(w ? w[1] : null);
        });
        const players = (list?.players || []).map((p, i) => ({ name: p.name, team: p.team, pos: p.pos, until: dates[i] || null }));
        return sendJson(res, 200, { players, fetchedAt: new Date().toISOString() }, { 'Cache-Control': 'public, s-maxage=600, stale-while-revalidate=600' });
      }
      const teamId = query(req).get('team');
      if (teamId) {
        // Ett lags trupp (lagsidan) -> spelare med NHL-lag och plats, för markeringarna
        if (!/^\d{1,3}$/.test(teamId)) return sendJson(res, 400, { error: 'Ogiltigt lag' }, noStore);
        // date: truppen som den stod den dagen, med Yahoos poäng för dagen (fp)
        const date = query(req).get('date') || '';
        if (date && (!/^\d{4}-\d{2}-\d{2}$/.test(date) || Number.isNaN(Date.parse(date)))) return sendJson(res, 400, { error: 'Ogiltigt datum' }, noStore);
        const tp = await fetchLeaguePage(y, teamId + (date ? `?date=${date}` : ''));
        const toks = textTokens(tp.html);
        if (query(req).get('debug') === '1') {
          const i = toks.findIndex((t) => /^[A-Z]{2,4} - [A-Z]/.test(t));
          return sendJson(res, 200, { status: tp.status, n: toks.length, tokens: toks.slice(Math.max(0, i - 60), i + 120) }, noStore);
        }
        const [team] = parsePaste(toks.join('\n'));
        if (tp.status !== 200 || !team?.players?.length) {
          return sendJson(res, 502, { error: tp.status === 200 ? 'Hittade ingen trupp' : `Yahoo svarade ${tp.status}` }, { 'Cache-Control': 'public, s-maxage=60' });
        }
        // Yahoo visar dagens trupp om datumet inte går att visa – hellre ett fel än fel trupp
        if (date && team.date !== date) return sendJson(res, 502, { error: `Yahoo visade inte truppen för ${date}` }, { 'Cache-Control': 'public, s-maxage=60' });
        const fps = date ? dayFanPts(toks) : [];
        const fp = fps.length === team.players.length ? fps : [];
        const players = team.players.map((p, i) => ({ name: p.name, team: p.team, pos: p.pos, slot: p.slot, active: p.active, goalie: p.goalie, status: p.status,
          ...(fp[i] != null ? { fp: fp[i] } : {}) }));
        // Äldre dagar är färdiga; gårdagen kan ännu få rättad statistik
        const cache = date && date < addDays(etDate(), -1) ? 'public, s-maxage=21600, stale-while-revalidate=21600' : 'public, s-maxage=300, stale-while-revalidate=300';
        return sendJson(res, 200, { id: teamId, ...(date ? { date, opp: weekOpponent(tp.html, teamId) } : {}), players, fetchedAt: new Date().toISOString() }, { 'Cache-Control': cache });
      }
      const [page, scoring] = await Promise.all([fetchLeaguePage(y), leagueScoring(y)]);
      if (query(req).get('debug') === '1') {
        const i = page.html.indexOf('matchup?week=');
        return sendJson(res, 200, { status: page.status, url: page.url, length: page.html.length, title: (/<title>([^<]*)/i.exec(page.html) || [])[1], excerpt: page.html.slice(Math.max(0, i - 3000), i + 6000) }, noStore);
      }
      const data = parseLeaguePage(page.html, y);
      if (page.status !== 200 || !data.matchups.length) {
        return sendJson(res, 502, { error: page.status === 200 ? 'Hittade inga matchups – är ligan publik hos Yahoo?' : `Yahoo svarade ${page.status}` }, { 'Cache-Control': 'public, s-maxage=60' });
      }
      return sendJson(res, 200, { ...data, scoring, fetchedAt: new Date().toISOString() }, { 'Cache-Control': 'public, s-maxage=300, stale-while-revalidate=300' });
    }
    if (req.method === 'GET') {
      const id = query(req).get('id');
      if (!validId(id)) return sendJson(res, 400, { error: 'Ogiltig liga' }, noStore);
      const lg = await readJson(path(id));
      if (!lg) return sendJson(res, 404, { error: 'Ligan finns inte' }, noStore);
      return sendJson(res, 200, publicLeague(lg), noStore);
    }
    if (req.method !== 'POST') return sendJson(res, 405, { error: 'Metoden stöds inte' }, noStore);

    const body = await readBody(req);
    const { action } = body;

    // ---- Profil: namn + PIN, inställningar som följer med mellan enheter ----
    if (action?.startsWith('profile-')) return profile(req, res, body);

    if (action === 'create') {
      const name = String(body.name || '').trim().slice(0, 60);
      if (!name) return sendJson(res, 400, { error: 'Ange ett namn på ligan' }, noStore);
      const id = newId();
      await writeJson(path(id), { id, name, createdAt: new Date().toISOString(), members: {}, rosters: {} });
      return sendJson(res, 200, { id }, noStore);
    }

    if (!validId(body.id)) return sendJson(res, 400, { error: 'Ogiltig liga' }, noStore);
    const lg = await readJson(path(body.id));
    if (!lg) return sendJson(res, 404, { error: 'Ligan finns inte' }, noStore);
    lg.members ||= {};

    if (action === 'join') {
      const team = String(body.team || '').trim().slice(0, 60);
      const manager = String(body.manager || '').trim().slice(0, 40);
      if (!team) return sendJson(res, 400, { error: 'Ange lagets namn' }, noStore);
      if (!validPin(body.pin)) return sendJson(res, 400, { error: 'PIN ska vara 4–8 siffror' }, noStore);
      if (Object.values(lg.members).some((m) => slug(m.team) === slug(team))) {
        return sendJson(res, 409, { error: 'Laget finns redan i ligan – logga in med lagets PIN i stället' }, noStore);
      }
      if (Object.keys(lg.members).length >= 30) return sendJson(res, 400, { error: 'Ligan är full' }, noStore);
      const mid = newId(6);
      lg.members[mid] = { id: mid, team, manager, pin: hashPin(lg.id, mid, body.pin), createdAt: new Date().toISOString(), fails: 0 };
      // Lag som någon redan klistrat in som motståndare tas över av den nya medlemmen
      const t = `t:${slug(team)}`;
      if (lg.rosters?.[t]) {
        lg.rosters[mid] = lg.rosters[t];
        delete lg.rosters[t];
        // …och motståndaren blir den som klistrade in matchupen
        for (const m of Object.values(lg.members)) if (m.opp === t) { m.opp = mid; lg.members[mid].opp ||= m.id; }
      }
      await writeJson(path(lg.id), lg);
      return sendJson(res, 200, { token: signToken({ l: lg.id, m: mid }), member: mid, league: publicLeague(lg) }, noStore);
    }

    if (action === 'login') {
      const m = lg.members[body.member];
      if (!m) return sendJson(res, 404, { error: 'Laget finns inte' }, noStore);
      if (m.lockedUntil && Date.now() < m.lockedUntil) {
        return sendJson(res, 429, { error: `För många felaktiga försök – vänta ${Math.ceil((m.lockedUntil - Date.now()) / 60000)} min` }, noStore);
      }
      if (hashPin(lg.id, m.id, String(body.pin || '')) !== m.pin) {
        m.fails = (m.fails || 0) + 1;
        if (m.fails >= MAX_FAILS) { m.lockedUntil = Date.now() + LOCK_MS; m.fails = 0; }
        await writeJson(path(lg.id), lg);
        return sendJson(res, 403, { error: 'Fel PIN' }, noStore);
      }
      m.fails = 0; delete m.lockedUntil;
      await writeJson(path(lg.id), lg);
      return sendJson(res, 200, { token: signToken({ l: lg.id, m: m.id }), member: m.id, league: publicLeague(lg) }, noStore);
    }

    // Resten kräver inloggning
    const tok = verifyToken(String(req.headers.authorization || '').replace(/^Bearer\s+/i, ''));
    const member = tok && tok.l === lg.id ? lg.members[tok.m] : null;
    if (!member) return sendJson(res, 401, { error: 'Inte inloggad' }, noStore);

    if (action === 'save') {
      const me = body.me === null ? null : cleanRoster(body.me);
      const opp = body.opp === null ? null : cleanRoster(body.opp);
      if (body.me === null) delete lg.rosters?.[member.id];
      applySave(lg, member, me, body.opp === undefined ? undefined : opp);
      await writeJson(path(lg.id), lg);
      return sendJson(res, 200, { ok: true, league: publicLeague(lg) }, noStore);
    }

    if (action === 'pin') {
      if (hashPin(lg.id, member.id, String(body.pin || '')) !== member.pin) return sendJson(res, 403, { error: 'Fel nuvarande PIN' }, noStore);
      if (!validPin(body.newPin)) return sendJson(res, 400, { error: 'PIN ska vara 4–8 siffror' }, noStore);
      member.pin = hashPin(lg.id, member.id, body.newPin);
      await writeJson(path(lg.id), lg);
      return sendJson(res, 200, { ok: true }, noStore);
    }

    return sendJson(res, 400, { error: 'Okänd åtgärd' }, noStore);
  } catch (err) {
    sendJson(res, 500, { error: 'Något gick fel', detail: String(err.message || err) }, noStore);
  }
}
