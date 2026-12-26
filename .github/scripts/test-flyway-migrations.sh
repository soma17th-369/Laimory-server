#!/usr/bin/env bash
# Flyway 최초 편입 및 다중 프로세스 실행 계약. 기존 local DB·volume에는 연결하지 않는다.
# 실행: ./gradlew bootJar 후 bash .github/scripts/test-flyway-migrations.sh (Docker·unzip 필요)
set -euo pipefail
# 함수 호출의 로그 리다이렉션 중 실패해도 진단은 원래 stderr로 보낸다.
exec 3>&2

REPO_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
MIGRATIONS="$REPO_ROOT/src/main/resources/db/migration"
LEGACY="$REPO_ROOT/src/test/resources/db/legacy/pre-flyway-schema.sql"
FLYWAY_IMAGE=flyway/flyway:11.7.2-alpine@sha256:a493a5ef0700f6d1ef4f7b83320f79601071b20749c2eca1d73dd2e352948656
WORK=$(mktemp -d)
TEST_NAME="laimory-flyway-$$-$RANDOM"
TEST_PASSWORD=flyway-local-test-only

cleanup() {
  result=$?
  if [ "$result" -ne 0 ]; then
    # 이 컨테이너에는 합성 fixture만 존재한다.
    for log in "$WORK"/*.log; do
      [ ! -f "$log" ] || tail -n 50 "$log" >&3
    done
  fi
  docker rm -f -v "$TEST_NAME-cli" "$TEST_NAME-first" "$TEST_NAME-second" "$TEST_NAME" >/dev/null 2>&1 || true
  docker network rm "$TEST_NAME" >/dev/null 2>&1 || true
  rm -rf "$WORK"
  exit "$result"
}
trap cleanup EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }
ok() { echo "ok - $1"; }

# 공식 CLI는 MariaDB JDBC를 포함하므로 앱 JAR의 MySQL Connector/J를 그대로 사용한다.
# 인증 옵션을 느슨하게 만들거나 CLI 드라이버 버전을 별도로 관리하지 않는다.
set -- "$REPO_ROOT"/build/libs/*.jar
[ "$#" -eq 1 ] && [ -f "$1" ] || fail 'run ./gradlew bootJar first (expected one executable JAR)'
APP_JAR=$1
MYSQL_DRIVER=$(unzip -Z1 "$APP_JAR" | grep '^BOOT-INF/lib/mysql-connector-j-[^/]*\.jar$')
[ -n "$MYSQL_DRIVER" ] || fail 'MySQL Connector/J missing from app JAR'
unzip -p "$APP_JAR" "$MYSQL_DRIVER" >"$WORK/mysql-connector-j.jar"

mysql() {
  docker exec -i -e MYSQL_PWD="$TEST_PASSWORD" "$TEST_NAME" \
    mysql -uroot --default-character-set=utf8mb4 --batch --skip-column-names "$@"
}

flyway() {
  database=$1
  location=$2
  shift 2
  docker run --rm --name "${FLYWAY_CONTAINER_NAME:-$TEST_NAME-cli}" --network "$TEST_NAME" \
    -e "FLYWAY_URL=jdbc:mysql://mysql:3306/$database?serverTimezone=Asia/Seoul&characterEncoding=UTF-8" \
    -e FLYWAY_USER=root -e FLYWAY_PASSWORD="$TEST_PASSWORD" \
    -v "$location:/flyway/sql:ro" \
    -v "$WORK/mysql-connector-j.jar:/flyway/drivers/mysql-connector-j.jar:ro" "$FLYWAY_IMAGE" \
    -driver=com.mysql.cj.jdbc.Driver -locations=filesystem:/flyway/sql \
    -baselineOnMigrate=false -cleanDisabled=true -outOfOrder=false -validateOnMigrate=true "$@"
}

# 별도 JVM/커넥션 두 개가 같은 DB/history를 사용한다. 양쪽 종료 상태를 모두 확인한다.
start_two_migrations() {
  phase=$1
  shift
  FLYWAY_CONTAINER_NAME="$TEST_NAME-first" flyway "$@" migrate >"$WORK/$phase-first.log" 2>&1 &
  first_pid=$!
  FLYWAY_CONTAINER_NAME="$TEST_NAME-second" flyway "$@" migrate >"$WORK/$phase-second.log" 2>&1 &
  second_pid=$!
}

wait_for_migrations() {
  first_status=0; wait "$first_pid" || first_status=$?
  second_status=0; wait "$second_pid" || second_status=$?
  [ "$first_status" -eq 0 ] && [ "$second_status" -eq 0 ] || fail 'concurrent migration process failed'
}

dump() {
  database=$1
  shift
  docker exec -e MYSQL_PWD="$TEST_PASSWORD" "$TEST_NAME" \
    mysqldump -uroot --default-character-set=utf8mb4 --skip-comments --no-tablespaces \
    --set-gtid-purged=OFF --skip-add-locks --skip-disable-keys --skip-extended-insert \
    --order-by-primary "--ignore-table=$database.flyway_schema_history" "$@" "$database"
}

docker network create "$TEST_NAME" >/dev/null
docker run -d --name "$TEST_NAME" --network "$TEST_NAME" --network-alias mysql \
  -e MYSQL_ROOT_PASSWORD="$TEST_PASSWORD" -e MYSQL_ROOT_HOST=% mysql:8.0 >/dev/null
ready=false
for attempt in $(seq 1 60); do
  # entrypoint의 --skip-networking 임시 서버는 제외하고 실제 TCP 서버를 기다린다.
  if mysql -h 127.0.0.1 --protocol=tcp -e 'SELECT 1' >/dev/null 2>&1; then ready=true; break; fi
  sleep 2
done
[ "$ready" = true ] || fail 'temporary MySQL did not become ready'
mysql -e 'CREATE DATABASE flyway_fresh; CREATE DATABASE flyway_legacy;'

# 최초 편입 회귀 검증은 V1에 고정한다. 이후 버전의 정상 추가가 이 검증을 깨뜨리면 안 된다.
start_two_migrations fresh flyway_fresh "$MIGRATIONS" -target=1
wait_for_migrations
[ "$(mysql flyway_fresh -e 'SELECT COUNT(*) FROM app_config')" = 1 ] || fail 'app_config seed missing or duplicated'
[ "$(mysql flyway_fresh -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME <> 'flyway_schema_history'")" = 17 ] || fail 'business table count changed'
[ "$(mysql flyway_fresh -e "SELECT COUNT(*) FROM flyway_schema_history WHERE version='1' AND type='SQL' AND success=1")" = 1 ] || fail 'V1 not recorded'
ok 'two processes on an empty DB create V1 and app_config exactly once'

dump flyway_fresh --no-create-info >"$WORK/fresh-before.sql"
flyway flyway_fresh "$MIGRATIONS" -target=1 migrate >"$WORK/repeat.log" 2>&1
dump flyway_fresh --no-create-info >"$WORK/fresh-after.sql"
cmp -s "$WORK/fresh-before.sql" "$WORK/fresh-after.sql" || fail 'repeat migrate changed data'
[ "$(mysql flyway_fresh -e 'SELECT COUNT(*) FROM flyway_schema_history')" = 1 ] || fail 'repeat migrate changed history'
ok 'repeat migrate preserves data and history'

# 도입 직전 저장소 SQL은 독립 fixture로 동결한다. 실제 DB의 #432 cutover 이름 네 개만
# 명시적으로 맞춘 사본을 편입한다. 이외 모든 DDL은 원문과 V1이 같아야 한다.
sed \
  -e 's/idx_term_agreements_user_history/idx_term_agreements_v2_432_history/g' \
  -e 's/idx_term_agreements_document/idx_term_agreements_v2_432_document/g' \
  -e 's/fk_term_agreements_document/fk_term_agreements_v2_432_document/g' \
  -e 's/chk_term_documents_version_canonical/chk_term_documents_v2_432_version/g' \
  "$LEGACY" >"$WORK/legacy-adoption.sql"
mysql flyway_legacy <"$WORK/legacy-adoption.sql"
dump flyway_fresh --no-data >"$WORK/fresh-schema.sql"
dump flyway_legacy --no-data >"$WORK/legacy-schema.sql"
diff -u "$WORK/legacy-schema.sql" "$WORK/fresh-schema.sql" || fail 'V1 changed the pre-Flyway schema'
ok 'V1 preserves columns, defaults, collations, indexes, FK and CHECK definitions'

mysql flyway_legacy <<'SQL'
UPDATE app_config SET min_app_version=7, recommend_app_version=9, debug_test_message='기존 설정 보존';
INSERT INTO users (user_id, provider, provider_user_id, nickname, created_at, updated_at)
VALUES (42, 'GOOGLE', 'flyway-test-user', '기존 회원', '2026-01-02 03:04:05.123456', '2026-01-02 03:04:05.123456');
INSERT INTO term_documents (term_type, version, title, content_url, created_at, updated_at)
VALUES ('TERMS_OF_SERVICE', '1.0', '테스트 약관', 'https://example.invalid/terms/1.0', '2026-01-02 03:04:05.123456', '2026-01-02 03:04:05.123456');
INSERT INTO term_agreements (user_id, term_type, version, accepted_at, created_at, updated_at)
VALUES (42, 'TERMS_OF_SERVICE', '1.0', '2026-01-02 03:04:05.123456', '2026-01-02 03:04:05.123456', '2026-01-02 03:04:05.123456');
SQL
dump flyway_legacy --no-create-info >"$WORK/legacy-before.sql"

if flyway flyway_legacy "$MIGRATIONS" -target=1 migrate >"$WORK/no-baseline.log" 2>&1; then
  fail 'non-empty DB was migrated without explicit baseline'
fi
grep -q 'Found non-empty schema' "$WORK/no-baseline.log" || fail 'migrate failed for an unrelated reason'
[ "$(mysql flyway_legacy -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='flyway_schema_history'")" = 0 ] || fail 'history created without baseline'
ok 'non-empty DB requires explicit baseline'

flyway flyway_legacy "$MIGRATIONS" -baselineVersion=1 baseline >"$WORK/baseline.log" 2>&1
flyway flyway_legacy "$MIGRATIONS" -target=1 migrate >"$WORK/adopt.log" 2>&1
flyway flyway_legacy "$MIGRATIONS" -target=1 validate >"$WORK/validate.log" 2>&1
dump flyway_legacy --no-create-info >"$WORK/legacy-after.sql"
cmp -s "$WORK/legacy-before.sql" "$WORK/legacy-after.sql" || fail 'baseline adoption changed existing data'
[ "$(mysql flyway_legacy -e "SELECT COUNT(*) FROM flyway_schema_history WHERE version='1' AND type='BASELINE' AND success=1")" = 1 ] || fail 'baseline not recorded'
[ "$(mysql flyway_legacy -e "SELECT COUNT(*) FROM flyway_schema_history WHERE type='SQL'")" = 0 ] || fail 'V1 was replayed on the existing DB'
ok 'baseline adoption preserves users, consent history and customized app_config'

mkdir "$WORK/tampered"
cp "$MIGRATIONS/"*.sql "$WORK/tampered/"
printf '\n-- changed after application\n' >>"$WORK/tampered/V1__initial_schema.sql"
if flyway flyway_fresh "$WORK/tampered" -target=1 validate >"$WORK/checksum.log" 2>&1; then
  fail 'modified V1 passed validation'
fi
grep -qi 'checksum mismatch' "$WORK/checksum.log" || fail 'validation failed for an unrelated reason'
ok 'modified applied migration fails checksum validation'

# 운영 migration에 추가하지 않는 임시 V2. 중복 실행하면 CREATE/INSERT가 실패한다.
mkdir "$WORK/concurrent"
cp "$MIGRATIONS/V1__initial_schema.sql" "$WORK/concurrent/"
cat >"$WORK/concurrent/V2__concurrent_probe.sql" <<'SQL'
SELECT GET_LOCK('flyway-migration-test-gate', 120);
CREATE TABLE migration_execution_probe (id INT NOT NULL PRIMARY KEY);
INSERT INTO migration_execution_probe (id) VALUES (1);
SELECT RELEASE_LOCK('flyway-migration-test-gate');
SQL

# 첫 migration을 gate에서 멈춰 두고 둘째 프로세스의 native Flyway 잠금 대기를 관측한다.
# 고정 sleep으로 동시 실행을 추측하지 않는다. gate 소유 연결만 끊어 migration을 진행시킨다.
mysql flyway_fresh -e "SELECT GET_LOCK('flyway-migration-test-gate', 0); SELECT SLEEP(120);" >"$WORK/gate.log" 2>&1 &
gate_pid=$!
for attempt in $(seq 1 30); do
  gate_connection=$(mysql -e "SELECT IS_USED_LOCK('flyway-migration-test-gate')")
  [ "$gate_connection" = NULL ] || break
  sleep 1
done
[ "$gate_connection" != NULL ] || fail 'test gate was not acquired'

start_two_migrations upgrade flyway_fresh "$WORK/concurrent" -target=2
lock_waiters=0
for attempt in $(seq 1 60); do
  lock_waiters=$(mysql -e "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE DB='flyway_fresh' AND INFO LIKE 'SELECT GET_LOCK(%'")
  [ "$lock_waiters" -lt 2 ] || break
  sleep 1
done
[ "$lock_waiters" -ge 2 ] || fail 'two migration processes did not overlap at the database locks'
mysql -e "KILL $gate_connection"
wait "$gate_pid" || true
wait_for_migrations

[ "$(mysql flyway_fresh -e 'SELECT COUNT(*) FROM migration_execution_probe WHERE id=1')" = 1 ] || fail 'V2 result missing or duplicated'
[ "$(mysql flyway_fresh -e "SELECT COUNT(*) FROM flyway_schema_history WHERE version='2' AND type='SQL' AND success=1")" = 1 ] || fail 'V2 history missing or duplicated'
dump flyway_fresh --no-create-info --ignore-table=flyway_fresh.migration_execution_probe >"$WORK/concurrent-after.sql"
cmp -s "$WORK/fresh-before.sql" "$WORK/concurrent-after.sql" || fail 'concurrent migration changed existing data'
ok 'overlapping migrations wait for the native lock and apply V2 exactly once'

# #474: V1의 대표 초안 행을 보존하면서 선점 컬럼/인덱스만 제거한다.
# 위 잠금 시험의 임시 V2와 독립된 DB에서 실제 앱 migration을 검증한다.
mysql -e 'CREATE DATABASE flyway_scheduler_upgrade;'
flyway flyway_scheduler_upgrade "$MIGRATIONS" -target=1 migrate >"$WORK/scheduler-v1.log" 2>&1
mysql flyway_scheduler_upgrade <<'SQL'
INSERT INTO user_subject_links VALUES
  (UNHEX(REPEAT('1',64)), '00000000-0000-4000-8000-000000000001', 1);
INSERT INTO timeline_draft_source_items
  (timeline_draft_source_item_id, task_id, subject_id, item_type, raw_id, payload,
   created_at, updated_at, cleanup_available_at)
VALUES (1, '474-fixture', '00000000-0000-4000-8000-000000000001', 'CALENDAR',
        '00000000-0000-4000-8000-000000000002', JSON_OBJECT('title', 'fixture'),
        '2026-01-01 00:00:00', '2026-01-01 00:00:00', '2026-01-02 00:00:00');
SQL
mysql flyway_scheduler_upgrade -e 'SELECT timeline_draft_source_item_id, task_id, subject_id, item_type, raw_id, payload, created_at, updated_at, modified_by FROM timeline_draft_source_items' >"$WORK/scheduler-before.tsv"
flyway flyway_scheduler_upgrade "$MIGRATIONS" -target=2 migrate >"$WORK/scheduler-v2.log" 2>&1
mysql flyway_scheduler_upgrade -e 'SELECT timeline_draft_source_item_id, task_id, subject_id, item_type, raw_id, payload, created_at, updated_at, modified_by FROM timeline_draft_source_items' >"$WORK/scheduler-after.tsv"
cmp -s "$WORK/scheduler-before.tsv" "$WORK/scheduler-after.tsv" || fail 'V2 changed source data'
[ "$(mysql flyway_scheduler_upgrade -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='timeline_draft_source_items' AND COLUMN_NAME='cleanup_available_at'")" = 0 ] || fail 'cleanup column remains'
[ "$(mysql flyway_scheduler_upgrade -e "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='timeline_draft_source_items' AND INDEX_NAME='idx_draft_source_cleanup'")" = 0 ] || fail 'cleanup index remains'
[ "$(mysql flyway_scheduler_upgrade -e "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='timeline_draft_source_items' AND INDEX_NAME='idx_draft_source_created'")" = 1 ] || fail 'created_at index missing'
flyway flyway_scheduler_upgrade "$MIGRATIONS" -target=2 validate >"$WORK/scheduler-validate.log" 2>&1
ok 'V1 to V2 preserves source data and drops only the draft claim column and index'

# V2→V3(#517): notices 테이블 추가. 기존 행 보존과 신규 테이블의 컬럼·hidden 기본값을 확인한다.
mysql -e 'CREATE DATABASE flyway_notice_upgrade;'
flyway flyway_notice_upgrade "$MIGRATIONS" -target=2 migrate >"$WORK/notice-v2.log" 2>&1
mysql flyway_notice_upgrade -e 'SELECT app_config_id, min_app_version, recommend_app_version FROM app_config' >"$WORK/notice-before.tsv"
flyway flyway_notice_upgrade "$MIGRATIONS" -target=3 migrate >"$WORK/notice-v3.log" 2>&1
mysql flyway_notice_upgrade -e 'SELECT app_config_id, min_app_version, recommend_app_version FROM app_config' >"$WORK/notice-after.tsv"
cmp -s "$WORK/notice-before.tsv" "$WORK/notice-after.tsv" || fail 'V3 changed app_config data'
[ "$(mysql flyway_notice_upgrade -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='notices' AND COLUMN_NAME IN ('notice_id','title','content_url','hidden','created_at','updated_at','modified_by')")" = 7 ] || fail 'notices columns missing'
mysql flyway_notice_upgrade -e "INSERT INTO notices (title, content_url, created_at, updated_at) VALUES ('probe', 'https://example.com/n', NOW(6), NOW(6))"
[ "$(mysql flyway_notice_upgrade -e "SELECT hidden FROM notices WHERE title='probe'")" = 0 ] || fail 'notices.hidden default is not false'
flyway flyway_notice_upgrade "$MIGRATIONS" -target=3 validate >"$WORK/notice-validate.log" 2>&1
ok 'V2 to V3 adds notices with hidden defaulting to false and preserves existing rows'

# V3→V4(#518): inquiries·inquiry_attachments 추가. subject FK RESTRICT와 첨부 FK가 실제로 걸리는지 확인한다.
mysql -e 'CREATE DATABASE flyway_inquiry_upgrade;'
flyway flyway_inquiry_upgrade "$MIGRATIONS" -target=3 migrate >"$WORK/inquiry-v3.log" 2>&1
mysql flyway_inquiry_upgrade -e "INSERT INTO notices (title, content_url, created_at, updated_at) VALUES ('kept', 'https://example.com/n', NOW(6), NOW(6))"
flyway flyway_inquiry_upgrade "$MIGRATIONS" -target=4 migrate >"$WORK/inquiry-v4.log" 2>&1
[ "$(mysql flyway_inquiry_upgrade -e "SELECT COUNT(*) FROM notices WHERE title='kept'")" = 1 ] || fail 'V4 changed notices data'
[ "$(mysql flyway_inquiry_upgrade -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='inquiries' AND COLUMN_NAME IN ('inquiry_id','subject_id','email','body','answered_at','created_at','updated_at','modified_by')")" = 8 ] || fail 'inquiries columns missing'
[ "$(mysql flyway_inquiry_upgrade -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='inquiry_attachments' AND COLUMN_NAME IN ('inquiry_attachment_id','inquiry_id','filename','position')")" = 4 ] || fail 'inquiry_attachments columns missing'
# 존재하지 않는 subject를 가리키는 문의는 FK가 거절해야 한다(탈퇴 fail-closed의 전제).
if mysql flyway_inquiry_upgrade -e "INSERT INTO inquiries (subject_id, email, body, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 'x@example.com', 'b', NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'inquiries.subject_id FK is not enforced'
fi
mysql flyway_inquiry_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ab', 32)), '00000000-0000-4000-8000-000000000001', 1)"
mysql flyway_inquiry_upgrade -e "INSERT INTO inquiries (subject_id, email, body, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 'x@example.com', 'b', NOW(6), NOW(6))"
mysql flyway_inquiry_upgrade -e "INSERT INTO inquiry_attachments (inquiry_id, filename, position) SELECT inquiry_id, 'a.jpg', 0 FROM inquiries"
if mysql flyway_inquiry_upgrade -e "DELETE FROM user_subject_links WHERE subject_id='00000000-0000-4000-8000-000000000001'" >/dev/null 2>&1; then
  fail 'subject mapping delete succeeded while an inquiry still references it'
fi
if mysql flyway_inquiry_upgrade -e "DELETE FROM inquiries" >/dev/null 2>&1; then
  fail 'inquiry delete succeeded while an attachment still references it'
fi
mysql flyway_inquiry_upgrade -e "DELETE FROM inquiry_attachments; DELETE FROM inquiries; DELETE FROM user_subject_links"
flyway flyway_inquiry_upgrade "$MIGRATIONS" -target=4 validate >"$WORK/inquiry-validate.log" 2>&1
ok 'V3 to V4 adds inquiries with enforced subject and attachment FKs and preserves existing rows'

# V4→V5(#530): inquiries.body를 description으로 rename하고 title을 추가한다. 기존 행의 원문 보존과
# title backfill, 기본값 제거(이후 title 누락 INSERT 거절)를 확인한다.
mysql -e 'CREATE DATABASE flyway_inquiry_title_upgrade;'
flyway flyway_inquiry_title_upgrade "$MIGRATIONS" -target=4 migrate >"$WORK/inquiry-title-v4.log" 2>&1
mysql flyway_inquiry_title_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ab', 32)), '00000000-0000-4000-8000-000000000001', 1)"
mysql flyway_inquiry_title_upgrade -e "INSERT INTO inquiries (subject_id, email, body, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 'x@example.com', 'kept body', NOW(6), NOW(6))"
flyway flyway_inquiry_title_upgrade "$MIGRATIONS" -target=5 migrate >"$WORK/inquiry-title-v5.log" 2>&1
[ "$(mysql flyway_inquiry_title_upgrade -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='inquiries' AND COLUMN_NAME='body'")" = 0 ] || fail 'inquiries.body still exists'
[ "$(mysql flyway_inquiry_title_upgrade -e "SELECT description FROM inquiries WHERE email='x@example.com'")" = 'kept body' ] || fail 'V5 did not keep body as description'
[ "$(mysql flyway_inquiry_title_upgrade -e "SELECT title FROM inquiries WHERE email='x@example.com'")" = '(제목 없음)' ] || fail 'V5 did not backfill existing title'
if mysql flyway_inquiry_title_upgrade -e "INSERT INTO inquiries (subject_id, email, description, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 'y@example.com', 'd', NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'inquiry insert without title succeeded'
fi
mysql flyway_inquiry_title_upgrade -e "INSERT INTO inquiries (subject_id, email, title, description, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 'y@example.com', 't', 'd', NOW(6), NOW(6))"
# 첨부 position 제거: 컬럼이 없어지고, 한 문의에 첨부 여러 장이 들어가며(UNIQUE(inquiry_id)로 줄어들지 않음),
# 첨부 FK는 inquiry_id 단독 index 위에서 계속 강제된다.
[ "$(mysql flyway_inquiry_title_upgrade -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='inquiry_attachments' AND COLUMN_NAME='position'")" = 0 ] || fail 'inquiry_attachments.position still exists'
mysql flyway_inquiry_title_upgrade -e "INSERT INTO inquiry_attachments (inquiry_id, filename) SELECT inquiry_id, 'a.jpg' FROM inquiries WHERE email='y@example.com'; INSERT INTO inquiry_attachments (inquiry_id, filename) SELECT inquiry_id, 'b.jpg' FROM inquiries WHERE email='y@example.com'"
[ "$(mysql flyway_inquiry_title_upgrade -e "SELECT COUNT(*) FROM inquiry_attachments")" = 2 ] || fail 'inquiry_attachments no longer accepts multiple attachments per inquiry'
if mysql flyway_inquiry_title_upgrade -e "INSERT INTO inquiry_attachments (inquiry_id, filename) VALUES (999999, 'c.jpg')" >/dev/null 2>&1; then
  fail 'inquiry_attachments.inquiry_id FK is not enforced'
fi
flyway flyway_inquiry_title_upgrade "$MIGRATIONS" -target=5 validate >"$WORK/inquiry-title-validate.log" 2>&1
ok 'V4 to V5 renames inquiry body to description, backfills title, requires it afterwards and drops attachment position'

# V5→V6(#548): subject_credits 추가 + 기존 subject 전원 60 backfill. 감사 컬럼이 KST 벽시계(UTC+9)인지,
# 음수 CHECK와 subject FK RESTRICT가 실제로 걸리는지 확인한다.
mysql -e 'CREATE DATABASE flyway_credit_upgrade;'
flyway flyway_credit_upgrade "$MIGRATIONS" -target=5 migrate >"$WORK/credit-v5.log" 2>&1
mysql flyway_credit_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ab', 32)), '00000000-0000-4000-8000-000000000001', 1), (UNHEX(REPEAT('cd', 32)), '00000000-0000-4000-8000-000000000002', 1)"
flyway flyway_credit_upgrade "$MIGRATIONS" -target=6 migrate >"$WORK/credit-v6.log" 2>&1
[ "$(mysql flyway_credit_upgrade -e "SELECT COUNT(*) FROM subject_credits WHERE remaining = 60")" = 2 ] || fail 'V6 did not grant 60 credits to every existing subject'
[ "$(mysql flyway_credit_upgrade -e "SELECT COUNT(*) FROM subject_credits WHERE TIMESTAMPDIFF(MINUTE, UTC_TIMESTAMP(6), created_at) BETWEEN 535 AND 545 AND updated_at = created_at")" = 2 ] || fail 'V6 backfill audit time is not the KST wall clock'
if mysql flyway_credit_upgrade -e "UPDATE subject_credits SET remaining = -1" >/dev/null 2>&1; then
  fail 'subject_credits.remaining CHECK is not enforced'
fi
if mysql flyway_credit_upgrade -e "INSERT INTO subject_credits (subject_id, remaining, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000009', 60, NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'subject_credits.subject_id FK is not enforced'
fi
if mysql flyway_credit_upgrade -e "DELETE FROM user_subject_links WHERE subject_id='00000000-0000-4000-8000-000000000001'" >/dev/null 2>&1; then
  fail 'subject mapping delete succeeded while a credit row still references it'
fi
flyway flyway_credit_upgrade "$MIGRATIONS" -target=6 validate >"$WORK/credit-validate.log" 2>&1
ok 'V5 to V6 adds subject_credits with 60 credits per existing subject, KST audit time, non-negative CHECK and subject FK'

# V6→V7(#553): notices.popup 추가. 기존 공지 행·노출 상태 보존과 popup 기본값 false를 확인한다.
mysql -e 'CREATE DATABASE flyway_notice_popup_upgrade;'
flyway flyway_notice_popup_upgrade "$MIGRATIONS" -target=6 migrate >"$WORK/notice-popup-v6.log" 2>&1
mysql flyway_notice_popup_upgrade -e "INSERT INTO notices (title, content_url, hidden, created_at, updated_at) VALUES ('kept', 'https://example.com/n', TRUE, NOW(6), NOW(6))"
flyway flyway_notice_popup_upgrade "$MIGRATIONS" -target=7 migrate >"$WORK/notice-popup-v7.log" 2>&1
[ "$(mysql flyway_notice_popup_upgrade -e "SELECT COUNT(*) FROM notices WHERE title='kept' AND hidden = TRUE AND popup = FALSE")" = 1 ] || fail 'V7 did not keep existing notice with popup defaulting to false'
mysql flyway_notice_popup_upgrade -e "INSERT INTO notices (title, content_url, created_at, updated_at) VALUES ('probe', 'https://example.com/n', NOW(6), NOW(6))"
[ "$(mysql flyway_notice_popup_upgrade -e "SELECT popup FROM notices WHERE title='probe'")" = 0 ] || fail 'notices.popup default is not false for inserts without the column'
flyway flyway_notice_popup_upgrade "$MIGRATIONS" -target=7 validate >"$WORK/notice-popup-validate.log" 2>&1
ok 'V6 to V7 adds notices.popup defaulting to false and preserves existing notices'

# V7→V8(#558): credit_costs 추가 + 타임라인 생성 비용 1 seed. 기존 잔액 보존, seed 값·KST 감사 시각,
# 음수 CHECK를 확인한다.
mysql -e 'CREATE DATABASE flyway_credit_cost_upgrade;'
flyway flyway_credit_cost_upgrade "$MIGRATIONS" -target=7 migrate >"$WORK/credit-cost-v7.log" 2>&1
mysql flyway_credit_cost_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ab', 32)), '00000000-0000-4000-8000-000000000001', 1); INSERT INTO subject_credits (subject_id, remaining, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 42, NOW(6), NOW(6))"
flyway flyway_credit_cost_upgrade "$MIGRATIONS" -target=8 migrate >"$WORK/credit-cost-v8.log" 2>&1
[ "$(mysql flyway_credit_cost_upgrade -e "SELECT remaining FROM subject_credits WHERE subject_id='00000000-0000-4000-8000-000000000001'")" = 42 ] || fail 'V8 changed existing credit balances'
[ "$(mysql flyway_credit_cost_upgrade -e "SELECT CONCAT(COUNT(*), ':', MAX(cost)) FROM credit_costs WHERE type='TIMELINE_CREATION'")" = '1:1' ] || fail 'V8 did not seed timeline creation cost 1'
[ "$(mysql flyway_credit_cost_upgrade -e "SELECT COUNT(*) FROM credit_costs")" = 1 ] || fail 'V8 seeded unexpected credit cost rows'
[ "$(mysql flyway_credit_cost_upgrade -e "SELECT COUNT(*) FROM credit_costs WHERE TIMESTAMPDIFF(MINUTE, UTC_TIMESTAMP(6), created_at) BETWEEN 535 AND 545 AND updated_at = created_at")" = 1 ] || fail 'V8 seed audit time is not the KST wall clock'
if mysql flyway_credit_cost_upgrade -e "UPDATE credit_costs SET cost = -1" >/dev/null 2>&1; then
  fail 'credit_costs.cost CHECK is not enforced'
fi
flyway flyway_credit_cost_upgrade "$MIGRATIONS" -target=8 validate >"$WORK/credit-cost-validate.log" 2>&1
ok 'V7 to V8 adds credit_costs with timeline creation cost 1, KST audit time and non-negative CHECK, keeping balances'

# V8→V9(#560): notices.thumbnail_filename 추가 + 썸네일 없는 기존 팝업 지정 해제. 공지 행·노출 상태 보존,
# 기존 행의 썸네일 NULL, 팝업 일괄 해제와 비팝업 행 불변을 확인한다.
mysql -e 'CREATE DATABASE flyway_notice_thumbnail_upgrade;'
flyway flyway_notice_thumbnail_upgrade "$MIGRATIONS" -target=8 migrate >"$WORK/notice-thumbnail-v8.log" 2>&1
mysql flyway_notice_thumbnail_upgrade -e "INSERT INTO notices (title, content_url, hidden, popup, created_at, updated_at) VALUES ('designated', 'https://example.com/a', TRUE, TRUE, NOW(6), NOW(6)), ('plain', 'https://example.com/b', FALSE, FALSE, NOW(6), NOW(6))"
flyway flyway_notice_thumbnail_upgrade "$MIGRATIONS" -target=9 migrate >"$WORK/notice-thumbnail-v9.log" 2>&1
[ "$(mysql flyway_notice_thumbnail_upgrade -e "SELECT COUNT(*) FROM notices WHERE title='designated' AND hidden = TRUE AND popup = FALSE AND thumbnail_filename IS NULL")" = 1 ] || fail 'V9 did not release the thumbnail-less popup while keeping the notice'
[ "$(mysql flyway_notice_thumbnail_upgrade -e "SELECT COUNT(*) FROM notices WHERE title='plain' AND hidden = FALSE AND popup = FALSE AND thumbnail_filename IS NULL")" = 1 ] || fail 'V9 changed a non-popup notice'
flyway flyway_notice_thumbnail_upgrade "$MIGRATIONS" -target=9 validate >"$WORK/notice-thumbnail-validate.log" 2>&1
ok 'V8 to V9 adds nullable notices.thumbnail_filename and releases thumbnail-less popups, keeping notices'

# V9→V10(#565): credit_histories 추가. 기존 잔액 보존·빈 테이블, amount·refund_reason 짝 CHECK, 대상 UNIQUE,
# subject FK가 삽입과 mapping 삭제를 거절하는지 확인한다.
mysql -e 'CREATE DATABASE flyway_credit_history_upgrade;'
flyway flyway_credit_history_upgrade "$MIGRATIONS" -target=9 migrate >"$WORK/credit-history-v9.log" 2>&1
mysql flyway_credit_history_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ab', 32)), '00000000-0000-4000-8000-000000000001', 1); INSERT INTO subject_credits (subject_id, remaining, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 42, NOW(6), NOW(6))"
flyway flyway_credit_history_upgrade "$MIGRATIONS" -target=10 migrate >"$WORK/credit-history-v10.log" 2>&1
[ "$(mysql flyway_credit_history_upgrade -e "SELECT remaining FROM subject_credits WHERE subject_id='00000000-0000-4000-8000-000000000001'")" = 42 ] || fail 'V10 changed existing credit balances'
[ "$(mysql flyway_credit_history_upgrade -e "SELECT COUNT(*) FROM credit_histories")" = 0 ] || fail 'V10 created credit history rows'
CREDIT_HISTORY_COLUMNS="(subject_id, cost_type, reference_id, amount, status, refund_reason, created_at, updated_at)"
mysql flyway_credit_history_upgrade -e "INSERT INTO credit_histories $CREDIT_HISTORY_COLUMNS VALUES ('00000000-0000-4000-8000-000000000001', 'TIMELINE_CREATION', 'task-1', 1, 'CHARGED', NULL, NOW(6), NOW(6))"
if mysql flyway_credit_history_upgrade -e "INSERT INTO credit_histories $CREDIT_HISTORY_COLUMNS VALUES ('00000000-0000-4000-8000-000000000001', 'TIMELINE_CREATION', 'task-1', 1, 'CHARGED', NULL, NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'credit_histories (cost_type, reference_id) UNIQUE is not enforced'
fi
if mysql flyway_credit_history_upgrade -e "INSERT INTO credit_histories $CREDIT_HISTORY_COLUMNS VALUES ('00000000-0000-4000-8000-000000000001', 'TIMELINE_CREATION', 'task-2', -1, 'CHARGED', NULL, NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'credit_histories.amount CHECK is not enforced'
fi
if mysql flyway_credit_history_upgrade -e "INSERT INTO credit_histories $CREDIT_HISTORY_COLUMNS VALUES ('00000000-0000-4000-8000-000000000001', 'TIMELINE_CREATION', 'task-3', 1, 'REFUNDED', NULL, NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'credit_histories REFUNDED without refund_reason was accepted'
fi
if mysql flyway_credit_history_upgrade -e "INSERT INTO credit_histories $CREDIT_HISTORY_COLUMNS VALUES ('00000000-0000-4000-8000-000000000001', 'TIMELINE_CREATION', 'task-4', 1, 'CONSUMED', 'TIMEOUT', NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'credit_histories refund_reason on a non-REFUNDED row was accepted'
fi
if mysql flyway_credit_history_upgrade -e "INSERT INTO credit_histories $CREDIT_HISTORY_COLUMNS VALUES ('00000000-0000-4000-8000-000000000009', 'TIMELINE_CREATION', 'task-5', 1, 'CHARGED', NULL, NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'credit_histories.subject_id FK is not enforced'
fi
mysql flyway_credit_history_upgrade -e "DELETE FROM subject_credits"
if mysql flyway_credit_history_upgrade -e "DELETE FROM user_subject_links WHERE subject_id='00000000-0000-4000-8000-000000000001'" >/dev/null 2>&1; then
  fail 'subject mapping delete succeeded while a credit history row still references it'
fi
flyway flyway_credit_history_upgrade "$MIGRATIONS" -target=10 validate >"$WORK/credit-history-validate.log" 2>&1
ok 'V9 to V10 adds empty credit_histories with UNIQUE target, amount and refund_reason CHECKs and subject FK, keeping balances'

# V10→V11(#568): daily_records·timeline_events.deleted_at 추가와 같은 날짜 unique를 활성 행에만 거는 교체.
# 기존 행 보존(활성), 옛 unique 제거·새 unique 존재, subject FK 유지, 같은 날짜 삭제 행 여러 개 + 활성 행 중복 거부를 확인한다.
mysql -e 'CREATE DATABASE flyway_soft_delete_upgrade;'
flyway flyway_soft_delete_upgrade "$MIGRATIONS" -target=10 migrate >"$WORK/soft-delete-v10.log" 2>&1
SOFT_DELETE_SUBJECT='00000000-0000-4000-8000-000000000002'
RECORD_COLUMNS="(subject_id, record_date, record_at, record_timezone, status, created_at, updated_at)"
mysql flyway_soft_delete_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('cd', 32)), '$SOFT_DELETE_SUBJECT', 1); INSERT INTO daily_records $RECORD_COLUMNS VALUES ('$SOFT_DELETE_SUBJECT', '2026-01-05', '2026-01-05 10:00:00', 'Asia/Seoul', 'SAVED', NOW(6), NOW(6))"
mysql flyway_soft_delete_upgrade -e "INSERT INTO timeline_events (daily_record_id, start_at, title, created_at, updated_at) SELECT daily_record_id, '2026-01-05 10:00:00', 'kept', NOW(6), NOW(6) FROM daily_records"
flyway flyway_soft_delete_upgrade "$MIGRATIONS" -target=11 migrate >"$WORK/soft-delete-v11.log" 2>&1
[ "$(mysql flyway_soft_delete_upgrade -e "SELECT COUNT(*) FROM daily_records WHERE deleted_at IS NULL AND active_marker = 1")" = 1 ] || fail 'V11 did not keep the existing record active'
[ "$(mysql flyway_soft_delete_upgrade -e "SELECT COUNT(*) FROM timeline_events WHERE title='kept' AND deleted_at IS NULL")" = 1 ] || fail 'V11 did not keep the existing event active'
[ "$(mysql flyway_soft_delete_upgrade -e "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'daily_records' AND INDEX_NAME = 'uq_daily_records_subject_date'")" = 0 ] || fail 'V11 kept the old (subject_id, record_date) UNIQUE'
[ "$(mysql flyway_soft_delete_upgrade -e "SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'daily_records' AND INDEX_NAME = 'uq_daily_records_subject_active_date' AND NON_UNIQUE = 0")" = 'subject_id,record_date,active_marker' ] || fail 'V11 did not add the active-row UNIQUE'
[ "$(mysql flyway_soft_delete_upgrade -e "SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'fk_daily_records_subject'")" = 1 ] || fail 'V11 dropped fk_daily_records_subject'
if mysql flyway_soft_delete_upgrade -e "INSERT INTO daily_records $RECORD_COLUMNS VALUES ('$SOFT_DELETE_SUBJECT', '2026-01-05', '2026-01-05 11:00:00', 'Asia/Seoul', 'DRAFT', NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'a second active record for the same date was accepted'
fi
mysql flyway_soft_delete_upgrade -e "UPDATE daily_records SET deleted_at = '2026-01-06 09:00:00' WHERE subject_id = '$SOFT_DELETE_SUBJECT'; INSERT INTO daily_records $RECORD_COLUMNS VALUES ('$SOFT_DELETE_SUBJECT', '2026-01-05', '2026-01-06 10:00:00', 'Asia/Seoul', 'DRAFT', NOW(6), NOW(6)); UPDATE daily_records SET deleted_at = '2026-01-07 09:00:00' WHERE subject_id = '$SOFT_DELETE_SUBJECT' AND deleted_at IS NULL; INSERT INTO daily_records $RECORD_COLUMNS VALUES ('$SOFT_DELETE_SUBJECT', '2026-01-05', '2026-01-07 10:00:00', 'Asia/Seoul', 'DRAFT', NOW(6), NOW(6))"
[ "$(mysql flyway_soft_delete_upgrade -e "SELECT CONCAT(SUM(deleted_at IS NOT NULL), '/', SUM(deleted_at IS NULL)) FROM daily_records WHERE subject_id = '$SOFT_DELETE_SUBJECT' AND record_date = '2026-01-05'")" = '2/1' ] || fail 'V11 did not allow repeated deletions of the same date beside one active record'
if mysql flyway_soft_delete_upgrade -e "DELETE FROM user_subject_links WHERE subject_id='$SOFT_DELETE_SUBJECT'" >/dev/null 2>&1; then
  fail 'subject mapping delete succeeded while daily records still reference it'
fi
flyway flyway_soft_delete_upgrade "$MIGRATIONS" -target=11 validate >"$WORK/soft-delete-validate.log" 2>&1
ok 'V10 to V11 adds deleted_at and an active-row date UNIQUE, keeping rows active and the subject FK'

# V11→V12(#551): timeline_photo_delete_jobs 제거. 남아 있던 job 행이 있어도 DROP되고(FK도 함께 제거),
# 그 job이 가리키던 timeline_items 행은 보존되어 이후 orphan 스위퍼가 정리할 수 있어야 한다.
mysql -e 'CREATE DATABASE flyway_photo_job_drop_upgrade;'
flyway flyway_photo_job_drop_upgrade "$MIGRATIONS" -target=11 migrate >"$WORK/photo-job-drop-v11.log" 2>&1
mysql flyway_photo_job_drop_upgrade -e "INSERT INTO timeline_items (item_type, raw_id, payload, created_at, updated_at) VALUES ('PHOTO', 'raw-photo-job-drop', JSON_OBJECT('filename', 'a.jpg'), NOW(6), NOW(6)); INSERT INTO timeline_photo_delete_jobs (timeline_item_id, object_key, created_at, updated_at) SELECT timeline_item_id, 'ns/photos/a.jpg', NOW(6), NOW(6) FROM timeline_items WHERE raw_id = 'raw-photo-job-drop'"
flyway flyway_photo_job_drop_upgrade "$MIGRATIONS" -target=12 migrate >"$WORK/photo-job-drop-v12.log" 2>&1
[ "$(mysql flyway_photo_job_drop_upgrade -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'timeline_photo_delete_jobs'")" = 0 ] || fail 'V12 kept timeline_photo_delete_jobs'
[ "$(mysql flyway_photo_job_drop_upgrade -e "SELECT COUNT(*) FROM timeline_items WHERE raw_id = 'raw-photo-job-drop'")" = 1 ] || fail 'V12 removed the timeline item a job referenced'
mysql flyway_photo_job_drop_upgrade -e "DELETE FROM timeline_items WHERE raw_id = 'raw-photo-job-drop'"
[ "$(mysql flyway_photo_job_drop_upgrade -e "SELECT COUNT(*) FROM timeline_items WHERE raw_id = 'raw-photo-job-drop'")" = 0 ] || fail 'timeline item is still blocked after V12'
flyway flyway_photo_job_drop_upgrade "$MIGRATIONS" -target=12 validate >"$WORK/photo-job-drop-validate.log" 2>&1
ok 'V11 to V12 drops timeline_photo_delete_jobs with existing rows, keeping and unblocking the referenced timeline item'

# V12→V13(#514): refresh_tokens.expires_at 인덱스 추가. 상태별 기존 refresh 행 보존과 인덱스 정의(expires_at
# 단일 컬럼, non-unique)를 확인한다.
mysql -e 'CREATE DATABASE flyway_refresh_expiry_index_upgrade;'
flyway flyway_refresh_expiry_index_upgrade "$MIGRATIONS" -target=12 migrate >"$WORK/refresh-expiry-v12.log" 2>&1
mysql flyway_refresh_expiry_index_upgrade -e "INSERT INTO refresh_tokens (user_id, token_hash, status, parent_id, expires_at, created_at, updated_at) VALUES (1, REPEAT('a', 64), 'ACTIVE', NULL, '2026-01-01 00:00:00', NOW(6), NOW(6)), (1, REPEAT('b', 64), 'ROTATED', NULL, '2026-01-02 00:00:00', NOW(6), NOW(6)), (1, REPEAT('c', 64), 'REVOKED', NULL, '2026-01-03 00:00:00', NOW(6), NOW(6))"
mysql flyway_refresh_expiry_index_upgrade -e 'SELECT refresh_token_id, user_id, token_hash, status, expires_at FROM refresh_tokens ORDER BY refresh_token_id' >"$WORK/refresh-expiry-before.tsv"
flyway flyway_refresh_expiry_index_upgrade "$MIGRATIONS" -target=13 migrate >"$WORK/refresh-expiry-v13.log" 2>&1
mysql flyway_refresh_expiry_index_upgrade -e 'SELECT refresh_token_id, user_id, token_hash, status, expires_at FROM refresh_tokens ORDER BY refresh_token_id' >"$WORK/refresh-expiry-after.tsv"
cmp -s "$WORK/refresh-expiry-before.tsv" "$WORK/refresh-expiry-after.tsv" || fail 'V13 changed existing refresh_tokens rows'
[ "$(mysql flyway_refresh_expiry_index_upgrade -e "SELECT CONCAT(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX), ':', MAX(NON_UNIQUE)) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'refresh_tokens' AND INDEX_NAME = 'idx_refresh_tokens_expires_at'")" = 'expires_at:1' ] || fail 'V13 expires_at index missing or not a single-column non-unique index'
flyway flyway_refresh_expiry_index_upgrade "$MIGRATIONS" -target=13 validate >"$WORK/refresh-expiry-validate.log" 2>&1
ok 'V12 to V13 adds a non-unique expires_at index on refresh_tokens, keeping existing rows'

# V13→V14(#612): timeline_events 좌표 2컬럼(nullable) 추가 + timeline_event_place_candidates 생성. 기존 Event 보존·
# 좌표 NULL, 후보의 Event FK 강제와 Event 삭제 시 CASCADE, 묶음 조회 index를 확인한다.
mysql -e 'CREATE DATABASE flyway_place_candidates_upgrade;'
flyway flyway_place_candidates_upgrade "$MIGRATIONS" -target=13 migrate >"$WORK/place-candidates-v13.log" 2>&1
PLACE_SUBJECT='00000000-0000-4000-8000-000000000003'
mysql flyway_place_candidates_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ef', 32)), '$PLACE_SUBJECT', 1); INSERT INTO daily_records (subject_id, record_date, record_at, record_timezone, status, created_at, updated_at) VALUES ('$PLACE_SUBJECT', '2026-01-05', '2026-01-05 10:00:00', 'Asia/Seoul', 'SAVED', NOW(6), NOW(6))"
mysql flyway_place_candidates_upgrade -e "INSERT INTO timeline_events (daily_record_id, start_at, title, place, created_at, updated_at) SELECT daily_record_id, '2026-01-05 12:00:00', 'kept', '성수 카페', NOW(6), NOW(6) FROM daily_records"
mysql flyway_place_candidates_upgrade -e 'SELECT timeline_event_id, daily_record_id, start_at, title, place, deleted_at FROM timeline_events ORDER BY timeline_event_id' >"$WORK/place-candidates-before.tsv"
flyway flyway_place_candidates_upgrade "$MIGRATIONS" -target=14 migrate >"$WORK/place-candidates-v14.log" 2>&1
mysql flyway_place_candidates_upgrade -e 'SELECT timeline_event_id, daily_record_id, start_at, title, place, deleted_at FROM timeline_events ORDER BY timeline_event_id' >"$WORK/place-candidates-after.tsv"
cmp -s "$WORK/place-candidates-before.tsv" "$WORK/place-candidates-after.tsv" || fail 'V14 changed existing timeline_events rows'
[ "$(mysql flyway_place_candidates_upgrade -e "SELECT COUNT(*) FROM timeline_events WHERE latitude IS NULL AND longitude IS NULL")" = 1 ] || fail 'V14 did not leave existing event coordinates NULL'
[ "$(mysql flyway_place_candidates_upgrade -e "SELECT GROUP_CONCAT(CONCAT(COLUMN_NAME, ':', DATA_TYPE, ':', IS_NULLABLE) ORDER BY COLUMN_NAME) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'timeline_events' AND COLUMN_NAME IN ('latitude', 'longitude')")" = 'latitude:double:YES,longitude:double:YES' ] || fail 'V14 coordinate columns are not nullable DOUBLE'
[ "$(mysql flyway_place_candidates_upgrade -e "SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'timeline_event_place_candidates' AND INDEX_NAME = 'idx_timeline_event_place_candidates_event'")" = 'timeline_event_id' ] || fail 'V14 candidate event index missing'
CANDIDATE_COLUMNS="(timeline_event_id, name, created_at, updated_at)"
if mysql flyway_place_candidates_upgrade -e "INSERT INTO timeline_event_place_candidates $CANDIDATE_COLUMNS VALUES (999999, 'x', NOW(6), NOW(6))" >/dev/null 2>&1; then
  fail 'timeline_event_place_candidates.timeline_event_id FK is not enforced'
fi
mysql flyway_place_candidates_upgrade -e "INSERT INTO timeline_event_place_candidates $CANDIDATE_COLUMNS SELECT timeline_event_id, '성수 카페', NOW(6), NOW(6) FROM timeline_events; INSERT INTO timeline_event_place_candidates $CANDIDATE_COLUMNS SELECT timeline_event_id, '△△공원', NOW(6), NOW(6) FROM timeline_events"
[ "$(mysql flyway_place_candidates_upgrade -e "SELECT GROUP_CONCAT(name ORDER BY timeline_event_place_candidate_id SEPARATOR '|') FROM timeline_event_place_candidates")" = '성수 카페|△△공원' ] || fail 'V14 candidates do not keep insertion order by id'
mysql flyway_place_candidates_upgrade -e "DELETE FROM daily_records WHERE subject_id = '$PLACE_SUBJECT'"
[ "$(mysql flyway_place_candidates_upgrade -e "SELECT COUNT(*) FROM timeline_event_place_candidates")" = 0 ] || fail 'deleting the record did not cascade to place candidates'
flyway flyway_place_candidates_upgrade "$MIGRATIONS" -target=14 validate >"$WORK/place-candidates-validate.log" 2>&1
ok 'V13 to V14 adds nullable event coordinates and place candidates with event FK CASCADE, keeping existing events'

# V14→V15(#620): 장소 후보 좌표 2컬럼(nullable) 추가. 기존 후보 보존·좌표 NULL을 확인한다.
mysql -e 'CREATE DATABASE flyway_candidate_coordinates_upgrade;'
flyway flyway_candidate_coordinates_upgrade "$MIGRATIONS" -target=14 migrate >"$WORK/candidate-coordinates-v14.log" 2>&1
COORD_SUBJECT='00000000-0000-4000-8000-000000000004'
mysql flyway_candidate_coordinates_upgrade -e "INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version) VALUES (UNHEX(REPEAT('ee', 32)), '$COORD_SUBJECT', 1); INSERT INTO daily_records (subject_id, record_date, record_at, record_timezone, status, created_at, updated_at) VALUES ('$COORD_SUBJECT', '2026-01-06', '2026-01-06 10:00:00', 'Asia/Seoul', 'SAVED', NOW(6), NOW(6))"
mysql flyway_candidate_coordinates_upgrade -e "INSERT INTO timeline_events (daily_record_id, start_at, title, place, created_at, updated_at) SELECT daily_record_id, '2026-01-06 12:00:00', 'kept', '성수 카페', NOW(6), NOW(6) FROM daily_records"
mysql flyway_candidate_coordinates_upgrade -e "INSERT INTO timeline_event_place_candidates $CANDIDATE_COLUMNS SELECT timeline_event_id, '성수 카페', NOW(6), NOW(6) FROM timeline_events"
mysql flyway_candidate_coordinates_upgrade -e 'SELECT timeline_event_place_candidate_id, timeline_event_id, name FROM timeline_event_place_candidates ORDER BY timeline_event_place_candidate_id' >"$WORK/candidate-coordinates-before.tsv"
flyway flyway_candidate_coordinates_upgrade "$MIGRATIONS" -target=15 migrate >"$WORK/candidate-coordinates-v15.log" 2>&1
mysql flyway_candidate_coordinates_upgrade -e 'SELECT timeline_event_place_candidate_id, timeline_event_id, name FROM timeline_event_place_candidates ORDER BY timeline_event_place_candidate_id' >"$WORK/candidate-coordinates-after.tsv"
cmp -s "$WORK/candidate-coordinates-before.tsv" "$WORK/candidate-coordinates-after.tsv" || fail 'V15 changed existing place candidate rows'
[ "$(mysql flyway_candidate_coordinates_upgrade -e "SELECT COUNT(*) FROM timeline_event_place_candidates WHERE latitude IS NULL AND longitude IS NULL")" = 1 ] || fail 'V15 did not leave existing candidate coordinates NULL'
[ "$(mysql flyway_candidate_coordinates_upgrade -e "SELECT GROUP_CONCAT(CONCAT(COLUMN_NAME, ':', DATA_TYPE, ':', IS_NULLABLE) ORDER BY COLUMN_NAME) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'timeline_event_place_candidates' AND COLUMN_NAME IN ('latitude', 'longitude')")" = 'latitude:double:YES,longitude:double:YES' ] || fail 'V15 candidate coordinate columns are not nullable DOUBLE'
flyway flyway_candidate_coordinates_upgrade "$MIGRATIONS" -target=15 validate >"$WORK/candidate-coordinates-validate.log" 2>&1
ok 'V14 to V15 adds nullable place candidate coordinates, keeping existing candidates'

# V15→V16(#684): 기존 잔액과 FK를 보존하고 구매 환불에 한해 음수 잔액을 허용한다.
mysql -e 'CREATE DATABASE flyway_play_upgrade;'
flyway flyway_play_upgrade "$MIGRATIONS" -target=15 migrate >"$WORK/play-v15.log" 2>&1
mysql flyway_play_upgrade <<'SQL'
INSERT INTO user_subject_links (user_lookup_key, subject_id, lookup_key_version)
VALUES (UNHEX(REPEAT('aa', 32)), '00000000-0000-4000-8000-000000000684', 1);
INSERT INTO subject_credits (subject_id, remaining, created_at, updated_at)
SELECT subject_id, 17, NOW(6), NOW(6) FROM user_subject_links;
SQL
flyway flyway_play_upgrade "$MIGRATIONS" -target=16 migrate >"$WORK/play-v16.log" 2>&1
[ "$(mysql flyway_play_upgrade -e 'SELECT remaining FROM subject_credits WHERE google_play_account_id IS NULL')" = 17 ] || fail 'V16 changed existing balance or linked account'
[ "$(mysql flyway_play_upgrade -e 'SELECT GROUP_CONCAT(base_credits ORDER BY display_order) FROM credit_products WHERE active = FALSE')" = '1,7,30' ] || fail 'V16 catalog seed mismatch'
if mysql flyway_play_upgrade -e 'DELETE FROM user_subject_links' >"$WORK/play-fk.log" 2>&1; then
  fail 'V16 lost credit owner FK'
fi
mysql flyway_play_upgrade -e 'UPDATE subject_credits SET remaining = remaining - 30'
[ "$(mysql flyway_play_upgrade -e 'SELECT remaining FROM subject_credits')" = -13 ] || fail 'V16 failed to allow refund debt'
flyway flyway_play_upgrade "$MIGRATIONS" -target=16 validate >"$WORK/play-validate.log" 2>&1
ok 'V15 to V16 keeps balances and FK, adds dormant catalog and supports refund debt'

# V16→V17(#685): 기존 결제 UUID·음수 잔액은 유지하고 기존 행은 발급 가능 상태로 시작한다.
mysql flyway_play_upgrade -e "UPDATE subject_credits SET google_play_account_id = '00000000-0000-4000-8000-000000000685'"
flyway flyway_play_upgrade "$MIGRATIONS" -target=17 migrate >"$WORK/play-v17.log" 2>&1
[ "$(mysql flyway_play_upgrade -e "SELECT remaining FROM subject_credits WHERE google_play_account_id = '00000000-0000-4000-8000-000000000685' AND google_play_account_closed = FALSE")" = -13 ] || fail 'V17 changed Play account or balance'
flyway flyway_play_upgrade "$MIGRATIONS" -target=17 validate >"$WORK/play-v17-validate.log" 2>&1
ok 'V16 to V17 keeps existing Play accounts open and preserves refund debt'
