// Matchfönstret för telefonens automatik (MacroDroid): aktivt från 30 minuter före
// nästa matchstart till 30 minuter efter att sista pågående match tog slut.
// Rent och testbart (test/worker-window.test.js).

import { isLive } from './events.js';

export const LEAD = 30 * 60_000;
export const TAIL = 30 * 60_000;
// En match som ännu inte startat fast starttiden passerat (försenad) räknas som kommande i högst så här länge
const LATE = 3 * 3600_000;

const upcoming = (s) => s === 'FUT' || s === 'PRE';

/**
 * now: ms, games: schemats matcher ({ startTimeUTC, gameState }),
 * live: cron-läget har pågående matcher, lastEnd: ms när sista pågående match tog slut (eller null).
 * -> { active, state: 'live'|'pre'|'post'|'off', from?, until? }
 */
export function nightWindow({ now, games = [], live = false, lastEnd = null }) {
  if (live || games.some((g) => isLive(g.gameState))) return { active: true, state: 'live' };
  const next = games
    .filter((g) => upcoming(g.gameState))
    .map((g) => Date.parse(g.startTimeUTC))
    .filter((t) => Number.isFinite(t) && t > now - LATE)
    .sort((a, b) => a - b)[0];
  if (lastEnd && now < lastEnd + TAIL) return { active: true, state: 'post', until: lastEnd + TAIL };
  if (next != null && now >= next - LEAD) return { active: true, state: 'pre', from: next - LEAD };
  return { active: false, state: 'off', ...(next != null ? { from: next - LEAD } : {}) };
}
