-- AR Battle — PostgreSQL schema (PLANNED persistence layer)
--
-- STATUS: the server currently keeps all match state in memory (see src/state.rs).
-- This schema is the target for the next iteration: durable match history, leaderboards
-- and reconnection tokens. Wiring it up means adding `sqlx` (with the `postgres`,
-- `runtime-tokio` and `uuid` features) and a small repository module; the trait-shaped
-- accessors you would add are documented in docs/INCOMPLETE.md.
--
-- Apply with:  psql "$DATABASE_URL" -f schema.sql

BEGIN;

-- ---------------------------------------------------------------- enums
DO $$ BEGIN
    CREATE TYPE match_phase AS ENUM ('lobby', 'countdown', 'playing', 'ended');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;

DO $$ BEGIN
    CREATE TYPE match_end_reason AS ENUM ('health_zero', 'time_up', 'opponent_left', 'forfeit');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;

-- ---------------------------------------------------------------- players
-- Optional persistent profile. The game is playable without accounts; this exists for
-- leaderboards and naming future sessions.
CREATE TABLE IF NOT EXISTS players (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    display_name TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------- rooms
CREATE TABLE IF NOT EXISTS rooms (
    code        TEXT PRIMARY KEY,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ,
    config      JSONB NOT NULL DEFAULT '{}'::jsonb
);

-- ---------------------------------------------------------------- matches
CREATE TABLE IF NOT EXISTS matches (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    room_code    TEXT REFERENCES rooms(code) ON DELETE SET NULL,
    round        INTEGER NOT NULL DEFAULT 1,
    phase        match_phase NOT NULL DEFAULT 'lobby',
    winner_slot  TEXT,                       -- 'P1' / 'P2' / NULL for a draw
    end_reason   match_end_reason,
    config       JSONB NOT NULL DEFAULT '{}'::jsonb,
    started_at   TIMESTAMPTZ,
    ended_at     TIMESTAMPTZ,
    duration_ms  BIGINT
);

CREATE INDEX IF NOT EXISTS idx_matches_room ON matches (room_code);
CREATE INDEX IF NOT EXISTS idx_matches_ended ON matches (ended_at DESC);

-- ---------------------------------------------------------------- match participation
-- One row per participant per match. Health/score are the FINAL values; per-hit events
-- live in match_events for audit and anti-cheat review.
CREATE TABLE IF NOT EXISTS match_players (
    match_id    UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    slot        TEXT NOT NULL,               -- 'P1' / 'P2'
    player_id   UUID REFERENCES players(id) ON DELETE SET NULL,
    display_name TEXT NOT NULL,
    final_health INTEGER NOT NULL DEFAULT 0,
    final_score  INTEGER NOT NULL DEFAULT 0,
    hits_landed  INTEGER NOT NULL DEFAULT 0,
    shots_fired  INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (match_id, slot)
);

-- ---------------------------------------------------------------- hit audit log
-- Append-only record of every server-validated shot. This is what lets you prove a hit
-- was legitimate later, and is the foundation for anti-cheat analysis.
CREATE TABLE IF NOT EXISTS match_events (
    id          BIGINT GENERATED ALWAYS AS IDENTITY,
    match_id    UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    shooter_slot TEXT NOT NULL,
    target_slot  TEXT NOT NULL,
    origin       REAL[] NOT NULL,            -- arena-space ray origin
    direction    REAL[] NOT NULL,            -- arena-space ray direction
    hit          BOOLEAN NOT NULL,
    damage       INTEGER NOT NULL DEFAULT 0,
    rejection_reason TEXT                    -- 'cooldown' | 'miss' | 'out_of_range' | ...
);

CREATE INDEX IF NOT EXISTS idx_match_events_match ON match_events (match_id, occurred_at);

COMMIT;