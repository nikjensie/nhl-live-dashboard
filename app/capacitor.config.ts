// Capacitor-konfiguration för Rinkside. Webbdelen laddas direkt från Vercel, så att appen alltid
// kör senaste versionen av public/ utan ny APK (native-delen uppdateras via GitHub-releaser).
// Lokal utveckling: RINKSIDE_DEV_URL=http://<macens-ip>:3000 npx cap sync android
const PROD = 'https://nhl-live-dashboard.vercel.app';
const dev = process.env.RINKSIDE_DEV_URL;
const base = dev || PROD;

const config = {
  appId: 'se.gizmo.rinkside',
  appName: 'Rinkside',
  webDir: 'www',
  server: {
    url: `${base}/?app=android`,
    errorPath: 'offline.html',
    allowNavigation: [new URL(base).host],
    ...(dev ? { cleartext: true } : {}),
  },
  plugins: {
    // Appen lägger själv utrymme för status- och navigeringsfältet (MainActivity), eftersom
    // WebView:n inte alltid ger sidan env(safe-area-inset-*).
    SystemBars: { insetsHandling: 'disable' },
  },
  android: {
    appendUserAgent: 'RinksideApp',
    backgroundColor: '#0b0f14',
  },
};

export default config;
