import { test } from 'node:test';
import assert from 'node:assert/strict';
import { nightWindow } from '../worker/src/window.js';

const H = 3600_000, M = 60_000;
const start = Date.parse('2026-12-21T00:00:00Z');
const g = (t, s = 'FUT') => ({ startTimeUTC: new Date(t).toISOString(), gameState: s });

test('av långt före första matchen, med starttid för fönstret', () => {
  const w = nightWindow({ now: start - 2 * H, games: [g(start), g(start + 3 * H)] });
  assert.equal(w.active, false);
  assert.equal(w.from, start - 30 * M);
});

test('på 30 minuter före första matchen', () => {
  assert.equal(nightWindow({ now: start - 29 * M, games: [g(start)] }).state, 'pre');
  assert.equal(nightWindow({ now: start - 31 * M, games: [g(start)] }).active, false);
});

test('på medan en match pågår, enligt schemat eller cron-läget', () => {
  assert.equal(nightWindow({ now: start + H, games: [g(start, 'LIVE')] }).state, 'live');
  assert.equal(nightWindow({ now: start + H, games: [g(start, 'OFF')], live: true }).state, 'live');
});

test('på i 30 minuter efter att sista matchen tog slut, sedan av', () => {
  const end = start + 3 * H;
  const games = [g(start, 'OFF')];
  assert.equal(nightWindow({ now: end + 20 * M, games, lastEnd: end }).state, 'post');
  assert.equal(nightWindow({ now: end + 31 * M, games, lastEnd: end }).active, false);
});

test('försenad match som inte startat räknas fortfarande som kommande', () => {
  assert.equal(nightWindow({ now: start + 20 * M, games: [g(start, 'PRE')] }).state, 'pre');
});

test('uppskjuten match (PPD) öppnar inget fönster', () => {
  assert.equal(nightWindow({ now: start - 10 * M, games: [g(start, 'PPD')] }).active, false);
});
