\set ON_ERROR_STOP on
BEGIN;
DO $$ BEGIN
  IF current_database() <> 'diagramio_http_bench' THEN
    RAISE EXCEPTION 'Only run in diagramio_http_bench';
  END IF;
  IF EXISTS (SELECT 1 FROM diagrams) THEN
    RAISE EXCEPTION 'Dataset must start empty; do not seed twice';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM users WHERE id = '11111111-1111-1111-1111-111111111111') THEN
    RAISE EXCEPTION 'Expected V2 sample account';
  END IF;
END $$;

INSERT INTO users (id, username, email, password_hash)
SELECT md5('http-bench-user-' || n)::uuid,
       'httpbench' || n, 'httpbench' || n || '@example.test', password_hash
FROM generate_series(1, 99) n
CROSS JOIN (SELECT password_hash FROM users
            WHERE id = '11111111-1111-1111-1111-111111111111') sample;

INSERT INTO diagrams
  (id, title, diagram_type, data, version, is_public, owner_id, created_at, updated_at)
SELECT md5('http-bench-diagram-' || n)::uuid,
       CASE WHEN n % 97 = 0 THEN 'needle ' ELSE 'diagram ' END || n,
       CASE WHEN n % 2 = 0 THEN 'UML' ELSE 'ERD' END,
       jsonb_build_object('nodes', jsonb_build_array(jsonb_build_object(
         'id', 'n1', 'label', repeat(md5(n::text), 256))), 'edges', '[]'::jsonb),
       1, n % 10 = 0,
       CASE WHEN n <= 20000 THEN '11111111-1111-1111-1111-111111111111'::uuid
            ELSE md5('http-bench-user-' || (1 + n % 99))::uuid END,
       timestamptz '2026-01-01 00:00:00+00',
       timestamptz '2026-01-01 00:00:00+00' + (n % 10000) * interval '1 second'
FROM generate_series(1, 100000) n;
COMMIT;
ANALYZE diagrams;
SELECT count(*) AS diagrams, count(*) FILTER (WHERE is_public) AS public_diagrams,
       count(*) FILTER (WHERE owner_id = '11111111-1111-1111-1111-111111111111') AS owner_diagrams
FROM diagrams;
