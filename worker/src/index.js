// Rinksides notisserver (Cloudflare Worker, gratisplanen).
//
// Cron varje minut: läser NHL:s /v1/score/now, jämför med förra läget (D1) och skickar
//   – mål, periodslut och slutresultat till FCM-ämnet "goals" (alla appar, filtreras på telefonen)
//   – personliga mål till enheter vars spelare (eller målvakt) är inblandade: kind mine/opp
// Hoppar ut direkt när inga matcher pågår. Varje körning ska hålla sig inom 10 ms CPU och 50 anrop.
//
// HTTP:
//   POST /register { token, profile, leagues: [{id, team}], settings, version, previous? }
//   POST /test     { token, kind }    testnotis via FCM till en enhet
//   GET  /window   matchfönstret för telefonens automatik (JSON); /window.txt svarar on/off
//   GET  /         status

import { accessToken, send } from './fcm.js';
import { buildIndex } from '../../public/marks.js';
import { diffGames, goalKey, isLive } from './events.js';
import { periodText, liveData, liveSig } from './live.js';
import { nightWindow } from './window.js';

export { periodText };

const NHL = 'https://api-web.nhle.com/v1';
const TOPIC = 'goals';
const TOPIC_LIVE = 'live'; // bara appversioner som kan visa Live Updates prenumererar
const ROSTER_TTL = 10 * 60_000;
const MAX_CALLS = 45; // marginal mot gratisplanens 50 anrop per körning

class Budget {
  constructor(max = MAX_CALLS) { this.n = 0; this.max = max; }
  use(k = 1) { this.n += k; }
  left() { return this.max - this.n; }
}

const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status, headers: { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' },
});

async function getJson(url, budget, timeout = 0) {
  budget.use();
  const r = await fetch(url, { headers: { 'User-Agent': 'Rinkside-push' }, cf: { cacheTtl: 0 }, ...(timeout ? { signal: AbortSignal.timeout(timeout) } : {}) });
  if (!r.ok) throw new Error(`${url} svarade ${r.status}`);
  return r.json();
}

async function kvGet(env, k, budget) {
  budget.use();
  const row = await env.DB.prepare('SELECT v FROM kv WHERE k = ?1').bind(k).first();
  return row ? JSON.parse(row.v) : null;
}
async function kvPut(env, k, v, budget) {
  budget.use();
  await env.DB.prepare('INSERT INTO kv (k, v) VALUES (?1, ?2) ON CONFLICT(k) DO UPDATE SET v = ?2').bind(k, JSON.stringify(v)).run();
}

// ---------- Texter ----------
const periodName = (n, type) => (type === 'SO' ? 'straffar' : type === 'OT' ? (n > 4 ? `${n - 3}OT` : 'OT') : `P${n}`);
const STRENGTH = { pp: 'PP', sh: 'SH', en: 'tom bur' };
function scoreLine(g, a, h) { return `${g.awayTeam.abbrev} ${a}–${h} ${g.homeTeam.abbrev}`; }

const fullName = (r) => `${r?.firstName?.default || ''} ${r?.lastName?.default || ''}`.trim();

/**
 * Målets texter med för- och efternamn. Assisterna har bara initial i målflödet ("L. Draisaitl"),
 * så förnamnen tas ur trupplistan i play-by-play; saknas den visas initialen.
 */
export function goalText(g, x, pbp = null) {
  const p = x.periodDescriptor || { number: x.period };
  const spots = new Map((pbp?.rosterSpots || []).map((r) => [r.playerId, r]));
  const assists = (x.assists || []).map((a) => fullName(spots.get(a.playerId)) || a.name?.default || '').filter(Boolean);
  const tags = [STRENGTH[x.strength], x.goalModifier === 'empty-net' ? 'tom bur' : null].filter(Boolean);
  const when = p.periodType === 'SO' ? 'Straffar' : `${periodName(p.number, p.periodType)} ${x.timeInPeriod}`;
  return {
    score: scoreLine(g, x.awayScore, x.homeScore),
    scorer: fullName(x) || x.name?.default || '',
    total: x.goalsToDate,
    assists,
    when: [when, ...new Set(tags)].join(' · '),
    time: [periodText(p, x.timeInPeriod), ...new Set(tags)].join(' · '),
  };
}

const escHtml = (t) => String(t).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
/**
 * Målraden och tidsraden, som ren text och som HTML (<b> för mina/motståndarens spelare,
 * assisterna kursivt inom parentes). marks = { scorer: bool, assists: [bool] }.
 */
export function goalLines(gt, marks = {}, extra = '') {
  const b = (on, t) => (on ? `<b>${escHtml(t)}</b>` : escHtml(t));
  const total = gt.total != null ? ` (${gt.total})` : '';
  const ass = gt.assists;
  const plain = `${gt.scorer}${total}${ass.length ? ` (${ass.join(', ')})` : ''}${extra ? ` · ${extra.replace(/<[^>]+>/g, '')}` : ''}`;
  const html = `${b(marks.scorer, gt.scorer)}${escHtml(total)}${ass.length ? ` <i>(${gt.assists.map((a, k) => b(marks.assists?.[k], a)).join(', ')})</i>` : ''}${extra ? ` · ${extra}` : ''}`;
  return { body: `${plain}\n${gt.time}`, html: `${html}<br>${escHtml(gt.time)}` };
}

function baseData(g, kind, tag) {
  return { kind, tag, game: g.id, teams: `${g.awayTeam.abbrev},${g.homeTeam.abbrev}`, at: Date.now() };
}

// ---------- Trupper ----------
async function loadRosters(env, leagueTeams, budget) {
  if (!leagueTeams.length) return new Map();
  budget.use();
  const { results } = await env.DB.prepare('SELECT league, team, name, me, them, fetched FROM rosters').all();
  const out = new Map();
  for (const r of results || []) out.set(`${r.league}|${r.team}`, r);
  return out;
}

/** Hämta mitt lag och veckans motståndare från Vercel-api:t (3 anrop). */
async function refreshRoster(env, league, team, budget) {
  const api = env.RINKSIDE_API;
  const lg = await getJson(`${api}/api/league?yahoo=${league}`, budget);
  const mu = (lg.matchups || []).find((m) => m.teams.some((t) => String(t.id) === String(team)));
  const opp = mu?.teams.find((t) => String(t.id) !== String(team));
  const [me, them] = await Promise.all([
    getJson(`${api}/api/league?yahoo=${league}&team=${team}`, budget).then((j) => j.players || []),
    opp ? getJson(`${api}/api/league?yahoo=${league}&team=${opp.id}`, budget).then((j) => j.players || []) : Promise.resolve([]),
  ]);
  const slim = (ps) => ps.map((p) => ({ name: p.name, team: p.team, active: p.active !== false, goalie: !!p.goalie }));
  budget.use();
  await env.DB.prepare(`INSERT INTO rosters (league, team, name, opp, me, them, fetched) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
    ON CONFLICT(league, team) DO UPDATE SET name = ?3, opp = ?4, me = ?5, them = ?6, fetched = ?7`)
    .bind(league, String(team), lg.name || null, opp ? String(opp.id) : null, JSON.stringify(slim(me)), JSON.stringify(slim(them)), Date.now()).run();
}

/** Uppdatera högst `max` trupper som är äldre än 10 minuter och som någon enhet följer. */
async function refreshStale(env, budget, max = 1) {
  if (budget.left() < 8) return 0;
  budget.use();
  const { results } = await env.DB.prepare(`SELECT DISTINCT json_extract(l.value, '$.id') AS league, json_extract(l.value, '$.team') AS team
    FROM devices d, json_each(d.leagues) l WHERE json_extract(l.value, '$.team') IS NOT NULL`).all();
  if (!results?.length) return 0;
  budget.use();
  const { results: have } = await env.DB.prepare('SELECT league, team, fetched FROM rosters').all();
  const age = new Map((have || []).map((r) => [`${r.league}|${r.team}`, r.fetched]));
  const stale = results.map((r) => ({ league: String(r.league), team: String(r.team), at: age.get(`${r.league}|${r.team}`) || 0 }))
    .filter((r) => Date.now() - r.at > ROSTER_TTL).sort((a, b) => a.at - b.at).slice(0, max);
  let n = 0;
  for (const r of stale) {
    if (budget.left() < 6) break;
    try { await refreshRoster(env, r.league, r.team, budget); n++; } catch (e) { console.log('Truppen kunde inte hämtas', r.league, r.team, e.message); }
  }
  return n;
}

// ---------- Personliga notiser ----------
export function indexFor(r) {
  return buildIndex({ leagues: [{ key: `y${r.league}`, name: r.name || `Liga ${r.league}`, me: { players: JSON.parse(r.me || '[]') }, opp: { players: JSON.parse(r.them || '[]') } }] });
}

/** Vilka av enhetens spelare är inblandade i målet? -> { kind, text } eller null */
export function involvement(indexes, goal) {
  const mine = [], opp = [];
  const add = (who, role, hits) => {
    for (const h of hits) (h.side === 'me' ? mine : opp).push({ who: h.name || who, role, league: h.league, active: h.active });
  };
  const marks = { scorer: false, assists: goal.assists.map(() => false), goalie: false };
  for (const ix of indexes) {
    const sh = ix.lookup(goal.team, goal.scorer.name);
    add(goal.scorer.name, 'mål', sh);
    if (sh.length) marks.scorer = true;
    goal.assists.forEach((a, k) => {
      const ah = ix.lookup(goal.team, a.name);
      add(a.name, 'assist', ah);
      if (ah.length) marks.assists[k] = true;
    });
    if (goal.goalie) {
      const gh = ix.lookup(goal.goalie.team, goal.goalie.name);
      add(goal.goalie.name, 'insläppt', gh);
      if (gh.length) marks.goalie = true;
    }
  }
  // Bänkade spelare räknas också (notisen säger det), men aktiva går först
  const pick = mine.length ? { kind: 'mine', list: mine } : opp.length ? { kind: 'opp', list: opp } : null;
  if (!pick) return null;
  const seen = new Set();
  const list = pick.list.sort((a, b) => b.active - a.active).filter((x) => !seen.has(x.who + x.role) && seen.add(x.who + x.role));
  return { kind: pick.kind, list, marks };
}

export function personalText(kind, inv, gt, goal) {
  const benched = inv.list.every((x) => !x.active) ? ' (bänk)' : '';
  const goalie = inv.list.every((x) => x.role === 'insläppt');
  const many = new Set(inv.list.map((x) => x.who)).size > 1;
  const title = goalie
    ? `${kind === 'mine' ? '😬 Mål på din målvakt' : '🧱 Mål på motståndarens målvakt'}${benched} · ${gt.score}`
    : `${kind === 'mine' ? `🚨 Din${many ? 'a' : ''}` : `Motståndarens`} spelare${benched} · ${gt.score}`;
  const extra = goalie && goal.goalie ? `mot <b>${escHtml(goal.goalie.name)}</b>` : '';
  return { title, ...goalLines(gt, inv.marks, extra), sub: [...new Set(inv.list.map((x) => x.league))].join(', ') };
}

/** Målvakten som släppte in målet, från play-by-play (goalieInNetId). */
export function goalieFor(pbp, x) {
  const p = (pbp.plays || []).find((e) => e.typeDescKey === 'goal' && e.timeInPeriod === x.timeInPeriod
    && (e.periodDescriptor?.number === (x.periodDescriptor?.number ?? x.period)) && e.details?.scoringPlayerId === x.playerId);
  const id = p?.details?.goalieInNetId;
  if (!id) return null;
  const r = (pbp.rosterSpots || []).find((s) => s.playerId === id);
  if (!r) return null;
  const team = r.teamId === pbp.homeTeam?.id ? pbp.homeTeam.abbrev : pbp.awayTeam?.abbrev;
  return { name: fullName(r), team };
}

// ---------- Körningen ----------
export async function runOnce(env, { force = false } = {}) {
  const budget = new Budget();
  const log = { calls: 0, events: 0, sent: 0, personal: 0 };
  const now = await getJson(`${NHL}/score/now`, budget);
  const games = now.games || [];
  const anyLive = games.some((g) => isLive(g.gameState));
  // Snabbaste vägen ut: inga pågående matcher och inget sparat läge med pågående matcher
  const prev = await kvGet(env, 'games', budget) || {};
  const prevLive = Object.values(prev).some((p) => isLive(p.s));
  if (!anyLive && !prevLive && !force) {
    // Rensa gammalt läge en gång när natten är slut
    if (Object.keys(prev).length) await kvPut(env, 'games', {}, budget);
    log.calls = budget.n;
    return log;
  }

  const { next, events } = diffGames(prev, games);
  log.events = events.length;

  let oauth = null;
  if (events.length) {
    oauth = await accessToken(env, budget);
    const goalEvents = events.filter((e) => e.type === 'goal');

    // Personligt: enheter med ligor/lag, deras trupper och målvakten från play-by-play
    budget.use();
    const { results: devs } = await env.DB.prepare('SELECT token, settings, leagues FROM devices').all();
    const devices = (devs || []).map((d) => ({ token: d.token, settings: JSON.parse(d.settings || '{}'), leagues: JSON.parse(d.leagues || '[]') }))
      .filter((d) => d.settings.enabled !== false && d.leagues.some((l) => l.team));
    const personalWanted = goalEvents.length && devices.some((d) => d.settings.mine !== false || d.settings.opp !== false);
    const rosters = personalWanted ? await loadRosters(env, devices, budget) : new Map();
    const pbpCache = new Map();
    const ixCache = new Map();

    for (const ev of events) {
      const g = ev.game;
      let data;
      if (ev.type === 'goal') {
        const x = ev.goal;
        // Play-by-play ger assisternas förnamn och målvakten som släppte in målet
        if (!pbpCache.has(g.id) && budget.left() > 3) {
          pbpCache.set(g.id, await getJson(`${NHL}/gamecenter/${g.id}/play-by-play`, budget, 5000).catch(() => null));
        }
        const pbp = pbpCache.get(g.id);
        const gt = goalText(g, x, pbp);
        const scoringTeam = x.teamAbbrev?.default || x.teamAbbrev;
        data = { ...baseData(g, 'goal', `g-${g.id}-${goalKey(x)}`), title: `🚨 Mål ${scoringTeam}! ${gt.score}`, ...goalLines(gt) };
        // Allmänt meddelande först, så att den personliga notisen (högre rang) kan ersätta den på telefonen
        if (budget.left() > 1) { const r = await send(env, oauth, { topic: TOPIC }, data, budget); if (r.ok) log.sent++; }

        if (personalWanted && rosters.size) {
          const goal = {
            team: scoringTeam,
            scorer: { name: gt.scorer },
            assists: (x.assists || []).map((a) => ({ name: a.name?.default || '' })),
            goalie: pbp ? goalieFor(pbp, x) : null,
          };
          for (const d of devices) {
            const ixs = d.leagues.filter((l) => l.team).map((l) => {
              const k = `${l.id}|${l.team}`;
              if (!ixCache.has(k)) ixCache.set(k, rosters.has(k) ? indexFor(rosters.get(k)) : null);
              return ixCache.get(k);
            }).filter(Boolean);
            const inv = involvement(ixs, goal);
            if (!inv || d.settings[inv.kind] === false) continue;
            if (budget.left() < 2) { console.log('Anropsbudgeten slut – personliga notiser hoppades över'); break; }
            const t = personalText(inv.kind, inv, gt, goal);
            const r = await send(env, oauth, { token: d.token }, { ...data, kind: inv.kind, ...t }, budget);
            if (r.ok) log.personal++;
            else if (r.unregistered) { budget.use(); await env.DB.prepare('DELETE FROM devices WHERE token = ?1').bind(d.token).run(); }
          }
        }
        continue;
      }
      if (ev.type === 'period') {
        const n = g.periodDescriptor?.number ?? g.period;
        data = { ...baseData(g, 'period', `p-${g.id}-${n}`), title: `Periodslut: ${scoreLine(g, g.awayTeam.score, g.homeTeam.score)}`,
          body: `Efter ${periodName(n, g.periodDescriptor?.periodType)}${g.awayTeam.sog != null ? ` · skott ${g.awayTeam.sog}–${g.homeTeam.sog}` : ''}` };
      } else if (ev.type === 'final') {
        const last = g.gameOutcome?.lastPeriodType;
        data = { ...baseData(g, 'final', `f-${g.id}`), title: `Slut: ${scoreLine(g, g.awayTeam.score, g.homeTeam.score)}${last && last !== 'REG' ? ` (${last === 'SO' ? 'straffar' : 'förl.'})` : ''}`,
          body: g.awayTeam.sog != null ? `Skott ${g.awayTeam.sog}–${g.homeTeam.sog}` : 'Matchen är slut' };
      }
      if (data && budget.left() > 1) { const r = await send(env, oauth, { topic: TOPIC }, data, budget); if (r.ok) log.sent++; }
    }
  }

  // Pågående matcher till statusraden och Now Bar: en gång per match när något syns ändras.
  // Går till ämnet; telefonen visar bara matcher och lag som användaren bevakar.
  for (const g of games) {
    const cur = next[g.id];
    if (!cur) continue;
    const before = prev[g.id]?.l;
    const sig = liveSig(g);
    cur.l = before;
    if (before === sig) continue;
    if (budget.left() < 3) break;
    const score = (l) => (l ? l.split('|').slice(1, 3).join('-') : null);
    try {
      oauth ||= await accessToken(env, budget);
      const r = await send(env, oauth, { topic: TOPIC_LIVE }, liveData(g, { fresh: before != null && score(before) !== score(sig) }), budget);
      if (r.ok) { cur.l = sig; log.live = (log.live || 0) + 1; }
    } catch (e) { console.log('Live-uppdateringen misslyckades', g.id, e.message); }
  }

  if (JSON.stringify(next) !== JSON.stringify(prev)) await kvPut(env, 'games', next, budget);
  // Sista pågående match tog slut: matchfönstret stängs 30 minuter senare
  if (prevLive && !anyLive) await kvPut(env, 'lastEnd', Date.now(), budget);
  // Lugn minut under matchtid: passa på att förnya en gammal trupp
  if (anyLive && !events.length) await refreshStale(env, budget, 1);
  log.calls = budget.n;
  return log;
}

// ---------- HTTP ----------
const cleanLeagues = (ls) => (Array.isArray(ls) ? ls : []).slice(0, 4)
  .filter((l) => /^\d{1,9}$/.test(String(l?.id || '')))
  .map((l) => ({ id: String(l.id), team: /^\d{1,3}$/.test(String(l.team ?? '')) ? String(l.team) : null }));

function cleanSettings(s) {
  s = s && typeof s === 'object' ? s : {};
  const b = (v, d = true) => (typeof v === 'boolean' ? v : d);
  return {
    enabled: b(s.enabled), mine: b(s.mine), opp: b(s.opp), goals: b(s.goals), periods: b(s.periods), finals: b(s.finals), live: b(s.live, false),
    teams: (Array.isArray(s.teams) ? s.teams : []).filter((t) => /^[A-Z]{2,4}$/.test(t)).slice(0, 32),
    games: (Array.isArray(s.games) ? s.games : []).map(String).filter((g) => /^\d{6,12}$/.test(g)).slice(-30),
  };
}

async function register(req, env, ctx) {
  const body = await req.json().catch(() => null);
  const token = String(body?.token || '');
  if (token.length < 20 || token.length > 4096) return json({ error: 'Ogiltig token' }, 400);
  if (body.previous && body.previous !== token) await env.DB.prepare('DELETE FROM devices WHERE token = ?1').bind(String(body.previous)).run();
  const settings = cleanSettings(body.settings);
  if (!settings.enabled) {
    await env.DB.prepare('DELETE FROM devices WHERE token = ?1').bind(token).run();
    return json({ ok: true, removed: true });
  }
  const leagues = cleanLeagues(body.leagues);
  await env.DB.prepare(`INSERT INTO devices (token, profile, settings, leagues, version, updated) VALUES (?1, ?2, ?3, ?4, ?5, ?6)
    ON CONFLICT(token) DO UPDATE SET profile = ?2, settings = ?3, leagues = ?4, version = ?5, updated = ?6`)
    .bind(token, body.profile ? String(body.profile).slice(0, 30) : null, JSON.stringify(settings), JSON.stringify(leagues), Number(body.version) || 0, Date.now()).run();
  // Hämta trupperna direkt för nya ligor/lag (i bakgrunden)
  if (leagues.some((l) => l.team)) ctx.waitUntil(refreshStale(env, new Budget(40), 3).catch((e) => console.log('Trupper', e.message)));
  return json({ ok: true, leagues: leagues.length });
}

async function test(req, env) {
  const body = await req.json().catch(() => null);
  const token = String(body?.token || '');
  const known = await env.DB.prepare('SELECT 1 FROM devices WHERE token = ?1').bind(token).first();
  if (!known) return json({ error: 'Okänd enhet – registrera först' }, 404);
  const kind = ['mine', 'opp', 'goal'].includes(body.kind) ? body.kind : 'mine';
  const budget = new Budget();
  const oauth = await accessToken(env, budget);
  const r = await send(env, oauth, { token }, {
    kind, tag: `t-${Date.now()}`, game: 'test', teams: '', at: Date.now(),
    title: String(body.title || 'Testnotis från Rinkside').slice(0, 120),
    body: String(body.body || 'Notisservern når din telefon.').slice(0, 300),
    ...(body.html ? { html: String(body.html).slice(0, 400) } : {}),
  }, budget);
  return json(r, r.ok ? 200 : 502);
}

async function windowState(env) {
  const [sched, games, lastEnd] = await Promise.all([
    fetch(`${NHL}/schedule/now`, { headers: { 'User-Agent': 'Rinkside-push' }, cf: { cacheTtl: 300, cacheEverything: true } })
      .then((r) => (r.ok ? r.json() : null)).catch(() => null),
    env.DB.prepare("SELECT v FROM kv WHERE k = 'games'").first(),
    env.DB.prepare("SELECT v FROM kv WHERE k = 'lastEnd'").first(),
  ]);
  const state = games ? JSON.parse(games.v) : {};
  const w = nightWindow({
    now: Date.now(),
    games: (sched?.gameWeek || []).flatMap((d) => d.games || []),
    live: Object.values(state).some((p) => isLive(p.s)),
    lastEnd: lastEnd ? JSON.parse(lastEnd.v) : null,
  });
  const iso = (t) => (t ? new Date(t).toISOString() : undefined);
  return { ...w, from: iso(w.from), until: iso(w.until), schedule: !!sched };
}

async function status(env) {
  const [d, r, g] = await Promise.all([
    env.DB.prepare('SELECT COUNT(*) AS n FROM devices').first(),
    env.DB.prepare('SELECT league, team, name, fetched FROM rosters').all(),
    env.DB.prepare("SELECT v FROM kv WHERE k = 'lastRun'").first(),
  ]);
  return json({ devices: d?.n || 0, rosters: (r.results || []).map((x) => ({ ...x, age: Math.round((Date.now() - x.fetched) / 60000) + ' min' })), lastRun: g ? JSON.parse(g.v) : null });
}

export default {
  async fetch(req, env, ctx) {
    const { pathname } = new URL(req.url);
    if (req.method === 'OPTIONS') return new Response(null, { headers: { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'POST, GET', 'Access-Control-Allow-Headers': 'Content-Type' } });
    try {
      if (req.method === 'POST' && pathname === '/register') return await register(req, env, ctx);
      if (req.method === 'POST' && pathname === '/test') return await test(req, env);
      if (req.method === 'GET' && pathname === '/') return await status(env);
      if (req.method === 'GET' && pathname === '/window') return json(await windowState(env));
      if (req.method === 'GET' && pathname === '/window.txt') {
        const w = await windowState(env);
        return new Response(w.active ? 'on' : 'off', { headers: { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' } });
      }
      return json({ error: 'Finns inte' }, 404);
    } catch (e) {
      console.log('Fel', e.stack || e.message);
      return json({ error: e.message }, 500);
    }
  },

  async scheduled(event, env, ctx) {
    try {
      const log = await runOnce(env);
      // Spara bara när något hände (sparar D1-skrivningar under tomma minuter)
      if (log.events) await env.DB.prepare("INSERT INTO kv (k, v) VALUES ('lastRun', ?1) ON CONFLICT(k) DO UPDATE SET v = ?1")
        .bind(JSON.stringify({ ...log, at: new Date().toISOString() })).run();
      if (log.events) console.log('Körning', JSON.stringify(log));
    } catch (e) {
      console.log('Körningen misslyckades', e.stack || e.message);
    }
  },
};
