-- =========================================================
-- Dev seed: fuzzy_match_pair rows for the fuzzy-match-wasm-job demo
-- Run AFTER V9__fuzzy_match_tables.sql has been applied
--
-- 12 pairs of customer records from two sources. With the default
-- THRESHOLD=0.85 the expected outcome is:
--   ids  1- 6  likely duplicates (case, accents, spacing, one typo)
--   ids  7-10  different entities (likely_duplicate = FALSE)
--   ids 11-12  a missing text: the job skips them and their results stay NULL
--
-- Idempotent: the WHERE NOT EXISTS guard ensures a re-run is a no-op.
--
-- The texts contain accented letters. SET NAMES makes the client send them
-- as UTF-8 even when its default character set is latin1, as it is for the
-- mysql client inside the MySQL container; otherwise they would be stored
-- double-encoded and the distances would be wrong.
-- =========================================================

SET NAMES utf8mb4;

INSERT INTO fuzzy_match_pair (left_text, right_text)
SELECT * FROM (VALUES
    -- Likely duplicates
    ROW('José Pérez, Av. Reforma 222', 'JOSE PEREZ, AV. REFORMA 222'),
    ROW('María Fernanda López', 'Maria Fernanda Lopez'),
    ROW('Juan Carlos Ramírez', 'Juan Carlos Ramirez'),
    ROW('Calle Insurgentes Sur 1602', 'Calle Insurgentes Sur 1620'),
    ROW('  Ana Sofía Núñez  ', 'ana sofía núñez'),
    ROW('Peña Nieto Distribuciones', 'Pena Nieto Distribuciones'),

    -- Different entities
    ROW('Pedro Gómez', 'María López'),
    ROW('Av. Universidad 3000', 'Calle Madero 15'),
    ROW('Distribuidora del Norte', 'Comercializadora del Sur'),
    ROW('Luis Hernández', 'Luisa Fernández Ortega'),

    -- Missing text: skipped by the job
    ROW(NULL, 'Roberto Sánchez'),
    ROW('Elena Torres', NULL)
) AS seed
WHERE NOT EXISTS (SELECT 1 FROM fuzzy_match_pair);
