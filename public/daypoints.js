// Dagens fantasypoäng per lag: lagets trupp (Yahoos lagsida) + dagens matchstatistik (/api/fstats)
// räknat med ligans poängsystem (weights, från Yahoos inställningssida). Bara spelare i startuppställningen räknas; bänk och IR visas
// men ingår inte i summan. Används av matchup-korten ("I dag") och Topplistans läge Lag.

import { nhlAbbr, splitName } from './marks.js';
import { fantasyPoints } from './roster.js';

const key = (team, name) => { const { init, last } = splitName(name); return `${nhlAbbr(team)}|${init}|${last}`; };
const lastKey = (team, name) => `${nhlAbbr(team)}|${splitName(name).last}`;

// Yegor/Egor, Jevgeni/Evgeni: samma namn trots olika initial
const firstInit = (name) => splitName(String(name).trim().replace(/^(?:y(?=[aeu])|j(?=e[vw]))/i, '')).init;
/** Kan spelaren i statistiken vara den i truppen? Backar och forwards skiljs åt (VAN har två Elias Pettersson). */
const samePos = (st, pos) => {
  const list = [pos].flat().filter(Boolean);
  if (!list.length || !st.pos) return true;
  const group = (x) => (x === 'G' || x === 'D' ? x : 'F');
  return list.some((x) => group(x) === group(st.pos));
};

/**
 * Slå upp spelare i dagens statistik på lag + initial + efternamn, annars lag + efternamn (om entydigt
 * och förnamnet kan vara samma: Luke Hughes ska inte få Jack Hughes poäng när han inte spelar).
 */
export function statsIndex(fs) {
  const byKey = new Map(), byLast = new Map();
  const push = (m, k, p) => { if (m.has(k)) m.get(k).push(p); else m.set(k, [p]); };
  for (const p of fs?.players || []) { push(byKey, key(p.team, p.name), p); push(byLast, lastKey(p.team, p.name), p); }
  return (team, name, pos) => {
    const exact = (byKey.get(key(team, name)) || []).filter((p) => samePos(p, pos));
    if (exact.length) return exact[0];
    const init = firstInit(name);
    const near = (byLast.get(lastKey(team, name)) || []).filter((p) => samePos(p, pos) && (!init || !firstInit(p.name) || firstInit(p.name) === init));
    return near.length === 1 ? near[0] : null;
  };
}

const benched = (p) => p.active === false || p.slot === 'BN' || /^IR/.test(p.slot || '');

/**
 * Ett lags dag: { total, live, rest, played, players }.
 * live = startspelare vars match pågår, rest = vars match inte har börjat, played = vars match är slut.
 * players = de som fått poäng eller spelar just nu, sorterade på poäng (bänk sist).
 */
export function teamDay(roster, fs, lookup = statsIndex(fs), weights = undefined) {
  const out = { total: 0, live: 0, rest: 0, played: 0, players: [] };
  for (const p of roster || []) {
    const st = lookup(p.team, p.name, p.pos);
    const state = fs?.teams?.[nhlAbbr(p.team)] || null;
    // Trupp för ett visst datum: Yahoos egna poäng när matchen är slut (ligans poängsystem, rättad statistik)
    const fp = state === 'final' && Number.isFinite(p.fp) ? p.fp : st ? fantasyPoints(st, st.goalie ?? p.goalie, weights) : 0;
    const bench = benched(p);
    if (!bench) {
      out.total += fp;
      if (state === 'live') out.live++;
      else if (state === 'pre') out.rest++;
      else if (state === 'final') out.played++;
    }
    if (fp !== 0 || (state === 'live' && !bench) || (state === 'pre' && !bench)) {
      out.players.push({ name: p.name, team: nhlAbbr(p.team), fp, state, bench, line: st ? statLine(st) : '' });
    }
  }
  out.total = Math.round(out.total * 10) / 10;
  out.players.sort((a, b) => (a.bench - b.bench) || (a.state === 'pre') - (b.state === 'pre') || b.fp - a.fp);
  return out;
}

/** Kort statistikrad: "1+2" för utespelare, "31 R" för målvakter. */
function statLine(s) {
  if (s.goalie) return s.sv != null ? `${s.sv} R` : '';
  return `${s.g || 0}+${s.a || 0}`;
}
