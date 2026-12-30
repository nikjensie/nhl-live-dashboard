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
