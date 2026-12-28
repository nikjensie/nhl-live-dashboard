import { splitName, nhlAbbr } from './marks.js';
import { DEFAULT_COLORS } from './palette.js';

// Android-appen (Capacitor): notisinställningar, registrering hos notisservern (Cloudflare Worker)
// och appuppdateringar. Gör ingenting i en vanlig webbläsare.
//
// Inställningarna sparas i rs.push (följer med profilen) och skickas till telefonen (Rinkside-pluginen),
// men om notiser är på gäller varje telefon för sig (rs.pushOn, följer inte med profilen),
// som själv avgör tysta timmar, kanaler och bevakade lag när en notis kommer – även när appen är stängd.
// Worker får token, profilnamn, ligor/lag och inställningarna för att veta vem som äger vilka spelare.

const WORKER = 'https://rinkside-push.nikjensie.workers.dev';
const TOPIC = 'goals';
const TOPIC_LIVE = 'live'; // pågående matcher (Live Update), bara appversioner som kan visa dem
const C = window.Capacitor;
const NATIVE = !!C?.isNativePlatform?.() && C.getPlatform?.() === 'android';

const TEAMS = ['ANA', 'BOS', 'BUF', 'CAR', 'CBJ', 'CGY', 'CHI', 'COL', 'DAL', 'DET', 'EDM', 'FLA', 'LAK', 'MIN', 'MTL', 'NJD',
  'NSH', 'NYI', 'NYR', 'OTT', 'PHI', 'PIT', 'SEA', 'SJS', 'STL', 'TBL', 'TOR', 'UTA', 'VAN', 'VGK', 'WPG', 'WSH'];

export const DEFAULT_PUSH = {
  enabled: false, mine: true, opp: true, goals: true, periods: true, finals: true, live: true,
  teams: [], games: [], quiet: { on: false, from: '23:00', to: '07:00', mineThrough: true },
};

const call = (method, args = {}) => C.nativePromise('Rinkside', method, args);

// Matchwidgeten: utseende och vad den visar (per telefon)
export const DEFAULT_WIDGET = { look: 'glas', clear: 40, matchup: true, first: true, shots: true, swipe: true };
const LOOKS = [['glas', 'Glas'], ['mork', 'Mörk'], ['ljus', 'Ljus']];

/** Matchup-spelarna till widgeten: lag, initial och efternamn (som i marks.js), sida och ligans färg. */
export function widgetPlayers(fantasy) {
  const out = [];
  for (const l of fantasy?.leagues || []) {
    for (const side of ['me', 'opp']) {
      const color = l.colors?.[side] || DEFAULT_COLORS[side];
      for (const p of l[side]?.players || []) {
        const { init, last } = splitName(p.first && p.last ? `${p.first} ${p.last}` : p.name);
        if (!last) continue;
        out.push({ t: nhlAbbr(p.team), i: init, l: last, s: side, c: color, n: p.name, g: String(l.key || '').replace(/^y/, '') });
      }
    }
  }
  return out;
}

/**
 * Ligorna till widgeten, så att den själv kan hämta veckans matchup när appen är stängd:
 * [{ id, team, me, opp }] (färgerna per sida). null = inga ligor sparade än (behåll det widgeten har).
 */
export function widgetLeagues(saved) {
  if (!Array.isArray(saved)) return null;
  return saved.filter((l) => l?.id && l.team != null && l.mark !== false).map((l) => ({
    id: String(l.id), team: String(l.team), me: l.colors?.me || DEFAULT_COLORS.me, opp: l.colors?.opp || DEFAULT_COLORS.opp,
  }));
}

export function initNative({ store, esc }) {
  if (!NATIVE) return null;
  document.body.classList.add('native');

  const read = () => {
    const p = { ...DEFAULT_PUSH, ...(store.get('rs.push', null) || {}) };
    p.quiet = { ...DEFAULT_PUSH.quiet, ...(p.quiet || {}) };
    // På/av per telefon. Tidigare låg det i rs.push och kunde skrivas över av en annan enhets profil;
    // har den här telefonen registrerat sig (rs.pushSent) var notiserna på.
    let on = store.get('rs.pushOn', null);
    if (on == null) { on = !!(store.get('rs.pushSent', null) || p.enabled); store.set('rs.pushOn', on); }
    p.enabled = on;
    return p;
  };
  let prefs = read();
  let info = null;
  let msg = '';
  let games = null; // dagens matcher för valet av matcher
  let wcfg = { ...DEFAULT_WIDGET, ...(store.get('rs.widget', null) || {}) };
  let wplayers = null;
  const sendWidget = () => {
    if (!info?.widget) return;
    const leagues = widgetLeagues(store.get('rs.yleagues', null));
    call('setWidget', { cfg: wcfg, ...(leagues ? { leagues } : {}), ...(wplayers ? { players: wplayers } : {}) }).catch(() => {});
    // Skicka varje hämtning en gång: en app som legat i bakgrunden får inte lägga tillbaka förra veckans spelare
    wplayers = null;
  };

  // Knapp i toppen (klocka) och dialogen
  const btn = document.createElement('button');
  btn.id = 'pushBtn';
  btn.className = 'iconbtn pushbtn';
  btn.title = 'Notiser';
  btn.setAttribute('aria-label', 'Notiser');
  btn.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 16V11a6 6 0 0 1 12 0v5l1.5 2h-15z"/><path d="M10 20.5a2 2 0 0 0 4 0"/></svg>';
  document.querySelector('#profileBtn')?.before(btn);
  const dlg = document.createElement('dialog');
  dlg.className = 'pfdlg pushdlg';
  dlg.setAttribute('aria-label', 'Notiser');
  document.body.append(dlg);

  const paintBtn = () => btn.classList.toggle('on', !!(prefs.enabled && info?.notifications));

  function save() {
    store.set('rs.pushOn', prefs.enabled);
    store.set('rs.push', prefs);
    call('setPrefs', { prefs }).catch(() => {});
    paintBtn();
    sync(true);
  }

  // ---------- Registrering hos Worker ----------
  function payload(token) {
    const profile = store.get('rs.profile', null);
    const leagues = (store.get('rs.yleagues', []) || []).filter((l) => l && l.id).map((l) => ({ id: String(l.id), team: l.team == null ? null : String(l.team) }));
    const { mine, opp, goals, periods, finals, teams, games: g, quiet } = prefs;
    return { token, profile: profile?.name || null, platform: 'android', version: info?.versionCode || 0, leagues,
      // live: ändras den (eller blir appen kapabel) registreras telefonen om och ämnet "live" följs/släpps
      settings: { enabled: prefs.enabled, mine, opp, goals, periods, finals, teams, games: g, quiet, live: !!info?.live && prefs.live !== false } };
  }

  /** Registrera om något ändrats, eller om det gått ett dygn sedan sist. */
  async function sync(force = false) {
    if (!prefs.enabled || (info && !info.notifications)) return;
    try {
      const { token } = await call('token');
      const body = payload(token);
      const sig = JSON.stringify(body);
      const last = store.get('rs.pushSent', null);
      if (!force && last?.sig === sig && Date.now() - last.at < 24 * 3600_000) return;
      await call('register', { url: WORKER, payload: body });
      await call('subscribe', { topic: TOPIC, on: true });
      if (info?.live) await call('subscribe', { topic: TOPIC_LIVE, on: prefs.live !== false });
      store.set('rs.pushSent', { sig, at: Date.now() });
    } catch (e) {
      msg = e?.message || String(e);
      if (dlg.open) render();
    }
  }

  async function enable() {
    msg = '';
    const { granted } = await call('requestNotifications').catch(() => ({ granted: false }));
    info = await call('info').catch(() => info);
    if (!granted) {
      msg = 'Notiser är avstängda för Rinkside. Slå på dem i Androids inställningar.';
      render();
      return;
    }
    prefs.enabled = true;
    save();
    render();
  }

  async function disable() {
    prefs.enabled = false;
    store.set('rs.pushOn', false);
    store.set('rs.push', prefs);
    call('setPrefs', { prefs: { ...prefs, mine: false, opp: false, goals: false, periods: false, finals: false, live: false } }).catch(() => {});
    call('subscribe', { topic: TOPIC, on: false }).catch(() => {});
    if (info?.live) call('subscribe', { topic: TOPIC_LIVE, on: false }).catch(() => {});
    try {
      const { token } = await call('token');
      await call('register', { url: WORKER, payload: { ...payload(token), settings: { enabled: false } } });
    } catch { /* servern städar bort enheten senare */ }
    store.set('rs.pushSent', null);
    paintBtn();
    render();
  }

  async function loadGames() {
    try {
      const r = await fetch('/api/scores', { cache: 'no-store' });
      const j = await r.json();
      games = (j.games || []).map((g) => ({ id: String(g.id), away: g.away?.abbrev, home: g.home?.abbrev, state: g.state, start: g.startTimeUTC }));
    } catch { games = []; }
    if (dlg.open) render();
  }

  // ---------- Dialogen ----------
  const sw = (key, label, sub = '', on = prefs[key]) => `<label class="switch push-sw"><input type="checkbox" role="switch" data-p="${key}" ${on ? 'checked' : ''}>
    <span class="track" aria-hidden="true"><span class="knob"></span></span><span class="lbl">${label}${sub ? `<small>${sub}</small>` : ''}</span></label>`;
  const timeFmt = new Intl.DateTimeFormat('sv-SE', { hour: '2-digit', minute: '2-digit' });

  const wsw = (key, label, sub) => `<label class="switch push-sw"><input type="checkbox" role="switch" data-w="${key}" ${wcfg[key] ? 'checked' : ''}>
    <span class="track" aria-hidden="true"><span class="knob"></span></span><span class="lbl">${label}<small>${sub}</small></span></label>`;

  function widgetSec() {
    if (!info?.widgetPin && !info?.widgets) return '';
    const add = info.widgetPin ? `<button class="textbtn" data-a="widget">${info.widgets ? 'Lägg till en till' : 'Lägg till'}</button>` : '';
    if (!info.widget) return `<section class="push-sec"><h3>Widget</h3><div class="push-row"><span class="lbl">Matchwidget<small>Pågående matcher, annars nästa match – på hemskärmen eller låsskärmen</small></span>${add}</div></section>`;
    return `<section class="push-sec"><h3>Widget</h3>
      <div class="push-row"><span class="lbl">Matchwidget<small>Pågående matcher, annars nästa match – på hemskärmen eller låsskärmen</small></span>${add}</div>
      <div class="w-seg" role="radiogroup" aria-label="Utseende">${LOOKS.map(([k, n]) => `<button type="button" role="radio" aria-checked="${wcfg.look === k}" class="${wcfg.look === k ? 'on' : ''}" data-wlook="${k}">${n}</button>`).join('')}</div>
      <label class="w-range">Genomskinlighet <span>${wcfg.clear} %</span><input type="range" min="0" max="100" step="5" value="${wcfg.clear}" data-wclear></label>
      <div class="push-row">${wsw('matchup', 'Färga efter min matchup', 'Mål och spelare från din matchup i ligans färger; kortet tonas en stund vid deras mål')}</div>
      <div class="push-row">${wsw('first', 'Matchup-matcher först', 'Matchen med flest av dina och motståndarens spelare visas först')}</div>
      <div class="push-row">${wsw('shots', 'Skott', 'Skottstatistik på andra raden')}</div>
      <div class="push-row">${wsw('swipe', 'Bläddra mellan matcher', 'Kvällens matcher ett kort i taget – byt med pilarna. Av: pågående matcher som rader under (stor widget)')}</div>
    </section>`;
  }

  function render() {
    const allTeams = !prefs.teams.length;
    const blocked = info && !info.notifications;
    const chanWarn = (b) => (b ? ' <em class="push-warn">avstängd i Android</em>' : '');
    dlg.innerHTML = `<h2>Notiser</h2>
      ${!prefs.enabled || blocked ? `<p>Få en notis när dina spelare gör mål, när motståndarens spelare är inblandade och när matcher tar slut – även när appen är stängd.</p>
        ${widgetSec()}
        <div class="pf-actions"><button class="btn" data-a="enable">${blocked && prefs.enabled ? 'Slå på i Android' : 'Slå på notiser'}</button><button class="mu-btn ghost" data-a="close">Stäng</button></div>`
      : `<section class="push-sec"><h3>Kanaler</h3>
        <div class="push-row">${sw('mine', 'Mina spelare', 'Mål/assist av din spelare eller mål på din målvakt – målhorn')}${chanWarn(info?.blockedMine)}<button class="textbtn" data-test="mine">Testa</button></div>
        <div class="push-row">${sw('opp', 'Motståndarens spelare', 'Egen signal när motståndaren är inblandad')}${chanWarn(info?.blockedOpp)}<button class="textbtn" data-test="opp">Testa</button></div>
        <div class="push-row">${sw('goals', 'Övriga mål', 'Utan ljud')}${chanWarn(info?.blockedGeneral)}<button class="textbtn" data-test="goal">Testa</button></div>
        <div class="push-row">${sw('periods', 'Periodslut', 'Utan ljud')}</div>
        <div class="push-row">${sw('finals', 'Slutresultat', 'Utan ljud')}</div>
        ${info?.live ? `<div class="push-row">${sw('live', 'Pågående matcher', 'Ställningen i statusraden och Now Bar, för matcherna du bevakar')}<button class="textbtn" data-test="live">Testa</button></div>` : ''}
        <p class="push-note">Mina och motståndarens spelare kommer från lagen du valt i Fantasy-kolumnen. <button class="textbtn" data-a="android">Ljud och vibration i Android</button></p>
      </section>
      <section class="push-sec"><h3>Bevaka</h3>
        <div class="push-row">${sw('allteams', 'Alla matcher', 'Av: bara valda lag och matcher (dina spelare följs alltid)', allTeams)}</div>
        ${allTeams ? '' : `<div class="push-chips">${TEAMS.map((t) => `<button class="chip-btn ${prefs.teams.includes(t) ? 'on' : ''}" data-team="${t}">${t}</button>`).join('')}</div>
        <h4>Dagens matcher</h4>
        <div class="push-chips">${games == null ? '<span class="push-note">Laddar…</span>' : games.length ? games.map((g) => `<button class="chip-btn ${prefs.games.includes(g.id) ? 'on' : ''}" data-game="${g.id}">${esc(g.away)}–${esc(g.home)}${g.start && g.state === 'pre' ? ` <small>${timeFmt.format(new Date(g.start))}</small>` : ''}</button>`).join('') : '<span class="push-note">Inga matcher</span>'}</div>`}
      </section>
      <section class="push-sec"><h3>Tysta timmar</h3>
        <div class="push-row">${sw('quiet', 'Tysta timmar', '', prefs.quiet.on)}</div>
        ${prefs.quiet.on ? `<div class="push-row push-times"><label>Från <input type="time" data-q="from" value="${esc(prefs.quiet.from)}"></label><label>Till <input type="time" data-q="to" value="${esc(prefs.quiet.to)}"></label></div>
        <div class="push-row">${sw('mineThrough', 'Släpp igenom mina spelare', '', prefs.quiet.mineThrough)}</div>` : ''}
      </section>
      ${msg ? `<p class="pf-msg">${esc(msg)}</p>` : ''}
      ${widgetSec()}
      <div class="pf-actions"><button class="mu-btn ghost" data-a="update">Sök efter uppdatering</button><button class="mu-btn ghost" data-a="off">Stäng av notiser</button><button class="btn" data-a="close">Klar</button></div>`}
      <p class="push-ver">Rinkside ${esc(info?.versionName || '')}</p>`;
  }

  btn.addEventListener('click', async () => {
    msg = '';
    info = await call('info').catch(() => null);
    paintBtn();
    render();
    dlg.showModal();
    if (prefs.enabled && prefs.teams.length && games == null) loadGames();
  });

  dlg.addEventListener('click', async (e) => {
    if (e.target === dlg) { dlg.close(); return; }
    const a = e.target.closest('[data-a]')?.dataset.a;
    if (a === 'close') { dlg.close(); return; }
    if (a === 'enable') { if (info && !info.notifications && prefs.enabled) call('openSettings', {}); else enable(); return; }
    if (a === 'off') { disable(); return; }
    if (a === 'android') { call('openSettings', {}); return; }
    if (a === 'update') { call('installUpdate'); return; }
    if (a === 'widget') { call('pinWidget').then((r) => { if (!r?.ok) { msg = 'Startskärmen kan inte lägga till widgets härifrån. Håll fingret på hemskärmen och välj Widgets › Rinkside.'; render(); } }).catch(() => {}); return; }
    const look = e.target.closest('[data-wlook]')?.dataset.wlook;
    if (look) { wcfg.look = look; saveWidget(); render(); return; }
    const test = e.target.closest('[data-test]')?.dataset.test;
    if (test) { call('test', { kind: test }); return; }
    const team = e.target.closest('[data-team]')?.dataset.team;
    if (team) {
      prefs.teams = prefs.teams.includes(team) ? prefs.teams.filter((t) => t !== team) : [...prefs.teams, team];
      if (!prefs.teams.length) prefs.teams = [team]; // minst ett lag när "Alla matcher" är av
      save(); render(); return;
    }
    const game = e.target.closest('[data-game]')?.dataset.game;
    if (game) {
      prefs.games = prefs.games.includes(game) ? prefs.games.filter((g) => g !== game) : [...prefs.games, game].slice(-30);
      save(); render();
    }
  });

  const saveWidget = () => { store.set('rs.widget', wcfg); sendWidget(); };
  dlg.addEventListener('input', (e) => {
    if (e.target.dataset.wclear == null) return;
    wcfg.clear = Number(e.target.value);
    const lbl = e.target.parentElement.querySelector('span');
    if (lbl) lbl.textContent = `${wcfg.clear} %`;
  });

  dlg.addEventListener('change', (e) => {
    if (e.target.dataset.wclear != null) { saveWidget(); return; }
    const w = e.target.dataset.w;
    if (w) { wcfg[w] = e.target.checked; saveWidget(); return; }
    const k = e.target.dataset.p;
    const q = e.target.dataset.q;
    if (q) { prefs.quiet[q] = e.target.value; save(); return; }
    if (!k) return;
    const on = e.target.checked;
    if (k === 'allteams') {
      prefs.teams = on ? [] : (store.get('rs.pushTeams', null) || ['TOR']);
      if (!on && games == null) loadGames();
    } else if (k === 'quiet') prefs.quiet.on = on;
    else if (k === 'mineThrough') prefs.quiet.mineThrough = on;
    else prefs[k] = on;
    if (prefs.teams.length) store.set('rs.pushTeams', prefs.teams);
    save();
    render();
  });

  // Vid start: skicka inställningarna till telefonen och registrera om något ändrats (t.ex. ny liga)
  (async () => {
    info = await call('info').catch(() => null);
    paintBtn();
    sendWidget();
    if (prefs.enabled) { call('setPrefs', { prefs }).catch(() => {}); sync(); }
  })();
  document.addEventListener('visibilitychange', () => { if (!document.hidden) sync(); });

  return {
    /** Öppna notisinställningarna (från inställningsmenyn). */
    open: () => btn.click(),
    enabled: () => !!(prefs.enabled && info?.notifications),
    /** Fantasy-trupperna ändrades: matchup-spelarna till widgeten. */
    rosters(fantasy) {
      // null medan trupperna laddas: behåll det widgeten redan har
      if (!fantasy?.leagues?.length) return;
      wplayers = widgetPlayers(fantasy); sendWidget();
    },
    /** Anropas när en inställning ändras i appen (rs.yleagues, rs.push från profilen …). */
    changed(key) {
      if (key === 'rs.yleagues') setTimeout(() => { sync(); sendWidget(); }, 500);
      if (key === 'rs.push') { prefs = read(); call('setPrefs', { prefs }).catch(() => {}); paintBtn(); }
    },
  };
}
