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
    FOREACH budget IN ARRAY ARRAY[1, 1048576, 1048576] LOOP
      SELECT written_location INTO STRICT before_write
        FROM orioledb_undo_buffer_stats() WHERE undo_type = kind;
      SELECT * INTO STRICT result FROM orioledb_force_undo_eviction(kind, budget);
      SELECT written_location INTO STRICT after_write
        FROM orioledb_undo_buffer_stats() WHERE undo_type = kind;
      RAISE NOTICE '% budget %: %', kind, budget, result;
      IF after_write - before_write <> result.freed_bytes
         OR result.freed_bytes NOT BETWEEN 0 AND budget
         OR result.transferred_bytes NOT BETWEEN 0 AND result.freed_bytes THEN
        RAISE EXCEPTION '% reported counts do not match the ring advance or budget', kind;
      END IF;

      IF budget = 1 AND result.freed_bytes <> 1 THEN
        RAISE EXCEPTION '% did not free the requested byte', kind;
      ELSIF budget > 1 AND NOT drained THEN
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
