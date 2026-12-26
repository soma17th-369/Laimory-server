# HTTP API Contract

## Scope

HTTP path, versioning, response envelope, error, authentication 표시와 transaction ID 계약을 설명한다.

## Read When

endpoint, DTO, HTTP status, error code/message, OpenAPI annotation 또는 transaction ID 노출을 바꿀 때 읽는다.

## Authoritative Sources

- `com.laimory.server.common.ApiUrls`
- 각 feature의 `*Api.java`, controller, request/response DTO
- `ApiResponse`, `ExceptionType`, `GlobalExceptionHandler`
- `OpenApiConfig`, API/controller/error contract tests
- 실행 중 생성되는 OpenAPI 문서

수동 endpoint·field 목록보다 위 source가 우선한다.

## Current Implementation

### Path spaces

| Prefix | Contract | Current enforcement |
|---|---|---|
| `/api/{version}` | 인증 없는 app-facing public API | public |
| `/s/api/{version}` | server-to-server API, endpoint별 자체 인증 | AI는 단계별 task token, 결제 알림은 Google OIDC 검증 |
| `/a/api/{version}` | bearer-authenticated user API | security chain이 `authenticated()` 강제 — 무토큰/무효 토큰 401 `-2001` |
| `/admin/**` | localhost 운영 UI·API(비버전·공개 OpenAPI 제외) | 실제 admin local port + exact Host, unsafe method는 paired Origin·CSRF·JSON 필수; 다른 connector/비활성은 404 |

`GET /api/{version}/intro`의 URL·response shape는 유지한다. 다만 `app_config`가 정확히 1행이
아니면 내부 불변식 위반 500이며 임의의 첫 행을 선택하지 않는다. 관리자 앱 설정 변경도 같은
exact-one 조회를 사용한다. 관리자 약관의 같거나 낮은 버전·PK 중복은 409 `-3003`,
Origin/CSRF 거절은 403 `-403`이고 이는 앱 약관 동의 gate와 무관하다.

`version`은 `ApiUrls.VERSION` 정규식 path variable을 사용한다. controller는 값을 service로 전달하고
version별 동작은 service가 결정한다. 분기는 문자열 비교 대신 `ApiVersion.of(...)`로 읽어
`isLowerThan` 같은 대소 비교로 쓴다(현재 분기는 AI 입력 조회의 `v2` 미만 `places` 이름 변환 하나다).

Play 활성화 시 보호 operation 38개(timeline 20 + push-registrations PUT/DELETE + push-settings GET·PUT 2종 +
user GET/DELETE + terms agreements GET/POST + initializer GET + onboarding complete POST +
inquiries attachment-uploads POST·접수 POST + 내 문의 목록·상세 GET + credit GET + 상점 GET + 구매 검증 POST)는
`bearerAuth` security requirement와
401 응답을 문서화한다. principal parameter는 operation마다 원칙적으로 하나다 —
콘텐츠·push operation은 hidden `@CurrentSubject UUID subjectId`, 회원 account operation은 hidden
`@AuthenticationPrincipal Long userId`로 주입돼 둘 다 OpenAPI parameter에 나타나지 않는다(클라이언트
입력이 아님). 유일한 예외인 앱 초기화 GET만 온보딩(subject 소유)과 약관 동의 필요 판정(계정 raw
`user_id` 소유)을 함께 반환하므로 두 hidden principal을 받는다(#434). 인증 흐름 상세는
[authentication runtime](../runtime/authentication.md)이 소유한다.

`POST /a/api/{version}/timeline/drafts`의 각 sourceItem은 `startAt` 필수·`endAt` nullable이다(원래
timestamp 계약 — 누락 `startAt`은 lookup·저장·dispatch 전 400/`-400`). `rawId`는 canonical lowercase
UUID(version 무관)만 허용하며 위반은 400/`-400`이다(허용값은 정규화 없이 저장/echo). 지오코딩 대상 고유 좌표
(rawId dedupe·기존 저장 item 제외 뒤 STAY 1개·MOVEMENT 최대 2개 좌표를 dedupe한 수)는 최대 30개이며
초과는 외부 지도 API 호출 없이 400/`-400`이다 — `sourceItems` 배열 길이 제약(`maxItems`)이 아니라
runtime 파생 계산이라 OpenAPI에는 description과 400 응답으로만 표현한다. 지오코딩 부분 실패 허용/거절
경계는 [timeline draft runtime](../runtime/timeline-draft.md)이 소유한다.

`POST /a/api/{version}/timeline/drafts/check`(#594)는 타임라인 생성 가능 확인이다. body `sourceItems`의 원소는
`itemType`·`startAt`(필수)·`endAt`(nullable)만 받고(그 밖의 필드는 무시), 200 `body.creatable`을 반환한다 —
PHOTO·CALENDAR 1개 이상, 위치(STAY·MOVEMENT `endAt − startAt` 합, endAt 없음·역전은 0) 30분 초과, NOTIFICATION
3건 이상, 위치 20분 이상+NOTIFICATION 1건 이상 중 하나면 true이고 HEALTH는 세지 않으며 빈 배열은 false다.
`sourceItems` null·null 원소·`itemType`/`startAt` 누락은 400 `-400`이며 새 error code는 없다. 판정은 받은 목록만 보고
(같은 날 저장된 item·SAVED·크레딧·미래 날짜는 보지 않음) DB·외부 호출·저장이 없다. draft 생성 POST는 이 판정을
강제하지 않는다(클라 버튼 활성화 힌트 전용). `TimelineApi`의 principal 계약에 따라 hidden subject를 받지만 판정에
쓰지 않는다. 조회지만 객체 목록을 body로 받아야 해 POST다(Android HTTP client가 GET body를 거부).

`GET /a/api/{version}/timeline/drafts`는 인증 사용자가 소유한 현재 진행 중(`PROCESSING`) draft 작업의
taskId만 생성 최신순으로 `body.taskIds` 배열에 반환한다. 진행 작업이 없으면 404가 아니라 200과
`taskIds=[]`다. 완료·실패·만료 작업과 타 사용자 작업은 개별 오류 없이 목록에서 제외한다(존재 비노출).
목록은 앱 재진입 시 잃은 taskId를 재발견하는 힌트이고, 각 작업의 최신 상태·결과는 기존 단건 폴링
(`GET .../drafts/{taskId}`)이 권위다. Redis 권위 read·task JSON 해석 실패는 catch-all 500 `-500`이다.

draft 작업이 실패로 끝나면(폴링 FAILED, draft POST의 task 저장 실패·미접수 확정 502 `-1009`) 그 날짜의 DailyRecord가 활성 Event 없는 DRAFT일 때
soft delete된다(#593) — 앱에는 없는 기록이라 날짜 조회는 404 `-404`(`DAILY_RECORD_NOT_FOUND`), 월별·전체 목록에서
빠진다. 결과·실패 보고가 없는 작업은 처리 기한(PROCESSING 시작 3분)에 폴링이 404 틈 없이 FAILED `-1008`이 된다.

`GET /a/api/{version}/timeline/daily-records`는 인증 사용자의 DRAFT/SAVED DailyRecord 전체를
`recordDate DESC, dailyRecordId DESC` 순서로 반환한다. 기록이 없으면 200과 `timelines=[]`다.
`{recordDate}`를 path로 받는 다섯 API(일별 GET·DELETE, `/save`, `/emotion`, `/events`)는 ISO parse에
성공해도 MySQL `DATE` 지원 범위 `1000-01-01`~`9999-12-31`(양끝 포함) 밖이면 service 호출 전에 400 `-400`으로
거절한다(#366 — 신규 error code 없이 기존 `-400`으로 수렴). 미래 날짜 제한은 **draft 생성 POST 하나에만**
있다(요청 `recordTimeZone` 기준 오늘보다 미래면 400). `DailyRecord`를 만드는 경로가 draft 하나뿐이라
이 경계만으로 미래 날짜 record가 생기지 않으므로 `/save`를 포함한 나머지 API는 미래 날짜를 막지 않는다.
`recordDate`와 `recordAt`의 날짜가 다른 것도 계속 정상 계약이다.

하루 단건의 날짜 기반 공개 계약은
`GET /a/api/{version}/timeline/daily-records/{recordDate}`이며 `(request subjectId, recordDate)`가
일치하는 DRAFT/SAVED record를 반환한다. 기존
`GET /a/api/{version}/timeline/daily-records/by-id/{dailyRecordId}`도 같은 응답·소유권 계약으로 동작하지만
Android 전환 동안만 유지하는 deprecated 호환 API다. 없음·비소유는 두 경로 모두 같은 404 `-404`로
은닉하며 `DailyTimelineResponse.dailyRecordId`는 응답에 계속 포함한다. `DailyTimelineResponse`는
non-null `status`(`DRAFT`/`SAVED`)를 포함한다 — 전체·날짜·deprecated ID 단건 조회와 draft polling
SUCCESS `body.result`가 같은 공용 DTO라 네 경로 모두 상태가 일관되게 나간다(상태별 필터는 없다).
필드 순서는 `dailyRecordId`·`recordDate`·`status`·`emotionType`·`events`다. 전체·단건 응답 모두
Event별 연결 Item을 `events[].items[]`에 포함한다.

`GET /a/api/{version}/timeline/monthly-records?year=&month=`는 인증 사용자가 소유한 해당 월(양끝 포함)의
DRAFT/SAVED DailyRecord를 `recordDate` 오름차순으로 반환하는 캘린더용 경량 조회다. 각 항목은
`MonthlyDailyRecordResponse(recordDate, non-null status, nullable emotionType)`이고
`dailyRecordId`·`events`는 싣지 않으며 Event·Item graph를 조회하지 않는다. null 감정은 key 생략이
아니라 명시적 JSON null이다.
기록 없는 월은 404가 아니라 200과 `dailyRecords=[]`다. `year`·`month`는 필수 정수 query parameter이며
`year`는 1000~9999(MySQL `DATE` 지원 범위), `month`는 1~12만 허용한다 — 누락·비정수·범위 밖은 모두
400 `-400`이다. URL·DTO·method 이름에 `calendar`는 쓰지 않는다(Source Item `ItemType.CALENDAR`와 충돌).

`GET /a/api/{version}/timeline/events/{timelineEventId}`는 인증 사용자가 소유한 DRAFT/SAVED record의
Event 하나와 연결 Item을 기존 `TimelineEventResponse`로 반환한다. Event·부모 record 없음과 부모 비소유는
같은 404 `-404`로 은닉하고, Item이 없으면 `items=[]`다.

`TimelineEventResponse`는 일별 목록·단건 조회 모두 nullable `question`(AI가 Event마다 만든 질문)과
nullable `place`·`address`(Event 장소명과 그 주소)를 포함한다. 값이 없으면 `null`이다. `question`·`address`는
사용자 편집 API 입력 계약에 없어 앱이 바꿀 수 없는 읽기 전용 필드이고, `place`는 수동 생성 때 선택 입력으로 받고
생성 뒤에는 아래 장소 지정 API로만 바꾼다.
draft polling SUCCESS의 `result`도 같은 DTO라 그대로 실린다.

장소 후보·대표 좌표(#612)도 같은 DTO의 필드다 — `TimelineEventResponse`를 싣는 응답 전부(기간 목록·일별·by-id·
Event 단건·수동 생성 응답·draft SUCCESS polling)에 실리고, 월별 경량 조회는 Event가 없어 해당하지 않는다.

- `subtitle`: 장소 자리 표시 `{place}`가 든 템플릿일 수 있다. 서버는 저장한 그대로 내려주고, 클라가 표시할 때
  `{place}`를 현재 `place`로 채운다. `title`에는 장소가 없다.
- `latitude`·`longitude`: nullable, 항상 쌍. AI 결과의 1번 장소 후보 좌표(#620), 그것이 없으면 관측 위치(이동은
  도착지)가 초기값이고, 사용자가 수동 생성·
  PATCH·장소 지정에서 좌표 쌍을 보내면 그 값으로 바뀐다(#616). 수동 생성에서 생략하면 null이다. 세 입력 경로는
  `TimelineEventInputRules`의 같은 규칙을 쓴다 — 한쪽만이거나 범위 밖(위도 -90~90, 경도 -180~180, NaN 포함)이면
  400 `-400`이다.
- `placeCandidates: [{name, latitude, longitude}]`: 우선순위 순서, 없으면 `[]`. 장소를 지정한 뒤·SAVED 날에도
  그대로 내려간다. 후보 좌표(#620)는 그 후보 장소의 위치로 항상 쌍이고, 좌표 없는 후보(AI가 생략·#620 이전 후보)는
  `null` 쌍이다. 저장 때 장소 지정 PUT과 같은 규칙으로 검사했으므로 앱이 고른 후보의 이름·좌표를 그대로 PUT에
  보내면 통과한다.
  목록 조회는 event id 묶음으로 후보를 한 번에 읽는다(N+1 없음).

`PUT /a/api/{version}/timeline/events/{timelineEventId}/place` `{"place": "...", "latitude"?, "longitude"?}`는
Event `place`를 교체하고(#612), 좌표 쌍을 함께 보내면 좌표도 교체한다(#616 — 지도로 고른 장소). 좌표를 생략하면
기존 좌표를 유지한다.
`place`는 필수(누락·null·공백뿐 400 `-400`)이고 strip 후 최대 255자다(초과 400). 후보 중 하나인지 검사하지 않고
(직접 입력 허용) 후보 없는 Event에도 호출할 수 있다. 한 transaction에서 소유·활성 Event를 확인(없음·비소유 404
`-404`)한 뒤 `place`(와 보낸 좌표)만 바꾸며 `title`·`subtitle`·`address`·장소 후보는 그대로다 — 지도로 다른
위치를 골라도 `address`는 이전 값으로 남는다(클라 미사용). 같은 값 반복 호출은 결과가
같고, 성공은 `200 + body=null`이다. 기존 PATCH 계약은 바뀌지 않았다 — subtitle PATCH로 `{place}` 템플릿 대신
채운 문장을 보내면 이후 장소 변경이 subtitle에 반영되지 않는다(템플릿 유지 여부는 Android 계약).

`PATCH /a/api/{version}/timeline/events/{timelineEventId}`는 기존 Event 상세 편집 endpoint 하나에서
선택적 `title`·`subtitle`·`startAt`·`endAt`·`eventType`·`memo`·`latitude`·`longitude`와 `photosToAdd`를 처리한다.
`title`·`startAt`·`eventType`은 누락·null이면 유지하며, title 값은 strip 후 1~255자여야 한다.
`subtitle`·`memo`는 누락·null이면 유지, 빈 문자열·공백뿐이면 제거다(subtitle은 strip 후 최대 255자,
memo는 trim 없이 원문 최대 500자). **endAt만 누락·null 모두 비움(단일 시점)**이므로 종료 시각을
유지하려면 현재 값을 보내야 한다. 시간 범위는 transaction 안에서 기존 startAt과 병합한 뒤 검증한다.
`latitude`·`longitude`는 둘 다 보내면 Event 좌표를 교체하고 둘 다 누락·null이면 유지한다(지우는 방법은 없다).
`photosToAdd`는 누락·null·빈 배열 모두 Item 변경 없음이며 비배열은 400이다. 배열 원소는
`rawId`·`startAt`·`endAt`과 PHOTO payload(`filename`, `clientPhotoUri`, `latitude`, `longitude`)만 받는다 —
nullable startAt/endAt은 MySQL 저장 정밀도에 맞춰 초 단위만 허용하며 소수 초는 400이다.
`description`과 `photoUrl`은 입력 계약에 없다. `rawId`는 draft source와 같은 canonical lowercase UUID
규칙이며 위반은 400이다. 대상 Event에 같은 rawId가 이미 연결된 사진은 이미 추가된 것으로 보고 오류 없이 건너뛰며
(같은 PATCH의 재시도 — 나머지 항목은 정상 처리, 응답 200) 그 외는 새 Item이다 — record의 다른 Event나 저장본과
비교하지 않는다(#502). non-empty 추가는 Event/memo 변경과 PHOTO Item/junction 저장을
한 DB transaction으로 commit한다. 성공 응답은
`200 + ApiResponse<Void>`이고 `body=null`이다. 신규 PHOTO의 서버 ID가 필요하면 날짜 기반 DailyRecord 단건 GET으로
권위 상태를 다시 조회한다. 별도 PHOTO 추가 endpoint는 없고
`PUT .../events/{timelineEventId}/memo`도 memo만 교체하는 현재 지원 API이며 성공 응답은 동일하게
`body=null`이다. memo PUT은 필드 부재·null·blank 모두 제거라 PATCH의 null=유지와 다르다.
`photosToAdd`는 삭제 대기 사진과 대조하지 않는다 — filename은 presign마다 서버가 새로 발급하므로
삭제된 사진을 다시 넣는 것은 새 presign·새 filename의 새 사진이다(#500).
기존 operation을 확장한 것이라 이 편집 계약으로 보호 operation 수가 늘지는 않았다.

`DELETE /a/api/{version}/timeline/events/{timelineEventId}`와 날짜 기반
`DELETE /a/api/{version}/timeline/daily-records/{recordDate}`는 soft delete(#568)가 MySQL에서 commit되면 200을
반환한다. 기존 `DELETE /a/api/{version}/timeline/daily-records/by-id/{dailyRecordId}`도 같은 의미로 동작하는
deprecated 호환 API다. 삭제한 Event·하루는 이후 모든 조회·수정에서 없음(404·목록 제외)과 같고, 삭제한 날짜에
다시 draft를 만들면 새 하루 기록이 생긴다. S3 호출이 없으므로 S3 장애와 무관하다. 없음·비소유 404 계약은
유지하고 SAVED record도 삭제할 수 있다. 잘못된 날짜 형식은 400이며, 같은 날짜 작업 중이라는 이유로 `-1016`을
반환하지 않는다.

`DELETE /a/api/{version}/timeline/events/{timelineEventId}/items/{timelineItemId}`는 Event-Item junction
한 줄만 해제한다 — 다른 Event에 연결된 같은 Item은 유지되고, 마지막 참조였으면 고아로 남아 orphan 스위퍼가
S3 사진과 함께 정리한다(#551). 현재 정책상 PHOTO Item만
허용하며 연결된 non-PHOTO는 400 `-1018`이다. Event 없음·비소유·Item 없음·해당 Event 미연결은 구분 없이
404 은닉이고(미연결 non-PHOTO도 404가 우선), SAVED record에서도 해제할 수 있다. 성공 응답은 `body=null`이다.

`POST /a/api/{version}/timeline/daily-records/{recordDate}/save`는 필수 request body
`{"emotionType": "..."}`(허용값 `VERY_HAPPY`·`HAPPY`·`NEUTRAL`·`UNHAPPY`·`VERY_UNHAPPY`)로 하루 감정을
받아 그 날짜의 DRAFT record를 SAVED로 확정한다. 감정과 `status=SAVED`는 같은 조건부 UPDATE 하나로
함께 commit된다(부분 상태 없음). **200이 곧 저장 완료다** — 전이가 commit된 뒤 응답하므로 클라이언트가
기다릴 비동기 작업이 없고 폴링 endpoint도 없다. 저장 후에도 Event PATCH·memo PUT·Event/record 삭제·Item
연결 해제는 계속 허용되며, 같은 날짜 draft append만 기존 `-1003`으로 거절된다. 없음·비소유는 404 `-404`, 이미 SAVED는
409 `-1003`(응답 유실 뒤 재시도한 클라이언트에게 "앞선 저장이 성공했다"는 신호), 잘못된 날짜 형식·
zero-byte body(Content-Type 유무 무관)·`emotionType` 누락/null/미지원 literal·깨진 JSON은 400 `-400`,
body는 있는데 Content-Type이 없거나 JSON이 아니면 415 `-415`다. **새 error code는 추가하지 않았다.**
commit 뒤 서버가 User Memory 갱신을 별도로 진행하지만
그 성패는 이 응답과 무관하며 클라이언트가 조회할 대상이 아니다. ID 기반 deprecated 경로는 만들지 않았다.

`PUT /a/api/{version}/timeline/daily-records/{recordDate}/emotion`(#325)은 저장 완료(SAVED) record의
확정 감정을 필수 body `{"emotionType": "..."}`(save와 같은 5개 literal)로 교체한다. 대상은 SAVED뿐이다 —
DRAFT의 최초 감정 확정은 save API가 계속 담당하며, DRAFT에 요청하면 409 `-1020`
(`DAILY_RECORD_NOT_SAVED`, 신규 code)이다. status는 바꾸지 않고 같은 값 재요청도 멱등 성공이다
(동시 수정은 마지막 commit이 남는다). 성공은 `200 + ApiResponse<Void>`·`body=null`, 없음·비소유는
404 `-404`, 잘못된 날짜 형식·zero-byte body·`emotionType` 누락/null/미지원 literal·깨진 JSON은
400 `-400`, body는 있는데 Content-Type이 없거나 JSON이 아니면 415 `-415`다. save와 달리 User Memory
갱신을 새로 등록하지 않는다(SAVED 후 편집과 같은 정책).

`POST /a/api/{version}/timeline/daily-records/{recordDate}/events`(#326)는 기존 하루 기록에 Event를
수동 생성한다(DRAFT/SAVED 모두, DailyRecord 자동 생성 없음 — 없음·비소유는 404 `-404` 은닉).
`eventType`·`title`·`startAt`만 필수다(누락·null은 Bean Validation으로 서비스 호출 전 400).
`eventType`은 `UNKNOWN` 포함 기존 literal만 받는다. `subtitle`·`endAt`은 누락·null 모두 비움이고,
`memo`는 optional 키다(누락/null/blank는 메모 없음, 그 외 trim 없이 원문 최대 500자).
`photosToAdd`도 optional 키다(누락/null/빈 배열은 사진 없음, 비배열은 400). `place`도 optional 키다
(누락/null/blank는 장소 없음, 그 외 strip 후 최대 255자 — 장소 지정 PUT과 같은 길이 규칙). `latitude`·`longitude`도
optional이며 생략하면 좌표 없음이다. 사진 입력·개수·
rawId 중복 규칙은 Event PATCH와 같으며(새 Event라 사진은 항상 새 Item) PHOTO startAt/endAt의 소수 초도
400이다. Event·PHOTO Item·junction은 한 transaction으로
commit된다. 클라이언트는 presign·S3 업로드 성공 뒤 요청하며 서버는 S3 object 존재를 확인하지 않는다.
사진 수 초과는 400 `-1004`다. 상세 필드 규칙(title strip 1~255자, subtitle strip 최대 255자, endAt은 startAt 이전 불가)은
Event PATCH와 같은 규칙을 공유하며, 시각은 보낸 값 그대로 저장한다(+10분 충돌 보정 없음). 성공은
`200 + ApiResponse<TimelineEventResponse>` — 생성된 `timelineEventId`와 입력을 반영한 Event,
`question`/`address`=null, 연결 PHOTO가 조회 경로와 같은 순서로 포함된 `items`다(사진 없으면
`items=[]`). body는 있는데 Content-Type이 없거나 JSON이 아니면 415 `-415`이고, User Memory 갱신은
새로 등록하지 않는다.

`POST /s/api/{version}/user-memory/updates/{taskId}/result`는 AI가 만든 새 User Memory 문서를 사용자
문서 전체와 교체하는 서버간 endpoint다. 성공·실패가 같은 경로로 오며 `status`가 갈래를 정한다(FAILED도
200 — DB는 바뀌지 않고 작업만 종결된다). draft 흐름과 달리 입력 조회·폴링·별도 callback이 없어 이
호출 하나가 결과 전달과 종료 통보를 겸하고, 그래서 token 재발급 지점도 없다(작업당 token 하나).
`Task-Token` 불일치는 401 `-1002`, 작업 없음·만료·이미 종결·중복 도착은 404 `-1001`, 접수 이후 다른
날짜의 갱신이 문서를 교체했으면 409 `-1017`, 계약 위반(status 누락·SUCCESS인데 문서 없음)은 400 `-400`이다.
**4xx는 전부 재시도해도 달라지지 않는 실패**이고 AI는 이를 재시도 중단 신호로 읽는다.

`/s/api/{version}/timeline/drafts/{taskId}`에는 AI 서버간 endpoint 셋이 있다 — `GET .../input`(정규 AI 입력
반환), `POST .../result`(Event/Item/junction 저장 + 채택 source 삭제), `POST .../callback`(작업 상태 전이).
세 endpoint 모두 현재 단계에서 받은 `Task-Token` header를 검증하고 Redis 내부 `ProcessStage`가 호출
순서를 제한한다. 입력·결과 성공 응답은 후속 요청용 `taskToken`을 body로 반환한다. 토큰 불일치는
401 `-1002`, 작업 없음·만료는 404 `-1001`, 현재 stage와 맞지 않는 입력·결과·callback 또는 상충
terminal callback은 409 `-1017`다. 이미 소비된 token의 재요청은 재시도 창(기본 15s, 첫 요청 도착 기준)
안에서만 멱등 처리된다 — 입력은 같은 입력과 새 result token을, 결과는 같은 결과일 때만
새 callback token을 200으로 반환하며 graph는 다시 쓰지 않는다(응답 shape는 신규 저장과 같다).
창 만료·저장 증거 없음은 401 `-1002`, 선점 중 중복 요청은 409 `-1017`다. 결과도 callback도 없이 처리 기한(3분)이
지나 크레딧 유실 처리가 FAILED로 종결한 task(#565·#593 — token hash 보존)는 일반 terminal task와 같이 응답한다.
계약 상세는 [ai-contract](ai-contract.md)가 소유한다.

`POST /t/api/{version}/timeline/test`는 제거됐다. App Server에 해당 mapping과 AI 호출 구현이 없으므로
기존 활성화 설정을 남겨 두어도 404이고 OpenAPI에 나타나지 않는다. 일반 타임라인 생성·AI 입력 조회·
결과 저장·callback 계약은 그대로다. 폐기 경로의 기존 access-log 마스킹은 잔여 요청의 원문 보호를 위해 유지한다.

`PUT/DELETE /a/api/{version}/push-registrations`는 FID(Firebase Installation ID)를 path/query가 아닌
request body(`firebaseInstallationId`)로 받는다 — access log·프록시 URL에 민감 opaque 식별자가 남지
않게 하는 의도적 계약이다(body는 access log masker가 마스킹). PUT은 등록·갱신·계정 전환 재결합의
멱등 upsert, DELETE는 (owner, FID) 동시 일치 시에만 지우는 멱등 해제다(미존재도 200).
`GET /a/api/{version}/push-settings`와 두 개의 `PUT` (`/enabled`, `/daily-reminder/enabled`)은 푸시
수신 설정의 서버 권위 계약이다(#314, #318). GET은
전체 ON/OFF와 일일 리마인더 ON/OFF·`HH:mm` 시각을 반환한다(순수 조회 — 행 생성은 가입 transaction과
rollout backfill이 소유한다). 행이 없으면 GET·PUT 모두 기본값으로 가리거나 조용한 no-op 없이 500이다 —
기본이 ON이라 가려버리면 "켜짐"이라 답하면서 실제로는 아무것도 발송되지 않는 상태가 된다.
`/enabled`는 **예정 알림 전체 스위치**이며 타임라인 완료 통지는 이 스위치를 따르지 않는다(#319 — 사용자가
직접 시작한 작업의 결과 통지). 종류가 하나뿐인 현재는 마스터 OFF와 리마인더 OFF의 효과가 같다.
일일 리마인더는 기본 ON이고 전체 사용자에게 매일 21:00(`Asia/Seoul`) 일괄 발송한다(#318) — 사용자
조작은 `/daily-reminder/enabled`로 끄고 켜는 것뿐이고, 응답의 `time`은 서버가 고정한 읽기 전용 값이다
(시각 변경 API 없음 — 앱의 "매일 21:00" 안내 문구용). 두 알림 모두 정보성 통지라 별도 수신 동의
절차를 두지 않으며 리마인더의 수신거부 수단은 일일 알림 OFF다 — 영리 목적의
광고성 알림을 추가하려면 정보통신망법 제50조가 요구하는 동의·야간 제한·표기·수신거부 수단을 함께
도입해야 한다.

`GET /a/api/{version}/initializer`와 `POST /a/api/{version}/onboarding/complete`(#382)는 앱 시작 상태의
조회·기록 계약이다. GET은 최상위 `onboardingCompleted`, 약관 그룹 `terms.agreementRequired`(#434),
최상위 `popupNotices`(#553·#560)를 반환하고, POST는 온보딩 완료 값을 `true`로 전이한다.
`popupNotices`는 관리자가 팝업으로 지정했고 숨김이 아닌 공지의 최신 순(`noticeId DESC`) 배열이며
없으면 `[]`다(사용자와 무관한 전역 값). 원소는 `noticeId`·`title`·`thumbnailUrl`(무서명 CDN URL)이고 세 field
모두 non-null이다(팝업 지정은 썸네일이 있어야 한다). 앱이 시작 직후 WebView를 띄우기 어려워 팝업을 제목·썸네일로
네이티브로 그리기 위한 값만 싣는다(#560 — #553의 "id만" 결정을 번복). **원문 URL은 싣지 않는다** — 팝업을 탭하면
앱이 공지 단건 조회로 `contentUrl`을 받고, 그 조회가 404면(응답 뒤 숨겨진 공지) 원문을 열지 않는다.
#553의 `popupNoticeIds`는 prod 출시 전이라 호환 유지 없이 교체했다.
이미 본 팝업의 재노출 방지는 앱이 id로 로컬 기억하며 서버는 관여하지 않는다. 온보딩 완료 값의 단일 권위는 저장된 subject 설정
(`subject_preferences.onboarding_completed`)이며 약관 동의 이력·기록 존재 여부로 계산하거나
자동 동기화하지 않는다 — 약관 개정도 저장된 완료 상태를 되돌리지 않는다. `terms.agreementRequired`는
지금 현재 버전과 같은 major의 동의가 없는 동의 대상 약관(고지 전용 `PRIVACY_POLICY` 제외 5종)의 `(termType, version)`
목록이다 — 빈 배열이면 동의 절차가 불필요하고, 최초 동의와 재동의를 구분하지 않으며, current 문서가 없는
종류는 그 종류만 판정에서 빠진다(종류별 fail-open — seed 누락이 500으로 앱 시작을 막지 않는다). 서버는
이 결과로 다른 요청을 차단하지 않는다 — 진행 차단은 클라이언트 책임이고, 앱은 받은 `(termType, version)`
을 동의 등록에 그대로 회신한다. 일반 앱 API의 완료는 **단방향**이며, 이미 완료한
subject의 반복 POST도 같은 `200 + body=null`로 멱등 성공한다(matched row 기준 — 값이 같아도 0행이
아니다). POST는 request body가 없다: 대상은 언제나 인증 subject 자신이고 바꿀 값도 하나뿐이다. 두
operation 모두 bearer 인증과 `ACTIVE` 회원 검사를 요구한다. 설정 행이 없으면 push 설정과 같은 정책으로 조회·기록
모두 기본값 추정이나 조용한 no-op 없이 500이다 — `false`로 가리면 앱이 온보딩을 다시 태우고 그 완료
요청은 다시 실패한다. GET 응답에 초기 상태가 추가되더라도 기존 field의 의미와 호환성은 유지하며,
그룹(depth)은 미래에도 여러 field를 가질 도메인에만 만든다(응답에 다른 상태를 미리 넣거나 provider 병렬
aggregation framework를 만들지 않는다).

Google Play 활성화 시 아래 세 경로가 추가된다(#684). 잔액은 음수일 수 있다.

- `GET /a/api/{version}/credit/store`는 `title`, `obfuscatedAccountId`와 `sections`를 반환한다. 각 섹션은
  `id/type/data`를 가지며 첫 구성은 BALANCE, PRODUCT_LIST, NOTICE다. 앱은 상품 ID로 Play 가격을 조회한다.
  상품마다 `productId`, `purchaseOptionId`(옵션 ID가 없으면 null), `offerId`(일반 판매는 null)를 함께 반환한다.
  Android는 세 값이 일치하는 Play 항목의 가격과 결제 토큰을 사용한다. 모르는 섹션은 건너뛴다.
  Swagger의 regular는 일반 응답 예시다. promotion의 BANNER·할인·보너스는 앱 개발용 모의 응답에만 있다.
- `POST /a/api/{version}/payments/google-play`는 `purchaseToken`만 받는다. 성공 시 `productId`, `baseCredits`,
  `bonusCredits`(0), `grantedCredits`, `remainingCredits`, `alreadyGranted`를 반환한다. 409 -4001 대기, 400 -4002 취소·무효,
  403 -4003 계정 불일치, 503 -4004 일시 장애, 409 -4005 지급 최종 거절이다. 일시 장애 시 같은 구매를 재확인한다.
- `POST /s/api/v1/payments/google-play/notifications`는 Google 서명 OIDC와 구독·패키지를 검증한다.
  wrapped Pub/Sub 메시지를 받아 처리 완료·중복·테스트에는 HTTP 204, 일시 실패에는 재전송을 위해 5xx를 반환한다.

`GET /a/api/{version}/credit`(#548)은 인증 subject의 남은 크레딧을 `{"remainingCredits": n}`로 반환하는
순수 조회다(평면 필드 하나 — 총량 필드 없음). 행 생성은 가입 transaction과 rollout backfill이 소유하고, 행이
없으면 push 설정과 같은 정책으로 기본값 추정 없이 500이다. 크레딧을 소비하는 작업은 잔액이 그 작업의 비용보다
적으면 403 `-1021`(`INSUFFICIENT_CREDIT`)로 거절된다 — 현재 소비처는 타임라인 draft 생성 하나이며, 차감은 draft
요청 시점이다(#565): `POST /a/api/{version}/timeline/drafts`가 202를 반환한 시점에 잔액은 이미 비용만큼 줄어 있다. 동시
요청도 잔액을 넘지 못한다(잔액 1에서 두 날짜를 동시에 요청하면 하나는 403). 생성이 실패하면 돌려준다 — 폴링이
FAILED면 이미 환불됐고, 502 `-1009`는 AI 미접수가 확정된 경우뿐이라 응답 전에 환불된다. AI 접수 결과를 모르면(UNKNOWN)
POST는 202와 taskId를 돌려주고(#600), 결과가 오지 않으면 PROCESSING 시작 약 3분 뒤 환불된다(그때 FAILED 완료 push가 오고
폴링도 FAILED `-1008`). 유실 처리 전(만료 알림 지연 수 초) 폴링은 아직 PROCESSING이고, 처리가 빠진 경우 PROCESSING 시작 5분 뒤
404 `-1001`이며 이것도 실패로 다룬다.

`GET /api/{version}/credit/costs`(#555)는 작업별 크레딧 비용을 `{"timelineCreation": n}`로 반환하는 **공개**
조회다. 비용은 사용자와 무관한 DB 값(`credit_costs` 행, #558)이라 인증·subject 변환 없이 응답하며, 앱은 이 값으로
"크레딧 N개 사용"을 고지한다 — 앱이 비용을 하드코딩하지 않으므로 비용 변경은 서버의 Flyway migration만으로 끝난다.
사전 검사와 결과 저장 차감이 같은 행을 읽는다(캐시 없음). 비용 행이 없으면 기본값 없이 500이다. 크레딧을 소비하는
기능이 늘면 같은 응답에 평면 필드를 추가한다. 보호 API(`CreditApi`)와
인터페이스를 나눈 것은 principal 없는 보호 operation이 인증 계약 테스트의 형태에 없기 때문이다.

`GET /a/api/{version}/user`는 토큰 응답과 분리된 인증 회원 본인 조회다. 응답 body 필드는 `userId`(회원 행
PK = access token의 `sub`, 항상 존재하는 JSON number — 가명화 subjectId가 아님)와 nullable `nickname`이며,
nickname 값이 없으면 key 생략이 아니라 명시적 JSON null이다. 다른 회원을 선택하는
parameter는 없고, 유효하게 서명된 토큰의 userId에 회원 행이 없으면 무토큰과 같은 401 `-2001`로 수렴해
탈퇴 여부·내부 식별자 존재를 노출하지 않는다. 토큰 response·JWT claim에 회원 정보를 싣지 않는다.

`DELETE /a/api/{version}/user`(#305)는 인증 회원 본인의 탈퇴 접수다. request body는 없고(유효한
bearer 인증이 본인 확인 수단) 첫 성공은 `202 Accepted + body=null`이다 — 202는 논리 탈퇴(이후 이
회원의 모든 `/a/api` 접근·token/refresh 발급 차단), 전체 push 마스터와 일일 알림 OFF, 개인정보 삭제
작업의 durable 접수가 한 DB transaction으로 commit됐다는 뜻이며 MySQL
콘텐츠·Redis·S3의 물리 삭제 완료(#302 worker 책임)를 뜻하지 않는다. **이 transaction은 행을 지우지
않는다**(#367) — refresh 행·push 등록(FID)·두 알림 설정 행은 모두 보존되고, 발송 차단은 삭제가 아니라
OFF로 표현하며, credential 사용·연장 차단은 요청·발급 전 `ACTIVE` 검사가 담당한다(#429·#441 —
필터·발급·회전 모두 commit 후 캐시 evict부터; authentication.md "탈퇴 차단 정책"). 보존 행의 물리
삭제 책임은 #302에 있다. 이미 인증을 통과한 동시 요청은
같은 202로 멱등 수렴하고, commit 뒤 같은 access token의 새 요청은 401 `-2001`로 수렴한다 — 통상은
commit 후 evict로 즉시이나, 캐시 정책상 한시적 stale 통과가 가능하다(시점 보장은 authentication.md
"탈퇴 차단 정책" 소유). 응답을 잃은 앱은 401을 이미 탈퇴된 terminal 결과로 취급한다.
미인증/무효/만료/이미 최종 삭제된 회원도 401 `-2001`로
존재를 노출하지 않는다. 내부
userId/subjectId/jobId는 응답·OpenAPI에 노출하지 않는다. 같은 소셜 계정의 다음 로그인은 과거
데이터·동의와 연결되지 않는 신규 가입으로 진행된다(재가입 차단·전용 오류 코드 없음). **새 error
code는 추가하지 않았다.**

`GET /api/{version}/notices`(#517)는 로그인 전 화면에서도 쓸 수 있는 public 공지사항 조회다
(`PublicNoticeApi` — 보호 operation 목록 밖, bearer 문서 없음). 숨김이 아닌 공지 전체를 최신 순
(`noticeId DESC`)으로 `notices[]`에 담고 각 원소는 `noticeId`·`title`·`contentUrl`·`publishedAt`이다 —
페이지네이션은 없고, 공지가 없으면 404가 아니라 200과 `notices=[]`다. 원문은 응답에 없다(약관과 같은
구조) — `contentUrl`은 게시된 공지 page의 절대 HTTPS URL이고 클라이언트가 WebView로 연다(이미지·서식은
page가 소유하며 Server에는 공지 원문 route가 없다). `GET /api/{version}/notices/{noticeId}`(#553)는 같은
public 단건 조회로 목록 원소와 같은 `NoticeResponse`를 반환하고, 숨김이거나 없는 공지는 404(`-404`),
숫자가 아닌 id는 400이다 — 앱 시작 팝업을 탭했을 때 이니셜라이저 `popupNotices`의 id로 원문 URL을 받는 경로다.
목록 원소와 단건 응답은 아직 같은 타입이므로 단건에만 field를 더하려면 먼저 타입을 분리해야 한다(분리 전에
더한 field는 목록에도 남는다). `publishedAt`은 행의 `created_at`(Asia/Seoul 벽시계, offset 없음)이고 예약 게시는 없다.
등록·수정·숨김·팝업 지정은 앱 API에 없고 localhost 관리자 웹의 `/admin/api/notices`(목록 GET·등록 POST 201·
`PUT /{id}` 제목·URL 전체 교체·`PUT /{id}/visibility` 숨김/재노출·`PUT /{id}/popup` 팝업 지정/해제·
`POST /thumbnail-uploads` 썸네일 업로드 URL 발급·`PUT /{id}/thumbnail` 썸네일 교체)가
소유하며, 숨김이 삭제 역할이라 hard delete 경로는 없다. 팝업 지정은 공지별 토글이라 여러 건을 동시에
지정할 수 있고, 숨김과 독립이다 — 숨긴 팝업 공지는 지정이 남은 채 `popupNotices`와 단건 조회에서 빠지고
다시 노출하면 팝업으로 복귀한다. 지정(`popup=true`)은 썸네일이 없으면 400이고 해제는 항상 허용한다(#560).
썸네일은 앱 사진과 같은 presigned PUT 흐름이다 — 발급(`{contentType, size}` → `{filename, uploadUrl}`, jpg/png/webp·
사진 장당 상한, 위반은 사진과 같은 `-1007`·`-1005`)은 공지와 무관하고, 관리자 웹이 S3 PUT에 성공한 뒤에만
`{filename}`을 저장한다(`{uuidv7}.{ext}` 형식 외 400, S3 실존은 확인하지 않음). 교체만 있고 제거는 없어 지정된
팝업은 항상 썸네일을 가지며, 이전 객체는 지우지 않는다. 관리자 목록은 `thumbnailUrl`(없으면 null)을 싣는다. 관리자 입력 규칙은 title strip 후 1~255자, contentUrl은 host가 있는 절대
HTTPS·최대 512자(약관 등록과 같은 기준)이며 위반은 400이다. **새 error code는 추가하지 않았다.**

`POST /a/api/{version}/inquiries`와 `POST /a/api/{version}/inquiries/attachment-uploads`(#518)는 인증
사용자의 문의 접수 계약이다(`InquiryApi` — hidden `@CurrentSubject UUID subjectId`, 접수 operation 2개).
접수 body는 `email`·`title`·`description`이 필수이고(#530 — 구 `body` 필드는 받지 않는다) `attachmentFilenames`는
optional(누락·null·빈 배열 = 첨부 없음, 최대 3개)이다(분류·채널 필드는 두지 않는다). 누락·형식(`@Email`)·
길이(email 255자, description 2,000자) 위반은 Bean Validation 400 `-400`, title은 앞뒤 공백 제거 후 100자 초과면
`Inquiry.of`가 거절해 같은 400 `-400`(경계 `@Size`는 제거 전 길이를 세므로 두지 않는다), 첨부 filename이 presign 형식(`{uuidv7}.{jpg|png|webp}`)이 아니거나
중복이면 400 `-400`, 3개 초과는 400 `-1004`다. 성공은 `201 + body=null` — 201이 곧 접수 완료이며 응답에
문의 ID를 싣지 않는다(접수 후 앱은 내 문의 목록을 다시 조회하면 되고, 답변은 입력한 이메일로 관리자가 직접 회신한다).
서버는 첨부의 S3 업로드 완료를 확인하지 않고, 같은 내용의 재요청은 새 문의로 접수된다(중복 차단 없음 —
승인된 결정). 첨부 presign은 사진 업로드와 같은 계약(`contentType`·`size` 필수, `size`가 서명의
Content-Length에 바인딩, `-1004`/`-1005`/`-1007`)이되 요청당 최대 3장이고 key prefix가
`{sha256(subject)}/inquiries/`다. 접수 request와 관리자 조회 response는 access log에서 privacy skeleton으로
마스킹된다(ID·처리 시각만 남는다). 관리자 열람·처리는 `/admin/api/inquiries`(목록 GET·상세 GET —
첨부 `viewUrl`은 앱 상세와 같은 무서명 CDN URL(#529)·`PUT /{id}/answered` 처리됨 표시/해제)가 소유한다. **새 error code는
추가하지 않았다.**

`GET /a/api/{version}/inquiries`와 `GET /a/api/{version}/inquiries/{inquiryId}`(#529)는 같은 `InquiryApi`의
"내 문의" 조회다(owner는 `@CurrentSubject` — 클라이언트 입력 아님). 목록은
`{ inquiries: [{ inquiryId, title, status, createdAt, answeredAt }] }`로 **최신 순(`inquiryId DESC`) 최대 50건**
(페이지네이션 없음 — 넘치면 가장 오래된 문의가 빠진다)이고 없으면 200 + 빈 배열이다. 목록은 제목으로 훑는
화면이라 `description`·`email`·첨부를 싣지 않는다. 상세는 평면
`{ inquiryId, title, status, email, description, attachmentUrls, createdAt, answeredAt }`이고, `attachmentUrls`는
접수 요청(PK) 순서의 문자열 배열(첨부 없음 = `[]`)이다 — 사진과 같은 **무서명 CloudFront 고정 URL**
(`https://{PHOTO_CDN_DOMAIN}/{sha256(subject)}/inquiries/{filename}`)이라 만료가 없고, filename은 싣지 않는다.
없는 문의와 다른 사용자의 문의는 `(inquiryId, subjectId)` 한 조회의 빈 결과라 같은 404 `-404`로 존재를
숨기고, 숫자가 아닌 id는 400 `-400`이다. `status`는 저장 컬럼이 아니라 `answered_at`에서 서버가 파생하는
`InquiryStatus`(`RECEIVED` = null, `ANSWERED` = not null)이며 관리자가 처리됨을 해제하면 `RECEIVED`로
되돌아간다(단조 증가 아님). 시각은 Asia/Seoul 벽시계·offset 없음. 두 응답은 access log에서 privacy
skeleton으로 마스킹된다(ID·상태·처리 시각만 남는다). 답변 본문은 여전히 서버에 없다. **새 error code는
추가하지 않았다.**

`GET /api/{version}/terms?termTypes=TERMS_OF_SERVICE&termTypes=LOCATION_BASED_SERVICE_TERMS`(#409)는
로그인 전 화면에서도 쓰는 public 약관 조회다(`PublicTermApi` — 보호 operation 목록 밖, bearer 문서 없음).
`termTypes`는 같은 query key를 반복하는 필수 비어 있지 않은 enum 배열이고 누락·빈 값·중복·미지원 값은
400 `-400`이다. 응답
`terms[]`는 요청 종류별 semantic 최신 버전을 클라이언트가 반복 query에 보낸 순서로 담으며 각 원소는
`termType`·`version`·`title`·`contentUrl`이다.
응답에 약관 원문은 없다(#320) — `contentUrl`은 always-present non-null HTTPS URI이고 클라이언트가
WebView로 연다. 이 값은 문서 행에 저장된 게시 주소를 그대로 내려준 것이지 서버가 규칙으로 만든 값이
아니다(현재 게시 규약은 `https://www.laimory.app/terms/{종류}/{version}`이지만 운영 규약이며 서버가
강제하는 형식은 https 절대 URI뿐이다). 원문 page는 랜딩페이지가 게시하며 Server에는 약관 원문 route가
없다(#418). `version`은 숫자가 아니라 canonical `major.minor` 문자열(`1.0`)이며, 서버는 요청 종류의
후보를 한 query로 읽고 major/minor를 숫자 비교해 current를 고른다(`1.9 < 1.10 < 2.0`). 문서가 없으면
404/500이 아니라 200과
`terms=[]`이고 일부 종류만 유효하면 그 문서만 반환한다. `PRIVACY_POLICY`도 같은 catalog에서
조회하며, 응답에 필수/고지 여부를 나타내는 별도 필드는 없다. 어떤 종류가 동의 대상인지는 API
메타데이터가 아니라 서버 정책이 소유한다(동의 필요 판정의 대상 5종은 `TermAgreementService`의 상수가
소유 — #434).

`POST /a/api/{version}/terms/agreements`(#303)는 동의 일괄 등록이다(`TermAgreementApi` — 회원 account
도메인이라 hidden `@AuthenticationPrincipal Long userId`). body `agreements[]`의 각
`(termType, version)`은 조회 응답 값을 그대로 회신한다. 배열 누락/빈 배열·항목 필드 누락·동일 pair
중복·non-canonical version·미지원 termType literal은 400 `-400`, 하나라도 존재하지 않거나 현재 버전이 아니면 전체 미기록 +
409 `-3002`(재조회 신호)다. 전부 현재 버전이면 한 DB transaction으로 기록하고 성공은 `200 + body=null`
이다. 수락 시각은 서버가 batch당 한 번 캡처한 KST 벽시계이며 같은 버전 재전송은 멱등 성공(최초 수락
시각 불변)이다. 동의 철회 API는 없다. `GET /a/api/{version}/terms/agreements`는 회원에게 남아 있는
전체 동의 이력을 `acceptedAt DESC, termType DESC, version DESC`로 반환한다 — 각 원소는 조회 응답과 같은 문서
필드(`contentUrl`은 동의한 그 버전 행에 저장된 URL이라 이후 게시 규약이 바뀌어도 변하지 않는다) +
`acceptedAt`이고, 이력이 없으면 404가 아니라 200과
`agreements=[]`다. 두 약관 GET response는 access log에서 privacy skeleton으로 마스킹되어 제목과
`contentUrl` 값이 남지 않는다([observability](../operations/observability.md)).

약관 동의 여부는 `/a/api`에서 강제하지 않는다(#436 — 403 `-3001` 미반환). 동의 확인·차단은 가입
flow와 위치정보 사용 시점의 클라이언트 책임이고, 동의 필요 여부는 앱 초기화 GET의
`terms.agreementRequired`(#434)가 알려준다.

### Boundary conventions

- `*Api` interface가 HTTP signature와 OpenAPI annotation을 소유하고 controller가 구현한다.
- controller의 base path는 class-level `@RequestMapping(ApiUrls.*)`으로 선언한다.
- request body는 `...Request`, 외부 response 표현은 `...Response`로 끝낸다.
  service 내부 DTO와 request 안의 domain input element는 domain 이름을 쓸 수 있다.
- controller는 `ResponseEntity<T>`를 반환하고 JPA Entity를 직접 노출하지 않는다.
- controller가 호출하는 service는 응답 DTO를 반환하거나 반환값이 없다(void). controller는 엔티티 인스턴스를
  받지 않고 envelope·wrapper 구성만 한다(관리자 API 포함, 예외 없음, #528). 검증 상수 같은 엔티티 클래스 상수
  참조는 허용한다. 관리자 쓰기는 void(`body: null`)이고 관리자 웹은 쓰기 직후 목록을 다시 조회한다.
  예외는 결과 자체가 응답인 쓰기 둘이다: 공지 썸네일 업로드 URL 발급과 크레딧 보상 통지 발송(#679,
  `POST /admin/api/push/credit-compensation` — body `{subjectIds: [UUID…]}`(비거나 null·UUID 아닌 원소는 400),
  응답 `{requestedSubjects, targets, accepted, acceptedSubjectIds, failedSubjectIds, noDeviceSubjectIds,
  pushDisabledSubjectIds}` — 요청 subject마다 정확히 한 목록에 들어가고 FID는 싣지 않는다). 이 발송은 크레딧을
  지급하지 않는다.

### Response

app-facing success/error는 다음 envelope를 사용한다.

```json
{
  "header": {
    "code": 0,
    "message": ""
  },
  "body": {
    "result": "..."
  }
}
```

- success code는 JSON integer `0`이고 성공 message는 항상 `""`다.
- 조회처럼 반환할 결과가 있는 성공은 typed response를 `body`에 담는다.
- 반환할 결과가 없는 성공도 envelope를 유지하며 `body` key를 명시적 JSON null로 반환한다.
- error code는 기존 번호를 음수화한 JSON integer이고 `body=null`이다.
- `/status`·`/readyz`(actuator readiness)는 infrastructure probe를 위한 plain JSON으로 envelope 밖이다.
- AI callback은 성공 시 body 없는 HTTP 200을 반환한다. callback `errorCode`는 JSON integer다.
- 서버간 AI endpoint(`/s/api`)는 app envelope를 쓰지 않고 typed JSON을 직접 반환한다(에러만 envelope).
- Entity를 직접 반환하지 않고 response DTO를 사용한다.

### Errors

- Boot 관리 ObjectMapper는 enum 숫자 ordinal과 정수 필드의 문자열·빈 문자열·소수 coercion을 거절한다.
  Event·감정·약관·AI 결과/콜백의 enum, AI errorCode와 presign size 등 JSON body 전체에 적용되며,
  query/path parameter의 Spring 타입 변환에는 적용되지 않는다. nullable 정수의 JSON null은 허용한다.
- service는 response를 만들지 않고 exception을 던진다.
- client가 구분해야 하는 domain rejection은 `BusinessException(ExceptionType)`이다.
  각 `ExceptionType`은 공개 `int code`, HTTP status와 access log level을 소유한다. 서로 다른 내부 타입이
  같은 code를 공유할 수 있다(예: `REFRESH_TOKEN_INVALID`/`REFRESH_TOKEN_REUSED` → 둘 다 `-2003`).
  numeric code를 타입으로 되돌리는 전역 lookup은 없고 task/callback 경계만 local allowlist를 소유한다.
- 서비스 입력 규칙 위반은 `IllegalArgumentException`이며 400 `-400`(`VALIDATION_FAILED`)으로 매핑한다.
  생성 DTO의 필수값(eventType·title·startAt)과 감정 수정 DTO의 emotionType은 `@NotNull` +
  `@Valid @RequestBody`로 검사한다. 실패는 `MethodArgumentNotValidException`을 거쳐
  400 `-400`(`MVC_REQUEST_REJECTED`)이며 공개 메시지는 같은 `ERROR_0400`이다.
  PATCH는 전 필드 optional이므로 필수 제약이 없고, 공백·길이·시간 관계는 서비스가 계속 소유한다.
- `ResponseStatusException`을 domain service에서 사용하지 않는다.
- 내부 invariant failure는 catch-all 500 `-500`(`UNEXPECTED_ERROR`)으로 처리한다.
- MVC 표준 예외·RSE 브리지는 framework가 정한 HTTP status를 그대로 보존하고 envelope code만
  `ExceptionType.fromStatus` 폴백으로 정한다(406이 `-400`과 함께 나갈 수 있음).
- 새 code block을 할당할 때 기존 번호 블록을 보존한다. domain block 숫자는 HTTP status와 무관하며
  status는 enum field가 결정한다. `1006`, `1010`, `1012`, `1016`, `1019` 번호는 재사용하지 않는다(`1019`는 #501에서 제거된 삭제 job 409).
- 새 error는 `ExceptionType`에 code/status/logLevel을 추가하고 기본·ko·en message bundle을 함께 추가한다.
  같은 공개 code의 새 내부 원인은 새 타입으로 구분할 수 있지만 같은 status/message를 유지한다.
- message bundle 문구는 client에게 직접 노출되는 짧은 사용자 문구로 쓰고 내부 진단·운영 지침을 넣지 않는다.
  client는 message가 아니라 code로 분기한다. bundle key는 numeric code에서 `ERROR_XXXX`로 계산하므로
  같은 code는 같은 message를 사용한다(bundle key는 외부에 노출하지 않음).
- 사용자 입력을 message argument에 넣지 않는다.

### Transaction ID

서버가 요청마다 UUIDv7 transaction ID를 새로 만든다. client 제공값은 재사용하지 않는다.
외부 노출은 HTTP response header `Transaction-Id`뿐이며 envelope에는 넣지 않는다.

## Invariants

- API contract 변경은 `*Api`, DTO, controller/handler, OpenAPI와 tests를 함께 확인한다.
- error message보다 code가 client 분기 기준이다.
- log 정책(무엇을 남기고 무엇을 금지하는지)은 [observability](../operations/observability.md)가 소유한다.
- `/a/api`를 현재 enforcement만 보고 public API로 재정의하지 않는다.

## Known Gaps

- exhaustive generated API reference는 없으며 runtime OpenAPI가 field-level source다.

## Update When

prefix/versioning, endpoint signature, DTO/envelope, error mapping, authentication 표시 또는 transaction ID가
바뀔 때 갱신한다.

## Validation

```bash
./gradlew test --tests '*ControllerTest' --tests '*ApiTest' --tests '*Error*Test'
```
