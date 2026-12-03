SET statement_timeout = '10s';
UPDATE undo_smoke SET value = 'after' WHERE id = 1;
INSERT INTO undo_smoke SELECT id, repeat('x', 256) FROM generate_series(2, 513) AS id;

DO $$
DECLARE
  kind text;
  before_write numeric;
  after_write numeric;
  result record;
  saw_transfer boolean;
  drained boolean;
BEGIN
  FOREACH kind IN ARRAY ARRAY['row', 'page'] LOOP
    saw_transfer := false;
    drained := false;
    -- Give the bgwriter time to publish its reservation frontier after the writes.
    FOR attempt IN 1..50 LOOP
      SELECT written_location INTO STRICT before_write
        FROM orioledb_undo_buffer_stats() WHERE undo_type = kind;
      SELECT * INTO STRICT result FROM orioledb_force_undo_eviction(kind);
      SELECT written_location INTO STRICT after_write
        FROM orioledb_undo_buffer_stats() WHERE undo_type = kind;
      RAISE NOTICE '%: %', kind, result;
      IF result.status IS NULL OR result.freed_bytes IS NULL OR result.transferred_bytes IS NULL
         OR after_write - before_write IS DISTINCT FROM result.freed_bytes
         OR result.freed_bytes < 0
         OR result.transferred_bytes NOT BETWEEN 0 AND result.freed_bytes THEN
        RAISE EXCEPTION '% reported counts do not match the ring advance', kind;
      END IF;

      IF result.status = 'transferred' THEN
        IF result.transferred_bytes <= 0 OR mod(after_write, 8) <> 0 THEN
          RAISE EXCEPTION '% did not transfer retained undo to an aligned boundary', kind;
        END IF;
        saw_transfer := true;
      ELSIF result.status = 'no_eligible_range' AND saw_transfer THEN
        IF result.freed_bytes <> 0 OR result.transferred_bytes <> 0 THEN
          RAISE EXCEPTION '% reported progress with no eligible range', kind;
        END IF;
        drained := true;
        EXIT;
      ELSE
        PERFORM pg_sleep(0.02);
      END IF;
    END LOOP;
    IF NOT drained THEN
      RAISE EXCEPTION '% did not transfer retained undo and then reach a no-progress outcome', kind;
    END IF;
  END LOOP;
END $$;
