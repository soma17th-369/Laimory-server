# External Integrations

## Scope

OAuth provider, Kakao Maps, S3/CloudFront, FCM push와 외부 AI mode의 현재 adapter 계약을 설명한다.

## Read When

외부 endpoint, credential 이름, validation, retry, timeout, object key 또는 provider mode를 바꿀 때 읽는다.

## Authoritative Sources

- `application*.properties`
- OAuth/security config and provider user services
- `geo/**` providers and tests
- `timeline/photo/**`, S3/CDN config and tests
- `push/**` sender/config and tests
- live IAM and deploy workflow

## Current Implementation

### Google and Kakao OIDC

- Google/Kakao login을 지원하고 provider `sub`로 user를 식별한다.
- Google 인가 요청에만 `prompt=select_account`를 추가해 계정 선택을 요청한다(#480).
  두 provider의 PKCE(S256), state, OIDC nonce는 유지하며 Kakao 인가 요청에는 `prompt`를 보내지 않는다.
- Kakao는 issuer claim을 의도적으로 요구하지 않고 JWK signature, audience와 nonce를 검증한다.
- Kakao scope는 `openid,profile_nickname`이며 콘솔 동의항목(닉네임) 활성화가 선행 조건이다
  (미설정 상태로 요청하면 KOE 에러). 닉네임은 id_token claim으로 받고 UserInfo endpoint는 호출하지 않는다.
- OAuth handshake만 Redis-backed session을 사용한다.
- 자체 access/refresh token과 provider token을 같은 용어로 부르지 않는다.

관련 변수 이름은 `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`,
`KAKAO_CLIENT_ID`, `KAKAO_CLIENT_SECRET`이다. 값은 문서에 기록하지 않는다.

### Google Play 크레딧 (#684)

- 앱의 purchaseToken과 RTDN의 ONE_TIME_PRODUCT_PURCHASED는 동일한 검증·지급 경로를 탄다. [구매 조회](https://developers.google.com/android-publisher/api-ref/rest/v3/purchases.productsv2)의
  `obfuscatedExternalAccountId`로 잔액 행을 찾고, 앱 경로에서는 인증된 subject와 일치해야 한다.
- 지급 commit 뒤 consume을 요청한다. 매분 미완료 건을 재조회하고 완료된 건은 토큰을 지운다. 1시간 이상 대기는 ERROR 로그를 남긴다.
- ONE_TIME_PRODUCT_CANCELED와 일회성 전액 voided 알림은 현재 상태를 조회해 취소를 확인한다.
  매일 01:00 KST에 최근 30일 Voided Purchases 전체 페이지를 대조한다. 권한 회수 없이 처리한 환불은 수동 대조가 필요하다.
- 상품 목록에서 ID를 찾지 못하면 지급·환불 대신 재검증을 요청한다. 상품의 구매 옵션·수량·오퍼가 단일 기본 구매 계약에 어긋나면 지급을 거절한다.
- 미지급 유료 주문의 최종 거절만 주문번호로 revoke 환불을 요청한다. 주문번호가 없거나 환불 요청에 실패하면
  ERROR 로그의 내부 `purchase_id`로 REJECTED 거래를 찾아 Play Console에서 확인한다.
  REFUND_REQUESTED는 요청 성공이며 최종 환불 확인 전이다. 주문번호로 확인할 수 있는 금액·통화는 서버에서 조회하지 않는다.
- 배포 전 [환경 설정](../operations/environments.md)과 [Google RTDN 설정](https://developer.android.com/google/play/billing/getting-ready)을 확인한다.

### Kakao Maps

- mode는 `noop|kakao`다. dev workflow는 Kakao mode를 켜고 기본값은 noop이다.
- 조회 대상은 STAY 좌표, MOVEMENT start/end와 좌표를 가진 PHOTO의 합집합을 dedupe한 unique coordinate다.
- unique coordinate마다 reverse geocoding 1회 + 주소(도로명 우선, 지번 fallback)를 질의어로 한
  keyword place search 1회, 정상 2회 외부 호출한다(주소가 없는 좌표는 keyword search를 생략해 1회).
- 저장 주소와 keyword 질의어는 같은 coord2address 응답에서 따로 고른다(#627). payload `address`는 지번 우선,
  없으면 도로명이고 질의어는 도로명 우선, 없으면 지번이다. 도로명은 좌표에 따라 오지 않을 수 있다.
- keyword search 결과는 "같은 주소(건물)의 입주 장소" 보장이 아니라 주소 질의어 + 반경 50m 매칭의
  실측 관찰 기반 휴리스틱이다.
- 주변 장소는 `{name, latitude, longitude}`로 저장한다(#620). keyword 장소의 좌표는 document의 `y`(위도)·`x`(경도)
  문자열이며, 둘 중 하나라도 없거나 유한한 숫자가 아니면 그 장소를 버리고 최대 10개 개수에도 세지 않는다.
  coord2address는 건물 좌표를 주지 않으므로 맨 앞에 합류하는 건물명은 조회한 관측 좌표를 쓴다. 같은 이름이
  keyword 결과에 이미 있으면 장소 좌표를 가진 keyword 항목을 남긴다.
- **좌표 실패는 coord2address 실패뿐이다**: keyword 콜이 최종 실패하면 분류(REMOTE·`LOCAL_REJECTED`·
  `NOT_PERMITTED`·shape·logical deadline)를 가리지 않고 빈 장소 목록으로 강등해 이미 확보한 주소와
  건물명을 보존한다 — 그 좌표는 실패가 아니라 "주소만 있는 성공"이다. 강등해도 콜 단위 관측
  (logical timer·warn 로그·circuit 통계)은 그대로 남는다.
- **HTTP 실행과 품질 판정 분리**: 외부 호출은 unique coordinate로 dedupe하고, 예상된 실패는 error가
  아니라 좌표별 최종 outcome으로 materialize해 나머지 조회를 계속한다(`GeoLookupOutcome`).
  부분 실패 허용/거절은 timeline 계층의 품질 판정(`GeoEnrichmentPolicy`)이 aggregate로 정한다 —
  unique 실패 20% 초과(`5F > U`) 또는 시간순 연속 실패 3개면 502로 거절, 그 외에는 성공 좌표를
  보존하고 실패 좌표만 `address` 생략·`places=[]`로 계속한다.
- 오류 코드: 거절된 batch의 materialized 실패 중 영구(`clientMayRetryLater=false` — 429·401·403·기타
  non-2xx·decode/shape)가 하나라도 있으면 `-1015`, 아니면 `-1014`다(first-observed 경쟁 제거).
- retry는 멱등 Kakao GET 한정, 전이 실패(`retryThisCall=true` — 5xx·I/O·connect/response timeout)만
  콜당 최대 2회(`RetryHelper` — exponential backoff+jitter, 좌표당 최대 4회 요청). local pool 거절·
  circuit open·logical deadline은 즉시 재시도하지 않는다(두 축 분류는 `MapPlaceLookupException`).
- transport는 전용 WebClient(reactive)다 — `app.geo.http.*`가 timeout SSOT이고 Kakao 전용
  `ConnectionProvider`(pool `kakao-local`: active/pending 유계, acquire timeout, idle/lifetime eviction),
  connect/response timeout, retry·backoff 포함 logical call deadline, Reactor Netty 숨은 retry
  비활성화(`disableRetry`)를 `KakaoGeoHttpConfiguration`이 배선한다(kakao mode 한정 생성, context
  종료 시 dispose).
- process-wide circuit breaker(`kakao-local`, Resilience4j count-based)가 두 endpoint의 remote attempt를
  함께 계수한다. 성공은 유효 2xx(`documents=[]` 포함), 실패는 429 포함 non-2xx·I/O·timeout·decode/shape다.
  local pool 거절·logical deadline·open 거절은 통계에서 ignore한다(local saturation이 remote 건강도를
  오염시키지 않음). open이면 wire 구독 전에 차단되고 automatic half-open transition은 꺼져 있다
  (open wait 경과 뒤 다음 호출이 probe).
- 좌표 간 병렬 fan-out: unique coordinate들을 요청당 동시 최대 `APP_GEO_LOOKUP_CONCURRENCY`(기본 20)개까지
  병렬 조회한다. 카카오 일 쿼터는 엔드포인트당 100,000건이지만 초당 한도는 존재하되 수치 비공개라
  무제한 대신 상한을 둔다. process 전체 상한은 전용 pool(기본 active 20·pending 20)이 담당한다.
- 공개 입력 상한: rawId dedupe·기존 저장 item 제외 뒤 unique coordinate 최대 30개
  (`app.geo.max-unique-coordinates`) — 초과는 외부 호출 전 400/`-400`. 제품 계약이라 운영 tuning으로
  낮추지 않는다.
- `app.geo.kakao-base-url`은 운영 endpoint 변경용이 아니라 MockWebServer용 test seam이다.
- 좌표, request URL/query, response body를 log/metric tag에 넣지 않는다(관측 계약은
  [observability](../operations/observability.md)).
- `address`, `places`, `durationText`는 server-derived이며 client 값을 무시한다.
  `address`·`places`는 STAY·MOVEMENT endpoint와 **draft 경로의 좌표를 가진 PHOTO**에 채워진다.

credential 이름은 `KAKAO_REST_API_KEY`다. 값은 복제하지 않는다.

### S3 and CloudFront

- client는 server-issued presigned PUT URL로 S3에 직접 업로드한다.
- signature는 content type과 content length를 묶는다.
- object key namespace는 subject 기반
  `{hex(SHA-256(subjectId 16 bytes))}/photos/{filename}` 단일 규칙이다.
  presign/enrich/수동 PHOTO 추가/cleanup 모두 `PhotoObjectKeys.subjectFullKey`과
  `PhotoUrlService.buildSubjectUrl`을 사용한다. orphan 스위퍼는 subject를 모르므로 저장된 `photoUrl`
  path에서 같은 key를 복원한다(`PhotoObjectKeys.objectKeyFromServingUrl`, #551).
- response/AI가 쓰는 `photoUrl`은 unsigned CloudFront URL이며 payload에 materialize한다.
- Event PATCH와 Event 생성 POST의 수동 PHOTO는 client가 S3 업로드 성공 뒤 보내는 계약이다. 서버는
  object 존재 여부를 HEAD하지 않고, 입력에 `description`·`photoUrl`을 받지 않으며
  `description=null`과 server-derived `photoUrl`을 final payload에 저장한다.
- key/CDN domain 변경은 기존 payload backfill을 검토한다.
- cleanup은 만료 draft photo object를 먼저 지우고 성공 뒤 DB row를 삭제한다.
- finalized PHOTO는 Event/DailyRecord hard delete transaction이 원문 PHOTO Item과 MySQL delete-job을
  남긴 뒤 별도 worker가 verbose `DeleteObjects`로 처리한다. 성공 job과 Item만 한 DB transaction에서
  삭제하고 Error·응답 누락·SDK 예외면 둘 다 남겨 재시도한다.

관련 이름은 `AWS_REGION`, `PHOTO_S3_BUCKET`, `PHOTO_CDN_DOMAIN`과 upload limit property들이다.

**저장소 구성 — S3 → Cloudflare R2 이전(#642)**: 저장소는 AWS S3(`PHOTO_S3_BUCKET`)와 R2(`PHOTO_R2_BUCKET`이 있을 때만)다.
`PHOTO_STORAGE_PRIMARY`(`s3` 기본 | `r2`)가 고른 저장소에만 presign하고 `PHOTO_CDN_DOMAIN`도 그 저장소의 서빙 도메인을
가리킨다. **삭제(`deleteAll`·계정 삭제)는 설정된 저장소 전부에** 하고 key는 모든 저장소가 `Deleted`로 확인해야
삭제로 본다(어느 한쪽 Error면 Error, 예외는 전파해 job 유지). S3는 primary이거나 bucket 값이 있을 때 포함된다 —
R2 primary + S3 bucket 비움이 R2 단독이다. env를 바꾸지 않으면 S3 단독으로 이전과 같다.
- R2에는 버전 API(`ListObjectVersions`)가 없고 버전도 없다. 계정 삭제 목록은 S3를 먼저 version까지 읽고, S3 prefix가
  비면 R2를 `ListObjectsV2`로 읽는다(R2 항목은 versionId `null`). 삭제는 같은 페이지를 두 저장소에 보낸다(S3는
  version 지정, R2는 key만).
- R2 클라이언트는 `PHOTO_R2_ENDPOINT`·`PHOTO_R2_ACCESS_KEY_ID`·`PHOTO_R2_SECRET_ACCESS_KEY`로 만든 **전용 static
  자격증명**만 쓴다(`R2PhotoBucket`) — AWS 기본 체인에 섞지 않는다. path-style, checksum은 요구될 때만 계산·검증.
  presigned URL은 R2 S3 API 도메인(`<account>.r2.cloudflarestorage.com`)에서만 동작한다(custom domain 불가).
- R2 서빙: `cdn.laimory.app`은 Amazon CloudFront(정액 Free 요금제, DNS-only CNAME)가 받고, 캐시 미스만 origin
  `cdn-origin.laimory.app`의 Worker(`deploy/cloudflare/cdn-worker/`)로 간다. Worker는 R2 binding에서만 읽고(이전
  CloudFront 폴백은 2026-11-16에 껐다 — 아래 운영 상태), 엣지 1일 캐시(`s-maxage=86400`)·404 no-store.
  CloudFront를 앞에 둔 이유는 Cloudflare Free 프록시가 국내 일부 통신사를 미국 서부 엣지로 보내서다. 서버 설정
  (`PHOTO_CDN_DOMAIN=cdn.laimory.app`)과 URL 형태는 앞단과 무관하다.
- DB에 URL이 materialize되는 것은 사진 `photoUrl`뿐이다. 문의 첨부·공지 썸네일은 filename만 저장하고 조회 때
  `PHOTO_CDN_DOMAIN`을 붙이므로 도메인 변경 시 backfill 대상이 아니다.
- **운영 상태(2026-11-17)**: dev·prod 모두 `PHOTO_STORAGE_PRIMARY=r2` + `PHOTO_S3_BUCKET` 유지 — 업로드는 R2, 삭제는
  양쪽이다. 기존 S3 객체는 전부 R2에 있다(전환 기간 S3 이벤트 → Lambda 복제(#647)로 R2를 S3의 완전한 사본으로 유지하고
  전수 대조 후 제거). Worker의 이전 CloudFront 폴백도 꺼져 있다(`FALLBACK_ORIGIN` 바인딩 제거) — R2에 없는 key는 404.
  DB의 옛 `cloudfront.net` `photoUrl`은 이전 CloudFront·S3가 계속 서빙하므로 S3 버킷은 그 URL을 backfill한 뒤 지운다.
  지우기 전에 `PHOTO_S3_BUCKET`을 먼저 비우고 재배포한다 — 반대 순서면 삭제 경로가 없는 버킷 때문에 계속 실패한다.

**사진 bucket 운영 계약(2026-08-28 조회 확인)**: `laimory-photos-…`는 **versioning 미설정·Object
Lock 없음·lifecycle 없음**이다. versioning을 켤 계획이 없다 — 업로드마다 UUIDv7 파일명이라 덮어쓰기가
없어 복구 이점이 없고, delete marker가 계정 삭제(#302)의 삭제 요구와 충돌한다.

계정 삭제는 그럼에도 `ListObjectsV2`가 아니라 **`ListObjectVersions`로 version과 delete marker까지 읽고
versionId를 지정해 지운다**. `ListObjectsV2`는 versioning이 켜진 상태에서 delete marker만 남은 prefix를
**빈 목록**으로 보고해 "다 지웠다"는 오판을 만들기 때문이다 — bucket 설정을 문서 계약에만 맡기지 않고
코드가 확인하게 한 것이다. unversioned bucket에서는 versionId가 `"null"`이라 동작·호출 횟수가 같다.

런타임 role은 **환경별로 다른 role이다**(2026-09-25 실측) — dev WAS는 `laimory-ec2-role`(인라인
`laimory-ec2-s3`), prod WAS 2대는 `laimory-prod-was-role`(인라인 `laimory-prod-was-permissions`)이다.
한쪽에 권한을 넣어도 다른 쪽은 그대로이므로 **IAM 변경은 환경마다 따로 적용한다.**

사진 bucket 권한은 두 role 모두 `s3:PutObject`·`s3:DeleteObject`(객체) + `s3:ListBucketVersions`(bucket)·
`s3:DeleteObjectVersion`(객체)이다(2026-10-15 실측 — 2026-09-25 prod 누락 이후 추가됨). 삭제 경로는 version API를
쓰므로 versioning 여부와 무관하게 이 넷이 필요하다. bucket은 versioning을 켠 적이 없다(Unversioned) — 잘못 지운
객체는 복구할 수 없다. 두 role 모두 **`s3:ListBucket`은 없다**
(implicit deny) — 목록은 version API로만 하므로 필요하지 않다. `ListObjectsV2` 경로를 되살리려면 그
권한을 먼저 추가해야 한다.

같은 bucket의 `{sha256(subject)}/inquiries/{filename}` prefix는 문의 첨부(#518)가 쓴다 — presigned PUT
발급·계정 삭제의 prefix 비우기는 사진과 같은 권한으로 동작한다. 열람은 #529부터 앱 소유자·관리자 모두 무서명 CDN URL이라
**서버 코드는 S3 GetObject를 쓰지 않는다**(presigned GET 발급 코드 제거). 다만 #518 때 관리자 presigned GET용으로
두 role에 넣은 `LaimoryInquiryAttachmentsRead`(`s3:GetObject`, 객체 범위 `*/inquiries/*`, 2026-09-25)는 아직 남아 있다 —
코드 배포 후 환경별 별도 승인으로 제거할 대상이다. 사진 객체(`*/photos/*`)는 두 환경 모두 role에 GetObject가 없다.
⚠️ 권한을 `head-object`로 판정할 때는 **실재하는 객체**를 써야 한다 — `s3:ListBucket`이 없으면 없는 key는
404가 아니라 403으로 돌아와서, 권한이 있어도 거부처럼 보인다.

문의 첨부 열람(#529 — 앱 소유자 상세·관리자 상세 공용)은 사진과 같은 **무서명 CloudFront 고정 URL**
(`https://{PHOTO_CDN_DOMAIN}/{sha256(subject)}/inquiries/{filename}`, `InquiryAttachmentService.cdnUrl`)이다.
2026-09-29 조회로 확인한 전제: distribution은 path별 cache behavior·CloudFront Function·서명(trusted key group)
없이 bucket 하나를 origin으로 서빙하고, bucket 정책의 OAC `s3:GetObject`는 **bucket 전체(`/*`)** 범위다
(실재 `inquiries` 객체가 CDN으로 200, S3 직접은 403). dev·prod는 같은 bucket·distribution을 쓴다.
**제약: OAC 읽기 정책은 `*/inquiries/*`를 포함해야 한다.** `*/photos/*`로 좁히면 서버 에러 없이 앱·관리자의 문의
첨부가 전부 403으로 깨진다. CDN 캐시는 탈퇴 삭제 뒤에도 TTL 동안 사본을 낼 수 있다(사진과 같은 조건).

같은 bucket의 `notices/{filename}` prefix는 공지 썸네일(#560)이 쓴다 — subject namespace 밖이라 계정 삭제
대상이 아니고, 관리자 웹이 서버 발급 presigned PUT으로 올리며 열람은 같은 무서명 CDN URL
(`NoticeThumbnailService.cdnUrl`)이다. 업로드 권한은 기존 role의 `s3:PutObject`(`/*`)로 충분하고(IAM 변경 없음),
CDN 열람은 위 OAC 정책이 bucket 전체 범위라는 전제에 기댄다. 교체 시 이전 객체는 지우지 않는다.
**관리자 웹은 브라우저라 bucket CORS가 필요하다** — 앱 업로드(비브라우저)와 달리 `http://localhost:8081`
(SSM 터널 관리자 origin)에서 S3로 가는 cross-origin PUT은 bucket이 허용해야 한다. 필요한 규칙은 AllowedOrigins
`http://localhost:8081`·AllowedMethods `PUT`·AllowedHeaders `Content-Type`이다. CORS는 bucket 단위라 prefix로 좁힐
수 없지만 권한을 주지 않는다 — 업로드 가능 여부는 key·타입·크기를 고정한 presigned 서명이 정한다.
2026-10-08 조회 시 bucket에 CORS 설정이 없었다(`NoSuchCORSConfiguration`) — 규칙이 없거나 지워지면 서버 에러 없이
관리자 썸네일 업로드만 브라우저에서 차단된다(관리자 웹이 "CORS 설정을 확인하라"는 오류를 띄운다).
실제 bucket, domain, credential 값은 knowledge에 복제하지 않는다.

### Firebase Cloud Messaging (타임라인 완료 푸시·일일 리마인더·크레딧 보상 통지)

- mode는 `noop|firebase`(`app.push.mode`, 기본 noop) — noop에서도 FID 등록 API/DB는 동작하고
  외부 발송만 없다. 알 수 없는 mode는 sender 빈 부재로 기동 실패한다.
- Firebase Admin Java `9.10.0` 고정. 발송 target은 **FID(Firebase Installation ID)**다 — 9.10.0에서
  Send API `fid` target이 추가되고 registration token target이 deprecated돼, 새 코드에서
  `setToken/addToken/addAllTokens`를 쓰지 않는다.
- Android 선행조건: `firebase-messaging 25.1.1+`, manifest
  `firebase_messaging_installation_id_enabled=true`, `onRegistered(fid)`가 준 FID를 등록 API로 업로드.
- sender는 typed `PushMessage`(종류 + 고른 문구 + data)와 FID 목록을 받는다(#314). 문구(title/body 짝)
  후보는 `PushMessageType`이 코드로 소유하고 호출자가 문구를 만들지 않는다. 일일 리마인더는 여러 문구를
  발송 날짜(`Asia/Seoul`)의 `epochDay % 문구 수`로 선언 순서대로 돌린다(#609) — 같은 날은 전원·전 process가
  같은 문구를 받고 이틀 연속 같은 문구는 없다. 결과에 따라 문구가 달라지면 종류를 나누고
  (`TIMELINE_COMPLETION_SUCCESS`/`_FAILED`/`_NO_EVENTS` — 실패는 task에 저장한 실패 분류로 고르며 이벤트 0건
  `-1022`만 `_NO_EVENTS`, #658), 나뉜 종류는 같은 `metricGroup()`을 공유해 발송 metric의
  `type` 차원이 늘지 않는다. 현재 모든 종류가 정보성 통지다 — 일일 리마인더는 기본 ON 일괄 발송이고
  수신거부 수단은 일일 알림 OFF다(#318). 크레딧 보상 통지(`CREDIT_COMPENSATION`, #679)는 운영 SQL로 크레딧을
  수동 지급한 뒤 운영자가 관리자 웹에서 지정한 subject에게 1회 보내는 통지다. 문구는 지급 사실만 담고 수량·이용
  권유가 없으며 data도 없다. 크레딧 사용으로 수익이 없고 지급 사유가 불편 보상이라 정보성으로 판단했다 — 유료
  결제를 도입하면 다시 판단한다. 예정 알림 마스터가 OFF이거나 행이 없는 subject는 제외하고, 중복 발송 방지는
  없다(같은 요청은 다시 발송). subject마다 따로 발송해 결과(수락·거절·기기 없음·알림 꺼짐)를 subject별로 관리자
  응답에 돌려주며, 그 목록은 access log(요청·응답 body, 마스크 안 함)가 감사 기록으로 남긴다 — push 로그에는
  개수만 남긴다. 광고성 알림을
  추가하려면 수신 동의·야간 제한·`(광고)` 표기·무료 수신거부 수단을 함께 도입해야 한다.
- Android TTL은 종류가 정한다(`PushMessageType.androidTtl()`): 기본 1시간(늦은 알림은 polling·재진입이
  대체), 크레딧 보상 통지만 7일(늦게 받아도 의미가 같고 대체 경로가 없음, #679). TTL이 지나면 FCM이 폐기하며
  서버는 알 수 없다. priority는 지정하지 않는다(기본).
- Android 앱은 실행 중 수신(`onMessageReceived`)에서 타임라인 완료 data만 처리하고 알림을 직접 그리지 않는다 —
  data 없는 통지(보상 통지)는 앱이 떠 있는 순간 도착하면 표시되지 않는다. 백그라운드면 시스템이 기본 채널
  (`timeline_draft_completion`)로 그린다.
- 타임라인 완료 발송은 AI callback이 처음 확정한 terminal(SUCCESS/FAILED 모두) 뒤 비동기 best-effort
  1회다. 메시지는 일반 문구 notification + data(`taskId`, `status`) 조합이고 Android TTL 1시간, 기본
  priority다. 타임라인 결과·오류 원문·기록 내용은 싣지 않는다(polling이 권위이자 유실 안전망).
  **예정 알림 마스터를 읽지 않는다** — 사용자가 직접 시작한 작업의 결과 통지라 리텐션 알림 스위치의
  적용 대상이 아니다(#319). 사용자가 이 통지를 끄는 수단은 OS 알림 권한이다.
- FID 등록·해제·callback 발송 대상 조회의 owner는 UUID subjectId다. 인증된 앱 요청은 MVC 경계에서 매핑된
  subject를 쓰고, callback은 Redis task의 subject owner로 FID를 조회한다(raw userId 역조회 없음).
- multicast는 호출당 최대 500 FID chunk(입력 순서 보존)로 나누고 response index로 실패 FID를
  매핑한다. `UNREGISTERED`와 target-level `INVALID_ARGUMENT`만 등록 삭제 대상이다(server-built
  payload 정상은 unit test로 고정). 인증·project mismatch·quota·internal 오류는 삭제 근거가 아니며,
  SDK 내부 재시도 후에도 실패한 전이 오류는 로그만 남긴다(durable retry/outbox 없음).
- 무효 등록 삭제는 발송 대상 조회 snapshot 시각 기준 **조건부**다(`last_registered_at <= snapshot`) —
  지연 도착한 무효 응답이 snapshot 이후 같은 FID로 갱신된 정상 재등록을 지우지 않는다.
- credential은 ADC로만 읽는다 — `GOOGLE_APPLICATION_CREDENTIALS`에 컨테이너 내부 read-only
  service-account JSON **파일 경로**만 두고, JSON 원문을 property/Git/이미지에 넣지 않는다.
  파일은 컨테이너 runtime user(appuser, UID 1001)가 읽을 수 있어야 한다(chown 1001·0400).
  firebase 모드에서 ADC/초기화 실패는 기동 실패다(fail-fast). Admin SDK HTTP timeout은
  기본 0(무한)이라 `FirebasePushConfig`가 connect/read/write 유한값을 강제한다.
- log에는 알림 종류·개수·오류 분류만 남긴다 — FID·subjectId·Firebase 응답 원문·credential 금지.

### AI

현재 외부 production AI adapter는 없다. `noop`과 dev/test `fake`만 있으며 상세 계약은
[AI contract](ai-contract.md)를 따른다.

## Invariants

- 환경변수·property 이름과 역할만 문서화한다.
- token, secret, credential, presigned URL, 실제 provider payload를 log/knowledge에 남기지 않는다.
- server-derived payload field를 client 값으로 덮어쓰지 않는다.

## Known Gaps

- production AI adapter와 delivery retry가 없다.
- 실제 OAuth round trip은 환경별 provider credential과 redirect URI 운영 설정이 필요하다.
- orphan presigned S3 object cleanup은 없다.

## Update When

provider, mode, API call/retry/validation, credential 이름, photo key/CDN materialization 또는 IAM 경계가
바뀔 때 갱신한다.

## Validation

```bash
./gradlew test --tests 'com.laimory.server.auth.*' \
  --tests 'com.laimory.server.geo.*' \
  --tests 'com.laimory.server.timeline.photo.*'
```
