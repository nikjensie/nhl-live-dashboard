import { test } from 'node:test';
import assert from 'node:assert/strict';
import { diffGames } from '../worker/src/events.js';

const goal = (period, time, playerId) => ({ periodDescriptor: { number: period }, timeInPeriod: time, playerId });
const game = (over = {}) => ({ id: 1, gameState: 'LIVE', periodDescriptor: { number: 1 }, clock: { inIntermission: false }, goals: [], ...over });

test('ny match mitt i: inga gamla mål skickas', () => {
  const { next, events } = diffGames({}, [game({ goals: [goal(1, '05:00', 7)] })]);
  assert.equal(events.length, 0);
  assert.deepEqual(next[1].g, ['1-05:00-7']);
});

test('nytt mål ger en händelse', () => {
  const { next } = diffGames({}, [game()]);
  const { events } = diffGames(next, [game({ goals: [goal(1, '05:00', 7)] })]);
  assert.deepEqual(events.map((e) => e.type), ['goal']);
});

test('periodslut när pausen börjar, bara en gång', () => {
  const { next } = diffGames({}, [game()]);
  const a = diffGames(next, [game({ clock: { inIntermission: true } })]);
  assert.deepEqual(a.events.map((e) => e.type), ['period']);
  const b = diffGames(a.next, [game({ clock: { inIntermission: true } })]);
  assert.equal(b.events.length, 0);
});

test('slutresultat när matchen går från LIVE till OFF, sedan släpps den', () => {
  const { next } = diffGames({}, [game()]);
  const a = diffGames(next, [game({ gameState: 'OFF' })]);
  assert.deepEqual(a.events.map((e) => e.type), ['final']);
  const b = diffGames(a.next, [game({ gameState: 'OFF' })]);
  assert.equal(b.events.length, 0);
  assert.deepEqual(b.next, {});
});

test('kommande matcher sparas inte', () => {
  const { next } = diffGames({}, [game({ gameState: 'FUT' })]);
  assert.deepEqual(next, {});
});
