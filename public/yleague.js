// Fantasy-kolumnen: veckans matchups i en eller två Yahoo-ligor, lästa från Yahoos publika
// ligasidor via /api/league?yahoo=<id> (cachas 5 min). Väljer man sitt lag hämtas lagets och
// motståndarens trupper (/api/league?yahoo=<id>&team=<n>) och spelarna markeras i appen:
// orange (mitt lag) och ljusblå (motståndare) som standard; färgerna kan väljas per liga.
// ligataggen visar vilken liga.

import { nhlAbbr, splitName, leagueTag } from './marks.js';
import { fantasyPoints } from './roster.js';
import { teamDay, statsIndex } from './daypoints.js';
import { PALETTE, cleanColors, styleAttr } from './palette.js';

const REFRESH_MS = 5 * 60_000;
const MAX = 2;
const NO_SCORING = 'Ligans poängsystem kunde inte läsas från Yahoo.';

export function initYLeague({ store, esc, onRosters, onMarks, onNotice, getDate = () => null, getShown = () => null }) {
  const root = document.querySelector('#fantasy');
  // Sökrutan ligger utanför det som ritas om, så att fokus och text står kvar
  if (root) root.innerHTML = `<div class="yl-mode" role="tablist" aria-label="Visa">
      <button type="button" role="tab" data-yl-mode="mu">Matchups</button><button type="button" role="tab" data-yl-mode="top">Topplista</button></div><div class="yl-search"><input type="search" data-yl-q placeholder="Sök spelare – vilket lag, FA eller waivers?" autocomplete="off" enterkeyhint="search"><ul class="yl-res" hidden></ul></div><div data-yl-body></div>`;
  const el = root?.querySelector('[data-yl-body]');
  const qEl = root?.querySelector('[data-yl-q]');
  const resEl = root?.querySelector('.yl-res');

  // Sparade ligor: [{ id, team }]. Flytta över det gamla formatet (en liga).
  let saved = store.get('rs.yleagues', null);
  if (!Array.isArray(saved)) {
    const id = store.get('rs.yleague', '10098');
    saved = id ? [{ id: String(id), team: store.get('rs.yteam', null) }] : [];
  }
  const y = {
    palette: null, // index för ligan vars färgpanel är öppen
    leagues: saved.slice(0, MAX).map((l) => ({ id: String(l.id), team: l.team ?? null, mark: l.mark !== false, colors: cleanColors(l.colors), data: null, error: '', rosters: null })),
    form: null, // null | 'add' | index som byts
    timer: null,
  };
  // Läge: veckans matchups eller topplista över fantasypoäng. Topplistans period och filter sparas.
  let mode = store.get('rs.ylMode', 'mu') === 'top' ? 'top' : 'mu';
  const topOpt = { period: 'today', avail: false, more: false, view: 'players', ...(store.get('rs.ylTop', null) || {}) };
  const openTeams = new Set(); // utfällda lag i Topplistans läge Lag ("<liga>:<lag>")
  if (topOpt.v !== 2) Object.assign(topOpt, { period: 'today', v: 2 }); // "I dag" blev ny standard
  const modeBtns = root ? [...root.querySelectorAll('[data-yl-mode]')] : [];
  const paintMode = () => modeBtns.forEach((b) => { const on = b.dataset.ylMode === mode; b.classList.toggle('on', on); b.setAttribute('aria-selected', on); });
  paintMode();
  modeBtns.forEach((b) => b.addEventListener('click', () => {
    if (mode === b.dataset.ylMode) return;
    mode = b.dataset.ylMode;
    store.set('rs.ylMode', mode);
    paintMode();
    render();
    if (mode === 'top') y.leagues.forEach((L) => loadTop(L));
    else loadToday();
  }));
  // mark: färga ligans spelare (mitt lag/motståndaren) i mållistan och på matchkorten. Sparas bara när det är av.
  const persist = () => store.set('rs.yleagues', y.leagues.map(({ id, team, mark, colors }) => ({
    id, team, ...(mark ? {} : { mark: false }), ...(colors ? { colors } : {}),
  })));

  const myMatchup = (L) => L.data?.matchups.find((m) => m.teams.some((t) => String(t.id) === String(L.team)));

  // Nuvarande trupper (onRosters: widgeten och notiserna) och trupperna för matchdagen som visas
  // (onMarks: markeringarna i mållistan och på matchkorten).
  const pack = (pick) => {
    const leagues = y.leagues.map((L) => {
      const r = L.mark && pick(L);
      return r && { key: `y${L.id}`, name: L.data?.name || `Liga ${L.id}`, me: { players: r.me }, opp: { players: r.opp }, colors: L.colors };
    }).filter(Boolean);
    return leagues.length ? { loggedIn: true, leagues } : null;
  };
  // Yahoos fantasydag: byter 03.00 östkusttid (09.00 svensk tid)
  const yahooToday = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'America/New_York' }).format(new Date(Date.now() - 3 * 3600_000));
  function shownRosters(L) {
    const date = getShown();
    if (date && L.day?.date === date) return L.day.rosters;
    // I dag duger den nuvarande truppen tills dagens är hämtad; en annan dag visas hellre inget än fel
    return !date || date === yahooToday() ? L.rosters : null;
  }
  const emitMarks = () => onMarks(pack(shownRosters));
  function emit() { onRosters(pack((L) => L.rosters)); emitMarks(); }

  /** Min trupp och veckans motståndares, som de stod den visade matchdagen. */
  async function loadShown(L) {
    const date = getShown(), team = L.team;
    if (!date || !team) return;
    const get = (t) => fetchJson(`/api/league?yahoo=${L.id}&team=${t}&date=${date}`);
    try {
      const me = await get(team);
      const opp = me.opp ? (await get(me.opp)).players : [];
      if (L.team !== team || getShown() !== date) return; // bytt lag eller dag under tiden
      L.day = { date, rosters: { me: me.players, opp } };
      emitMarks();
    } catch (e) { console.warn('Truppen för dagen kunde inte hämtas', L.id, date, e.message); }
  }

  async function fetchJson(url) {
    const r = await fetch(url);
    const j = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(j.error || r.status);
    return j;
  }

  async function loadRosters(L) {
    const mu = myMatchup(L);
    if (!mu) { L.rosters = null; emit(); return; }
    const me = mu.teams.find((t) => String(t.id) === String(L.team));
    const opp = mu.teams.find((t) => t !== me);
    try {
      const [a, b] = await Promise.all([
        fetchJson(`/api/league?yahoo=${L.id}&team=${me.id}`), fetchJson(`/api/league?yahoo=${L.id}&team=${opp.id}`),
      ]);
      L.rosters = { me: a.players, opp: b.players };
    } catch (e) {
      L.error = `Kunde inte läsa trupperna: ${e.message}`;
    }
    emit();
    render();
  }

  async function loadLeague(L) {
    try {
      L.data = await fetchJson(`/api/league?yahoo=${L.id}`);
      if (L.data.scoring) L.scoring = L.data.scoring; // annars gäller det senast kända
      L.error = '';
      milestones(L);
    } catch (e) {
      L.error = `Kunde inte hämta ligan från Yahoo: ${e.message}`;
    }
    render();
    if (L.team) { loadRosters(L); loadShown(L); }
    // Dagens topplista behöver ligans lag för att hitta ägarna
    if (mode === 'top' && topOpt.period === 'today' && L.data && (!L.owners || !L.top?.[topKey()]?.players)) loadTop(L, true);
  }

  // Topplistan hämtas bara när den visas, och högst var 5:e minut per period och filter.
  // "Dag" följer datumet i kalendern och räknas fram ur NHL:s matchstatistik (/api/fstats)
  // med ligans poängsystem – Yahoos spelarlista kan bara visa dagens datum.
  const dayDate = () => getDate() || '';
  const topKey = () => `${topOpt.period === 'today' ? `day:${dayDate()}` : topOpt.period}|${topOpt.avail ? 1 : 0}`;
  // Dagens matchstatistik per datum ('' = i dag), delad av topplistan och matchup-kortens "I dag"
  const days = {};
  function dayStats(date, force) {
    const d = (days[date] ||= {});
    if (d.loading) return d.loading;
    if (!force && d.data && Date.now() - d.at < (date ? 30 * 60_000 : 2 * 60_000)) return Promise.resolve(d.data);
    d.loading = fetchJson(`/api/fstats${date ? `?date=${date}` : ''}`)
      .then((j) => { Object.assign(d, { data: j, at: Date.now() }); return j; })
      .finally(() => { d.loading = null; });
    return d.loading;
  }
  // "I dag" i matchup-korten: dagens statistik + alla lags trupper
  let todayBusy = false;
  async function loadToday() {
    if (todayBusy || !y.leagues.some((L) => L.data)) return;
    todayBusy = true;
    try { await Promise.all([dayStats(''), loadSearchData()]); } catch { /* visas utan I dag */ }
    todayBusy = false;
    if (mode === 'mu') render();
  }
  const fmt1 = (n) => n.toFixed(1);
  const signed = (n) => (n < 0 ? '−' : '+') + Math.abs(n).toFixed(1);
  function dayStatus(d) {
    const parts = [];
    if (d.live) parts.push(`<i class="dot"></i>${d.live} live`);
    if (d.rest) parts.push(`${d.rest} kvar`);
    return parts.join(' · ') || (d.played ? 'klart' : 'inga matcher');
  }
  function ownerOf(L, p) {
    const o = L.owners?.get(key(p.team, p.name)) || L.byLast?.get(lastKey(p.team, p.name));
    if (o) return { owner: o.name, ownerId: o.id };
    const k = key(p.team, p.name);
    if (L.waivers?.has(k)) return { owner: 'W', until: L.waivers.get(k) || null };
    return { owner: 'FA' };
  }
  // Vald dag i kalendern: alla lags trupper som de stod den dagen (bänken ändras dag för dag)
  async function loadDayRosters(L, force) {
    const date = dayDate();
    if (!date || topOpt.period !== 'today' || topOpt.view !== 'teams' || !L.data) return;
    const d = ((L.dayRosters ||= {})[date] ||= { at: 0, teams: new Map() });
    if (d.loading || (!force && Date.now() - d.at < 30 * 60_000)) return;
    d.loading = true;
    let failed = false;
    await Promise.all(L.data.matchups.flatMap((m) => m.teams).map(async (t) => {
      try { d.teams.set(String(t.id), (await fetchJson(`/api/league?yahoo=${L.id}&team=${t.id}&date=${date}`)).players); } catch { failed = true; }
    }));
    Object.assign(d, { loading: false, done: true, at: failed ? 0 : Date.now() });
    if (mode === 'top' && dayDate() === date) render();
  }
  async function loadTop(L, force) {
    loadDayRosters(L, force);
    const k = topKey();
    const cur = L.top?.[k];
    const day = topOpt.period === 'today';
    if (day && !L.data) return; // poängsystemet kommer med ligan; loadLeague fortsätter här
    // Dagens lista uppdateras varannan minut, en avslutad dag behöver inte hämtas om
    const maxAge = day ? (dayDate() ? 30 * 60_000 : 2 * 60_000) : REFRESH_MS;
    if (!force && cur && (cur.loading || Date.now() - cur.at < maxAge)) return;
    L.top ||= {};
    L.top[k] = { ...(cur || {}), loading: true, at: cur?.at || 0 };
    try {
      if (day) {
        const date = dayDate();
        const [fs] = await Promise.all([dayStats(date, force), loadSearchData()]);
        if (!L.scoring) throw new Error(NO_SCORING);
        let players = (fs.players || []).map((p) => ({
          name: p.name, team: p.team, pos: p.pos, gp: null, live: p.live, fp: fantasyPoints(p, p.goalie, L.scoring), ...ownerOf(L, p),
        })).filter((p) => p.fp !== 0);
        if (topOpt.avail) players = players.filter((p) => p.owner === 'FA' || p.owner === 'W');
        players.sort((a, b) => b.fp - a.fp);
        L.top[k] = { players: players.slice(0, 50), fetchedAt: new Date().toISOString(), at: Date.now(), source: 'nhl', games: (fs.games || []).length };
      } else {
        const j = await fetchJson(`/api/league?yahoo=${L.id}&top=${topOpt.period}${topOpt.avail ? '&avail=1' : ''}`);
        L.top[k] = { players: j.players, fetchedAt: j.fetchedAt, at: Date.now() };
      }
    } catch (e) {
      L.top[k] = { ...(cur || {}), loading: false, error: e.message, at: Date.now() };
    }
    if (mode === 'top' && topKey() === k) render();
  }

  setInterval(() => {
    if (document.hidden) return;
    if (mode === 'top' && topOpt.period === 'today' && !dayDate()) y.leagues.forEach((L) => loadTop(L));
    if (mode === 'mu') loadToday();
  }, 2 * 60_000);

  async function load() {
    clearTimeout(y.timer);
    if (mode === 'top') y.leagues.forEach((L) => loadTop(L));
    await Promise.all(y.leagues.map(loadLeague));
    render();
    if (mode === 'mu') loadToday();
    y.timer = setTimeout(load, REFRESH_MS);
  }

  const pts = (n) => (n == null ? '–' : n.toFixed(2));
  // Säsongens totalpoäng: Standings (uppdateras av Yahoo först på måndagar) + veckans poäng.
  // Har Yahoo inte hunnit räkna in förra veckan än visas bara Standings-siffran med en *.
  function seasonTotal(t, week) {
    if (t.season == null) return null;
    const behind = !!(week && t.played != null && t.played < week - 1);
    return { behind, total: behind ? t.season : t.season + (t.points || 0) };
  }

  // Notis när ett lags säsongstotal passerar 500, 1000, 1500 … Senast sedda nivå sparas per
  // liga och lag, så att varje gräns bara aviseras en gång (första hämtningen sätter bara nivåerna).
  const STEP = 500;
  function milestones(L) {
    const all = store.get('rs.ylMilestones', {}) || {};
    const first = !all[L.id];
    const seen = all[L.id] || {};
    const fmt = (n) => n.toLocaleString('sv-SE');
    for (const mu of L.data?.matchups || []) for (const t of mu.teams) {
      const s = seasonTotal(t, mu.week);
      if (!s) continue;
      const level = Math.floor(s.total / STEP) * STEP;
      const prev = seen[t.id];
      if (prev == null || level > prev) {
        if (!first && prev != null && level > 0 && !document.body.classList.contains('no-fantasy')) {
          onNotice?.(`🏒 ${t.name} har passerat ${fmt(level)} poäng för säsongen (${L.data.name || `liga ${L.id}`})`);
        }
        seen[t.id] = level;
      }
    }
    all[L.id] = seen;
    store.set('rs.ylMilestones', all);
  }

  function season(t, week) {
    const st = seasonTotal(t, week);
    if (!st) return '';
    const { behind, total } = st;
    const tip = behind
      ? `Säsong ${pts(t.season)} enligt Yahoos Standings – förra veckan är inte inräknad än`
      : `Säsong: ${pts(t.season)} (Standings) + ${pts(t.points || 0)} denna vecka`;
    return ` · <span class="yl-season" title="${esc(tip)}">Σ ${total.toFixed(1)}${behind ? '*' : ''}</span>`;
  }

  function teamRow(L, i, t, other, mu, top, day) {
    const mine = mu.teams.some((x) => String(x.id) === String(L.team));
    const side = String(t.id) === String(L.team) ? 'me' : mine ? 'opp' : '';
    const has = t.points != null && other.points != null && t.points !== other.points;
    const res = has ? (t.points > other.points ? ' win' : ' lose') : '';
    return `<div class="yl-team ${side}${res}">
      <div class="yl-name"><b>${esc(t.name)}</b><span>${esc(t.record)}${t.rank ? ` · ${esc(t.rank)}` : ''}${season(t, mu.week)}</span></div>
      ${day ? `<div class="yl-day" title="Dagens poäng för startuppställningen, uträknat ur NHL:s matchstatistik"><small>I dag</small><b>${signed(day.total)}</b><span>${dayStatus(day)}</span></div>` : ''}
      <div class="yl-pts"><b><span class="yl-slot">${t.points != null && t.points === top ? '<span class="yl-star" title="Veckans högsta poäng i ligan">⭐</span>' : ''}</span>${pts(t.points)}</b><span title="Yahoos prognos">${pts(t.proj)}</span></div>
    </div>`;
  }

  /** Färgpanelen under ligans rubrik: av/på och färger för mitt lag och motståndaren. */
  function palette(L, i) {
    const cur = { me: L.colors?.me || 'orange', opp: L.colors?.opp || 'sky' };
    const row = (side, label) => `<div class="yl-pal-row"><span>${label}</span><div class="yl-swatches">${PALETTE.map((p) => {
      const other = cur[side === 'me' ? 'opp' : 'me'] === p.id;
      return `<button type="button" class="yl-swatch" style="--c: var(--pal-${p.id})" data-yl-color="${i}:${side}:${p.id}" aria-pressed="${cur[side] === p.id}" aria-label="${p.name}${other ? ' (används redan)' : ''}" title="${p.name}"${other ? ' disabled' : ''}></button>`;
    }).join('')}</div></div>`;
    return `<div class="yl-pal${L.mark ? '' : ' off'}" role="group" aria-label="Färger för ${esc(L.data.name || 'ligan')}">
      <label class="switch"><input type="checkbox" role="switch" data-yl-markon="${i}" ${L.mark ? 'checked' : ''}><span class="track" aria-hidden="true"><span class="knob"></span></span><span class="lbl">Färga spelare i mållistan och på matchkorten</span></label>
      ${row('me', 'MITT LAG')}${row('opp', 'MOTSTÅNDAREN')}
      <div class="yl-pal-foot"><button type="button" class="textbtn" data-yl-colreset="${i}"${L.colors ? '' : ' disabled'}>Standardfärger</button><button type="button" class="textbtn" data-yl-palclose>Klar</button></div>
    </div>`;
  }

  function form(kind, value = '') {
    return `<form class="yl-form" data-yl-form="${kind}">
      <label>${kind === 'add' ? 'Lägg till Yahoo-liga – ID' : 'Yahoo-ligans ID'}<input name="league" inputmode="numeric" pattern="[0-9]+" value="${esc(value)}" placeholder="t.ex. 10098" required></label>
      <p>Ligan måste vara publik hos Yahoo. ID:t är siffrorna i adressen, t.ex. hockey.fantasysports.yahoo.com/hockey/<b>10098</b>.</p>
      <div class="yl-actions"><button class="btn">${kind === 'add' ? 'Lägg till' : 'Visa ligan'}</button>${y.leagues.length ? '<button type="button" class="mu-btn ghost" data-yl-cancel>Avbryt</button>' : ''}</div></form>`;
  }

  function section(L, i) {
    if (y.form === i) return form(i, L.id);
    const head = (name, week) => `<div class="yl-head">
        <div><b>${esc(name)}</b><span>${week}</span></div>
        ${L.data ? `<label class="yl-pick">Mitt lag <select data-yl-team="${i}"><option value="">Välj…</option>${
          L.data.matchups.flatMap((m) => m.teams).sort((a, b) => a.name.localeCompare(b.name, 'sv'))
            .map((t) => `<option value="${t.id}" ${String(t.id) === String(L.team) ? 'selected' : ''}>${esc(t.name)}</option>`).join('')
        }</select></label>` : ''}
        ${L.data && L.team ? `<button type="button" class="yl-chip yl-mark${L.mark ? ' on' : ''}" data-yl-mark="${i}" aria-expanded="${y.palette === i}" title="Färga mål och assist av spelare i ditt lag och hos motståndaren – tryck för att slå av/på och välja färger"><i class="me"></i><i class="opp"></i>Färga spelare</button>` : ''}
      </div>${y.palette === i && L.data && L.team ? palette(L, i) : ''}`;
    if (!L.data) {
      return `<section class="yl-league"${styleAttr(L.colors)}>${head(`Liga ${L.id}`, L.error ? '' : 'Hämtar…')}
        ${L.error ? `<p class="mu-msg">${esc(L.error)}</p>` : ''}
        <p class="yl-foot"><button class="textbtn" data-yl-edit="${i}">Byt liga</button> · <button class="textbtn" data-yl-remove="${i}">Ta bort</button></p></section>`;
    }
    const mine = myMatchup(L);
    const list = [...L.data.matchups].sort((a, b) => (b === mine) - (a === mine));
    // Veckans högsta poäng i ligan får en stjärna (alla vid delad topp)
    const all = L.data.matchups.flatMap((m) => m.teams.map((t) => t.points)).filter((n) => n != null && n > 0);
    const top = all.length ? Math.max(...all) : null;
    const at = new Date(L.data.fetchedAt).toLocaleTimeString('sv-SE', { hour: '2-digit', minute: '2-digit' });
    const fsT = days['']?.data;
    const look = fsT && L.teamRosters && L.scoring ? statsIndex(fsT) : null;
    const day = (t) => (look && L.teamRosters.has(String(t.id)) ? teamDay(L.teamRosters.get(String(t.id)), fsT, look, L.scoring) : null);
    return `<section class="yl-league"${styleAttr(L.colors)}>${head(L.data.name || 'Ligan', `Vecka ${L.data.week ?? '–'}`)}
      ${L.error ? `<p class="mu-msg">${esc(L.error)}</p>` : ''}
      ${list.map((m) => `<a class="yl-mu${m === mine ? ' mine' : ''}" href="${esc(m.url)}" target="_blank" rel="noopener">
        ${teamRow(L, i, m.teams[0], m.teams[1], m, top, day(m.teams[0]))}${teamRow(L, i, m.teams[1], m.teams[0], m, top, day(m.teams[1]))}</a>`).join('')}
      <p class="yl-foot">Från Yahoo kl. ${at} · <button class="textbtn" data-yl-edit="${i}">Byt liga</button>${y.leagues.length > 1 ? ` · <button class="textbtn" data-yl-remove="${i}">Ta bort</button>` : ''}</p>
    </section>`;
  }

  const dayLabel = () => (dayDate() ? new Date(`${dayDate()}T12:00:00`).toLocaleDateString('sv-SE', { day: 'numeric', month: 'short' }) : 'I dag');
  const PERIODS = [['today', null], ['season', 'Säsong'], ['l30', '30 dagar'], ['l7', '7 dagar']];
  function ownerTag(L, i, p) {
    if (p.owner === 'FA') return '<span class="yl-st fa" title="Free agent">FA</span>';
    if (p.owner === 'W') return `<span class="yl-st w" title="På waivers${p.until ? ` till ${esc(p.until)}` : ''}">W${p.until ? ` (${esc(p.until)})` : ''}</span>`;
    const mu = myMatchup(L);
    const side = L.team && String(p.ownerId) === String(L.team) ? 'me'
      : mu?.teams.some((t) => String(t.id) === String(p.ownerId)) ? 'opp' : '';
    return `<span class="yl-st own ${side}">${esc(p.owner)}</span>`;
  }
  function teamsSection(L, i) {
    const name = L.data?.name || `Liga ${L.id}`;
    const fs = days[dayDate()]?.data;
    const dated = dayDate() ? L.dayRosters?.[dayDate()] : null;
    const rosters = dayDate() ? (dated?.done ? dated.teams : null) : L.teamRosters;
    const headHtml = `<div class="yl-head"><div><b>${esc(name)}</b><span>Flest fantasypoäng per lag · ${dayDate() ? esc(dayLabel()) : 'i dag'}</span></div></div>`;
    if (L.data && !L.scoring) return `<section class="yl-league yl-top"${styleAttr(L.colors)}>${headHtml}<p class="yl-foot">${NO_SCORING}</p></section>`;
    if (!fs || !rosters || !L.data) return `<section class="yl-league yl-top"${styleAttr(L.colors)}>${headHtml}<p class="yl-foot">Hämtar…</p></section>`;
    const look = statsIndex(fs);
    const mu = myMatchup(L);
    const rows = L.data.matchups.flatMap((m) => m.teams)
      .map((t) => ({ t, d: rosters.has(String(t.id)) ? teamDay(rosters.get(String(t.id)), fs, look, L.scoring) : null }))
      .sort((a, b) => (b.d?.total ?? -1) - (a.d?.total ?? -1));
    const best = rows[0]?.d?.total > 0 ? rows[0].d.total : null;
    const at = new Date(days[dayDate()].at).toLocaleTimeString('sv-SE', { hour: '2-digit', minute: '2-digit' });
    return `<section class="yl-league yl-top"${styleAttr(L.colors)}>${headHtml}
      <ol class="yl-tlist">${rows.map(({ t, d }, k) => {
        const id = `${i}:${t.id}`;
        const open = openTeams.has(id) && d;
        const side = L.team && String(t.id) === String(L.team) ? 'me' : mu?.teams.some((x) => String(x.id) === String(t.id)) ? 'opp' : '';
        return `<li><button type="button" class="yl-trow ${side}" data-yl-open="${id}" aria-expanded="${!!open}"${d ? '' : ' disabled'}>
          <span class="yl-rk">${k + 1}</span>
          <span class="yl-pn"><b>${esc(t.name)}</b><span>${d ? dayStatus(d) : 'truppen kunde inte läsas'}</span></span>
          <span class="yl-fp${d?.live ? ' live' : ''}"><span class="yl-slot">${d && d.total === best ? '<span class="yl-star" title="Dagens högsta poäng i ligan">⭐</span>' : ''}</span>${d ? fmt1(d.total) : '–'}</span>
          <span class="yl-chev" aria-hidden="true">${d ? '⌄' : ''}</span></button>
          ${open ? `<div class="yl-tdet">${d.players.length ? d.players.map((p) => `<div class="${p.bench ? 'bench' : p.state === 'pre' ? 'pre' : ''}">
              <span>${p.state === 'live' && !p.bench ? '<i class="dot"></i>' : ''}${esc(p.name)} <small>${esc(p.team)}${p.bench ? ' · bänk, räknas inte' : p.state === 'pre' ? ' · har inte spelat än' : p.line ? ` · ${esc(p.line)}` : ''}</small></span>
              <b>${p.state === 'pre' && !p.fp ? '' : fmt1(p.fp)}</b></div>`).join('') : '<p>Inga spelare i dagens matcher.</p>'}</div>` : ''}</li>`;
      }).join('')}</ol>
      <p class="yl-foot">${dayDate() ? 'Yahoos trupper och poäng för den valda dagen' : `Uträknat ur NHL:s matchstatistik kl. ${at} · startuppställning enligt nuvarande trupper`}</p>
    </section>`;
  }
  function topSection(L, i) {
    if (topOpt.period === 'today' && topOpt.view === 'teams') return teamsSection(L, i);
    const cur = L.top?.[topKey()];
    const name = L.data?.name || `Liga ${L.id}`;
    const n = topOpt.more ? 50 : 25;
    const list = cur?.players?.slice(0, n) || [];
    const at = cur?.fetchedAt ? new Date(cur.fetchedAt).toLocaleTimeString('sv-SE', { hour: '2-digit', minute: '2-digit' }) : '';
    return `<section class="yl-league yl-top"${styleAttr(L.colors)}>
      <div class="yl-head"><div><b>${esc(name)}</b><span>Flest fantasypoäng${topOpt.period === 'today' ? ` · ${dayDate() ? esc(dayLabel()) : 'i dag'}` : ''}</span></div></div>
      ${cur?.error && !list.length ? `<p class="mu-msg">Kunde inte hämta topplistan: ${esc(cur.error)}</p>` : ''}
      ${!list.length && !cur?.error ? `<p class="yl-foot">${cur?.players ? (topOpt.period === 'today' ? (cur.games ? 'Ingen har fått poäng än – listan fylls på under matcherna.' : dayDate() ? 'Inga matcher den dagen.' : 'Ingen har fått poäng i dag än – listan fylls på när matcherna börjar.') : 'Inga spelare.') : 'Hämtar…'}</p>` : ''}
      ${list.length ? `<ol class="yl-toplist">${list.map((p, k) => `<li>
        <span class="yl-rk">${k + 1}</span>
        <div class="yl-pn"><b>${esc(p.name)}</b><span>${esc(p.team)} · ${esc(p.pos)}${p.gp != null ? ` · ${p.gp} GP` : ''}</span></div>
        ${ownerTag(L, i, p)}
        <span class="yl-fp${p.live ? ' live' : ''}"${p.live ? ' title="Matchen pågår"' : ''}>${p.fp.toFixed(1)}</span></li>`).join('')}</ol>` : ''}
      ${cur?.players?.length > 25 ? `<p class="yl-foot"><button class="textbtn" data-yl-more>${topOpt.more ? 'Visa topp 25' : 'Visa topp 50'}</button></p>` : ''}
      ${at ? `<p class="yl-foot">${cur.source === 'nhl' ? `Uträknat ur NHL:s matchstatistik kl. ${at} · ägare enligt nuvarande trupper` : `Från Yahoo kl. ${at}`}</p>` : ''}
    </section>`;
  }
  function renderTop() {
    const chips = PERIODS.map(([k, t]) => `<button type="button" class="yl-chip${topOpt.period === k ? ' on' : ''}" data-yl-period="${k}">${t ?? dayLabel()}</button>`).join('')
      + `<button type="button" class="yl-chip${topOpt.avail ? ' on' : ''}" data-yl-avail title="Bara free agents och waivers">Bara lediga</button>`;
    const views = topOpt.period === 'today'
      ? `<div class="yl-mode yl-view" role="tablist" aria-label="Topplista för">${[['players', 'Spelare'], ['teams', 'Lag']].map(([k, t]) => `<button type="button" role="tab" class="${topOpt.view === k ? 'on' : ''}" aria-selected="${topOpt.view === k}" data-yl-view="${k}">${t}</button>`).join('')}</div>` : '';
    el.innerHTML = `<div class="yl-chips">${chips}</div>${views}${y.leagues.map(topSection).join('')}`;
  }

  function render() {
    if (!el) return;
    if (!y.leagues.length) { el.innerHTML = form('add'); return; }
    if (mode === 'top' && y.form == null) { renderTop(); return; }
    el.innerHTML = y.leagues.map(section).join('')
      + (y.form === 'add' ? form('add')
        : y.leagues.length < MAX ? '<p class="yl-foot yl-add"><button class="textbtn" data-yl-add>+ Lägg till liga</button></p>' : '')
      + '<p class="yl-foot">Uppdateras var 5:e minut · stor siffra = poäng, liten = Yahoos prognos</p>';
  }

  el?.addEventListener('change', (e) => {
    const on = e.target.closest('[data-yl-markon]');
    if (on) {
      y.leagues[+on.dataset.ylMarkon].mark = on.checked;
      persist();
      emit();
      render();
      return;
    }
    const sel = e.target.closest('[data-yl-team]');
    if (!sel) return;
    const L = y.leagues[+sel.dataset.ylTeam];
    L.team = sel.value || null;
    L.rosters = null; L.day = null;
    persist();
    emit();
    render();
    if (L.team) { loadRosters(L); loadShown(L); }
  });
  el?.addEventListener('click', (e) => {
    const mk = e.target.closest('[data-yl-mark],[data-yl-color],[data-yl-colreset],[data-yl-palclose]');
    if (mk) {
      const d = mk.dataset;
      if (d.ylMark != null) y.palette = y.palette === +d.ylMark ? null : +d.ylMark;
      else if (d.ylPalclose != null) y.palette = null;
      else {
        const [li, side, id] = (d.ylColor || `${d.ylColreset}::`).split(':');
        const L = y.leagues[+li];
        L.colors = d.ylColor ? cleanColors({ ...L.colors, [side]: id }) : null;
        persist();
        emit();
      }
      render();
      return;
    }
    const v = e.target.closest('[data-yl-view],[data-yl-open]');
    if (v) {
      if (v.dataset.ylView) { topOpt.view = v.dataset.ylView; store.set('rs.ylTop', topOpt); y.leagues.forEach((L) => loadTop(L)); }
      else if (openTeams.has(v.dataset.ylOpen)) openTeams.delete(v.dataset.ylOpen);
      else openTeams.add(v.dataset.ylOpen);
      render();
      return;
    }
    const c = e.target.closest('[data-yl-period],[data-yl-avail],[data-yl-more]');
    if (c) {
      if (c.dataset.ylPeriod) topOpt.period = c.dataset.ylPeriod;
      else if (c.hasAttribute('data-yl-avail')) topOpt.avail = !topOpt.avail;
      else topOpt.more = !topOpt.more;
      store.set('rs.ylTop', topOpt);
      render();
      y.leagues.forEach((L) => loadTop(L));
      return;
    }
    const t = e.target.closest('[data-yl-edit],[data-yl-remove],[data-yl-add],[data-yl-cancel]');
    if (!t) return;
    e.preventDefault();
    if (t.dataset.ylEdit != null) y.form = +t.dataset.ylEdit;
    else if (t.dataset.ylAdd != null) y.form = 'add';
    else if (t.dataset.ylCancel != null) y.form = null;
    else if (t.dataset.ylRemove != null) { y.leagues.splice(+t.dataset.ylRemove, 1); persist(); emit(); }
    render();
    el.querySelector('form input')?.focus();
  });
  el?.addEventListener('submit', (e) => {
    const f = e.target.closest('[data-yl-form]');
    if (!f) return;
    e.preventDefault();
    const id = String(new FormData(f).get('league') || '').trim();
    if (!/^\d+$/.test(id)) return;
    const kind = f.dataset.ylForm;
    if (y.leagues.some((L, i) => L.id === id && String(i) !== kind)) { y.form = null; render(); return; } // redan med
    let L;
    if (kind === 'add') {
      if (y.leagues.length >= MAX) return;
      L = { id, team: null, mark: true, colors: null, data: null, error: '', rosters: null };
      y.leagues.push(L);
    } else {
      L = y.leagues[+kind];
      if (L.id !== id) Object.assign(L, { id, team: null, mark: true, colors: null, data: null, error: '', rosters: null, day: null });
    }
    y.form = null;
    persist();
    emit();
    render();
    loadLeague(L);
  });

  // ---- Spelarsök: ägare i varje liga, waivers eller free agent ----
  const key = (team, name) => { const { init, last } = splitName(name); return `${nhlAbbr(team)}|${init}|${last}`; };
  const lastKey = (team, name) => `${nhlAbbr(team)}|${splitName(name).last}`;
  const norm = (x) => String(x || '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '');
  let pool = null, poolLoading = null;

  async function loadSearchData() {
    if (!pool) poolLoading ||= fetchJson('/api/fstats?list=players').then((j) => { pool = j.players; }).catch(() => { poolLoading = null; });
    const jobs = [poolLoading];
    for (const L of y.leagues) {
      if (!L.data || (L.owners && Date.now() - L.ownersAt < REFRESH_MS) || L.ownersLoading) { jobs.push(L.ownersLoading); continue; }
      L.ownersLoading = (async () => {
        const teams = L.data.matchups.flatMap((m) => m.teams);
        const owners = new Map(), byLast = new Map(), teamRosters = new Map();
        await Promise.all(teams.map(async (t) => {
          try {
            const { players } = await fetchJson(`/api/league?yahoo=${L.id}&team=${t.id}`);
            teamRosters.set(String(t.id), players);
            for (const p of players) {
              const v = { id: t.id, name: t.name, slot: p.slot };
              owners.set(key(p.team, p.name), v);
              byLast.set(lastKey(p.team, p.name), byLast.has(lastKey(p.team, p.name)) ? null : v);
            }
          } catch { /* laget hoppas över */ }
        }));
        const waivers = new Map();
        try { for (const p of (await fetchJson(`/api/league?yahoo=${L.id}&waivers=1`)).players) waivers.set(key(p.team, p.name), p.until || ''); } catch { /* ingen waiverdata */ }
        Object.assign(L, { owners, byLast, teamRosters, waivers, ownersAt: Date.now(), ownersLoading: null });
      })();
      jobs.push(L.ownersLoading);
    }
    await Promise.all(jobs);
  }

  function status(L, i, p) {
    if (!L.owners) return '<span class="yl-st">…</span>';
    const o = L.owners.get(key(p.team, p.name)) || L.byLast.get(lastKey(p.team, p.name));
    const mu = myMatchup(L);
    if (o) {
      const side = String(o.id) === String(L.team) ? 'me' : mu?.teams.some((t) => String(t.id) === String(o.id)) ? 'opp' : '';
      return `<span class="yl-st own ${side}"${side ? styleAttr(L.colors) : ''}>${esc(o.name)}${o.slot === 'BN' ? ' <small>bänk</small>' : o.slot?.startsWith('IR') ? ' <small>IR</small>' : ''}</span>`;
    }
    if (L.waivers.has(key(p.team, p.name))) {
      const d = L.waivers.get(key(p.team, p.name));
      return `<span class="yl-st w" title="På waivers${d ? ` till ${esc(d)}` : ''}">W${d ? ` (${esc(d)})` : ''}</span>`;
    }
    return '<span class="yl-st fa" title="Free agent">FA</span>';
  }

  function renderResults() {
    if (!resEl) return;
    const q = norm(qEl.value).trim();
    if (q.length < 2) { resEl.hidden = true; resEl.innerHTML = ''; return; }
    resEl.hidden = false;
    if (!pool) { resEl.innerHTML = '<li class="yl-none">Hämtar spelare…</li>'; return; }
    const words = q.split(/\s+/);
    const hits = pool.filter((p) => { const h = norm(`${p.name} ${p.team}`); return words.every((w) => h.includes(w)); }).slice(0, 8);
    if (!hits.length) { resEl.innerHTML = '<li class="yl-none">Ingen spelare hittades.</li>'; return; }
    resEl.innerHTML = hits.map((p) => `<li>
      <div class="yl-pn"><b>${esc(p.name)}</b><span>${esc(p.team)} · ${esc(p.pos)}</span></div>
      <div class="yl-sts">${y.leagues.map((L, i) => `<div class="yl-lst"><i class="yl-tag" title="${esc(L.data?.name || L.id)}">${esc(leagueTag(L.data?.name || `Liga ${L.id}`))}</i>${status(L, i, p)}</div>`).join('')}</div>
    </li>`).join('');
  }

  let qTimer = null;
  qEl?.addEventListener('input', () => {
    clearTimeout(qTimer);
    renderResults();
    qTimer = setTimeout(() => loadSearchData().then(renderResults), 150);
  });
  qEl?.addEventListener('focus', () => { loadSearchData().then(renderResults); });
  qEl?.addEventListener('keydown', (e) => { if (e.key === 'Escape') { qEl.value = ''; renderResults(); } });

  return {
    start: load,
    /** Matchdagen som visas har bytts: markeringarna följer den dagens trupper. */
    shownChanged() { emitMarks(); y.leagues.forEach(loadShown); },
    dateChanged() {
      if (mode === 'top' && topOpt.period === 'today') { render(); y.leagues.forEach((L) => loadTop(L)); }
    },
    refresh() {
      const stale = y.leagues.some((L) => !L.data || Date.now() - Date.parse(L.data.fetchedAt) > REFRESH_MS);
      if (stale) load();
    },
  };
}
