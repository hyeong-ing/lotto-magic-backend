-- 통계 전용 DB에서 Flyway 적용 후 객체 소유자가 실행한다. 로그인 역할은 SQL로 따로 만든다.
BEGIN;
GRANT USAGE ON SCHEMA public TO lotto_stats_app;
GRANT INSERT (event_id), SELECT (event_id, created_at), DELETE ON receipt TO lotto_stats_app;
GRANT INSERT, SELECT (scope, expires_at), DELETE ON seen TO lotto_stats_app;
GRANT SELECT, INSERT, UPDATE (value) ON daily TO lotto_stats_app;

ALTER TABLE receipt ENABLE ROW LEVEL SECURITY;
ALTER TABLE seen ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS receipt_read ON receipt;
DROP POLICY IF EXISTS receipt_add ON receipt;
DROP POLICY IF EXISTS receipt_expired ON receipt;
DROP POLICY IF EXISTS seen_read ON seen;
DROP POLICY IF EXISTS seen_add ON seen;
DROP POLICY IF EXISTS seen_expired ON seen;
CREATE POLICY receipt_read ON receipt FOR SELECT TO lotto_stats_app USING (true);
CREATE POLICY receipt_add ON receipt FOR INSERT TO lotto_stats_app WITH CHECK (true);
CREATE POLICY receipt_expired ON receipt FOR DELETE TO lotto_stats_app
    USING (created_at < now() - interval '48 hours');
CREATE POLICY seen_read ON seen FOR SELECT TO lotto_stats_app USING (true);
CREATE POLICY seen_add ON seen FOR INSERT TO lotto_stats_app WITH CHECK (true);
CREATE POLICY seen_expired ON seen FOR DELETE TO lotto_stats_app USING (expires_at < now());
COMMIT;
