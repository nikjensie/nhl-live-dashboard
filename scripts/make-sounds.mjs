// Renderar appens notisljud till WAV (Android-kanalernas ljud i res/raw).
//   goal_horn.wav – målhornet i arenastil, samma recept som public/horn.js
//   opp_alert.wav – motståndarens spelare: två fallande, dovare toner
// Kör: node scripts/make-sounds.mjs
import { writeFileSync } from 'node:fs';

const RATE = 44100;
const OUT = new URL('../app/android/app/src/main/res/raw/', import.meta.url);

function wav(samples) {
  const buf = Buffer.alloc(44 + samples.length * 2);
  buf.write('RIFF', 0); buf.writeUInt32LE(36 + samples.length * 2, 4); buf.write('WAVE', 8);
  buf.write('fmt ', 12); buf.writeUInt32LE(16, 16); buf.writeUInt16LE(1, 20); buf.writeUInt16LE(1, 22);
  buf.writeUInt32LE(RATE, 24); buf.writeUInt32LE(RATE * 2, 28); buf.writeUInt16LE(2, 32); buf.writeUInt16LE(16, 34);
  buf.write('data', 36); buf.writeUInt32LE(samples.length * 2, 40);
  samples.forEach((s, i) => buf.writeInt16LE(Math.round(Math.max(-1, Math.min(1, s)) * 32000), 44 + i * 2));
  return buf;
}
const saw = (ph) => 2 * (ph - Math.floor(ph + 0.5));
const shape = (x, a) => ((1 + a) * x) / (1 + a * Math.abs(x));
function normalize(out, peak = 0.95) {
  const m = out.reduce((a, v) => Math.max(a, Math.abs(v)), 0) || 1;
  return out.map((v) => (v / m) * peak);
}
// Envelope: exponentiell attack, platå, exponentiell avklingning (som i horn.js)
function env(t, attack, dur, release) {
  if (t < attack) return 0.0001 * Math.pow(1 / 0.0001, t / attack);
  if (t > dur - release) return Math.pow(0.0001, (t - (dur - release)) / release);
  return 1;
}

function horn(duration = 3.2) {
  const n = Math.floor(RATE * duration);
  const out = new Float64Array(n);
  const freqs = [138.6, 174.6, 207.7, 69.3];
  const voices = freqs.flatMap((f) => [-7, 6].map((c) => ({ f, c: Math.pow(2, c / 1200), g: f < 100 ? 0.16 : 0.11, ph: Math.random() })));
  let y1 = 0, y2 = 0; // tvåpoligt lågpass
  for (let i = 0; i < n; i++) {
    const t = i / RATE;
    let s = 0;
    for (const v of voices) {
      const glide = t < 0.12 ? 0.97 * Math.pow(1 / 0.97, t / 0.12) : 1; // tonen glider upp i början
      v.ph += (v.f * glide * v.c) / RATE;
      s += saw(v.ph) * v.g;
    }
    s = shape(s, 6);
    const fc = t < 0.25 ? 900 * Math.pow(2200 / 900, t / 0.25) : 2200; // hornet "öppnar sig"
    const a = 1 - Math.exp((-2 * Math.PI * fc) / RATE);
    y1 += a * (s - y1); y2 += a * (y1 - y2);
    out[i] = y2 * env(t, 0.09, duration, 0.45);
  }
  return normalize(out);
}

function oppAlert() {
  const tones = [{ f: 392, t0: 0, d: 0.32 }, { f: 294, t0: 0.36, d: 0.6 }];
  const duration = 1.05;
  const n = Math.floor(RATE * duration);
  const out = new Float64Array(n);
  let y = 0;
  for (const { f, t0, d } of tones) {
    let ph = 0;
    for (let i = Math.floor(t0 * RATE); i < Math.min(n, Math.floor((t0 + d) * RATE)); i++) {
      const t = i / RATE - t0;
      ph += f / RATE;
      // Fyrkant + grundton, mjukt avrundad: en dov "buzzer"
      const s = 0.55 * Math.sign(Math.sin(2 * Math.PI * ph)) + 0.45 * Math.sin(2 * Math.PI * ph);
      out[i] += s * env(t, 0.02, d, 0.18);
    }
  }
  const a = 1 - Math.exp((-2 * Math.PI * 1400) / RATE);
  for (let i = 0; i < n; i++) { y += a * (out[i] - y); out[i] = y; }
  return normalize(out, 0.8);
}

writeFileSync(new URL('goal_horn.wav', OUT), wav(horn()));
writeFileSync(new URL('opp_alert.wav', OUT), wav(oppAlert()));
console.log('Klart: goal_horn.wav, opp_alert.wav');
