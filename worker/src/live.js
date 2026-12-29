// Pågående matcher som Live Update på telefonen (statusradens chip, Samsungs Now Bar).
// En match ger ett datameddelande (kind "live") när ställning, period, paus eller klockans minut
// ändras. Telefonen bygger notisen själv (LiveScore.java). Rent och testbart (test/worker-live.test.js).

const ORD = ['', 'första', 'andra', 'tredje', 'fjärde', 'femte'];

/** "3:04 i tredje perioden", "1:12 i förlängningen", "Straffläggning" */
export function periodText(p, time) {
  if (p.periodType === 'SO') return 'Straffläggning';
  const t = String(time || '').replace(/^0(\d)/, '$1');
  if (p.periodType === 'OT') {
    const k = (p.number || 4) - 3;
    return `${t} i ${k > 1 ? `${ORD[k] || `${k}:e`} ` : ''}förlängningen`;
  }
  return `${t} i ${ORD[p.number] || `${p.number}:e`} perioden`;
}

const isFinal = (s) => s === 'FINAL' || s === 'OFF';
const secs = (mmss) => { const [m, s] = String(mmss || '0:0').split(':').map(Number); return (m || 0) * 60 + (s || 0); };
const abbrev = (t) => t?.default || t || '';

/** pre | live | int | ot | so | final */
export function liveState(g) {
  if (isFinal(g.gameState)) return 'final';
  if (g.gameState !== 'LIVE' && g.gameState !== 'CRIT') return 'pre';
  const type = g.periodDescriptor?.periodType;
  if (type === 'SO') return 'so';
  if (g.clock?.inIntermission) return 'int';
  return type === 'OT' ? 'ot' : 'live';
}

/** Ändras när det finns något nytt att visa: ställning, läge, period eller klockans minut. */
export function liveSig(g) {
  const rem = g.clock?.secondsRemaining ?? 0;
  return [liveState(g), g.awayTeam?.score ?? 0, g.homeTeam?.score ?? 0, g.periodDescriptor?.number ?? g.period ?? 0, Math.ceil(rem / 60)].join('|');
}

/** Datat för telefonen. fresh = ställningen ändrades sedan förra meddelandet (målet visas en stund). */
export function liveData(g, { fresh = false } = {}) {
  const away = g.awayTeam?.abbrev, home = g.homeTeam?.abbrev;
  const goals = g.goals || [];
  const last = goals[goals.length - 1];
  const pd = g.periodDescriptor || { number: g.period, periodType: 'REG' };
  const data = {
    kind: 'live', tag: `live-${g.id}`, game: g.id, teams: `${away},${home}`, at: Date.now(),
    away, home, as: g.awayTeam?.score ?? 0, hs: g.homeTeam?.score ?? 0,
    state: liveState(g), period: pd.number ?? 0, ptype: pd.periodType || 'REG',
    rem: g.clock?.secondsRemaining ?? 0, playoff: g.gameType === 3 ? 1 : 0,
    // a/h, period, sekunder in i perioden: "a1-318,h2-75"
    goals: goals.filter((x) => (x.periodDescriptor?.periodType || 'REG') !== 'SO')
      .map((x) => `${abbrev(x.teamAbbrev) === away ? 'a' : 'h'}${x.periodDescriptor?.number ?? x.period}-${secs(x.timeInPeriod)}`).join(','),
    fresh: fresh ? 1 : 0,
  };
  if (last) {
    const name = `${abbrev(last.firstName)} ${abbrev(last.lastName)}`.trim() || abbrev(last.name);
    data.last = `${name}${last.goalsToDate ? ` (${last.goalsToDate})` : ''}`;
    data.lastTeam = abbrev(last.teamAbbrev);
    data.lastWhen = periodText(last.periodDescriptor || { number: last.period, periodType: 'REG' }, last.timeInPeriod);
  }
  if (data.state === 'final') data.outcome = g.gameOutcome?.lastPeriodType || 'REG';
  return data;
}
