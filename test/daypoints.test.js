import test from 'node:test';
import assert from 'node:assert/strict';
import { teamDay } from '../public/daypoints.js';

test('dagens lagpoäng: startspelare räknas, bänk och IR inte; live/kvar/klart räknas per spelare', () => {
  const fs = {
    teams: { EDM: 'live', VAN: 'final', BOS: 'pre', NYR: 'final' },
    players: [
      { name: 'Connor McDavid', team: 'EDM', goalie: false, g: 1, a: 2, p: 3, sog: 4 },
      { name: 'Quinn Hughes', team: 'VAN', goalie: false, g: 0, a: 2, p: 2, sog: 1 },
      { name: 'Jason Robertson', team: 'VAN', goalie: false, g: 1, a: 0, p: 1, sog: 3 },
    ],
  };
  const roster = [
    { name: 'C. McDavid', team: 'Edm', slot: 'C', active: true },
    { name: 'Quinn Hughes', team: 'Van', slot: 'D', active: true },
    { name: 'David Pastrnak', team: 'Bos', slot: 'RW', active: true },
    { name: 'Jason Robertson', team: 'Van', slot: 'BN', active: false },
    { name: 'Igor Shesterkin', team: 'NYR', slot: 'IR', active: false },
  ];
  const d = teamDay(roster, fs);
  assert.deepEqual([d.live, d.rest, d.played], [1, 1, 1]);
  assert.ok(d.total > 0);
  const bench = d.players.find((p) => p.name === 'Jason Robertson');
  assert.equal(bench.bench, true);
  assert.ok(bench.fp > 0);
  const withBench = teamDay(roster.map((p) => ({ ...p, slot: 'C', active: true })), fs);
  assert.ok(withBench.total > d.total, 'bänkspelarens poäng ingår inte');
  assert.equal(d.players.at(-1).name, 'Jason Robertson', 'bänk sist');
  assert.equal(d.players.find((p) => p.name === 'David Pastrnak').state, 'pre');
  assert.equal(d.players.find((p) => p.name === 'C. McDavid').line, '1+2');
});

test('trupp för en viss dag: Yahoos poäng gäller när matchen är slut, annars räknas de fram', () => {
  const fs = {
    teams: { PHI: 'final', EDM: 'live' },
    players: [{ name: 'Matvei Michkov', team: 'PHI', goalie: false, g: 1, a: 0, sog: 2 }, { name: 'Connor McDavid', team: 'EDM', goalie: false, g: 0, a: 1, sog: 0 }],
  };
  const d = teamDay([
    { name: 'Matvei Michkov', team: 'PHI', slot: 'RW', active: true, fp: 7.5 },
    { name: 'Connor McDavid', team: 'EDM', slot: 'C', active: true, fp: 0.3 },
  ], fs);
  assert.equal(d.players.find((p) => p.name === 'Matvei Michkov').fp, 7.5);
  assert.equal(d.players.find((p) => p.name === 'Connor McDavid').fp, 1);
  assert.equal(d.total, 8.5);
});

test('Yahoos dagspoäng läses i sidans ordning, null utan match', async () => {
  const { dayFanPts } = await import('../lib/yleague.js');
  assert.deepEqual(dayFanPts(['C', 'Nick Suzuki', 'Player Note', 'MTL - C', 'x', 'L, 3-4 vs CBJ', 'x', 'x', 'CBJ', '2.30', '90%', '99%', '25', '0',
    'C', 'Leo Carlsson', 'ANA - C', 'x', 'x', '–', '65%', '96%', '32', '-', '-', 'LW', 'Matthew Knies', 'CBJ - LW,RW', 'W, 4-3 @ MTL', 'x', 'x', '@MTL', '-1.20', '57%', 'IR-LT', 'Injured Reserve', 'IR-NR']), [2.3, null, -1.2]);
});

test('poängsystemet läses från Yahoos inställningssida och används per liga', async () => {
  const { parseScoring } = await import('../lib/yleague.js');
  const row = (a, b) => `<tr><td>${a}</td><td>${b}</td></tr>`;
  const w = parseScoring(`<table>${row('Max Teams:', '10')}${row('Forwards/Defensemen Stat Category', 'Value')}${row('Goals (G)', '6')}${row('Assists (A)', '4')}`
    + `${row('Plus/Minus (+/-)', '2')}${row('Powerplay Points (PPP)', '2')}${row('Shots on Goal (SOG)', '0.9')}${row('Goaltenders Stat Category', 'Value')}${row('Goals Against (GA)', '-3')}${row('Saves (SV)', '0.6')}</table>`);
  assert.deepEqual(w, { G: 6, A: 4, '+/-': 2, PPP: 2, SOG: 0.9, GA: -3, SV: 0.6 });
  assert.equal(parseScoring('<p>Forwards/Defensemen Stat Category</p><p>Goals (G)</p><p>Assists (A)</p>'), null);
  const fs = { teams: { MTL: 'live' }, players: [{ name: 'Nick Suzuki', team: 'MTL', goalie: false, g: 0, a: 1, pm: 1, ppg: 0, ppa: 0, sog: 2 }] };
  assert.equal(teamDay([{ name: 'Nick Suzuki', team: 'MTL', slot: 'C', active: true }], fs, undefined, w).total, 7.8);
});

test('namnar i samma lag blandas inte ihop', async () => {
  const { statsIndex } = await import('../public/daypoints.js');
  const p = (name, team, pos) => ({ name, team, pos });
  const look = statsIndex({ players: [p('Jack Hughes', 'NJD', 'C'), p('Elias Pettersson', 'VAN', 'D'), p('Egor Chinakhov', 'PIT', 'L')] });
  assert.equal(look('NJD', 'Luke Hughes', ['D']), null);
  assert.equal(look('NJD', 'Jack Hughes', ['C']).name, 'Jack Hughes');
  assert.equal(look('VAN', 'Elias Pettersson', ['C']), null);
  assert.equal(look('VAN', 'Elias Pettersson', ['D']).pos, 'D');
  assert.equal(look('PIT', 'Yegor Chinakhov', ['LW']).name, 'Egor Chinakhov');
  assert.equal(look('PIT', 'Chinakhov').name, 'Egor Chinakhov');
});

test('veckans motståndare läses från lagsidans matchup-länk', async () => {
  const { weekOpponent } = await import('../lib/yleague.js');
  const html = '<a href="/hockey/10098/matchup?week=13&amp;mid1=1&amp;mid2=6">x</a>';
  assert.equal(weekOpponent(html, 1), '6');
  assert.equal(weekOpponent(html, '6'), '1');
  assert.equal(weekOpponent(html, 2), null);
});

test('fantasydagen byter 09.00 svensk tid, sommar som vinter', async () => {
  const { fantasyDate } = await import('../lib/nhl.js');
  assert.equal(fantasyDate(new Date('2026-12-30T08:59:00+01:00')), '2026-12-29');
  assert.equal(fantasyDate(new Date('2026-12-30T09:00:00+01:00')), '2026-12-30');
  assert.equal(fantasyDate(new Date('2026-12-31T00:30:00+01:00')), '2026-12-30');
  assert.equal(fantasyDate(new Date('2027-04-10T08:59:00+02:00')), '2027-04-09');
  assert.equal(fantasyDate(new Date('2027-04-10T09:00:00+02:00')), '2027-04-10');
});
