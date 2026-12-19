-- Enheter som vill ha notiser (en rad per FCM-token)
CREATE TABLE IF NOT EXISTS devices (
  token    TEXT PRIMARY KEY,
  profile  TEXT,
  settings TEXT NOT NULL,          -- JSON: { mine, opp, goals, periods, finals, teams, games, quiet }
  leagues  TEXT NOT NULL,          -- JSON: [{ id, team }]
  version  INTEGER,
  updated  INTEGER NOT NULL
);

-- Cachade trupper per Yahoo-liga och lag: mitt lag och veckans motståndare
CREATE TABLE IF NOT EXISTS rosters (
  league   TEXT NOT NULL,
  team     TEXT NOT NULL,
  name     TEXT,                   -- liganamn
  opp      TEXT,                   -- motståndarlagets id den här veckan
  me       TEXT,                   -- JSON: spelare i mitt lag
  them     TEXT,                   -- JSON: spelare i motståndarlaget
  fetched  INTEGER NOT NULL,
  PRIMARY KEY (league, team)
);

-- Litet nyckel/värde-lager: matchläget mellan körningarna och OAuth-token
CREATE TABLE IF NOT EXISTS kv (
  k   TEXT PRIMARY KEY,
  v   TEXT NOT NULL,
  exp INTEGER
);
