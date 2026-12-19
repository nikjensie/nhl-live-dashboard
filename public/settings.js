// Inställningsmenyn (profilknappen i toppen): profil och profilbild, tema, målhorn, vad matchlistan visar
// och – i Android-appen – notiser. Menyn styr de befintliga kontrollerna, så att allt sparas och
// synkas till profilen precis som förut.

const THEMES = [['auto', 'Auto'], ['dark', 'Mörkt'], ['light', 'Ljust']];
const SIZES = [['compact', 'Kompakt'], ['medium', 'Medium'], ['large', 'Stort']];
/** Storleken sätts som html[data-size]; index.html sätter den redan innan sidan ritas. */
const applySize = (v) => { document.documentElement.dataset.size = SIZES.some(([k]) => k === v) ? v : 'medium'; };
const AVATAR_PX = 160;

/** Skala ned och beskär en vald bild till en kvadratisk JPEG (data-URL), som tar lite plats i profilen. */
async function toAvatar(file) {
  if (!file?.type?.startsWith('image/')) throw new Error('Välj en bild');
  const url = URL.createObjectURL(file);
  try {
    const img = await new Promise((ok, fail) => {
      const i = new Image();
      i.onload = () => ok(i);
      i.onerror = () => fail(new Error('Bilden gick inte att läsa'));
      i.src = url;
    });
    const side = Math.min(img.naturalWidth, img.naturalHeight);
    const c = document.createElement('canvas');
    c.width = c.height = AVATAR_PX;
    const g = c.getContext('2d');
    g.imageSmoothingQuality = 'high';
    g.drawImage(img, (img.naturalWidth - side) / 2, (img.naturalHeight - side) / 2, side, side, 0, 0, AVATAR_PX, AVATAR_PX);
    for (const q of [0.85, 0.7, 0.55]) {
      const d = c.toDataURL('image/jpeg', q);
      if (d.length <= 55_000) return d;
    }
    throw new Error('Bilden blev för stor');
  } finally {
    URL.revokeObjectURL(url);
  }
}

export function initSettings({ store, esc, profile, native }) {
  const btn = document.querySelector('#profileBtn');
  const dlg = document.createElement('dialog');
  dlg.className = 'pfdlg setdlg';
  dlg.setAttribute('aria-label', 'Inställningar');
  document.body.append(dlg);
  let msg = '';
  let busy = false;

  const toggle = (id) => document.getElementById(id);
  const sw = (key, label, sub, on) => `<label class="set-row">
      <span class="set-txt"><b>${label}</b>${sub ? `<small>${sub}</small>` : ''}</span>
      <input type="checkbox" role="switch" data-set="${key}" ${on ? 'checked' : ''}>
      <span class="track" aria-hidden="true"><span class="knob"></span></span>
    </label>`;

  function render() {
    const me = profile.me();
    const theme = store.get('rs.theme', 'auto');
    const sound = store.get('rs.sound', false);
    const size = store.get('rs.size', 'medium');
    const pic = me?.avatar
      ? `<img src="${esc(me.avatar)}" alt="">`
      : `<span>${me ? esc(me.name.slice(0, 1).toUpperCase()) : '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="8" r="4"/><path d="M4 20c1.5-4 4.5-6 8-6s6.5 2 8 6"/></svg>'}</span>`;
    const sec = (icon, title, body) => `<section class="set-sec">
        <h3><span class="set-ico" aria-hidden="true">${icon}</span>${title}</h3>
        <div class="set-card">${body}</div>
      </section>`;
    const I = {
      user: '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 20c1.5-4 4.5-6 8-6s6.5 2 8 6"/></svg>',
      eye: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="8"/><path d="M12 4a8 8 0 0 1 0 16z" fill="currentColor"/></svg>',
      rink: '<svg viewBox="0 0 24 24"><rect x="3" y="6" width="18" height="12" rx="5"/><path d="M12 6v12"/><circle cx="12" cy="12" r="2"/></svg>',
      bell: '<svg viewBox="0 0 24 24"><path d="M6 16V11a6 6 0 0 1 12 0v5l1.5 2h-15z"/><path d="M10 20.5a2 2 0 0 0 4 0"/></svg>',
    };
    dlg.innerHTML = `<div class="set-head"><h2>Inställningar</h2><button class="iconbtn" data-set-close aria-label="Stäng">✕</button></div>
      ${sec(I.user, 'Profil', `
        <div class="set-profile">
          <button class="set-avatar ${me ? '' : 'off'}" data-set-pic ${me ? '' : 'disabled'} title="${me ? 'Byt profilbild' : ''}" aria-label="Byt profilbild">${pic}${me ? '<i aria-hidden="true">✎</i>' : ''}</button>
          <div class="set-who">
            ${me ? `<b>${esc(me.name)}</b><small>Inställningar och ligor följer med mellan enheter</small>`
              : '<b>Inte inloggad</b><small>Logga in för att ta med inställningar, ligor och profilbild mellan enheter</small>'}
          </div>
        </div>
        <div class="set-btns">
          ${me ? `<button class="mu-btn ghost" data-set-pic ${busy ? 'disabled' : ''}>Byt bild</button>
            ${me.avatar ? `<button class="mu-btn ghost" data-set-nopic ${busy ? 'disabled' : ''}>Ta bort bild</button>` : ''}
            <button class="mu-btn ghost set-logout" data-set-logout>Logga ut</button>`
            : '<button class="btn" data-set-login>Logga in eller skapa profil</button>'}
        </div>
        ${msg ? `<p class="pf-msg">${esc(msg)}</p>` : ''}
        <input type="file" accept="image/*" data-set-file hidden>`)}
      ${sec(I.eye, 'Utseende och ljud', `
        <div class="set-row set-theme"><span class="set-txt"><b>Tema</b><small>Auto följer telefonens inställning</small></span>
          <div class="seg" role="radiogroup" aria-label="Tema">${THEMES.map(([v, l]) => `<button role="radio" aria-checked="${theme === v}" class="${theme === v ? 'on' : ''}" data-set-theme="${v}">${l}</button>`).join('')}</div>
        </div>
        <div class="set-row set-theme set-size"><span class="set-txt"><b>Storlek</b><small>Text, matchkort och avstånd i hela appen</small></span>
          <div class="seg" role="radiogroup" aria-label="Storlek">${SIZES.map(([v, l]) => `<button role="radio" aria-checked="${size === v}" class="${size === v ? 'on' : ''}" data-set-size="${v}"><i aria-hidden="true">Aa</i><span>${l}</span></button>`).join('')}</div>
        </div>
        ${sw('sound', 'Målhorn', 'Spela målhornet i appen när det blir mål', sound)}`)}
      ${sec(I.rink, 'Matcher', `
        ${sw('predToggle', 'Prognoser', 'Visa prognoser på matchkorten', toggle('predToggle')?.checked)}
        ${sw('resultsToggle', 'Resultat', 'Visa slutresultatet på avslutade matcher. Av: dolda tills du väljer att se dem', toggle('resultsToggle')?.checked)}
        ${sw('fantasyToggle', 'FH', 'Visa Fantasy-kolumnen med ligans matchups', toggle('fantasyToggle')?.checked)}`)}
      ${native ? sec(I.bell, 'Notiser', `
        <button class="set-row set-link" data-set-push><span class="set-txt"><b>Notiser ${native.enabled() ? '<em class="set-on">På</em>' : '<em>Av</em>'}</b><small>Kanaler, bevakade lag och tysta timmar</small></span><span class="set-chev" aria-hidden="true">›</span></button>`) : ''}`;
  }

  async function pickedFile(file) {
    busy = true; msg = 'Sparar bilden …'; render();
    try {
      await profile.setAvatar(await toAvatar(file));
      msg = '';
    } catch (e) {
      msg = e.message;
    } finally {
      busy = false;
      render();
    }
  }

  btn?.addEventListener('click', () => { msg = ''; render(); dlg.showModal(); });
  btn?.setAttribute('title', 'Inställningar');
  profile.onChange(() => { if (dlg.open) render(); });

  dlg.addEventListener('click', async (e) => {
    const t = e.target;
    if (t === dlg || t.closest('[data-set-close]')) { dlg.close(); return; }
    if (t.closest('[data-set-pic]')) { dlg.querySelector('[data-set-file]')?.click(); return; }
    if (t.closest('[data-set-nopic]')) {
      busy = true; render();
      try { await profile.setAvatar(null); msg = ''; } catch (err) { msg = err.message; }
      busy = false; render();
      return;
    }
    if (t.closest('[data-set-logout]')) { profile.logout(); msg = ''; render(); return; }
    if (t.closest('[data-set-login]')) { dlg.close(); profile.open(); return; }
    if (t.closest('[data-set-push]')) { dlg.close(); native?.open(); return; }
    const sz = t.closest('[data-set-size]');
    if (sz) { applySize(sz.dataset.setSize); store.set('rs.size', sz.dataset.setSize); render(); return; }
    const th = t.closest("[data-set-theme]");
    if (th) {
      // Temaknappen växlar auto → ljust → mörkt; tryck tills rätt läge är valt
      for (let i = 0; i < 3 && store.get('rs.theme', 'auto') !== th.dataset.setTheme; i++) document.getElementById('themeBtn')?.click();
      render();
    }
  });

  dlg.addEventListener('change', (e) => {
    const t = e.target;
    if (t.matches('[data-set-file]')) { if (t.files?.[0]) pickedFile(t.files[0]); return; }
    const key = t.dataset.set;
    if (!key) return;
    if (key === 'sound') {
      if (store.get('rs.sound', false) !== t.checked) document.getElementById('soundBtn')?.click();
      setTimeout(render, 300);
      return;
    }
    const el = toggle(key);
    if (el && el.checked !== t.checked) {
      el.checked = t.checked;
      el.dispatchEvent(new Event('change', { bubbles: true }));
    }
  });
}
