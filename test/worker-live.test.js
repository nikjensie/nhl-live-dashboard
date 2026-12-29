import { test } from 'node:test';
import assert from 'node:assert/strict';
import { liveData, liveSig, liveState } from '../worker/src/live.js';

const goal = (period, time, team, name, n, type = 'REG') => ({
  periodDescriptor: { number: period, periodType: type }, timeInPeriod: time, teamAbbrev: team, name: { default: name }, goalsToDate: n,
});
const game = (over = {}) => ({
  id: 2026020576, gameState: 'LIVE', gameType: 2,
  awayTeam: { abbrev: 'PHI', score: 2 }, homeTeam: { abbrev: 'BOS', score: 1 },
  periodDescriptor: { number: 2, periodType: 'REG' },
  clock: { timeRemaining: '12:16', secondsRemaining: 736, running: true, inIntermission: false },
  goals: [goal(1, '05:18', 'PHI', 'T. Konecny', 11), goal(2, '01:20', 'BOS', 'D. Pastrnak', 19), goal(2, '06:02', 'PHI', 'T. Zegras', 8)],
  ...over,
});

test('lägen: live, paus, förlängning, straffar, slut', () => {
  assert.equal(liveState(game()), 'live');
  assert.equal(liveState(game({ clock: { inIntermission: true } })), 'int');
  assert.equal(liveState(game({ periodDescriptor: { number: 4, periodType: 'OT' } })), 'ot');
  assert.equal(liveState(game({ periodDescriptor: { number: 5, periodType: 'SO' } })), 'so');
  assert.equal(liveState(game({ gameState: 'OFF' })), 'final');
  assert.equal(liveState(game({ gameState: 'FUT' })), 'pre');
});

test('data: ställning, mål som lag-period-sekunder och senaste målet', () => {
  const d = liveData(game(), { fresh: true });
  assert.equal(d.kind, 'live');
  assert.equal(d.tag, 'live-2026020576');
  assert.equal(d.teams, 'PHI,BOS');
  assert.equal(`${d.as}-${d.hs}`, '2-1');
  assert.equal(d.rem, 736);
  assert.equal(d.goals, 'a1-318,h2-80,a2-362');
  assert.equal(d.last, 'T. Zegras (8)');
  const named = { ...goal(2, '06:02', 'PHI', 'T. Zegras', 8), firstName: { default: 'Trevor' }, lastName: { default: 'Zegras' } };
  assert.equal(liveData(game({ goals: [named] })).last, 'Trevor Zegras (8)');
  assert.equal(d.lastTeam, 'PHI');
  assert.equal(d.lastWhen, '6:02 i andra perioden');
  assert.equal(d.fresh, 1);
  assert.equal(d.outcome, undefined);
});

test('straffmål räknas inte i stapeln; slutet får utfall', () => {
  const d = liveData(game({ gameState: 'OFF', gameOutcome: { lastPeriodType: 'SO' }, goals: [goal(1, '05:18', 'PHI', 'T. Konecny', 11), goal(5, '00:00', 'BOS', 'D. Pastrnak', 19, 'SO')] }));
  assert.equal(d.goals, 'a1-318');
  assert.equal(d.state, 'final');
  assert.equal(d.outcome, 'SO');
});

test('signaturen ändras med klockans minut och ställningen, inte med sekunderna', () => {
  const a = liveSig(game());
  assert.equal(a, liveSig(game({ clock: { secondsRemaining: 721 } })));
  assert.notEqual(a, liveSig(game({ clock: { secondsRemaining: 715 } })));
  assert.notEqual(a, liveSig(game({ homeTeam: { abbrev: 'BOS', score: 2 } })));
});
