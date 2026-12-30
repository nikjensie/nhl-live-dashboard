// Dagens fantasypoäng per lag: lagets trupp (Yahoos lagsida) + dagens matchstatistik (/api/fstats)
// räknat med ligans poängsystem. Bara spelare i startuppställningen räknas; bänk och IR visas
// men ingår inte i summan. Används av matchup-korten ("I dag") och Topplistans läge Lag.

import { nhlAbbr, splitName } from './marks.js';
import { fantasyPoints } from './roster.js';

const key = (team, name) => { const { init, last } = splitName(name); return `${nhlAbbr(team)}|${init}|${last}`; };
const lastKey = (team, name) => `${nhlAbbr(team)}|${splitName(name).last}`;

/** Slå upp spelare i dagens statistik på lag + initial + efternamn, annars lag + efternamn (om entydigt). */
export function statsIndex(fs) {
  const byKey = new Map(), byLast = new Map();
  for (const p of fs?.players || []) {
    byKey.set(key(p.team, p.name), p);
    const lk = lastKey(p.team, p.name);
    byLast.set(lk, byLast.has(lk) ? null : p);
  }
  return (team, name) => byKey.get(key(team, name)) || byLast.get(lastKey(team, name)) || null;
}

const benched = (p) => p.active === false || p.slot === 'BN' || /^IR/.test(p.slot || '');

/**
 * Ett lags dag: { total, live, rest, played, players }.
 * live = startspelare vars match pågår, rest = vars match inte har börjat, played = vars match är slut.
 * players = de som fått poäng eller spelar just nu, sorterade på poäng (bänk sist).
 */
export function teamDay(roster, fs, lookup = statsIndex(fs)) {
  const out = { total: 0, live: 0, rest: 0, played: 0, players: [] };
  for (const p of roster || []) {
    const st = lookup(p.team, p.name);
    const state = fs?.teams?.[nhlAbbr(p.team)] || null;
    // Trupp för ett visst datum: Yahoos egna poäng när matchen är slut (ligans poängsystem, rättad statistik)
    const fp = state === 'final' && Number.isFinite(p.fp) ? p.fp : st ? fantasyPoints(st, st.goalie ?? p.goalie) : 0;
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
