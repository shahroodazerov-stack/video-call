CREATE TABLE host_link (id INTEGER PRIMARY KEY, instance TEXT NOT NULL, expires INTEGER NOT NULL);
--> statement-breakpoint
CREATE TABLE host_work (id TEXT PRIMARY KEY, instance TEXT NOT NULL, created INTEGER NOT NULL, data TEXT NOT NULL, verdict INTEGER);
--> statement-breakpoint
CREATE INDEX work_pending ON host_work(instance,verdict,created);
--> statement-breakpoint
CREATE INDEX work_expiry ON host_work(created);
--> statement-breakpoint
ALTER TABLE members ADD COLUMN joined INTEGER NOT NULL DEFAULT 0;
