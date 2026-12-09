-- The stored order (qits-3633): `?order=stored` pages the log by created_at, then id, so a durable
-- consumer's watermark follows the order rows became readable in rather than the publisher's
-- occurred_at. A publisher's outbox stores a retried row minutes after rows that happened later, and
-- a watermark on occurred_at had already read past it (2026-12-09, four BuildSuccessful rows lost).
--
-- The same two shapes V1 indexed for occurred_at, for the same two reads: the unfiltered page and
-- `where name in (…) order by created_at`, equality first and range second.
create index idx_event_created_at on event (created_at);
create index idx_event_name_created_at on event (name, created_at);
