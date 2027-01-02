CREATE TABLE members (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL COLLATE NOCASE UNIQUE, pub TEXT NOT NULL UNIQUE, device TEXT NOT NULL UNIQUE, session TEXT UNIQUE, seen INTEGER NOT NULL);
--> statement-breakpoint
CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, src INTEGER NOT NULL, dst INTEGER NOT NULL, type INTEGER NOT NULL, nonce TEXT NOT NULL, body TEXT NOT NULL, ts INTEGER NOT NULL, UNIQUE(src,nonce));
--> statement-breakpoint
CREATE INDEX inbox ON events(dst,id);
--> statement-breakpoint
CREATE INDEX sent ON events(src,id);
--> statement-breakpoint
CREATE INDEX expiry ON events(type,ts);
--> statement-breakpoint
CREATE TABLE packets (src INTEGER NOT NULL, dst INTEGER NOT NULL, cid TEXT NOT NULL, seq INTEGER NOT NULL, body TEXT NOT NULL, ts INTEGER NOT NULL, PRIMARY KEY(src,dst,cid,seq)) WITHOUT ROWID;
--> statement-breakpoint
CREATE INDEX media_expiry ON packets(ts);
--> statement-breakpoint
CREATE TABLE limits (ip TEXT PRIMARY KEY, n INTEGER NOT NULL, until_ms INTEGER NOT NULL);
