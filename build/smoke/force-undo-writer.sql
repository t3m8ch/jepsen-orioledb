SET statement_timeout = '10s';
UPDATE undo_smoke SET value = 'after' WHERE id = 1;
INSERT INTO undo_smoke SELECT id, repeat('x', 256) FROM generate_series(2, 513) AS id;

DO $$
DECLARE
  kind text;
  budget bigint;
  before_write numeric;
  after_write numeric;
  result record;
  drained boolean;
BEGIN
  FOREACH kind IN ARRAY ARRAY['row', 'page'] LOOP
    drained := false;
    FOREACH budget IN ARRAY ARRAY[1, 9, 1048576, 1048576] LOOP
      SELECT written_location INTO STRICT before_write
        FROM orioledb_undo_buffer_stats() WHERE undo_type = kind;
      SELECT * INTO STRICT result FROM orioledb_force_undo_eviction(kind, budget);
      SELECT written_location INTO STRICT after_write
        FROM orioledb_undo_buffer_stats() WHERE undo_type = kind;
      RAISE NOTICE '% budget %: %', kind, budget, result;
      IF result.status IS NULL OR result.freed_bytes IS NULL OR result.transferred_bytes IS NULL
         OR after_write - before_write IS DISTINCT FROM result.freed_bytes
         OR result.freed_bytes NOT BETWEEN 0 AND budget
         OR result.transferred_bytes NOT BETWEEN 0 AND result.freed_bytes THEN
        RAISE EXCEPTION '% reported counts do not match the ring advance or budget', kind;
      END IF;

      IF budget = 1 THEN
        IF result.status <> 'no_eligible_range' OR result.freed_bytes <> 0 THEN
          RAISE EXCEPTION '% advanced on a sub-alignment budget', kind;
        END IF;
      ELSIF budget = 9 THEN
        IF result.freed_bytes <> 8 OR mod(after_write, 8) <> 0 THEN
          RAISE EXCEPTION '% did not round down to an aligned boundary', kind;
        END IF;
      ELSIF NOT drained THEN
        IF result.status <> 'transferred' OR result.transferred_bytes <= 0 THEN
          RAISE EXCEPTION '% did not transfer retained undo', kind;
        END IF;
        drained := true;
      ELSIF drained AND (result.status <> 'no_eligible_range' OR result.freed_bytes <> 0) THEN
        RAISE EXCEPTION '% unexpectedly progressed with no new undo', kind;
      END IF;
    END LOOP;
  END LOOP;
END $$;
