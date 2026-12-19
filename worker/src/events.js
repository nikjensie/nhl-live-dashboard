// Jämför NHL:s /v1/score/now med förra läget och plockar fram händelserna att skicka.
// Rent och testbart (test/worker-events.test.js).

export const isLive = (s) => s === 'LIVE' || s === 'CRIT';
const isFinal = (s) => s === 'FINAL' || s === 'OFF';

/** Samma nyckel som appens mål-id: period-tid-spelare. */
export const goalKey = (x) => `${x.periodDescriptor?.number ?? x.period}-${x.timeInPeriod}-${x.playerId}`;

/**
 * prev: { [gameId]: { s, p, i, g: [goalKey] } }  (s = gameState, p = period, i = i paus)
 * Returnerar { next, events: [{ type: 'goal'|'period'|'final', game, goal? }] }.
 * En match som syns första gången mitt i (t.ex. efter driftstart) ger inga gamla mål.
 */
export function diffGames(prev, games) {
  const next = {};
  const events = [];
  for (const g of games) {
    const live = isLive(g.gameState);
    const before = prev[g.id];
    if (!live && !before) continue; // kommande eller redan avslutade matcher bryr vi oss inte om
    const goals = g.goals || [];
    const keys = goals.map(goalKey);
    const period = g.periodDescriptor?.number ?? g.period ?? 0;
    const inInt = !!g.clock?.inIntermission;
    const cur = { s: g.gameState, p: period, i: inInt, g: keys };

    if (before) {
      const seen = new Set(before.g || []);
      for (let k = 0; k < goals.length; k++) if (!seen.has(keys[k])) events.push({ type: 'goal', game: g, goal: goals[k] });
      // Periodslut: pausen börjar (gäller inte straffläggning eller slut)
      if (live && inInt && !before.i) events.push({ type: 'period', game: g });
      if (isFinal(g.gameState) && isLive(before.s)) events.push({ type: 'final', game: g });
    }
    // Avslutade matcher behålls ett varv till så att slutresultatet hinner skickas, sedan släpps de
    if (live || (before && isLive(before.s))) next[g.id] = cur;
  }
  return { next, events };
}
