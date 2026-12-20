import { test } from 'node:test';
import assert from 'node:assert/strict';
import { periodText, goalText, goalLines, personalText } from '../worker/src/index.js';

const g = { awayTeam: { abbrev: 'UTA' }, homeTeam: { abbrev: 'EDM' } };
const x = {
  periodDescriptor: { number: 3, periodType: 'REG' }, timeInPeriod: '03:04', strength: 'pp',
  awayScore: 2, homeScore: 5, goalsToDate: 12,
  firstName: { default: 'Connor' }, lastName: { default: 'McDavid' }, name: { default: 'C. McDavid' },
  assists: [{ name: { default: 'L. Draisaitl' } }, { name: { default: 'E. Bouchard' } }],
};

test('periodtext på svenska', () => {
  assert.equal(periodText({ number: 3, periodType: 'REG' }, '03:04'), '3:04 i tredje perioden');
  assert.equal(periodText({ number: 1, periodType: 'REG' }, '15:40'), '15:40 i första perioden');
  assert.equal(periodText({ number: 4, periodType: 'OT' }, '01:12'), '1:12 i förlängningen');
  assert.equal(periodText({ number: 5, periodType: 'OT' }, '00:30'), '0:30 i andra förlängningen');
  assert.equal(periodText({ number: 5, periodType: 'SO' }, '00:00'), 'Straffläggning');
});

test('målnotis: assister kursivt i parentes, tiden på egen rad, inget fetstilt utan egna spelare', () => {
  const r = goalLines(goalText(g, x));
  assert.equal(r.body, 'C. McDavid (12) (Draisaitl, Bouchard)\n3:04 i tredje perioden · PP');
  assert.equal(r.html, 'C. McDavid (12) <i>(Draisaitl, Bouchard)</i><br>3:04 i tredje perioden · PP');
});

test('målnotis: mina och motståndarens spelare i fetstil', () => {
  const r = goalLines(goalText(g, x), { scorer: false, assists: [true, false] });
  assert.equal(r.html, 'C. McDavid (12) <i>(<b>Draisaitl</b>, Bouchard)</i><br>3:04 i tredje perioden · PP');
});

test('personlig notis: poängen i rubriken, målvakten fetstil', () => {
  const gt = goalText(g, x);
  const inv = { list: [{ who: 'Connor Ingram', role: 'insläppt', league: 'Trades R Us', active: true }], marks: { scorer: false, assists: [false, false], goalie: true } };
  const t = personalText('mine', inv, gt, { goalie: { name: 'Connor Ingram', team: 'UTA' } });
  assert.equal(t.title, '😬 Mål på din målvakt · UTA 2–5 EDM');
  assert.equal(t.html, 'C. McDavid (12) <i>(Draisaitl, Bouchard)</i> · mot <b>Connor Ingram</b><br>3:04 i tredje perioden · PP');
  assert.equal(t.body, 'C. McDavid (12) (Draisaitl, Bouchard) · mot Connor Ingram\n3:04 i tredje perioden · PP');
  const s = personalText('mine', { list: [{ who: 'Connor McDavid', role: 'mål', league: 'L', active: false }], marks: { scorer: true, assists: [false, false] } }, gt, {});
  assert.equal(s.title, '🚨 Din spelare (bänk) · UTA 2–5 EDM');
  assert.match(s.html, /^<b>C\. McDavid<\/b> \(12\)/);
});
