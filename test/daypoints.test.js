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
