// Inställningsmenyn (profilknappen i toppen): profil och profilbild, tema, målhorn, vad matchlistan visar
// och – i Android-appen – notiser. Menyn styr de befintliga kontrollerna, så att allt sparas och
// synkas till profilen precis som förut.

const THEMES = [['auto', 'Auto'], ['dark', 'Mörkt'], ['light', 'Ljust']];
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
    const pic = me?.avatar
      ? `<img src="${esc(me.avatar)}" alt="">`
      : `<span>${me ? esc(me.name.slice(0, 1).toUpperCase()) : '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="8" r="4"/><path d="M4 20c1.5-4 4.5-6 8-6s6.5 2 8 6"/></svg>'}</span>`;
    dlg.innerHTML = `<div class="set-head"><h2>Inställningar</h2><button class="iconbtn" data-set-close aria-label="Stäng">✕</button></div>
      <section class="set-sec">
        <h3>Profil</h3>
        <div class="set-profile">
          <button class="set-avatar ${me ? '' : 'off'}" data-set-pic ${me ? '' : 'disabled'} title="${me ? 'Byt profilbild' : ''}" aria-label="Byt profilbild">${pic}${me ? '<i aria-hidden="true">✎</i>' : ''}</button>
          <div class="set-who">
            ${me ? `<b>${esc(me.name)}</b><small>Inställningar och ligor följer med mellan enheter</small>`
              : '<b>Inte inloggad</b><small>Logga in för att ta med inställningar, ligor och profilbild mellan enheter</small>'}
            <div class="set-btns">
              ${me ? `<button class="mu-btn ghost" data-set-pic ${busy ? 'disabled' : ''}>Byt bild</button>
                ${me.avatar ? `<button class="mu-btn ghost" data-set-nopic ${busy ? 'disabled' : ''}>Ta bort bild</button>` : ''}
                <button class="mu-btn ghost" data-set-logout>Logga ut</button>`
                : '<button class="btn" data-set-login>Logga in eller skapa profil</button>'}
            </div>
          </div>
        </div>
        ${msg ? `<p class="pf-msg">${esc(msg)}</p>` : ''}
        <input type="file" accept="image/*" data-set-file hidden>
      </section>
      <section class="set-sec">
        <h3>Utseende och ljud</h3>
        <div class="set-row"><span class="set-txt"><b>Tema</b></span>
          <div class="seg" role="radiogroup" aria-label="Tema">${THEMES.map(([v, l]) => `<button role="radio" aria-checked="${theme === v}" class="${theme === v ? 'on' : ''}" data-set-theme="${v}">${l}</button>`).join('')}</div>
        </div>
        ${sw('sound', 'Målhorn', 'Spela målhornet i appen när det blir mål', sound)}
      </section>
      <section class="set-sec">
        <h3>Matcher</h3>
        ${sw('predToggle', 'Prognoser', 'Visa prognoser på matchkorten', toggle('predToggle')?.checked)}
        ${sw('resultsToggle', 'Resultat', 'Visa slutresultatet på alla avslutade matcher (av = dolda tills du väljer att se dem)', toggle('resultsToggle')?.checked)}
        ${sw('fantasyToggle', 'FH', 'Visa Fantasy-kolumnen med ligans matchups', toggle('fantasyToggle')?.checked)}
      </section>
      ${native ? `<section class="set-sec">
        <h3>Notiser</h3>
        <button class="set-row set-link" data-set-push><span class="set-txt"><b>Notiser</b><small>${native.enabled() ? 'På' : 'Av'} · kanaler, lag och tysta timmar</small></span><span aria-hidden="true">›</span></button>
      </section>` : ''}`;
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
