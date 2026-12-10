-- =========================================================
-- V9: Fuzzy-match job table (fuzzy-match-wasm-job plugin, issue #127)
-- fuzzy_match_pair: two texts that may describe the same entity, from two
--                   sources, and the result of comparing them
--
-- Design notes:
--   - left_text / right_text are the inputs. They are nullable: a pair with a
--     missing text is skipped by the job and keeps NULL results.
--   - distance, similarity, likely_duplicate and matched_at are written by the
--     job. Rerunning the job overwrites them, so a run is idempotent.
--   - distance is the Levenshtein distance in Unicode code points, computed by
--     Rust code compiled to WebAssembly.
--   - similarity = 1 - distance / length of the longer text, from 0 to 1.
-- =========================================================

CREATE TABLE fuzzy_match_pair (
    id               BIGINT        AUTO_INCREMENT PRIMARY KEY,
    left_text        VARCHAR(500)  NULL,
    right_text       VARCHAR(500)  NULL,
    distance         INT           NULL,
    similarity       DECIMAL(5, 4) NULL,
    likely_duplicate BOOLEAN       NULL,
    matched_at       TIMESTAMP     NULL,
    created_at       TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
