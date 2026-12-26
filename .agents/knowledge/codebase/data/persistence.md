# Persistence

## Scope

MySQL schema/JPA, Redis key·TTL·namespace와 S3에 걸친 저장 규칙과 schema rollout 제약을 설명한다.

## Read When

entity, repository, table/index/FK, Redis key/value/TTL, photo object 또는 cleanup을 바꿀 때 읽는다.

## Authoritative Sources

- `src/main/resources/db/migration/*.sql`
- `docs/database/flyway-adoption.md`
- `src/main/resources/application*.properties`
- `src/main/java/com/laimory/server/**/entity/*.java`, repositories
- `BaseEntity`, `JpaAuditingConfig`, `RedisGateway`
- timeline task/photo cleanup services and stores
- `docker-compose.yml`, `.github/workflows/deploy-oci.yml`

## Current Implementation

### MySQL

MySQL 8과 JPA/Hibernate를 사용하며 `spring.jpa.hibernate.ddl-auto=validate`다.
Flyway 11.7.2가 모든 환경에서 앱 시작 시 schema를 관리한다. 기존 DataSource를 사용하며
migration 실행·이력 검증에 실패하면 JPA 초기화와 앱 기동도 실패한다.
앱 연결(Flyway 포함)의 격리 수준은 Hikari `transaction-isolation`으로 고정한 **READ COMMITTED**다(#576).
MySQL 서버 기본값(RR)은 바꾸지 않았으므로 DataGrip·수동 SQL·`mysqldump` 세션은 RR이다. 앱과 같은 잠금을
재현하려면 세션 격리 수준을 명시한다. InnoDB RC는 `binlog_format=ROW`(또는 MIXED)가 전제다 — STATEMENT면
모든 DML이 실패한다. dev·prod는 ROW이고 2026-10-14 실측했다. 격리 수준 확인은 `DatasourceIsolationIntegrationTest`가 한다.
약관 index/FK/CHECK는 #432 cutover의 `*_v2_432_*` 이름을 V1에서도 유지한다. baseline을 위한
legacy rollback 테이블 삭제는 하지 않으며, 활성 업무 구조와 보관 테이블을 구분해 대조한다.

이 저장소의 `DATETIME` 컬럼은 **애플리케이션이 바인딩해 쓰는 값 기준으로** `Asia/Seoul` 벽시계
계약(offset 없는 `LocalDateTime`, `Instant` 매핑 금지)이다. 이 계약의 전제로 JVM 기본 timezone을
기동 시 `Asia/Seoul`로 고정한다(#371 — `TimeZoneConfig` `@PostConstruct`가 권위, `main()`은 이중
안전장치, 스케줄러 `Clock` bean도 존 명시).

MySQL 세션 timezone은 여전히 UTC(SYSTEM)다 — URL의 `serverTimezone`은 세션을 바꾸지 않는다
(Connector/J `connectionTimeZone` alias, `forceConnectionTimeZoneToSession` 기본 false). 그래서
**서버가 생성하는 시각은 계약의 알려진 예외로 UTC 벽시계다**: `users`·`refresh_tokens`의 일부
JPQL bulk update가 `updated_at = CURRENT_TIMESTAMP`(서버 평가)를 쓴다. 표시·감사값이라 판정에는
쓰이지 않는다. 초안의 `cleanup_available_at`은 #474 V2에서 제거됐다.
`timeline_events`/`timeline_items` 감사 컬럼의
DEFAULT/ON UPDATE는 앱 경로가 항상 컬럼을 명시해 발동하지 않는 fallback이다(운영 raw SQL에서만 의미).
JDBC URL의 `serverTimezone=Asia/Seoul` 아래에서 `java.sql.Timestamp`를 거치는 바인딩(Hibernate
엔티티·JPQL·native query)은 "JVM 기본 존으로 해석 → 선언 존으로 렌더링"을 타므로, 두 존이 다르면
(JVM=UTC일 때 +9h) 저장 리터럴이 밀리고 읽기가 대칭으로 상쇄해 왕복 테스트로는 드러나지 않는다 —
비대칭은 `JdbcTimeFrameIntegrationTest`가 서버측 `DATE_FORMAT` 리터럴로 감지한다(UTC CI가 회귀를
잡는다). `JdbcTemplate`의 `setObject(LocalDateTime)`와 raw SQL 리터럴은 변환 없이 벽시계 그대로다.

주요 저장 영역:

- `app_config`
- `daily_records → timeline_events ⇄ timeline_items` (`timeline_event_items` junction N:M —
  Item은 record/event FK가 없는 독립 행이고 하루 범위는 junction→Event→DailyRecord로 해석)
- `timeline_events → timeline_event_place_candidates` (#612 — Event 장소 후보, 후보 1개 = 1행)
- `timeline_draft_source_items` (API→AI 입력 staging, `(task_id, raw_id)` UNIQUE — payload는
  v1 privacy 치환 저장본이고 `clientPhotoUri`만 원문 유지, retention 기준은 `created_at`)
- `users`, `refresh_tokens`, `account_erasure_jobs` (#305 — 탈퇴가 접수한 userId-only PENDING 삭제 작업).
  탈퇴 transaction은 `refresh_tokens`·`push_registrations`·`subject_preferences`·
  `daily_notification_preferences` 행을 **지우지 않는다**(#367) — 알림 두 행은 `false`로 UPDATE하고
  나머지는 그대로 둔다. 이 행들의 물리 삭제는 #302 삭제 worker가 소유하므로, 탈퇴 회원의 잔존 행은
  누락이 아니라 설계다. `refresh_tokens`에는 물리 삭제 경로가 하나 더 있다 — 만료 후 1일이 지난 행을
  상태·회원과 무관하게 지우는 일일 정리(#514, `delete ... where expires_at < :cutoff` 한 문장, cutoff는
  발급과 같은 application Clock). 모든 인스턴스가 같은 문장을 실행하고(멱등, 서버별 분배 없음)
  `idx_refresh_tokens_expires_at`(V13)으로 평시 만료 범위만 range 스캔한다. 만료 비율이 높으면 옵티마이저가
  전체 스캔을 고를 수 있어 READ COMMITTED(#576)를 전제로 한다 — REPEATABLE READ에서는 그 DELETE가 훑은 모든
  행을 잠근다.
- `user_subject_links` (인증 사용자↔콘텐츠 subject HMAC 매핑 — raw `user_id` 미저장)
- `user_memories` (subject당 1행 opaque JSON 문서, 행 존재=메모리 있음)
- `push_registrations`
- `subject_preferences → daily_notification_preferences` (#314·#318·#321·#382 — subject 축 설정 버킷이
  담은 예정 알림 마스터·앱 온보딩 완료 여부와 일일 알림의 ON/OFF·occurrence 스케줄 상태)
- `subject_credits` (#548 — subject당 1행 크레딧 잔액 `remaining`, V16부터 Play 환불로 음수 허용, subject FK
  `RESTRICT`, DB default 없음(가입 지급량 30의 권위는 `CreditService` 상수 — V6 backfill은 당시 값 60을 사본으로 넣었다). 행은 가입 transaction과 V6 backfill만
  만든다. draft 요청 시 잔액이 충분할 때만 비용을 차감하고, 실패 시 복원한다. V16의 nullable UNIQUE `google_play_account_id`는
  상점 최초 조회 때 설정하고 탈퇴 시 지운다. V17의 `google_play_account_closed`는 기본값이 false이며
  탈퇴 시 UUID를 지우는 UPDATE에서 true로 바꿔 물리 삭제 전까지 재발급을 막는다. 기존 잔액과 subject FK를 유지한다.)
- `credit_products`는 Play 상품 ID, 기본 구매 옵션, 고정 지급량, 설명, 노출 순서와 판매 여부를 저장한다. 판매 종료 시 삭제하지 않는다.
- `google_play_purchases`는 토큰 지문 UNIQUE, 주문번호, 테스트 여부와 지급·소비·거절·환불 결과를 저장한다.
  결제 금액과 통화는 저장하지 않는다. 미소비 토큰은 AES-GCM 암호문으로 저장하고 소비 또는 환불 확인 후 지운다.
  탈퇴 시 `subject_id`를 NULL로 변경하고 `account_withdrawn_at`을 남긴다. 탈퇴 후 5년 보존 정책이며 자동 파기는 미구현이다.
- `credit_histories` (#565 — 크레딧 사용 1건당 1행 상태 전이 기록. 대상은 `(cost_type, reference_id)` UNIQUE
  (`TIMELINE_CREATION`이면 taskId — timeline 도메인에 종속되지 않음), `amount` = 실제 차감액(환불액의 권위, `CHECK >= 0`),
  `status` `CHARGED`→`CONSUMED`|`REFUNDED` 한 번, `refund_reason`은 `REFUNDED`일 때만(`CHECK` 짝), 전이 시각은
  `created_at`·`updated_at`. subject FK `RESTRICT`·subject index. 범용 원장(지급·조정)이 아니다. 쓰기는 native INSERT와
  JPQL 전이 UPDATE라 감사 컬럼을 앱 Seoul 벽시계로 직접 채운다. 정리 작업은 없고 탈퇴 삭제가 함께 지운다.
  유실 수동 조회는 `status = 'CHARGED' AND created_at < now - (3m + 수 분)`. 1시간 기준 같은 조건의 건수를
  `laimory.credit.history.charged.stale` gauge가 5분마다 다시 세어 경보한다(#582). 결말 난 최근 5건의 AI 실패 수는
  `laimory.credit.history.recent.ai.failed` gauge가 PK 역순 조회로 센다(#617). V10에서 추가)
- `credit_costs` (#558 — 크레딧 소비 기능 종류별 비용. PK `type`은 `CreditCostType` literal(`ascii_bin` — `term_type`
  선례), `cost INT NOT NULL`, `CHECK (cost >= 0)`(0 = 무료). 앱 쓰기 경로는 없고 행 추가·값 변경은 Flyway
  migration만 한다(직접 운영 SQL 금지). 앱은 캐시 없이 매 요청 PK 조회한다. V8에서 추가하며 `TIMELINE_CREATION` = 1 seed)
- `term_documents → term_agreements` (버전별 불변 약관 문서와 회원 동의 이력 — #303)
- `notices` (#517 — 관리자가 등록하는 공지 제목 + 게시 URL(`content_url`, 원문은 게시 page 소유 —
  `term_documents` 선례). owner 없음. `hidden` flag 하나가 노출을 제어하고 hard delete는 없다.
  공개 응답의 `publishedAt`은 `created_at`이다. V3에서 추가. V7(#553)에서 앱 시작 팝업 지정 `popup`
  (기본 false)을 추가했다 — 여러 행이 동시에 true일 수 있고 `hidden`과 독립이라 숨겨도 지정은 남는다.
  V9(#560)에서 썸네일 파일명 `thumbnail_filename VARCHAR(64) NULL`({uuidv7}.{ext}, S3 key `notices/{filename}`·
  CDN URL은 서버 파생)을 추가하고 썸네일 없던 기존 팝업 지정을 모두 해제했다 — 이후 팝업 지정은 썸네일이 있어야 하고
  썸네일은 교체만 있어 `popup=true ⇒ thumbnail_filename IS NOT NULL`이 쓰기 경로로 유지된다.
  initializer의 팝업 목록(id·제목·썸네일 URL)은 공유 Redis 캐시 `notice:popup-notices`를 타며(#491·#560) 그 값을
  바꾸는 관리자 쓰기 `changePopup`·`changeVisibility`·`edit`·`changeThumbnail`이 commit 뒤 evict한다 — 등록만
  `popup=false`로 만들어 evict하지 않는다)
- `inquiries → inquiry_attachments` (#518 — 앱 인증 접수 문의. owner는 콘텐츠 subject(FK `RESTRICT`)이고
  답장 `email`·`title`(최대 100자)·`description`·관리자 `answered_at`을 담는다. 첨부는 filename만
  plain FK 자식 행으로 저장하고 S3 key는 `{sha256(subject)}/inquiries/{filename}`로 파생한다. 답변은
  저장하지 않으며 #302 삭제 worker가 owner 행 단계에서 첨부 → 문의 순으로 지운다. V4에서 추가,
  V5(#530)에서 `body`를 `description`으로 rename하고 `title`을 추가했다 — 기존 행 title은 `(제목 없음)`.
  같은 V5에서 첨부 `position`을 제거했다 — 첨부 순서는 한 transaction의 요청 순서 INSERT에 따른 PK 순서다.
  V5는 구 앱과 호환되지 않는 승인된 예외다(배포 중 구 앱 접수 실패, 구 image rollback 기동 실패).
  앱 "내 문의" 조회(#529)는 `idx_inquiries_subject`로 owner 문의를 `inquiry_id DESC` 최대 50건(`Pageable`) 읽고,
  상세는 `(inquiry_id, subject_id)` 한 조회로 없음·비소유를 구분하지 않는다. 처리 상태는 컬럼 없이 `answered_at`에서 파생한다.
  미처리 건수는 `laimory.inquiry.unanswered` gauge가 5분마다 `answered_at IS NULL` 인덱스 없는 count로 센다(#603))

`db/migration/V1__initial_schema.sql`은 빈 DB에 업무 테이블과 필수 `app_config` 한 행을 만든다.
Compose의 schema init mount는 없으며, 기존 DB는 구조 확인 후 명시적 baseline 1로 편입한다.
baseline은 V1 SQL이나 seed를 재실행하지 않는다. 이미 적용한 SQL은 수정하지 않고 새 버전을 추가한다.
일반 변경은 앱 시작 시 이력을 확인하고 미적용 SQL을 실행한다. 여러 서버는 같은 DB/history와 native
MySQL 잠금으로 중복 실행을 방지한다. CLI는 최초 편입/빈 운영 DB bootstrap/승인된 maintenance에 사용한다.
실제 편입·후속 변경 절차는 [Flyway runbook](../../../../docs/database/flyway-adoption.md)이 소유한다.
prod는 `main` push가 자동 배포를 트리거하므로(`.github/workflows/deploy-oci.yml` — 새 색 기동 시 migration),
최초 편입과 maintenance는 **머지 전에** `DEPLOY_PAUSED`와 진행 중인 배포 없음을 확인한다. 이후 호환 가능한 일반
migration은 기존 자동 배포에서 실행한다. dev·test 환경은 AWS 계정 삭제(2026-11-29)로 없다.
구조/권한 불일치나 SQL 실패는 기동 실패로 이어진다. 첫 host가 실패하면 다음 host는 교체하지 않는다.
테이블 rename은 DB를 공유하는 구 앱을 깨뜨리므로 단계적으로 전환하거나 해당 DB를 사용하는 구 앱을
모두 중단하는 maintenance가 필요하다. `RENAME TABLE`은 자식 FK의 참조 테이블만 자동 승계하고
**제약 이름은 옛 이름 그대로 남기므로**, 신규 DB의 제약 이름과 맞추려면 후속 migration의 `ALTER TABLE ... DROP
FOREIGN KEY ... ADD CONSTRAINT ...` 한 문장을 따로 실행해야 신규 DB와 기존 DB가 같아진다(이 ALTER는
애플리케이션이 제약 이름을 읽지 않으므로 cutover 창 밖에서 실행해도 안전하다).

#314의 두 subject 축 테이블(`subject_preferences`·`daily_notification_preferences`)은 DDL만으로
끝나지 않는다. 가입 transaction이 신규 회원의 기본 행을 만들지만
기존 subject에는 backfill이 필요하고, DDL 선적용~컨테이너 교체 사이에 가입한 회원은 구버전 코드가
설정 행 없이 만든다. 그래서 rollout은 **두 단계 insert-if-absent backfill**이다 — ① 구 컨테이너가 도는
동안 테이블 생성 + 당시 모든 subject의 기본 행 삽입, ② 새 컨테이너 health 확인 뒤 같은 문장을 다시 실행해
공백 구간 가입자를 수렴시킨다. 구 image로 rollback한 뒤 재배포하면 그 구간이 새 공백이므로 두 단계를
다시 수행한다. 각 단계는 subject 수 대비 행 수와 anti-join 누락 0건으로 검증한다. **#318 이후 재실행하는
backfill은 일일 알림 행을 `enabled=TRUE`로 넣어야 한다** — #314 때 쓴 `FALSE` 문장을 그대로 재실행하면 그
구간 사용자만 일괄 발송에서 조용히 빠지고, 쓰기·조회 어느 쪽도 그 행을 고치지 않는다.
설정 조회와 쓰기 모두 행을 만들지 않으며 행이 없으면 던진다 — 기본값으로 가리면 "켜짐"이라 답하면서
아무것도 보내지 않는 상태가 되기 때문이다. worker 스캔도 없는 행을 발견하지 못하므로
backfill이 <b>유일한</b> 복구 권위다. 탈퇴 subject의 `user_subject_links`는 물리 삭제(#302) 전까지 남아
있어 backfill이 그 행까지 다시 만든다 — FID가 없어 발송은 없지만 #302 삭제 대상에 포함해야 한다.

`subject_credits`(#548)도 같은 두 단계다 — ① V6 migration이 테이블 생성과 함께 당시 모든 subject에
`remaining=60`을 `INSERT IGNORE`하고, ② 모든 가입 writer가 새 image로 교체된 뒤 같은 `INSERT IGNORE ... SELECT
FROM user_subject_links`를 운영 SQL로 다시 실행해 공백 구간 가입자를 수렴시킨다. **②는 prod에서만 한다**
(dev·test는 하지 않기로 한 결정 — dev/test 공유 DB에서 구버전 test 앱으로 가입한 회원은 행 없이 남아 조회·draft가
500이다). 크레딧 조회·사전 검사는 행을 만들지 않고 행이 없으면 던진다. V6의 FK `RESTRICT`는 크레딧 삭제를
모르는 구 image의 탈퇴 worker(rolling 중·rollback 중)의 mapping 삭제를 막는다 — job은 보존돼 다음 날
재시도하고, 처리 창 마지막 날이면 기존 만료 경보로 드러난다(수용한 결정). `credit_histories`(V10, #565)는 backfill이
없는 additive CREATE지만 같은 `RESTRICT` 유형이라 기록 행이 있는 subject를 구 image 탈퇴 worker가 처리하면 같은 방식으로
막힌다(수용). V10 이전에 시작한 진행 중 task는 기록이 없어 결과 저장이 차감 없이 끝난다(최초 cutover 수용).

#318(일일 리마인더 기본 ON 전환)은 스키마를 바꾸지 않지만 **기존 행 일괄 갱신**이 필요하다. #314
rollout으로 이미 만들어진 행은 `enabled=false`라 코드 기본값만 바꿔서는 켜지지 않는다. `enabled`만
켜면 안 된다 — 꺼져 있는 동안 worker가 claim하지 않아 과거로 굳은 `next_due_at`은 다음 tick이 지연과
무관하게 발송 대상으로 잡는다(#318 당시 매분 tick에서는 켠 직후 예정에 없던 알림이 갔다). 그래서
`next_due_at`을 같은 문장에서 다음 미래 occurrence로 재장전한다(dev 적용 후 prod 별도):

```sql
SET @kst_now = CONVERT_TZ(NOW(6), '+00:00', '+09:00');
SET @next_due = IF(TIME(@kst_now) < '21:00:00',
                   TIMESTAMP(DATE(@kst_now), '21:00:00'),
                   TIMESTAMP(DATE(@kst_now) + INTERVAL 1 DAY, '21:00:00'));
UPDATE daily_notification_preferences
   SET enabled = TRUE, next_due_at = @next_due, updated_at = @kst_now;
```

DB 호스트 시간대가 UTC이므로 "지금"은 `CONVERT_TZ`로 KST 벽시계를 만들어 쓴다(이 저장소의 `DATETIME`
공통 계약). 검증은 갱신 행 수와 `enabled=TRUE`·`next_due_at`이 전부 미래인지로 한다.

신규 AWS MySQL 서버·DB/사용자 준비는 자동화하지 않는다. 스키마 초기화·기존 DB 편입은 위 Flyway 절차를
따르며, 편입 후 호환 가능한 스키마 변경은 앱 시작 시 미적용 migration으로 실행한다.

JPA auditing이 created/updated time을 채우지만 authenticated auditor가 없어 `modified_by`는 NULL이다.
`daily_records`의 AI 실패 정리 soft delete만 `modified_by='ai_failed'`를 직접 써 사용자 삭제(NULL)와 구분한다(#593).
final 테이블(`timeline_events`/`timeline_items`)의 writer는 API JPA 하나뿐이다 — AI 결과도 서버 결과 저장
transaction이 쓰고, Event PATCH의 Event/memo 수정·수동 PHOTO Item/junction 추가와 수동 Event 생성
(#326/#361 — Event + optional PHOTO Item/junction)도 같은 계층이 각각 한 transaction으로 commit한다.
timestamp DB default(`CURRENT_TIMESTAMP(6)`)는 과거 AI raw INSERT 계약의 잔재로 남아 있으며 무해하다.
`timeline_event_items`는 순수 연결 행이라 감사 컬럼이 없다. junction 행 삭제는 root(Event/Item) hard delete의
FK cascade가 기본이고(Event·record 삭제 API는 soft delete라 junction을 남긴다), Event-Item 연결 해제만 영향 행
수를 반환하는 직접 DELETE로 명시 삭제한다.

`timeline_draft_source_items`의 draft 준비 hot path INSERT는 생성 ID를 같은 transaction에서 사용하지 않으므로
전용 `JdbcTemplate` batch writer가 입력 순서대로 저장한다. Connector/J가 batch를 multi-values INSERT로
재작성하도록 기본/docker JDBC URL 모두 `rewriteBatchedStatements=true`를 사용한다. 이 native writer는 JPA
auditing을 우회하므로 Spring Data auditing과 같은 app `LocalDateTime.now()`를 batch 시작 전에 한 번 캡처해
`created_at`/`updated_at` 파라미터로 바인딩하고 `modified_by`는 NULL로 둔다. task 단위 조회·채택
삭제·cleanup은 기존 JPA repository가 담당한다. 초안 정리는 PK MOD 담당의 만료 행을 한 번 일반 조회하고
S3 성공 또는 S3가 불필요한 행만 최종 transaction에서 삭제한다. 선점 UPDATE나 재시도 시각 컬럼은 없다.

PHOTO 삭제 job 테이블(`timeline_photo_delete_jobs`)과 03:00 worker는 #551에서 제거됐다(V12 `DROP TABLE`) — 사진
S3 삭제는 orphan 스위퍼가 S3 성공을 확인한 뒤 Item을 지우는 방식으로 맡는다(아래 스위퍼 절).

`push_registrations`(#174)는 subject 1:N FCM 등록(FID)이다. `firebase_installation_id`는 전역 UNIQUE로
한 시점 단일 owner를 강제하고, 대소문자 구분 opaque 식별자라 **컬럼 단위** `utf8mb4_bin` collation을
쓴다(테이블 기본은 `_unicode_ci`). `subject_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin`이 FK 없는
owner이고 조회 index를 가진다. 행 존재 = 활성 등록이며 해제·영구 무효는 행 삭제다. 쓰기는 repository의
`INSERT ... ON DUPLICATE KEY UPDATE` native upsert(저장소 첫 native query — 등록·계정 전환 재결합을
한 문장으로 원자화, read-then-insert+unique 예외 복구 금지)와 조건부 delete뿐이라 JPA auditing이
돌지 않고 감사 컬럼(`created_at`/`updated_at`)은 upsert SQL이 직접 채운다(`modified_by` NULL).
entity는 조회·validate용 read model이다. live dev/prod 반영은 앱 배포 전 수동 `CREATE TABLE`이 필요하다.

`user_memories`는 subject별 User Memory 문서다. `subject_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin`이
PK인 subject당 1행이고
`memory`는 `JSON NOT NULL`이며, 행 존재 = 메모리 있음이고 제거는 행 삭제다. entity는
`@JdbcTypeCode(SqlTypes.JSON)`
`JsonNode`(`timeline_items.payload`와 같은 매핑)이고 서버는 문서 구조·스키마를 해석·정규화하지 않지만,
저장 직전 textual leaf를 v1 privacy 치환한다(구조 불변).

`users`의 컬럼이 아니라 별도 테이블인 이유는 문서 크기다 — JPA 엔티티 로드는 항상 전 컬럼을 SELECT하므로
컬럼으로 두면 로그인의 `User` 조회가 매번 blob을 함께 읽는다. 테이블을 나눠 `User`를 읽는 어떤 경로도
문서에 닿지 않게 한다. 두 entity 사이에 JPA 연관 매핑을 두지 않는 것이 이 분리의 전제다(저장소 전체
방침과 동일 — `@OneToOne`은 기본 EAGER이고 역방향은 지연 로딩이 불가능해 분리 효과가 사라진다).
조회는 service가 Java `UUID`를 `UserMemoryRepository.findBySubjectId(subjectId)`로 전달한다.
Hibernate UUID JDBC mapping은 `VARCHAR`로 명시하며 별도 subject wrapper나 converter를 두지 않는다.

쓰기는 repository의 native `INSERT ... ON DUPLICATE KEY UPDATE` upsert와 조건부 delete뿐이라(같은
사용자 동시 저장의 PK 중복을 한 문장으로 원자화 — `push_registrations` 선례) JPA auditing이 돌지 않고
감사 컬럼은 upsert SQL이 직접 채운다(`modified_by` NULL). entity는 조회·validate용 read model이다.
갱신은 문서 전체 교체뿐이고 부분 병합·JSON path 수정은 없다. Java `null`과 JSON `null`은 모두 행
삭제로 수렴한다.

신규 가입은 `NewUserProvisioner`의 같은 transaction에서 `UserMemoryService.createEmpty(subjectId)`로
초기 문서를 만든다(#536). `schemaVersion`은 문자열 `"1.0"`, 문서 `updatedAt`은 JSON null,
`basicProfile`·`lifeContext`·`relationships`·`personality`·`values`·`preferences`·`routines`·
`currentFocus`·`emotionalPatterns`·`memoryStyle`은 빈 문자열, `customAttributes`는 빈 객체다.
DB 감사 시각은 기존 upsert가 채운다. 기존 회원 재로그인이나 기존 문서 교체에는 초기 구조를 보충하지 않는다.

`subject_preferences`·`daily_notification_preferences`(#314·#321)는 푸시 수신 설정을 두 축으로 나눈다.
마스터는 subject PK 한 행(`push_enabled`, 기본 TRUE)이고, 일일 알림 설정도 subject PK 한 행이다.

`subject_preferences`는 알림 전용 테이블이 아니라 **subject 축 설정 버킷**이다 — worker·배치나 앱 시작
경로가 subject만 들고 읽는 값을 한 행에 모은다. "알림이 늘어도 컬럼을 추가하지 않는다"는 규칙은 알림별
값에만 걸리며(그 값은 그 알림의 테이블이 소유), `onboarding_completed`(#382, 기본 FALSE)처럼 알림이 아닌
subject 축 설정은 이 버킷의 원래 용도다. 온보딩 값은 약관 동의 이력에서 계산·동기화하지 않고 완료
command만 단방향으로 `true`로 바꾸며 되돌리는 writer가 없다. 논리 탈퇴는 이 값을 건드리지 않는다 —
접근은 `ACTIVE` 검사가 막고, 재가입은 새 subject의 기본값 `false`를 쓴다(#367로 행이 보존되므로 값을
초기화하면 남의 재가입 없이 옛 subject의 온보딩이 되살아난다). 쓰기는 컬럼 단위 조건 UPDATE라 마스터
ON/OFF와 온보딩 완료가 서로의 값을 덮지 않는다. 두 쓰기 모두 영향 0행은 값이 같아서가 아니라 행이
없다는 뜻이라(Connector/J 기본 matched-rows 계약) 예외로 드러내고 행을 만들지 않는다.

`onboarding_completed` 추가는 additive + `DEFAULT FALSE`라 구 서버와 호환된다 — `ddl-auto=validate`는
매핑되지 않은 여분 컬럼을 문제 삼지 않고, 컬럼을 나열하지 않는 구 native INSERT는 DB default를 받는다.
따라서 이 DDL은 서버 배포 **전에** 적용하고 rollback 시에도 컬럼을 DROP하지 않는다.
**두 번째 일일 알림은 이 테이블에 담을 수 없다** — #321이 값이 하나뿐이던 `notification_type` 판별자를
걷어내면서 PK를 `subject_id` 단독으로 줄였고, 새 알림은 컬럼도 판별자도 아니라 새 테이블이 된다.
발송 시각은 컬럼이 아니라 애플리케이션 상수가 소유한다(`NOTIFICATION_TIME=21:00`, #318 이후 사용자
입력 경로가 없어 행마다 같은 값을 복제할 이유가 없다). 그래서 이 테이블에는 `TIME` 컬럼이 없다.
`next_due_at`(DATETIME(6))은 `Asia/Seoul` 벽시계 계약이고 항상 **현재 이후 첫 occurrence**다 —
하루 1회 캡을 두지 않아 껐다 켠 시점에 고정 시각이 아직 오늘 미래면 같은 날 다시 발송될 수
있다(사용자 행동이므로 허용, 설계 검토 2026-08-19 확정). 행 값의 권위는 애플리케이션이다 —
`enabled` 컬럼 DDL default는 `FALSE`지만 insert가 항상 `enabled`를 명시하며 그 기본값은 코드의
`DEFAULT_ENABLED=true`다(#318 — 전체 사용자 일괄 발송). worker는 `(enabled, next_due_at, subject_id)`
index로 due 행을 `FOR UPDATE SKIP LOCKED` claim하고, 같은 짧은 transaction에서 "현재 시각 이후 첫
occurrence" 전진을 UPDATE 한 문장으로 끝낸 뒤 commit한다(FCM 호출은 transaction 밖). 시각이 서버
고정이라 claim된 행 전부가 같은 전진 값을 가져 문장이 하나로 수렴한다.

설정 쓰기는 행을 만들지 않으며 ON/OFF 쓰기(시각 변경 쓰기는 #318에서 제거)는 `next_due_at`을 다음 미래
occurrence로 재장전한다. 시각이 상수라 그 값을 알아내려고 행을 읽지 않는다 — 쓰기는 UPDATE 한 문장이다.
전진 값은 언제나 Java가 KST로 계산해 파라미터로 넘긴다. 이 계산을 SQL에 맡기면 JDBC가 `LocalDateTime`
파라미터를 connection timezone으로 변환하므로 JVM zone이 결과에 새어 들어간다(UTC 통합 테스트가 실측으로
잡는다). 행 존재는 가입 transaction과 rollout backfill이 보장하며 부재·0행은 조용히 넘기지 않고
던진다(운영 신호 — 복구는 backfill 재실행). 일일 알림 행은 마스터를 `ON DELETE RESTRICT`로 참조해
그 정리를 빠뜨린 삭제가 조용히 통과하지 않는다.

`user_subject_links`(#282)는 인증 사용자와 콘텐츠 subject의 매핑이다. raw `user_id`를 저장하지 않고
`HMAC-SHA-256(secret, "content-subject-lookup:v1" || userId 8-byte BE)` 결과가 `user_lookup_key BINARY(32)`
PK이며, `subject_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin`(CSPRNG UUIDv4 canonical lowercase,
UNIQUE)과 `lookup_key_version SMALLINT`만 갖는다. 감사 컬럼·auto-increment·`BaseEntity` 상속이 의도적으로
없다. lookup key만 `BINARY(32)`/`byte[]`이고 subject는 Java `UUID`를 VARCHAR JDBC type으로 매핑한다.
HMAC key는 배포에서 Secrets
Manager 기동 1회 로드(`app.subject.mode=secretsmanager`), 로컬/테스트는 docker 프로필의 fixture key다
(`fixture` 모드 — provider 선택은 mode property 단일 축이고, fixture-key 기본값은 docker 프로필만
소유해 배포 기본 프로필의 fixture는 무기본값으로 기동 실패하며, mode 미설정도 기동 실패). 접근은 `SubjectMappingService` 한
곳뿐이고(arch test 강제) 일반 경로는 `getRequired()`가 누락을 자동 생성 없이 fail-closed한다. 신규
사용자는 `NewUserProvisioner`가 user insert와 mapping insert를 한 transaction으로 커밋한다(mapping 실패
= user rollback). rotation은 previous key hit 때 PK·version만 native UPDATE로 원자 교체한다(subject 불변).

콘텐츠 owner는 Java `UUID subjectId`다. `daily_records`의 canonical UUID 문자열 `subject_id`는 NOT NULL이며
`uq_daily_records_subject_active_date (subject_id, record_date, active_marker)` UNIQUE·FK RESTRICT를 가진다.
`active_marker`는 V11(#568) VIRTUAL 생성 컬럼(`IF(deleted_at IS NULL, 1, NULL)`)이라 활성 행만 날짜 유일하고,
엔티티는 매핑하지 않는다(값은 MySQL이 계산). 이 unique가 `subject_id` FK의 지원 index와 `(subject_id, record_date)`
조회 prefix를 겸한다.

`daily_records`·`timeline_events`의 `deleted_at DATETIME(6) NULL`(V11)은 soft delete 표시다(NULL = 활성).
writer는 repository의 조건부 bulk UPDATE(`deleted_at IS NULL`)뿐이고 엔티티에 setter가 없다. `daily_records`의 writer는
사용자 삭제(`softDelete`, `modified_by` NULL)와 실패한 draft task의 AI 실패 정리(`softDeleteEmptyDraft` — `status='DRAFT'`·활성
Event 없음 조건, `deleted_at`·`updated_at`을 앱 Clock으로 직접 채우고 `modified_by='ai_failed'`, #593) 둘이다. 조회 repository
메서드는 이름에 `DeletedAtIsNull`을 담아 활성 행만 읽는다. 삭제 행까지 보는 경로는 계정 삭제(#302)의
`findIdsBySubjectIdAfterId`·native join·JPQL bulk delete와 FK cascade뿐이다. `DailyRecord`는 `@DynamicUpdate`다 —
유일한 dirty-checking 쓰기(draft append의 `updateRecordTime`)가 bulk UPDATE로 바뀐 `deleted_at`·`status`·
`emotion_type`을 로드 시점 값으로 되돌리지 않게 한다. 삭제·필드 제거 규칙은 [invariants](../../domain/invariants.md)의
Deletion 절이 소유한다.
`timeline_draft_source_items.subject_id`도 NOT NULL·FK RESTRICT이고,
`push_registrations.subject_id`는 NOT NULL·조회 index를 가지되 기존 soft-owner 방침대로 FK는 없다.
`user_memories`·`subject_preferences`는 subject PK·FK RESTRICT다. subject FK는 `user_subject_links.subject_id`를
`ON DELETE RESTRICT`로 참조한다 — mapping 삭제가 콘텐츠를 암묵 cascade하지 않게 하며, 탈퇴는 콘텐츠
명시 삭제 후 mapping을 마지막에 지우는 계약이다. 이 owner 테이블들에는 raw `user_id` 컬럼이 없고
runtime repository/entity도 subject만 읽고 쓴다.

`daily_records.emotion_type`(`VARCHAR(32) NULL`)의 writer는 JPA bulk UPDATE 둘뿐이다 — save의
`markSaved`(감정과 `status=SAVED`를 함께 최초 확정, `WHERE status='DRAFT'`)와 SAVED 전용 감정 수정
`updateSavedEmotion`(감정만 교체, `WHERE status='SAVED'` — #325). 둘 다 영향 행 수가 판정 기준이고
bulk UPDATE라 JPA auditing을 우회하므로 `updated_at`을 app Clock 파라미터로 직접 채운다(`modified_by`
NULL). 감정 수정은 비트랜잭션 사전 조회 → 조건부 UPDATE 우선(리포지토리 tx 한 문장) → 0행일 때만
재조회 분류 경계를 쓴다(#499) — 영향 행 수가 판정 기준이라 사전 조회를 쓰기 트랜잭션에 묶지 않고,
0행 뒤 분류 조회는 별도 문장으로 최신 커밋 상태를 읽는다. #325·#326은 신규 DDL·backfill 없이 기존
`daily_records`·`timeline_events` 컬럼만 쓴다.

`timeline_events.question`은 `VARCHAR(255) NULL`이다(#252). AI 결과 저장 transaction만 쓰는 컬럼이라
편집 API 경로는 값을 건드리지 않으며, 기존 행은 backfill하지 않고 NULL로 남는다. entity는 length 지정
없는 `String`(Hibernate 기본 255)이다. `place`·`address`(#330)도 같은 계약의 `VARCHAR(255) NULL`이다 —
조회 조건이 아닌 표시 데이터라 index를 두지 않는다. 세 컬럼 모두 V1에 포함되어 있으며, 이후 구조 변경은
후속 migration으로 JPA 검증 전에 반영한다. `address`는 AI 결과 저장 transaction만 쓰고, `place`는 AI 결과 저장이
초기값을 쓰거나 수동 생성이 선택 입력으로 쓴 뒤(#616) 장소 지정 PUT(#612)이 dirty-checking으로 교체한다
(`TimelineEvent`는 `@DynamicUpdate`).

`timeline_events.latitude`·`longitude`(V14, #612)는 `DOUBLE NULL` 2컬럼이다(POINT 아님 — 공간 검색이 없고
nullable이라 SPATIAL INDEX를 걸 수 없다). AI 결과 저장이 초기값을 쓰고, 수동 생성·Event PATCH·장소 지정 PUT이
사용자가 보낸 좌표 쌍으로 쓴다(#616). 항상 함께 NULL이거나 함께 값이다(앱 검증). 기존 행은 NULL이다. 좌표는
PATCH와 장소 지정 PUT이 함께 쓰는 필드 그룹이라, 두 요청이 같은 Event에 겹치고 한쪽의 위도나 경도 하나가 기존
값과 같으면 `@DynamicUpdate`가 그 컬럼을 SET에서 빼 두 요청의 값이 섞일 수 있다 — 막지 않는다.

`timeline_event_place_candidates`(V14, #612)는 `(timeline_event_place_candidate_id PK, timeline_event_id, name
VARCHAR(255) NOT NULL, latitude DOUBLE NULL, longitude DOUBLE NULL, BaseEntity 감사 컬럼)`이다. 좌표 2컬럼(V15, #620)은
그 후보 장소의 위치이며 항상 함께 NULL이거나 함께 값이다(결과 저장 검증). V15 이전 후보 행은 NULL이다. `timeline_event_id`는 `timeline_events` FK `ON DELETE CASCADE`
이고 `idx_timeline_event_place_candidates_event`가 FK·묶음 조회(IN)를 받친다. 우선순위 전용 컬럼은 없다 —
AI 결과 저장 transaction이 받은 순서대로 INSERT하고 조회는 `ORDER BY id`다. 1번 후보에 좌표가 있으면 같은
transaction이 그 좌표를 `timeline_events` 좌표 초기값으로 쓴다(#620). writer는 AI 결과 저장(INSERT)과
Event·DailyRecord soft delete transaction(hard DELETE)뿐이고, 장소 지정은 후보를 건드리지 않는다. 계정 삭제는
`daily_records` → `timeline_events` → 후보 FK CASCADE로 지운다.

`timeline_events.event_type`은 `VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN'`이다(#166). default는 기존 행
backfill과 컬럼을 생략하는 writer의 INSERT 호환용이다. entity는 `@Enumerated(STRING)`
`TimelineEventType`이며, 결과 저장 transaction은 allowlist literal만 INSERT한다(미지원 literal은 결과 저장
400 — 새 literal 활성화 순서는 "Server enum 배포 → AI writer 활성화").

`term_documents`(#303/#432)는 버전별 불변 약관 문서다. 핵심 컬럼은 `term_type`·`version`·`title`·
`content_url` 네 개이고 `(term_type, version)`이 복합 PK다. 원문은 담지 않고(#320) 게시된 버전별 page가
소유하며 이 행은 게시 시점에 확정한 주소만 저장한다. Server는 원문을 서빙·proxy하지 않고
`content_url`을 slug/version으로 역산하지 않는다. URL이 실제로 200인지는 요청·기동 중 확인하지 않고
게시 게이트가 검증한다.

`version`은 `VARCHAR(64) utf8mb4_bin`의 canonical `major.minor` 문자열이다. DB CHECK
`^[1-9][0-9]*[.](0|[1-9][0-9]*)$`와 `version NOT REGEXP '[^0-9.]'`를 함께 적용해
`1`, `01.0`, `1.01`, `1.0.0`과 줄 구분자가 붙은 값을 거절한다. MySQL ICU의 `$`가 마지막 줄 구분자
앞에도 매칭되므로 문자 집합 검사로 Java `TermDocumentId.validateVersion`의 전체 문자열 검증과 일치시킨다.
형식 검증은 키 생성·동의 등록 요청과 DB INSERT/UPDATE 경계가 담당하며, 조회 중에는 반복하지 않는다.
repository는 요청한 종류(최대 6종)의 전체 후보를 엔티티 한 query로 읽고,
`TermDocument.selectCurrent`가 `TermDocument.isNewerThan`의 `BigInteger` major/minor 비교로 종류별 maximum을
고른다(선택의 단일 지점). 공개 조회·동의 검증·initializer는 같은 경로를 공유한다 — `TermCatalogService`가
전 종류 current를 공유 Redis 캐시 `terms:current` 하나로 적재하고(#491), `TermDocumentService`가 요청 순서·
부분집합으로 재구성하며 요약이 필요한 호출자는 `(termType, version)`의 `TermDocumentSummary`로 변환한다.
관리자 등록의 상위 버전 검사와 관리자 이력은 캐시를 거치지 않고 DB를 직접 읽는다. 별도 summary 후보
쿼리와 버전 값 객체는 두지 않는다.
DB `MAX(VARCHAR)`, SQL 문자열 파싱, generated sort key는 쓰지 않는다. 관리자 등록의 새 상위 버전 INSERT는
commit 뒤 캐시 evict로 다음 요청부터 current가 되며 future 예약 효력 시각은 없다.

`term_type`은 enum literal exact-match를 위해 `ascii_bin`이다. 기동 검사(`TermCatalogReadiness`)는
raw projection으로 `term_type`·`content_url`을 한 번 읽어 전체 종류의 seed 누락·미지 literal·잘못된
HTTPS URL 형식을 로그로 알린다. 빈 catalog는 WARN, 잘못된 seed나 조회 실패는 ERROR이며 기동은 계속된다.
단계별 판정·current 후보 조회·상태 저장·별도 metric은 없다. 버전 형식은 enforced DB CHECK와 migration
preflight로 보장하며, 기동 검사에서 재검증하지 않는다.
공개 응답 순서는 반복 query의 `termTypes` 순서가 권위이고, 동의 대상 분류는 enum이나 DB가 아니라
`TermAgreementService`의 대상 5종 상수가 소유한다.

공개 page는 랜딩페이지(Vercel, `www.laimory.app`)가 게시한다(#418). Server는 원문을 서빙하지 않고
`/terms/*` route도 두지 않으므로 약관 열람 트래픽이 WAS에 오지 않는다. 게시 경로가 catalog 조회와 완전히
분리돼 있어 `content_url`을 코드에서 역산하지 않는다. 원문을 바꾸는 개정은 게시본 덮어쓰기가 아니라 새
version page와 새 catalog 행을 함께 추가한다.

관리자 등록(#461)은 **version별 page 게시 → 운영자가 URL 200·내용 확인 → 상위 canonical version
INSERT** 순서다. `TermDocumentRegistrationService`의 상위 버전 검사는 안내용이며,
기존 `TermDocumentRepository.insert`가 transaction 안에서 일반 native INSERT를 실행한다.
non-null `@EmbeddedId`에서 `save`/`merge`를 사용하면 기존 행을 UPDATE할 수 있어 이 경로에서는 금지한다.
MySQL duplicate(1062)는 rollback 후 409 `-3003`으로 변환하고 기존 title·URL·감사 값은 보존한다.
native INSERT는 JPA auditing을 거치지 않으므로 서비스가 캡처한 app 시각 하나를
`created_at`·`updated_at`에 전달하며, 운영자 identity가 없어 `modified_by`는 NULL로 명시한다.
수동 seed가 필요하면 같은 게시 순서를 따르고 감사 컬럼을 KST 벽시계 계약에 맞춰 `CONVERT_TZ`로 넣는다.

```sql
INSERT INTO term_documents
    (term_type, version, title, content_url, created_at, updated_at)
VALUES
    ('TERMS_OF_SERVICE', '1.0', '라이모리 이용약관',
     'https://www.laimory.app/terms/terms-of-service/1.0',
     CONVERT_TZ(NOW(6), @@session.time_zone, '+09:00'),
     CONVERT_TZ(NOW(6), @@session.time_zone, '+09:00'));
```

#432의 live 전환은 인조 PK/FK 제거 때문에 구·신 Server가 동시에 쓸 수 없는 maintenance cutover다.
앱 배포 전 계약 변경으로 Android도 `effectiveAt` 의존을 제거하며 구 build 호환 필드나 `/v2`는 두지 않는다.
배포 전 약관 조회·동의·이력을 새 응답으로 연동 검증한다. 데이터 보존용 shadow copy, final recopy,
atomic rename, 검증, rollback 순서는
[`docs/terms/term-version-composite-key-migration.md`](../../../../docs/terms/term-version-composite-key-migration.md)가
소유한다.

`app_config`는 정확히 1행이어야 한다. `findTop2ByOrderByAppConfigIdAsc`로 0행·2행 이상을 판별하고,
공개 `/api/{version}/intro`와 관리자 조회·변경 모두 `AppConfigService`의 같은 exact-one 경계를 사용한다.
조회는 공유 Redis 캐시 `appconfig:current`를 타고(#491) 관리자 UPDATE가 commit 뒤 evict한다. UPDATE 경로는
캐시를 거치지 않고 DB에서 행을 읽는다.
불변식 위반은 500이며 임의 첫 행이나 default를 반환하지 않는다. 배포 pre-stop도 COUNT=1을 요구한다.
관리자 UPDATE는 transaction 안에서 다시 1행을 조회하고 양의 Long인 최소·권장 버전에
`minimum <= recommended`를 강제한다. `debugTestMessage`는 읽기 전용이고 감사 DDL은 없다.

`users`(#305)는 회원 상태 컬럼을 가진다 — `status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE'`
(`ACTIVE`|`WITHDRAWAL_PENDING`)와 `withdrawal_requested_at DATETIME(6) NULL`. `provider_user_id`는
nullable이지만 `ACTIVE` 행은 application invariant로 non-null이며, NULL은 탈퇴 transaction의 identity
release뿐이다 — `(provider, provider_user_id)` UNIQUE는 유지되고 MySQL nullable UNIQUE가 여러 탈퇴
generation NULL을 허용하면서 같은 identity의 신규 ACTIVE 행은 하나로 제한한다. 탈퇴 전이·Kakao
nickname 갱신은 모두 `status` 조건부 UPDATE(영향 행 수 판정)이고 read-then-write entity 저장 경로는
없다(stale 저장의 탈퇴 부활 방지).

`account_erasure_jobs`(#305)는 탈퇴가 durable하게 접수한 계정 데이터 삭제 작업이다(#302 worker가
소비). `user_id`만 저장하고 `subject_id`를 같은 row/table에 두지 않는다 — DB만으로 raw identity와
content subject를 평문 join할 수 없다는 `user_subject_links` 보안 속성 유지(#302는 착수 시
`SubjectMappingService#getRequired`로 해석). `user_id` UNIQUE가 회원당 활성 job 하나를 강제하고 user
FK는 `ON DELETE RESTRICT`다(job이 남은 user 행 삭제 금지 — CASCADE 금지, 삭제 순서는 #302
finalization 소유). status는 `PENDING → (행 삭제)`와 격리용 `MANUAL_REVIEW` 둘뿐이며(#397에서 정지 단계의
`QUIESCED` 제거) 완료 상태는 두지 않는다 — 완료가 곧 행 삭제이고 그것이 user FK RESTRICT를 푸는 유일한 신호다. **#302는
컬럼을 하나도 추가하지 않았다**: 처리 자격은 `created_at`, claim 표식·재시도 간격은 `updated_at`,
단계는 `status`가 맡고 배치 cursor는 삭제가 단조적이라 필요 없다(#365가 `available_at`을 제거한 선례). 쓰기는 탈퇴 transaction에 합류하는 native `INSERT IGNORE`
(insert-if-absent)뿐이라 JPA auditing이 돌지 않고 감사 컬럼은 insert SQL이 직접 채운다(`modified_by`
NULL) — `created_at`이 접수 감사 시각이다. entity는 read model이다.
삭제 pass의 순서는 FK가 강제한다: record graph(batch마다 Item과 record를 **한 transaction**에서 — record가 먼저 사라지면 junction도
CASCADE로 사라져 Item을 다시 특정할 경로가 없다) → draft source → owner 행 → S3 prefix → finalization.
snapshot한 Item이 다른 subject의 Event에도 걸려 있으면 조용히 지우지 않고 수동 확인으로 보낸다.

User Memory 미반영 큐는 탈퇴 commit 직후 `UserWithdrawalService`가 비운다(#397) — 비우지 않으면 일일
User Memory 배치가 삭제 전까지 탈퇴 subject의 기록을 AI로 보낸다(그 배치는 subject만 알고 회원 상태를 볼
수 없다). 비우기 실패는 로그만 남기고 재시도하지 않는다. **삭제 worker**(일일 cron)는 접수일 D 기준
D+3·D+4·D+5 세 번만 시도하고(유예 2일 + 창 3일 — 약관 "탈퇴 접수일로부터 5일 이내 파기"에 묶인
worker 상수, 설정 아님), 창을 벗어난 미완료 job은 재시도 없이 보존한 채 건수만 ERROR로 경보한다. 유예 덕분에 가장 이른 삭제도 접수 후 이틀 넘게(최소 약 50시간) 지난 뒤라 탈퇴 시점의 AI
task·presigned PUT은 모두 만료돼 있다. 만료·수동 확인 job의 재처리는
[계정 삭제 수동 재처리](../../../../docs/database/account-erasure-recovery.md)를 따른다.

**운영 제약**: 계정 삭제 job 행이 하나라도 남아 있으면(상태 무관) previous HMAC key retire와 두 번째 rotation을
수행하지 않는다(탈퇴 회원 mapping은 lazy rekey 기회가 없음 — secret 갱신 전 job count 확인이
runbook gate). backlog 관측 지표는 두지 않는다(경보 미부착 지표 금지 원칙) — gate 확인은
`(status, created_at)` index를 타는 수동 SELECT다. users 탈퇴 필드와 `account_erasure_jobs` 구조는 V1에
포함되어 있으며, Flyway 최초 편입 시 다른 V1 구조와 함께 대조한다.

`term_agreements`(#303/#432)는 회원 동의 이력이다. owner는 인증 회원 raw `user_id`(users FK 없음 —
`refresh_tokens` 선례)이고 `(user_id, term_type, version)`이 복합 PK다. `(term_type, version)` 복합 FK는
`term_documents`를 `ON DELETE RESTRICT`로 참조하며, PK가 child FK의 leftmost가 아니므로
`idx_term_agreements_v2_432_document(term_type, version)`를 별도로 둔다. 이력 index는
`(user_id, accepted_at, term_type, version)`이다. 쓰기는 repository의 native
`INSERT IGNORE`(insert-if-absent)뿐이라 JPA auditing이 돌지 않고 감사 컬럼은 insert SQL이 직접 채우며
(`modified_by` NULL), 재전송·동시 동일 batch가 PK 예외 없이 수렴하고 기존 `accepted_at`을 덮어쓰지
않는다. `accepted_at`은 서버가 batch당 한 번 캡처한 KST 벽시계다. entity는 조회·validate용 read model이다.
동의 필요 판정은 회원의 agreed key를 `(term_type, major)` 집합으로 바꿔 current의 `(term_type, major)`가
없는 종류만 남긴다(#453 — minor 개정은 재동의 불필요). JPQL tuple-list IN에 의존하지 않고 쿼리는 current
후보 1 + agreed key 1을 유지한다.

### Redis

application-owned access는 `RedisGateway`를 거친다. 승인 예외는 `CacheConfig`(#429)와 그 캐시 구현
`SingleFlightRedisCacheManager`(#491)이며, Spring Cache의 Redis `CacheManager`가 gateway 대신 Spring Data Redis 타입을 직접 쓰되 같은
`app.redis.key-prefix`를 캐시 키 prefix로 붙여 환경 격리는 동일하게 유지한다. 세 번째 예외는 keyspace 만료 알림 구독
`RedisKeyExpirationSubscriber`(#565)다 — pub/sub 구독은 key 연산 경계 밖이라 Spring Data Redis listener container를 직접
쓰고, 채널 패턴 `__keyspace@<db>__:{app.redis.key-prefix}timeline:draft-task:loss-timer:*`에 같은 prefix를 넣어 Redis가 환경별로 나눠
보낸다. Redis 설정 `notify-keyspace-events`에 `K`·`x`가 있어야 하며(primary Redis 운영 전제 — environments.md) 앱은 설정을
바꾸지 않고 기동 뒤 `CONFIG GET`으로 확인해 누락·조회 실패를 ERROR로 남긴다. 구독은 기동 완료 뒤 걸며 등록 실패도 ERROR만
남기고 기동은 계속한다. 첫 구독 시도가 Redis 연결을 얻지 못하면 Spring Data Redis는 재시도하지 않아 그 서버는 재시작
전까지 만료 알림을 받지 못한다(수용 — ERROR 경보로 감지, 재시작으로 회복). 구독이 성립한 뒤의 연결 끊김은 listener
container가 backoff로 다시 구독한다(끊긴 동안의 알림은 유실).

Redis 이전 dual write(#638): `app.redis.mirror.host`가 설정되면 `RedisGateway`의 쓰기 연산이 primary 성공 뒤 secondary
`RedisMirror`에도 같은 env prefix 키로 동기 반영된다. 원자 연산은 primary 결과가 결정한다 — `setIfAbsent`는 이겼을 때만 SET PX,
`getAndDelete`는 값을 돌려줬을 때만 DEL, `setIfPresent*`·`expire`는 성공했을 때만 같은 명령(SET XX PX/KEEPTTL·PEXPIRE),
나머지 쓰기(SET·DEL·ZADD·ZADD NX·ZREM·ZREMRANGEBYSCORE)는 그대로 보낸다. 읽기는 반영하지 않는다. secondary에 키가 없으면
XX 계열은 아무것도 쓰지 않는다(dual write 전 생성 키). secondary 실패는 WARN `redis mirror write failed`만 남기고 gateway의
반환값·예외에 영향이 없다(지표 없음). Spring Cache·Spring Session·만료 구독은 반영 대상이 아니다. `RedisMirror`는
`RedisAccessArchTest`의 네 번째 승인 예외이며, 연결을 bean 없이 소유한다(bean이면 Boot의 primary 자동 구성이 꺼진다).

| Logical key/namespace | Purpose | Lifetime |
|---|---|---|
| `timeline:draft-task:{taskId}` | draft state (세 상태 모두 owner UUIDv4 subject·선생성 `dailyRecordId`·단계별 token hash 셋 보존, PROCESSING에만 `timelineWindow`·필수 `processingStartedAt`, 재시도 인지용 nullable `retryReceipt{previousTokenHash,claimedAt,retryableUntil}` 포함 — 소비된 직전 token의 hash와 결과 저장 선점 시각·재시도 절대 마감이며 원문 token도 요청 본문도 저장하지 않는다. terminal 전이가 버리고, key가 없는 배포 이전 JSON은 null로 역직렬화된다). stage·terminal 전이는 native `SET XX`(존재 확인만, 값 비교 없음)라 shape 변경이 배포 중 CAS 불일치를 만들지는 않지만, 구독자가 구/신 shape를 모두 읽을 수 있어야 하는 관대 수용 원칙은 그대로다. FAILED `error`는 JSON number이며 문자열 코드와 필수 필드가 빠진 shape는 역직렬화를 거부한다. null·미지 numeric error는 polling에서 `-1011`로 수렴한다. 처리 기한(3m)이 지나도록 보고가 없으면 유실 처리가 살아 있는 task를 일반 FAILED(`-1008`, `dailyRecordId`·`tokenHash` 보존)로 종결한다(#565·#593). PROCESSING key 만료는 그 처리마저 없었던 task의 key 소멸이며 FAILED 전이가 아니다. `dailyRecordId`·`tokenHash`가 없는 유실 FAILED(FAILED에 한해 null 허용·JSON 생략)는 #593 전 유실 처리가 key가 없을 때만(`SET NX`) 쓰던 형태로, 서버는 더 이상 쓰지 않고 배포 전·롤링 배포 중 옛 서버가 쓴 값을 terminal TTL 동안 읽기만 한다. 이 필드를 `long`으로 읽는 구 image는 유실 FAILED를 역직렬화하지 못해 그 task 폴링이 500이다(rolling·rollback 수용). | PROCESSING 최초 저장 기준 절대 5m(PROCESSING TTL — 처리 기한 3m보다 길어 유실 처리가 task를 읽는다; stage write는 `KEEPTTL`이라 연장 없음), terminal 24h |
| `timeline:draft-task:user:{canonicalUuid(subjectId)}:processing` | subject별 진행 작업 조회 index sorted set(member=taskId, score=processingStartedAt epoch ms). 최초 PROCESSING 저장 뒤 native ZADD+PEXPIRE, terminal 저장 뒤 native ZREM하며(중간 stage write는 index 무명령) 명령 실패·PEXPIRE=false는 같은 의도의 명령을 한 번 재시도한다. task JSON status/owner가 권위 — 목록 조회는 후보마다 JSON을 검증해 만료·terminal·타인 소유 member를 제외하고 best-effort ZREM한다(역직렬화 불가 JSON은 500·자동 삭제 금지). | key TTL 5m(PROCESSING TTL) — 새 task 생성마다 갱신(stage write는 갱신 안 함; 마지막 생성 뒤 inactivity cleanup이지 member별 TTL 아님 — task 수명도 생성 기준 5m이라 index가 유효 member보다 먼저 소멸하지 않는다); member는 terminal 전이·목록 조회 lazy prune 때 제거 |
| `timeline:user-memory-update:pending` | 미반영 날짜 sorted set(member=`canonicalUuid(subjectId):dailyRecordId`, score=최초 대기 epoch ms) | 기본 30d retention/TTL |
| `timeline:user-memory-update:user:{canonicalUuid(subjectId)}` | subject별 갱신 guard(`SET NX`) | PROCESSING 3m |
| `timeline:user-memory-update:{taskId}` | User Memory 작업 JSON(owner UUIDv4 subject, 대상 record IDs, base digest) | PROCESSING 3m |
| `timeline:draft-task:loss-timer:{taskId}` | 유실 타이머(#565) — 값 없는 유실 트리거. draft 선생성 commit 뒤 SET, 결과 저장·환불한 경로가 DEL. 만료(keyspace `expired` 알림)는 결과·실패 보고 없이 끝난 task에서만 온다. 금액·주인은 `credit_histories`가 권위 | 처리 기한(3m) — task key(5m)보다 먼저 만료된다 |
| `timeline:draft-task:dispatch-claim:{taskId}` | 접수 대기열 처리권(#515) — worker가 메시지를 처리하기 전에 `SET NX`. SQS 중복 전달이 동시에 같은 task를 AI에 보내지 못하게 한다. 접수 전 실패면 DEL하고 메시지를 다시 받는다 | 55s(대기열 visibility 60s보다 짧게 — 함께 바꾼다) |
| `ai-dispatch:session-rate:{epochMillis/250}` | AgentCore 새 세션 생성 limiter 창 카운터(#515) — TIMELINE worker·User Memory 배치가 접수 전에 `INCR`, 결과 1이면 `PEXPIRE`. 창당 `app.ai.dispatch.limiter.permits-per-window`까지 허가. 한도에 걸리면 다음 창에 다시 센다. `INCR` 응답을 받은 시각이 다른 창이면 그 허가를 버리고 지금 창에서 다시 센다(재시도마다 명령 1개, 일꾼당 대략 창마다 1개 — Upstash 무료 플랜 명령 수에 들어간다) | 2s(INCR 뒤 PEXPIRE 전 장애면 TTL 없는 정수 key가 남을 수 있다 — 창마다 새 key라 다시 쓰이지 않는다) |
| `timeline:draft-task:loss-lock:{taskId}` | 유실 유실 처리 잠금(#565) — 만료 알림을 함께 받은 서버 중 한 대만 처리하도록 유실 task에서만 `SET NX`. TTL로만 풀리고 재처리는 없다 | 3m |
| `auth:app-code:{sha256hex}` | one-time App Code | 60s |
| `user:active:{userId}` | ACTIVE 검사 캐시(#429 — `UserAccountService.isActive`의 `@Cacheable`, #441부터 `/a/api` 필터와 token 발급·회전이 공유). 저장소 배선은 `CacheConfig`의 Redis `CacheManager`가 소유하며 키는 `{app.redis.key-prefix}` + 캐시 이름(`user:active`) + `:` + userId로 조립된다. 값은 `GenericJackson2JsonRedisSerializer`가 쓴 JSON `true`이고 **ACTIVE=true만** 적재한다(음성은 `unless`로 미캐시). 무효화는 탈퇴 orchestrator가 commit 후 수행하는 `@CacheEvict` 하나뿐(갱신 경로 없음)이며, evict 실패·적재 경합의 stale은 TTL이 수렴시킨다(허용 범위는 authentication.md "탈퇴 차단 정책"). 저장소 연산 실패는 `FailSafeCacheErrorHandler`가 삼켜 miss로 강등하고 DB 직행한다. | 15m — 쓰기 시점 고정(조회가 연장하지 않음) |
| `appconfig:current:all` · `terms:current:all` · `notice:popup-notices:all` | 관리자 변경 값 캐시(#491) — 앱 설정 응답(`AppConfigService.getAppConfig`), 전 종류 current 약관 목록(`TermCatalogService.findAllCurrentTerms`), 앱 시작 팝업 공지 목록(`NoticeService.findPopupNotices` — id·제목·썸네일 URL, #560에서 값 shape가 id 목록에서 바뀌어 rolling 배포 중 구·신 값이 섞이지 않게 이름을 `notice:popup`에서 바꿨다). 키는 `{app.redis.key-prefix}` + 캐시 이름 + `:all`(전역 단일 엔트리)이고, 값은 `GenericJackson2JsonRedisSerializer` JSON이다(목록은 역직렬화 가능한 가변 구현으로 저장, `TermResponse`·`AppConfigResponse`·`PopupNoticeResponse`는 record). 무효화는 관리자 쓰기의 commit 뒤 `@CacheEvict`뿐이다 — `updateVersions` / 약관 `register` 성공 / `changePopup`·`changeVisibility`·`edit`·`changeThumbnail`. 앱을 우회한 DB 직접 쓰기는 무효화 대상이 아니다(TTL 이내 수렴, 앱 재시작으로 지워지지 않음). evict는 쓰기를 처리한 환경의 key prefix 키만 지운다 — dev MySQL을 공유하는 test(`test_`)와 dev(`dev_`)는 한쪽 관리자 웹 변경이 다른 쪽 캐시를 지우지 않아 최대 1h 옛 값을 본다. | 1h — 쓰기 시점 고정, evict 유실 안전망 |
| `${REDIS_KEY_PREFIX}spring:session` | OAuth handshake session namespace | 5m |

`RedisGateway`가 `app.redis.key-prefix`를 붙이므로 호출자는 logical key만 넘긴다.
Spring Cache 값의 shape 변경은 rolling 배포에서 안전하지 않다 — 저장된 값이 **유효 JSON인데 타입만
다르면** 역직렬화는 성공하고 프록시 반환 지점의 `ClassCastException`으로 500이 된다(error handler
사정권 밖). shape를 바꿀 때는 캐시 이름을 바꾸거나 배포 전에 해당 key를 비운다.
Redis 캐시 매니저는 `@Cacheable(sync = true)`를 서버(JVM) 안 키별 single-flight로 처리한다(#491,
`SingleFlightRedisCacheManager.SingleFlightRedisCache`) — Spring Data Redis 기본 `RedisCache`·non-locking writer는 적재를
동기화하지 않아 캐시가 빈 순간 동시 miss가 전부 DB로 간다. 서버 간은 막지 않는다(prod 최대 2회 적재).
Spring Data Redis의 locking writer는 잠금 키에 key prefix가 붙지 않아 환경끼리 잠금을 공유하므로 쓰지 않는다.
Timeline task 최초 저장은 native `SET PX`, 서버간 처리 stage 전이는 native `SET XX KEEPTTL`, terminal
전이는 native `SET XX PX`로 수행한다 — timeline task에 Lua script는 0개다. `XX`는 missing key에서
실패해 만료 task를 부활시키지 않고, `KEEPTTL`은 최초 PROCESSING 만료 시각을 보존한다. 전역·사용자별
index ZADD(+사용자 index PEXPIRE)는 최초 PROCESSING 저장 뒤에만, ZREM은 terminal write 성공 뒤에만
native 명령으로 실행하고, 실패는 task 재조회 없이 같은 의도의 명령을 한 번 재시도한다.
목록 조회용 ZREVRANGE·후보 순서 정렬 MGET·batch ZREM primitive도 gateway가 제공한다.
logical key는 `{feature}:{entity}:{id}` namespace 형태로 만들고 feature store의 상수에서 조립한다.
호출부 key에 `dev_` 같은 environment prefix를 hardcode하지 않는다.
dev·test는 공유 Redis에서 `dev_`·`test_` prefix를 쓰고, local과 prod(별도 Upstash primary)는 빈 문자열이다.
Spring Session은 framework-managed 영역이며 namespace 설정으로 격리한다.

과거 같은 날짜 작업 admission에 쓰던 `timeline:date-guard:*` key는 더 이상 application key 계약이
아니다. 배포 전에 남은 key는 읽거나 일괄 삭제하지 않으며 설정돼 있던 TTL로 자연 만료한다.
`RedisGateway`에는 keyspace `SCAN` primitive가 없으므로 namespace 전체 점검·삭제가 불가피하면
대상과 건수를 확인한 별도 승인 수동 `redis-cli` 작업으로 수행한다.

### S3

사진 object body를 저장하고 DB JSON payload에는 `filename`, client URI와 materialized CDN URL을 둔다.
full key는 DB column으로 저장하지 않는다. live 경로와 저장된 `photoUrl`은 subject 기반
`{hex(SHA-256(subjectId 16 bytes))}/photos/{filename}` 단일 규칙을 사용한다.
Event PATCH와 Event 생성 POST의 수동 PHOTO는 client가 업로드 완료 뒤 보내므로 서버가 object 존재를
조회하지 않는다.
해당 입력에는 `description`·`photoUrl`이 없고, 저장 시 `description=null`과 서버가 materialize한 CDN URL을
쓴다. 삭제된 PHOTO를 다시 추가할 때 Android는 새 presign 응답의 filename을 사용하고 과거 object key를
재사용하지 않는다. 이미 업로드를 마친 동일 pending addition의 PATCH 재시도만 그 pending filename을
보존할 수 있다.

draft cleanup은 PK MOD 담당에서 보관기간이 지난 source row를 slot당 최대 250개 한 번 일반 조회하고
PHOTO full key를 `DeleteObjects` batch로 지운 뒤 성공 PHOTO와 S3가 필요 없는 non-PHOTO를 DB bulk
delete한다. PHOTO payload/filename이 깨졌으면 기존 정책대로 S3 orphan을 허용하고 source row는 지운다.
draft cleanup과 orphan 스위퍼는 저장된 PHOTO payload를 `PhotoPayload`로 통째로 읽지 않고 `filename`·`photoUrl`
필드만 JSON 그대로 읽는다(#620) — 주변 장소 목록 `places`(STAY·PHOTO, MOVEMENT `start/end`)는 #620 이전 행의
이름 문자열 원소와 이후 행의 `{name, latitude, longitude}` 객체 원소가 섞여 있어 한 타입으로 읽으면 일부 행에서
파싱이 실패해 S3 삭제를 건너뛴다. 저장본 `places`를 새로 읽는 코드는 두 형태를 다 받거나 필요한 필드만 읽는다.
일괄 변환은 #621이다.
명시적 S3 실패·응답 누락·SDK 예외 PHOTO row는 다음 일일 실행까지 남는다.
Event-Item 연결 해제는 junction만 hard delete하고 즉시 성공한다(Event/DailyRecord 삭제는 soft delete, #568).
어느 삭제 API도 Item을 분류하거나 job을 만들지 않는다 — 연결을 잃은 Item과 그 S3 사진은 orphan 스위퍼가
정리한다(#551).

orphan 스위퍼(03:30 KST)는 활성 Event 연결(soft delete된 Event의 junction 제외, #569)이 없는
자기 PK MOD 담당 Item을 최대 250개
한 번 조회한다. 선택한 PK 중 미표시 고아에만 `modified_by='ORPHAN_SWEEPER'`와 앱 Clock의 KST
`updated_at`을 기록해 먼저 commit하고, 새 처리 transaction에서 같은 PK를 일반 조회·재검증한다.
후보의 PK 선점 락은 없다. 쓰기 SQL의 InnoDB 잠금은 남는다.
non-PHOTO·복원 불가 PHOTO는 처리 transaction에서 즉시 삭제한다(손상 PHOTO의 S3 객체는 orphan 허용). 유효 PHOTO는
행을 남긴 채 `(itemId, photoUrl에서 복원한 full key)`를 처리 commit 뒤 전용 executor에 넘기고, executor 스레드가
같은 `DeleteObjects` 규칙(10s/3s timeout)으로 삭제를 요청해 `Deleted`로 확인된 key의 Item만 새 transaction에서
지운다(#551). S3 Error·응답 누락·예외·executor 거절(queue 0)·결과 수신 전 종료는 Item을 남겨 다음 실행이 다시
요청한다 — S3 삭제는 멱등이라 이미 지운 key도 `Deleted`로 수렴한다. 별도 실패 기록·시도 횟수·중단 장치는 없다.

관측 표시가 있는 Item의 `updated_at`은 최초 관측 시각이다. 재시도와 처리 rollback은 이 시각을 바꾸지
않는다. `TimelineItem`에는 기존 행 필드 수정 writer가 없고, 관측된 Item에 junction을 다시 만드는 writer도
없으므로 표시를 해제하는 경로는 없다(#502). 공통 감사 동작은 유지한다.
처리 종료 뒤 담당 전체의 72시간 이상 관측된 고아를 별도 transaction에서 집계해 ERROR로 알린다 — S3 실패로
남은 PHOTO도 포함된다. 미관측 Item의 과거 고아 전환 시각은 추정하지 않는다.

object key 복원 경로는 저장된 `photoUrl`의 path 하나다 — junction 0 행은 subject를 잃어 다른 경로가
없고(삭제된 Event에 연결된 행도 같은 경로를 쓴다), 복원 불가 행은 S3 삭제 없이 삭제된다(S3 orphan 허용).
같은 object key를 공유하는 Item 상태에 대한 key 단위 사전 분류·소유자 규칙은 없다(#503 — 그런 상태를 만드는
writer가 없다는 전제와 수용 잔여는 invariants.md 소유). 같은 key의 고아가 여럿이면 각자 같은 key 삭제를 요청하고,
S3 삭제가 멱등이라 모두 `Deleted`로 수렴해 지워진다(#551).

## Invariants

- entity 변경에는 새 버전 migration SQL을 함께 추가하고 running DB rollout을 별도로 계획한다.
- JPQL `@Query`에 enum 값을 FQCN 리터럴로 넣지 않는다 — `@Param`으로 받고 고정값은 같은 이름의
  `default` 메서드가 채운다.
- Event↔Item 연결은 `timeline_event_items` junction이 유일 경로다. 같은 DailyRecord 안에서만 Item을
  공유한다는 규칙은 DB 제약이 아니라 writer 계약이다. AI·fake는 새 Item을 현재 task의 새 Event에만
  연결하고, 수동 PHOTO 추가(Event PATCH·Event 생성 POST)는 항상 새 Item을 대상 Event에만 연결한다(#502).
- `timeline_items.raw_id`는 DB UNIQUE가 없다 — draft는 API 사전 제외 + AI write 직전 재검사로 방어하고,
  수동 PHOTO 추가는 request rawId를 첫 항목 우선으로 dedupe한 뒤 대상 Event의 junction Item 중 같은 rawId가
  있으면 오류 없이 건너뛰고, 없으면 새 Item이다(#502) — record의 다른 Event나 저장본은 보지 않는다. race/legacy 중복 행은
  허용하며 조회·삭제는 `timeline_item_id` 기준이다.
- 수동 PHOTO의 nullable startAt/endAt은 `timeline_items.start_at/end_at`의 `DATETIME` 초 단위 정밀도에 맞춰
  소수 초를 입력 경계에서 거절한다.
- `raw_id`(source·final 둘 다)는 대소문자 구분 opaque 식별자라 **컬럼 단위 `utf8mb4_bin` collation**을 쓴다
  (FID 선례와 동일; 테이블 기본 `_unicode_ci`와 다름). 서버 dedupe(Java String)·기존 rawId 제외(HashSet/IN)와
  DB 비교 규칙을 일치시켜, `(task_id, raw_id)` UNIQUE가 `abc`/`ABC`를 다른 값으로 취급하게 한다(불일치 시 앱
  dedupe를 통과한 뒤 DB duplicate-key 500이 나거나 final 제외 결과가 어긋난다).
- `item_type`과 `raw_id`는 JSON payload 밖의 권위 column이다.
- staging·final payload의 텍스트 값, AI 결과가 저장한 `timeline_events`의
  `title`/`subtitle`/`question`/`place`/`address`와 장소 후보 `name`, `user_memories.memory`는 v1 privacy 치환
  후의 값이다(`clientPhotoUri`만 storage 원문 유지 — AI 전달에서만 치환). 사용자 편집(Event PATCH/memo PUT/
  place PUT·수동 Event 생성)의 title·subtitle·memo·place는 원문 저장이다.
- application Redis 접근은 `RedisGateway`를 우회하지 않는다(승인 예외: `CacheConfig`의 Spring Cache
  Redis manager와 그 캐시 구현 `SingleFlightRedisCacheManager` — 같은 key prefix를 붙인다).
- staging retention은 PROCESSING TTL보다 충분히 길어야 한다.
- 만료 PHOTO staging은 S3 삭제 성공 뒤 row를 삭제하고 실패 시 row를 남긴다.
- Event/DailyRecord 삭제는 soft delete(`deleted_at`)만 하고(#568) Event-Item 연결 해제는 junction만 hard
  delete한다 — 어느 쪽도 Item을 분류·삭제하거나 S3를 호출하지 않는다. Event/Record 행의 hard delete(계정 삭제)
  시 자기 junction은 DB FK `ON DELETE CASCADE`로 소멸하고(JPA cascade 없음), Item은 record FK가 없어
  cascade되지 않는다. 활성 연결이 없는 Item은 orphan 스위퍼가 수렴시키며, 유효 PHOTO는 S3 `Deleted` 확인
  뒤에만 행을 지우고 실패하면 행을 남겨 다음 실행이 다시 요청한다(#551).

## Known Gaps

- 비호환 schema의 자동 전환/복구는 없다. 실제 DB 최초 편입 여부는 live 이력으로 확인한다.
- finalized photo와 presign 후 staging이 없는 orphan object는 cleanup 대상이 아니다.
- authenticated auditor propagation이 없다.
- 같은 날짜 draft·수동 PHOTO 추가·삭제 사이의 공통 admission과 경합 정합성 보장은 미구현이다.

## Update When

table/entity/audit, schema bootstrap·rollout, Redis key/value/TTL/prefix/session 또는 photo key/cleanup이 바뀔 때
갱신한다.

## Validation

```bash
./gradlew test
docker compose up -d
./gradlew integrationTest
```

빈 DB bootstrap 검증이 꼭 필요할 때만 local data 삭제를 확인받고
`docker compose down -v` 뒤 다시 올린다.
