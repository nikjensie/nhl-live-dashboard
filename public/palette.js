// Färgerna man kan välja för mitt lag och motståndaren, per liga. Varje färg har en ljus
// variant för mörkt tema och en mörkare för ljust tema (--pal-<id> i styles.css).
export const PALETTE = [
  { id: 'orange', name: 'Orange' },
  { id: 'sky', name: 'Himmelsblå' },
  { id: 'green', name: 'Grön' },
  { id: 'yellow', name: 'Gul' },
  { id: 'pink', name: 'Rosa' },
  { id: 'violet', name: 'Lila' },
  { id: 'red', name: 'Röd' },
  { id: 'teal', name: 'Turkos' },
];
export const DEFAULT_COLORS = { me: 'orange', opp: 'sky' };
const known = new Set(PALETTE.map((p) => p.id));

/** Rensa ett sparat färgval: bara kända färger, inga standardvärden. */
export function cleanColors(c) {
  const out = {};
  for (const side of ['me', 'opp']) if (known.has(c?.[side]) && c[side] !== DEFAULT_COLORS[side]) out[side] = c[side];
  return Object.keys(out).length ? out : null;
}

/** CSS-variabler för ett element (style-attribut), tom sträng med standardfärgerna. */
export function colorVars(c) {
  let s = '';
  for (const side of ['me', 'opp']) {
    const id = c?.[side];
    if (!known.has(id) || id === DEFAULT_COLORS[side]) continue;
    s += `--${side}: var(--pal-${id}); --${side}-bg: color-mix(in srgb, var(--pal-${id}) 16%, transparent);`;
  }
  return s;
}
export const styleAttr = (c) => { const s = colorVars(c); return s ? ` style="${s}"` : ''; };
