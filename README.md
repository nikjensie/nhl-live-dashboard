# Rinkside – NHL live-dashboard

Översikt över nattens NHL-matcher: period och klocka, spelsituation (Even Strength, Power Play, Shorthanded, tom bur), en målfeed i kronologisk ordning med målgörare och passningsläggare, och dina Yahoo Fantasy Hockey-matchups i alla ligor du är med i.

- **Matcher** – pågående först, sedan kommande och avslutade. Tryck på ett matchkort för en boxscore med resultat per period, skott, alla mål med assist och NHL:s officiella spelarstatistik per lag (mål, assist, poäng, +/-, skott, istid). Klockan och powerplay-tiden tickar lokalt mellan uppdateringarna (var 10:e sekund när matcher pågår).
- **Radio** – lagloggorna i matchkortets topprad startar lagets egen radiosändning (samma strömmar som NHL.com använder). Ljudet spelas i en liten spelare längst ned; Safari spelar strömmen direkt, övriga webbläsare via hls.js (`public/vendor/`, Apache-2.0). Länkarna finns medan matchen pågår (`api/radio.js`).
- **Nattens mål** – alla mål från dagens matcher, senaste först (kan vändas). Nya mål blinkar på matchkortet, dyker upp som notis och markeras i feeden. Med högtalarknappen i toppen spelas ett målhorn i arenastil (syntetiserat i webbläsaren). Under varje mål i lika numerär eller boxplay visas vilka utespelare som var på isen och vem som fick + respektive − (inte för PP- eller straffslagsmål, enligt NHL:s regler). Uppgifterna kommer från NHL:s bytesdata, som publiceras med några minuters fördröjning. Längst ned på varje målkort står målvakten som släppte in målet ("mål på", eller Tom bur) med insläppta (GA) och räddningar (SV) i matchen hittills – markerad som din eller motståndarens om han finns i någon av ligorna. Boxscoren har även en målvaktstabell per lag.
- **Profil** – personikonen i toppen: skapa en profil med namn och PIN (4–8 siffror) och logga in på andra enheter. Inställningar (tema, ljud, prognoser, slutresultat, FH-matchups, sortering) samt Yahoo-ligor och valda lag sparas i profilen (Vercel Blob, `profiles/<namn>.json`) och hämtas vid start. PIN lagras som HMAC med `SESSION_SECRET`, spärr i 15 minuter efter 8 felaktiga försök.
- **Fantasy-kolumnen** – veckans alla matchups i en Yahoo-liga med poäng och Yahoos prognos, lästa från ligans publika sida (`/api/league?yahoo=<lig-ID>`, `lib/yleague.js`) och uppdaterade var 5:e minut. Ligan måste vara publik hos Yahoo; standard är liga 10098 ("Byt liga" längst ned) och en andra liga kan läggas till ("+ Lägg till liga"). Ditt lag är orange och motståndaren ljusblå i alla ligor; följer du två ligor visar en förkortning av liganamnet efter spelarens namn vilken liga det gäller. Under varje lag står säsongens totalpoäng (Σ) = Pts i ligans Standings + veckans poäng, eftersom Yahoo bara uppdaterar Standings på måndagar; före måndagens uppdatering visas bara Standings-siffran med *. Skjutknappen överst i kolumnen växlar mellan **Matchups** och **Topplista**: ligans 50 spelare med flest fantasypoäng (utespelare och målvakter, från Yahoos spelarlista) för dagen som är vald i kalendern (standard; räknas ur NHL:s matchstatistik med ligans poängsystem, ägare enligt nuvarande trupper), säsongen, 30 eller 7 dagar, med ägare, FA eller W (datum) – ditt lag och motståndaren i sina färger. "Bara lediga" visar bästa free agents/waivers (`/api/league?yahoo=<id>&top=today|season|l30|l7[&avail=1]`, cachas 10 min). När ett lag passerar 500, 1 000, 1 500 … poäng visas en notis (en gång per gräns, sparat i `rs.ylMilestones`). I matchup-korten visar kolumnen **I dag** varje lags poäng för dagen (startuppställningen, uträknat ur NHL:s matchstatistik med ligans poängsystem, `public/daypoints.js`) och hur många som är live eller har kvar att spela; Topplistans dagsläge kan växlas mellan **Spelare** och **Lag**, där ett lag fälls ut för att visa poängplockarna (bänk/IR räknas inte). Sökrutan överst i kolumnen slår upp en NHL-spelare och visar per liga vilket lag som äger honom (bänk/IR markeras), om han är på waivers (W, med datum) eller free agent (FA). Ägarna läses från lagsidorna och waivers från ligans spelarlista (`&waivers=1`). Väljer du "Mitt lag" läses ditt och motståndarens trupper från lagsidorna (`&team=<n>`) och spelarna markeras orange/ljusblå i resten av appen. Observera att Yahoos villkor inte tillåter automatisk hämtning och att sidans uppbyggnad kan ändras.
- **Matchup** – egen vy (Live/Vecka/Matchup i toppen, fliken Matchup på mobilen) för din fantasy-matchup utan Yahoos API. Kopiera hela **matchup-sidan** på Yahoo och klistra in – båda lagen, platser (BN/IR räknas inte), skadestatus, kategorier och Yahoos egna poäng per lag och spelare läses in direkt. Poängen utgår sedan från Yahoos siffror vid inklistringen plus det som hänt efter (NHL-statistik minus Yahoos statistik per spelare, för spelare på aktiva platser) – klistra in igen efter ändrad laguppställning så stämmer det exakt med Yahoo. Det går också att klistra in lagsidan för ett lag i taget; då räknas allt ur NHL-statistiken. Veckans fantasypoäng (H2H Points, måndag–söndag) räknas live ur NHL:s boxscore och play-by-play (`api/fstats.js`, `lib/fstats.js`): totalpoäng per lag, poäng per kategori och per spelare, statistik och matcher kvar. Poängsättningen (G 2, A 1, +/- 1, PPG 1, PPA 1, SHG 3, SHA 2, GWG 1, SOG 0,1, FW 0,1, FL −0,1, HIT 0,1, BLK 0,2; W 4, L −1, GA −0,5, SV 0,1, SHO 5) står i `POINTS` i `public/roster.js`. "+ Spelare" öppnar en spelarväljare (alla NHL-trupper, `/api/fstats?list=players`) för att plocka in en spelare på aktiv plats eller bänken – bara det som händer efter plocket räknas. × släpper en spelare: poängen fram till dess står kvar (↺ ångrar, 🗑 tar bort helt). "Klistra in nytt" ersätter ett lag, "Rensa" tömmer det. Spelarna markeras orange/ljusblå i resten av appen. Utan liga sparas trupperna i webbläsaren (per enhet). **Liga:** "Skapa liga" ger en hemlig länk (`/?liga=<id>`) att dela. Var och en lägger till sitt lag med en PIN (4–8 siffror) och loggar in med den på andra enheter; trupperna sparas då i ligan (Vercel Blob, `leagues/<id>.json`) och alla i ligan kan se varandras matchups (läsläge). En inklistrad matchup-sida uppdaterar även motståndarens lag. PIN-koderna lagras som HMAC med `SESSION_SECRET` och kontot spärras 15 minuter efter 8 felaktiga försök (`api/league.js`, `lib/league.js`). Tolkningen finns i `public/roster.js`.
- **Fantasy (Yahoo)** – logga in med Yahoo. Kategoriligor visar vinster/förluster per kategori, poängligor visar poäng och prognos. Spelare i ditt lag markeras **orange** och motståndarens **ljusblå** överallt i appen (målfeed, +/-, boxscore, notiser), med ligatagg om du är med i flera ligor. Bänk- och IR-spelare får streckad markering. "Bara matchups" i målkolumnen filtrerar fram mål som berör dina matchups. Yahoo och NHL har olika spelar-ID, så kopplingen görs på lag + efternamn + förnamnsinitial (`public/marks.js`).
- **Vecka** – egen vy (växeln Live/Vecka i toppen, fliken Vecka på mobilen) med antal matcher och motståndare per lag och dag för innevarande vecka (idag–söndag) eller nästa vecka (mån–sön). Bortamatcher markeras med @, B2B när motståndaren spelade dagen innan, lagen med flest/färst matcher färgmarkeras, och en grön ▲ / röd ▼ vid motståndaren i cellen visar motståndarens form enligt ett formindex (se nedan) (förluster efter förlängning/straffar räknas som förluster) – praktiskt för fantasy-streaming (`api/week.js`, `lib/week.js`).
- **Prognoser** – varje matchkort får en prognos (resultat, vinstchans, målvaktsstatus). Första preliminära prognosen läggs kl. 15:00 svensk tid på matchdagen, räknas om var 30:e minut och låses 30 minuter före nedsläpp. Den låsta prognosen ligger kvar under och efter matchen, där utfallet markeras: **SPOT ON!** (exakt resultat inklusive avgörande i ordinarie tid eller förlängning), **PROGNOSIS POSITIVE** (rätt lag vann med det avgörande prognosen sa – ordinarie tid eller förlängning/straffar) eller **PROGNOSIS NEGATIVE** (fel lag vann, eller avgörandet stämde inte – förlängning när prognosen sa ordinarie tid eller tvärtom). Tryck på ett kommande matchkort för detaljer. Skjutknappen "Prognoser" slår av/på alla – av som standard vid första besöket, därefter sparas valet i webbläsaren. Se *Prognosmodellen* nedan.
- **Slutresultat (spoilerskydd)** – avslutade matcher visas utan resultat som standard: ställning, antal mål, förlängning/straffar, senaste mål, prognosens utfall och matchens mål i målkolumnen döljs. Varje avslutat matchkort har en egen skjutknapp "Resultat", och huvudknappen "Visa alla slutresultat" bredvid Prognoser visar alla (och slår på kortens knappar). Pågående matcher visar ställningen som standard men har samma knapp: dold ställning döljer även senaste mål, tom bur-markering, målbanner, notis och målhorn för matchen, och matchen förblir dold när den tar slut. Matcher som tar slut medan sidan är öppen (och inte är dolda) visas direkt. Valen sparas i webbläsaren.
- **Tema** – knappen i toppen växlar mellan Auto (följer enhetens inställning), Ljust och Mörkt. Valet sparas i webbläsaren, och lagloggorna byter till NHL:s variant för ljus respektive mörk bakgrund.
- **Mobil** – tre flikar längst ned: Matcher, Mål (med räknare för nya mål) och Fantasy.

**Vilken dag visas?** Standardvyn visar NHL:s matchdag (amerikansk östkusttid), så nattens matcher hör till samma dag även när de spelas efter midnatt svensk tid. Gårdagens matchdag visas så länge någon av dess matcher pågår; när alla är klara byter vyn till dagens datum enligt östkusttid (tidigast kl. 06 svensk tid). Andra dagar nås med pilarna eller kalendern.

Testa utseendet utan pågående matcher: öppna `/?demo`.

> **Yahoo-delen är dold.** Yahoo kräver sedan juli 2026 att appar godkänns för Fantasy-API:et och godkänner bara utvecklare i USA och Kanada. Inloggningen fungerar, men API:et svarar 403 även för appar skapade före juni. Använd Matchup-vyn (inklistrade trupper) i stället. Den gamla delen kan visas med `/?fantasy`.

## Kom igång lokalt

Kräver Node 18+. Inga npm-beroenden.

```bash
cp .env.example .env.local   # fyll i värdena nedan
npm run dev                  # http://localhost:3000
npm test                     # enhetstester för tolkningen av NHL- och Yahoo-data
```

NHL-delen fungerar direkt utan konfiguration.

## Yahoo-inloggning

1. Gå till <https://developer.yahoo.com/apps/create/> och skapa en app.
   - **Application type:** Web Application
   - **Redirect URI(s):** `https://<din-app>.vercel.app/api/auth/callback`
   - **API Permissions:** Fantasy Sports → Read
2. Kopiera **Client ID** och **Client Secret**.
3. Sätt miljövariablerna (lokalt i `.env.local`, på Vercel under *Settings → Environment Variables*):

| Variabel | Värde |
|---|---|
| `YAHOO_CLIENT_ID` | Client ID från Yahoo |
| `YAHOO_CLIENT_SECRET` | Client Secret från Yahoo |
| `YAHOO_REDIRECT_URI` | Exakt samma redirect-URI som hos Yahoo |
| `SESSION_SECRET` | Slumpsträng, minst 32 tecken: `node -e "console.log(require('crypto').randomBytes(32).toString('hex'))"` |

Yahoo kräver https för redirect-URI, så inloggningen testas enklast på Vercel (eller via en https-tunnel lokalt).

Token lagras krypterat (AES-256-GCM) i en HttpOnly-cookie och förnyas automatiskt. Ingen databas behövs.

## Driftsättning på Vercel

```bash
gh repo create nhl-live-dashboard --private --source=. --push
```

Importera sedan repot på vercel.com (Framework preset: *Other*, inga build-inställningar behövs – `vercel.json` pekar ut `public/` och funktionerna i `api/`), lägg in miljövariablerna och driftsätt.

### Glömd PIN

PIN:en sparas bara som en HMAC med `SESSION_SECRET`, så den går inte att ta fram – men profilen kan få en ny. Inställningarna ligger kvar, spärren efter felförsök tas bort och inloggade enheter förblir inloggade.

```bash
vercel env pull .env.production.local --environment=production
npm run reset-pin -- "Anna Svensson"        # slumpar en sexsiffrig PIN
npm run reset-pin -- anna-svensson 4321     # eller välj själv
npm run reset-pin -- --list                 # alla profiler
```

Är `SESSION_SECRET` markerad som *Sensitive* i Vercel följer den inte med `vercel env pull`; skriv då in värdet i filen själv. Filen ignoreras av git – ta gärna bort den efteråt.

## Struktur

```
api/scores.js          NHL: matcher + mål för en dag (cachas 5 s på Vercels edge)
lib/espn.js            Riktiga klockslag för mål från ESPN
api/onice.js           NHL: spelare på isen och +/- per mål (play-by-play + shiftcharts)
api/radio.js           NHL: lagens radiosändningar (HLS) för en match
api/boxscore.js        NHL: officiell spelarstatistik (+/-, istid, skott) för boxscoren
api/week.js            NHL: veckoschema – matcher per lag denna/nästa vecka
api/predictions.js     Matchprognoser (NHL + ESPN), låses och sparas i Vercel Blob
api/fstats.js          NHL: fantasystatistik per spelare för en dag (Matchup-vyn)
api/league.js          Ligor för Matchup-vyn: lag med PIN, sparade trupper
api/fantasy.js         Yahoo: din matchup i varje NHL-liga
api/auth/*.js          Yahoo OAuth 2.0 (login, callback, logout)
lib/nhl.js             Hämtning och tolkning av NHL-data, situationCode -> PP/SH/EV
lib/yahoo.js           Yahoo OAuth + tolkning av Yahoos JSON
lib/session.js         Krypterad session-cookie
public/                Frontend (HTML/CSS/JS utan ramverk)
dev-server.js          Lokal server som kör api/ som Vercel gör
```

## Hur spelsituationen räknas ut

NHL anger en `situationCode` med fyra siffror: bortamålvakt, bortautespelare, hemmautespelare, hemmamålvakt. `1451` betyder alltså att bortalaget har fyra utespelare mot hemmalagets fem, dvs. hemmalaget spelar powerplay. När en målvakt är uttagen (`0`) räknas den extra utespelaren inte som numerärt överläge, så `0651` visas som *Tom bur* och inte som powerplay.

## Android-appen

`app/` är ett Capacitor-skal (paket `se.gizmo.rinkside`) med riktiga push-notiser.

- **Webbdelen laddas från Vercel** (`https://nhl-live-dashboard.vercel.app/?app=android`), så ändringar i `public/` når appen direkt utan ny APK. Utan nät visas `app/www/offline.html`. I appen får `<body>` klassen `native` och `public/native.js` lägger till klockan i toppen (notisinställningar). I en vanlig webbläsare gör filen ingenting.
- **Notiskanaler** (`Channels.java`): *Mina spelare* (hög prioritet, målhorn, stark vibration, orange), *Motståndarens spelare* (eget ljud, ljusblå) och *Övriga mål och resultat* (utan ljud). Ljuden renderas med `node scripts/make-sounds.mjs` (samma recept som målhornet i webben).
- **Inställningar** (klockan): på/av för mina spelare, motståndaren, övriga mål, periodslut och slutresultat; alla matcher eller valda lag och dagens matcher; tysta timmar (med "släpp igenom mina spelare"). De sparas i `rs.push` (följer med profilen) och i telefonen, där `PushService.java` avgör vad som visas – även när appen är stängd. Samma mål som kommer både allmänt och personligt visas en gång (den personliga ersätter den allmänna).
- **Fold-skärmen:** smal yttre skärm har flikarna som på mobilen; uppfälld (600–900 px) visar matcher och mål i två kolumner.
- **Automatiska uppdateringar:** som i Gizmo/Streamr frågar appen GitHub om senaste release (`app-b<versionCode>`, högst var 3:e timme). Har Rinkside själv installerat versionen som körs (Android 12+) laddas den nya ned i bakgrunden och installeras tyst när appen lämnas. Första gången (t.ex. efter installation via adb) frågar appen i stället och Android vill att *Installera okända appar* tillåts för Rinkside. Under klockan → *Sök efter uppdatering* söker direkt. versionCode = antal commits.

```bash
cd app && npm install
RINKSIDE_DEV_URL=http://<macens-ip>:3000 npx cap sync android   # debug mot lokala dev-servern (npm run dev)
cd android && ./gradlew assembleDebug                               # app/build/outputs/apk/debug/app-debug.apk
zsh scripts/release-android.sh "vad som är nytt"                    # signerad release + GitHub-release
```

Release signeras med samma nyckel som GizmoWeather (`~/.android/gizmoweather-release.jks`, kopia av inställningarna i `app/android/keystore.properties`; ingår inte i repot). Samma utvecklarnyckel gör att Google Play Protect känner igen appen och släpper igenom uppdateringarna. Utan nyckeln går appen inte att uppdatera – spara en kopia. `google-services.json` (Firebase-projektet `rinkside-62521`, bara FCM) ligger i `app/android/app/`.

## Notisservern (Cloudflare Worker)

`worker/` – gratisplanen, cron varje minut och D1 (`rinkside-push`) för läget.

- Läser `/v1/score/now`, jämför med förra läget och skickar **mål, periodslut och slutresultat** som FCM-datameddelanden till ämnet `goals`. Hoppar ut direkt när inga matcher pågår (1 anrop + 1 D1-läsning per minut).
- **Personligt:** vid mål hämtas play-by-play (för målvakten, `goalieInNetId`) och spelarna matchas mot varje enhets trupper (lag + initial + efternamn, `public/marks.js`). Min spelare gör mål/assist eller min målvakt släpper in → `mine`; motståndarens → `opp`.
- **Trupper** hämtas från `/api/league?yahoo=<liga>&team=<id>` (och motståndaren via veckans matchup), högst var 10:e minut, och cachas i D1.
- FCM HTTP v1 med OAuth-token från tjänstekontot (RS256 i WebCrypto), cachad i D1 i cirka 55 minuter. Varje körning håller sig under 45 anrop.
- `POST /register {token, profile, leagues, settings}` sparar enheten, `POST /test {token}` skickar en testnotis, `GET /` visar status.

```bash
cd worker
wrangler d1 execute rinkside-push --remote --file=schema.sql
wrangler secret put FCM_SERVICE_ACCOUNT     # hela JSON-nyckeln för Firebase-tjänstekontot
wrangler deploy
```

## Formindex (veckoschemat)

Bygger på de lagmått som definieras i [jordanpolischuk/nhl_trend_tracker](https://github.com/jordanpolischuk/nhl_trend_tracker) (`fact_team_day`: vinstrad samt vinster och mål för/emot över de senaste 10 matcherna). Repot innehåller ännu ingen färdig formel, så vägningen är vår egen (`lib/week.js`, `computeForm`):

```
index = 100 · (0,40·P + 0,35·M + 0,25·R)      −100 … +100
P = (poängprocent − 0,5) · 2                  poängprocent = (2·V + Fö) / (2·matcher), senaste 10
M = clamp(målskillnad per match, ±2) / 2      straffmål räknas inte
R = clamp(win_streak, ±5) / 5                 + raka vinster, − raka förluster (även efter förl./straffar)
```

▲ vid index ≥ +35, ▼ vid ≤ −35, minst 5 spelade matcher. Underlaget är NHL:s schema för de senaste 28 dagarna. xG ingår inte eftersom NHL inte publicerar det per match i de öppna API:erna.

## Prognosmodellen

`lib/predict.js` (modell), `lib/predict-data.js` (datainsamling), `api/predictions.js` (schemaläggning och lagring).

1. **Grund:** förväntade mål per lag enligt Poisson – anfall och försvar relativt ligasnittet (NHL-tabellen, regression mot snittet tidigt på säsongen) och hemmafördel (+4 %).
2. **Form:** formindexet från veckoschemat (±8 % egna mål, ±5 % motståndarens).
3. **Inbördes möten:** de 5 senaste mötena denna och förra säsongen (NHL), ±2 % per mål i snittmålskillnad.
4. **Skador:** ESPN:s skadelista viktad med spelarnas poäng per match (NHL). Spelare vars förväntade återkomst är matchdagen räknas som tillbaka och ger ett lyft.
5. **Startmålvakter:** ESPN:s *Confirmed/Expected*; startmålvaktens räddningsprocent mot lagets snitt justerar motståndarens förväntade mål (max ±10 %, målvakter med få matcher dras mot ligasnittet).
6. **Back-to-back:** lag som spelade dagen innan −4 % egna mål, +3 % insläppta.

Vinstchans = sannolikheten att vinna i ordinarie tid + andelen av oavgjort som avgörs i förlängning/straffar efter relativ styrka. Det visade resultatet är ett typiskt resultat, inte det enskilt mest sannolika (som nästan alltid blir 3–2): favoriten vinner, målskillnaden följer vinstchansen (under 53 % → vinst i förlängning, från 57 % → två mål, från 66 % → tre mål) och det totala antalet mål följer summan av lagens förväntade mål.

**Schema och lagring:** kl. 15:00 svensk tid på matchdagen (NHL:s datum) räknas den första prognosen; därefter ny beräkning när den är äldre än 30 minuter, fram till 30 minuter före nedsläpp då den låses. Prognoser sparas i Vercel Blob (`predictions/YYYY-MM-DD.json`) så att den låsta prognosen kan visas och jämföras med resultatet. Matcher utan sparad prognos får ingen i efterhand. `.github/workflows/predictions.yml` anropar API:et var 30:e minut så att det sker även när ingen har sidan öppen.

## Om måltiderna

NHL:s API anger bara tiden i perioden, inte klockslaget. Klockslagen hämtas därför från ESPN:s öppna API (`wallclock` per händelse) och paras ihop med NHL:s mål per period, med kontroll av målgörarens namn. Finns ingen säker matchning används i stället tiden då sidan såg målet dyka upp, eller en uppskattning utifrån matchstart (visas med `~`).

Data från NHL:s inofficiella publika API och Yahoo Fantasy Sports API. Inte associerat med NHL eller Yahoo.
