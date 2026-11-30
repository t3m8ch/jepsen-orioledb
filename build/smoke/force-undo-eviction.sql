-- This smoke cluster starts with fresh rings and no workload or checkpoints.
CREATE TABLE undo_smoke (id int PRIMARY KEY, value text) USING orioledb;
INSERT INTO undo_smoke VALUES (1, 'before');

BEGIN ISOLATION LEVEL REPEATABLE READ;
SET LOCAL statement_timeout = '15s';
-- Keep a sequential scan active so concurrent B-tree splits save full page images.
DECLARE held_scan NO SCROLL CURSOR FOR SELECT id, value FROM undo_smoke;
FETCH 1 FROM held_scan;

\! psql -X -v ON_ERROR_STOP=1 -f /work/smoke/force-undo-writer.sql
\if :SHELL_ERROR
  SELECT 1 / 0; -- Make ON_ERROR_STOP fail this build too.
\endif

DO $$
BEGIN
  IF (SELECT value FROM undo_smoke WHERE id = 1) IS DISTINCT FROM 'before'
     OR (SELECT count(*) FROM undo_smoke) <> 1 THEN
    RAISE EXCEPTION 'held snapshot lost its old row or saw new rows';
  END IF;
END $$;
COMMIT;
DO $$
BEGIN
  IF (SELECT value FROM undo_smoke WHERE id = 1) IS DISTINCT FROM 'after'
     OR (SELECT count(*) FROM undo_smoke) <> 513 THEN
    RAISE EXCEPTION 'fresh snapshot did not see committed data';
  END IF;
END $$;
