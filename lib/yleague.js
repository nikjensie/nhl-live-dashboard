// Ligans veckomatchups från Yahoos publika ligasida (hockey.fantasysports.yahoo.com/hockey/<id>).
// Fungerar bara för ligor som är publika hos Yahoo. Sidans uppbyggnad kan ändras – parsern
// letar därför efter länkarna "matchup?week=…&mid1=…&mid2=…" och läser text och siffror runt dem.

const ENT = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', '#39': "'" };
export const decode = (s) => String(s).replace(/&(#x?[0-9a-f]+|\w+);/gi, (m, e) => {
  if (e[0] === '#') return String.fromCodePoint(e[1] === 'x' || e[1] === 'X' ? parseInt(e.slice(2), 16) : parseInt(e.slice(1), 10));
  return ENT[e.toLowerCase()] ?? m;
});
export const textTokens = (html) => decode(String(html).replace(/<(script|style)[\s\S]*?<\/\1>/gi, ' ').replace(/<[^>]+>/g, '\n'))
  .split('\n').map((t) => t.replace(/\s+/g, ' ').trim()).filter(Boolean);

const MATCHUP = /matchup\?week=(\d+)&(?:amp;)?mid1=(\d+)&(?:amp;)?mid2=(\d+)/g;
const RECORD = /^(\d+-\d+-\d+)\s*\|\s*(\d+(?:st|nd|rd|th))$/i;
const NUM = /^-?\d+\.\d{2}$/;

export function parseLeaguePage(html, leagueId) {
  const page = String(html || '');
  // Ligans namn ur <title> ("Trades R Us | Yahoo Fantasy Hockey" eller liknande)
  const title = decode((/<title>([^<]*)<\/title>/i.exec(page) || [])[1] || '').split('|')[0].trim();

  // Första förekomsten av matchup-länken för varje par
  const hits = [];
  const seen = new Set();
  for (const m of page.matchAll(MATCHUP)) {
    const key = `${m[2]}-${m[3]}`;
    if (seen.has(key)) continue;
    seen.add(key);
    hits.push({ week: +m[1], mid1: +m[2], mid2: +m[3], at: m.index });
  }
  const teamName = (seg, mid) => {
    const re = new RegExp(`<a[^>]+href="[^"]*/hockey/${leagueId}/${mid}"[^>]*>([\\s\\S]*?)</a>`, 'gi');
    for (const m of seg.matchAll(re)) {
      const t = textTokens(m[1]).join(' ').trim();
      if (t && !/^view/i.test(t)) return t;
    }
    return '';
  };
  const matchups = hits.map((h, i) => {
    const end = i + 1 < hits.length ? hits[i + 1].at : h.at + 8000;
    const own = page.slice(h.at, end);
    const toks = textTokens(own);
    const nums = toks.filter((t) => NUM.test(t)).map(Number);
    const recs = toks.map((t) => RECORD.exec(t)).filter(Boolean);
    const team = (mid, k) => ({
      id: mid, name: teamName(own, mid), record: recs[k]?.[1] || '', rank: recs[k]?.[2] || '',
      points: nums[k * 2] ?? null, proj: nums[k * 2 + 1] ?? null,
    });
    return {
      week: h.week,
      url: `https://hockey.fantasysports.yahoo.com/hockey/${leagueId}/matchup?week=${h.week}&mid1=${h.mid1}&mid2=${h.mid2}`,
      teams: [team(h.mid1, 0), team(h.mid2, 1)],
    };
  });
  const standings = parseStandings(page, leagueId);
  for (const m of matchups) for (const t of m.teams) {
    const st = standings[t.id];
    if (st) t.season = st.points;
    if (st) t.played = st.played;
  }
  return { id: String(leagueId), name: title, week: matchups[0]?.week ?? null, matchups };
}

/** Standings-tabellen: lag-ID -> säsongens totalpoäng (Pts) och antal spelade veckor. */
export function parseStandings(html, leagueId) {
  const out = {};
  const page = String(html || '');
  const start = page.search(/id="standingstable"/);
  if (start < 0) return out;
  const end = page.indexOf('</table>', start);
  const table = page.slice(start, end < 0 ? undefined : end);
  const rowRe = new RegExp(`<tr[^>]*data-target="/hockey/${leagueId}/(\\d+)"[^>]*>([\\s\\S]*?)</tr>`, 'gi');
  for (const m of table.matchAll(rowRe)) {
    const toks = textTokens(m[2]);
    const rec = toks.find((t) => /^\d+-\d+-\d+$/.test(t));
    const pts = toks.find((t) => NUM.test(t));
    if (pts == null) continue;
    out[+m[1]] = { points: Number(pts), played: rec ? rec.split('-').reduce((a, b) => a + +b, 0) : null };
  }
  return out;
}

// (?!IR-): sidans teckenförklaring har "IR-LT" och "IR-NR"
const TEAMPOS = /^(?!IR-)[A-Z]{2,4}\s*-\s*[A-Z]{1,2}(\s*,\s*[A-Z]{1,2})*$/;
/**
 * Lagsidan för ett visst datum: Yahoos "Fan Pts" den dagen per spelare, i sidans ordning
 * (null = ingen match). Första talet med två decimaler efter "MTL - C"; statistiken efter är heltal.
 */
export function dayFanPts(toks) {
  const at = toks.map((t, i) => (TEAMPOS.test(t) ? i : -1)).filter((i) => i >= 0);
  return at.map((i, k) => {
    const v = toks.slice(i + 1, Math.min(at[k + 1] ?? Infinity, i + 10)).find((t) => NUM.test(t));
    return v == null ? null : Number(v);
  });
}

/**
 * Ligans poängsystem från inställningssidan: { G: 2, A: 1, …, SHO: 5 }.
 * null när sidan inte har några poäng (t.ex. en ren kategoriliga).
 */
export function parseScoring(html) {
  const toks = textTokens(html);
  const start = toks.findIndex((t) => /Stat Category$/i.test(t));
  if (start < 0) return null;
  const out = {};
  for (let i = start; i < toks.length - 1; i++) {
    const cat = /\(([A-Z0-9+/%-]{1,5})\)$/.exec(toks[i]);
    if (cat && /^-?\d*\.?\d+$/.test(toks[i + 1])) out[cat[1]] = Number(toks[i + 1]);
  }
  return Object.values(out).some((v) => v) ? out : null;
}

// Poängsystemet ändras nästan aldrig: behåll det sex timmar i funktionens minne
const scoringMemo = new Map();
export async function leagueScoring(leagueId) {
  const memo = scoringMemo.get(leagueId);
  if (memo && Date.now() - memo.at < 6 * 3600_000) return memo.scoring;
  try {
    const p = await fetchLeaguePage(leagueId, 'settings');
    const scoring = p.status === 200 ? parseScoring(p.html) : null;
    if (scoring) { scoringMemo.set(leagueId, { scoring, at: Date.now() }); return scoring; }
  } catch { /* det senast kända används */ }
  return memo?.scoring || null;
}

/** Lagets motståndare den vecka som lagsidan visar (följer ?date=), eller null. */
export function weekOpponent(html, teamId) {
  for (const m of String(html || '').matchAll(MATCHUP)) {
    if (m[2] === String(teamId)) return m[3];
    if (m[3] === String(teamId)) return m[2];
  }
  return null;
}

export async function fetchLeaguePage(leagueId, teamId) {
  const r = await fetch(`https://hockey.fantasysports.yahoo.com/hockey/${leagueId}${teamId ? `/${teamId}` : ''}`, {
    headers: { Accept: 'text/html,application/xhtml+xml', 'Accept-Language': 'en-US,en;q=0.9' },
    redirect: 'follow',
  });
  return { status: r.status, url: r.url, html: await r.text() };
}

/**
 * Yahoos spelarlista (players?…&sort=PTS) -> [{ id, name, team, pos, gp, fp, owner, ownerId, until }].
 * owner är lagnamnet, 'FA' eller 'W' (då står waiverdatumet i until).
 */
export function parsePlayerList(html, leagueId) {
  const page = String(html || '');
  const start = page.search(/id="players-table"/);
  const tbl = page.slice(start < 0 ? 0 : start);
  const thead = (/<thead[^>]*>([\s\S]*?)<\/thead>/i.exec(tbl) || [])[1] || '';
  const headRows = [...thead.matchAll(/<tr[^>]*>([\s\S]*?)<\/tr>/gi)];
  const ths = [...(headRows.at(-1)?.[1] || '').matchAll(/<th[^>]*>([\s\S]*?)<\/th>/gi)].map((m) => textTokens(m[1]).join(' ')
    .replace(/[\u00a0\u200b-\u200f\u2060\ufeff\ue000-\uf8ff]/g, ' ').replace(/\s+/g, ' ').trim());
  const col = (re) => ths.findIndex((t) => re.test(t));
  // Rubrikerna kan ha en sorteringsikon (privat Unicode-tecken) efter texten
  const iStatus = col(/^Roster Status\b/i), iGp = col(/^GP\b/i), iFp = col(/^Fan Pts\b/i);
  const body = (/<tbody[^>]*>([\s\S]*?)<\/tbody>/i.exec(tbl) || [])[1] || '';
  const out = [];
  for (const r of body.matchAll(/<tr[^>]*>([\s\S]*?)<\/tr>/gi)) {
    const cells = [...r[1].matchAll(/<td[^>]*>([\s\S]*?)<\/td>/gi)].map((m) => m[1]);
    if (iFp < 0 || cells.length <= iFp) continue;
    const nameM = /<a[^>]*class="[^"]*\bname\b[^"]*"[^>]*?(?:data-ys-playerid="(\d+)")?[^>]*>([^<]+)<\/a>/i.exec(r[1]);
    if (!nameM) continue;
    const toks = textTokens(r[1]);
    const tp = toks.map((t) => /^([A-Z]{2,4})\s*-\s*([A-Z]{1,2}(?:,[A-Z]{1,2})*)$/.exec(t)).find(Boolean);
    const st = iStatus >= 0 ? textTokens(cells[iStatus]).join(' ') : '';
    const w = /^W\s*\((.+)\)$/.exec(st);
    const ownerId = (new RegExp(`/hockey/${leagueId}/(\\d+)`).exec(cells[iStatus] || '') || [])[1];
    const fp = Number(textTokens(cells[iFp]).join('').replace(/,/g, ''));
    out.push({
      id: nameM[1] ? +nameM[1] : (/data-ys-playerid="(\d+)"/.exec(r[1]) || [])[1] * 1 || null,
      name: decode(nameM[2]).trim(),
      team: tp?.[1] || '', pos: tp?.[2] || '',
      gp: iGp >= 0 ? Number(textTokens(cells[iGp]).join('')) || 0 : null,
      fp: Number.isFinite(fp) ? fp : null,
      owner: w ? 'W' : st || 'FA', ownerId: ownerId ? +ownerId : null, until: w ? w[1] : null,
    });
  }
  return out;
}

/** Yahoos stat1-kod för en period: i dag (live), säsong, senaste 30 eller 7 dagarna. */
export function statPeriod(period, now = new Date()) {
  if (period === 'today') return 'S_L'; // Yahoos "Today (live)"
  if (period === 'l7') return 'S_L7';
  if (period === 'l30') return 'S_L30';
  const y = now.getUTCFullYear();
  return `S_S_${now.getUTCMonth() >= 7 ? y : y - 1}`;
}
