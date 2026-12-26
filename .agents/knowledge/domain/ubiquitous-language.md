# 용어 사전

## Scope

Laimory의 도메인 용어와 사용 금지 표현의 단일 기준이다.
상태는 `현재 구현`, `부분 구현`, `미구현`, `목표 계약`으로 구현 현실을 구분한다.

## Read When

도메인 개념·상태·필드·API·클래스·변수 이름을 만들거나 바꿀 때 읽는다.

## Authoritative Sources

- timeline/auth/user의 entity, enum, DTO, service와 tests
- `src/main/resources/db/migration/*.sql`
- `*Api.java`, security/OpenAPI config
- [Timeline draft runtime](../codebase/runtime/timeline-draft.md)
- [Authentication runtime](../codebase/runtime/authentication.md)
- [AI contract](../codebase/interfaces/ai-contract.md)

## 일일 기록

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 일일 기록 | Daily Record | 현재 구현 | 한 콘텐츠 subject의 특정 날짜 기록이다. 활성 기록은 `subject_id + record_date`가 유일하다(삭제 기록은 soft delete로 남는다, #568). |
| 기록 날짜 | Record Date | 현재 구현 | 일일 기록의 대상 날짜다. 클라이언트가 draft 요청에 명시한 선택 날짜가 단일 권위이며, 서버는 계산·보정 없이 DailyRecord 조회·선생성에 그대로 쓴다(과거 정오 경계 파생은 #164에서 삭제). 허용 범위는 MySQL `DATE`와 같은 `1000-01-01`~`9999-12-31`(양끝 포함)이고 범위 밖은 400 `-400`이다(#366). 미래 날짜는 하루 기록을 실제로 만드는 draft 생성에서만 거절하며(요청 record timezone 기준 — 서버 zone이 아니다), `DailyRecord` 생성 경로가 그 하나뿐이라 이 경계만으로 미래 record가 생기지 않는다. save·조회·삭제·감정 수정·Event 생성에는 미래 제한이 없다. `recordAt`과 날짜가 달라도 되는 계약은 유지된다. |
| 기록 시각 | Record At | 현재 구현 | 사용자가 실제로 기록을 만든 벽시계 시각(`recordAt`)이다. timezone(`recordTimeZone`)과 함께 역산용 메타데이터로만 저장하며 서버는 아무것도 파생하지 않는다 — 기록 날짜와 날짜가 달라도 된다(다음날 아침에 쓴 어제 일기). |
| 하루 감정 | Emotion Type | 현재 구현 | 하루 전체의 5단계 감정 enum(`VERY_HAPPY`~`VERY_UNHAPPY`)이다. draft에서는 NULL이고, save API의 필수 body `emotionType`이 `SAVED` 전이와 같은 조건부 UPDATE로 최초 확정한다. 확정 후에는 `PUT .../daily-records/{recordDate}/emotion`이 SAVED record의 감정만 교체한다(status 불변·멱등, DRAFT는 409 `-1020`, User Memory 재enqueue 없음). 저장 전 DRAFT·과거 SAVED 행의 NULL은 정상값이며(backfill 없음) 이벤트별 감정은 없다. |
| 작성중 | Draft | 현재 구현 | draft 요청 시 선생성되거나 사용자가 아직 편집 중인 일일 기록 상태 `DRAFT`다. 생성이 실패한 task의 record가 활성 Event 없는 DRAFT면 `modified_by='ai_failed'`로 soft delete해 그 날짜는 없는 기록이 된다(#593). |
| 작성완료 | Saved | 현재 구현 | `SAVED` enum, 같은 날짜 draft append 거부(`-1003`), 그리고 사용자가 필수 `emotionType` body와 함께 `DRAFT→SAVED`로 전환하는 `POST .../daily-records/{recordDate}/save`가 모두 있다. Event 수정·메모·삭제(Event/DailyRecord)·Event-Item 연결 해제는 SAVED에서도 허용된다. 전이는 하루 감정과 함께 동기 커밋이라 200이 곧 저장 완료이고, 뒤따르는 User Memory 갱신은 별개 흐름이다. |

## 타임라인 이벤트

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 타임라인 이벤트 | Timeline Event | 현재 구현 | 사용자에게 보이는 하루 타임라인의 이벤트 단위다. 생성 경로는 둘이다 — AI draft 결과 저장과, 기존 하루 기록에 대한 수동 생성(`POST .../daily-records/{recordDate}/events`, DRAFT/SAVED 모두 허용). 수동 생성 Event는 `question`/`address`가 항상 null이고 장소 후보가 없으며(`place`·좌표는 선택 입력 — #616) optional `photosToAdd`로 PHOTO Item을 함께 연결할 수 있다(없으면 `items=[]`; 생성 뒤 Event PATCH로 추가하는 경로도 유지). |
| 이벤트 타입 | Event Type | 현재 구현 | Event 자체의 분류다. Item Type(source 종류)과 독립이며 서로 변환·추론하지 않는다. `TimelineEventType` enum: `WAKE_UP`(기상), `SLEEP`(수면), `MOVEMENT`(이동), `CALENDAR_EVENT`(캘린더 일정), `MEAL`(식사), `PHOTO_MOMENT`(사진 기반 순간), `MEETING`(미팅), `CLASS`(수업), `WORK`(업무), `EXERCISE`(운동), `SOCIAL`(사회 활동), `REST`(휴식), `STAY`(머무름), `SHOPPING`(쇼핑), `CULTURE`(문화생활), `ERRAND`(개인적인 용무), `UNKNOWN`(분류할 수 없음). `UNKNOWN`은 기존 데이터·구버전 writer 컬럼 생략·AI 미판별의 fallback sentinel이다. AI가 어떤 입력을 어떤 타입으로 분류하는지(경계·우선순위)는 미구현·별도 결정이다. |
| 제목 | Title | 현재 구현 | 이벤트의 대표 문구다. AI 결과를 서버가 저장하며 사용자가 편집할 수 있다. 장소를 담지 않는다(#612). |
| 부제목 | Subtitle | 현재 구현 | 이벤트의 보조 설명이다. nullable이다. 장소 자리에 자리 표시 `{place}`를 담은 템플릿일 수 있다(#612). |
| 장소 자리 표시 | Place Placeholder | 현재 구현 | subtitle 안의 `{place}` literal(`TimelineEvent.PLACE_PLACEHOLDER`)이다. DB·앱 응답에는 그대로 두고, 클라가 표시할 때와 User Memory 전달 DTO에서 현재 `place`로 채운다. |
| 장소 | Place | 현재 구현 | Event당 하나의 장소명(`place`)이다. AI 결과 저장이 초기값을 채우거나(장소 후보가 있으면 1번 후보) 수동 생성이 선택 입력으로 받고, 사용자가 장소 지정 PUT으로 바꾼다. source item payload의 복수 `places`(주변 장소 목록)와 다른 개념이다. |
| 장소 후보 | Place Candidate | 현재 구현 | 장소가 애매한 Event에 AI가 우선순위 순서로 준 후보 장소명과 그 장소의 좌표(`timeline_event_place_candidates`, 응답 `placeCandidates[{name, latitude, longitude}]`)다. 순서 = id 순서 = 우선순위다. 좌표는 선택이며 항상 쌍이다(#620). 장소를 지정해도 남으며 Event 삭제 때만 지운다. |
| 장소 지정 | Place Assignment | 현재 구현 | `PUT .../events/{timelineEventId}/place`로 Event `place`를 바꾸는 사용자 행위다. 후보 중에서 고르거나 직접 입력할 수 있고, 지도로 고르면 좌표 쌍도 함께 바꿀 수 있다(#616). "후보 해소·선택 완료" 같은 상태는 없다. |
| 이벤트 좌표 | Event Coordinates | 현재 구현 | Event 대표 좌표(`latitude`·`longitude`)다. AI 결과의 1번 장소 후보 좌표, 그것이 없으면 AI가 준 관측 위치(이동 Event는 도착지)가 초기값이고(#620), 사용자가 수동 생성·Event PATCH·장소 지정에서 보낸 좌표로 바뀐다(#616). 항상 쌍이다. |
| 질문 | Question | 현재 구현 | AI가 이벤트마다 생성해 사용자에게 되묻는 문장이다. AI 결과 저장에서만 채워지는 nullable 값(trim 후 최대 255자, 공백은 null)이며 일별·단건 조회 응답에 그대로 실린다. 사용자 편집 API와 답변 저장은 미구현이다. |
| 메모 | Memo | 현재 구현 | 사용자가 이벤트에 남기는 텍스트다. Event PATCH에서 선택적으로 작성·수정·제거한다 — 필드 부재·null은 변경 없음, 빈 문자열·공백뿐이면 제거, 그 외는 trim 없이 원문 저장(최대 500자 — User Memory 갱신 접수 계약의 상한). PUT memo endpoint는 다른 필드 없이 memo만 교체하며, 필드 부재·null·blank 모두 제거라는 점이 PATCH와 다르다. 두 편집 API 모두 성공 시 `body=null`을 반환한다. |
| 이벤트 시작 시각 | Start At | 현재 구현 | 이벤트 시간 범위의 시작이다. 필수이며 읽을 때 정렬 기준이다. |
| 이벤트 종료 시각 | End At | 현재 구현 | 이벤트 시간 범위의 끝이다. 단일 시점이면 nullable이다. |

## 타임라인 아이템

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 타임라인 아이템 | Timeline Item | 현재 구현 | 채택된 draft source item을 최종 저장한 독립 행이다. `rawId`를 보존하며 Event와는 junction(`timeline_event_items`)으로만 연결된다 — 한 Item이 여러 Event에 공유될 수 있다(N:M, 같은 Daily Record 안에서만). 공유는 AI 결과 저장이 여러 Event가 채택한 source를 1행으로 만들 때만 생기고, 수동 PHOTO 추가는 항상 새 Item을 대상 Event에만 연결한다(#502). |
| 아이템 타입 | Item Type | 현재 구현 | `PHOTO`, `CALENDAR`, `STAY`, `MOVEMENT`, `HEALTH`, `NOTIFICATION` 중 하나다. DB `item_type`이 권위 필드다. |
| 아이템 시작 시각 | Start At | 현재 구현 | 아이템이 발생한 시작 시각이다. |
| 아이템 종료 시각 | End At | 현재 구현 | 기간형 아이템의 종료 시각이며 단일 시점이면 nullable이다. |
| 페이로드 | Payload | 현재 구현 | HTTP 입력·enrich에서는 sealed `TimelineItemPayload` subtype을 사용한다. staging/final DB와 response pass-through에서는 `JsonNode` JSON을 사용한다. |

## 소스 아이템

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 소스 아이템 | Source Item | 현재 구현 | Android가 보낸 draft 입력 개념이다. `SourceItemDto`는 비-entity 입력 표현이고, 서버는 이를 `TimelineDraftSourceItem` staging entity로 저장한다. |
| 소스 아이템 ID | Source Item ID | 현재 구현 | `timeline_draft_source_items.timeline_draft_source_item_id` PK다. 서버 내부 행 식별자이며 AI에는 노출하지 않는다(AI는 `rawId`로만 식별한다). |
| 원본 데이터 ID | rawId | 현재 구현 | 클라이언트 원본 식별자다. payload 밖 `raw_id` column에 저장해 dedupe한다. 서버는 canonical lowercase UUID(8-4-4-4-12, version 무관 — 형식 규칙은 `RawIds`가 단일 정의)만 허용하고 그 외는 400이다. Android는 전 itemType에서 lowercase UUIDv4를 발급하고 서버 Swagger 예시는 v7이라 version은 고정하지 않으며, 허용값은 정규화 없이 그대로 저장/echo한다. staging은 `(task_id, raw_id)` UNIQUE, final은 유일 constraint가 없다. Draft는 API 사전 제외 + AI write 직전 재검사로 방어하고, 수동 PHOTO 추가(Event PATCH·Event 생성 POST)는 request 첫 항목 우선 dedupe 뒤 대상 Event에 같은 rawId가 이미 연결돼 있으면 그 항목을 오류 없이 건너뛰고(응답 200), 아니면 새 Item이다(record의 다른 Event·저장본 비교 없음, #502). |
| 타임라인 생성 가능 확인 | Draft Check | 현재 구현 | draft 생성 전에 받은 source item의 종류·시각만으로 타임라인을 만들 수 있는지(`creatable`) 판정하는 것이다(`POST .../timeline/drafts/check`, `TimelineDraftCheckService`, #594). 클라 생성 버튼 활성화 힌트이며 draft 생성은 이를 강제하지 않는다. |
| 채택된 소스 아이템 | Accepted Source Item | 현재 구현 | AI가 결과에서 Event에 연결한 staging source item이다. 서버 결과 저장 transaction에서 Timeline Item이 되며 같은 transaction에서 staging 행이 삭제된다. |
| 누락된 소스 아이템 | Omitted Source Item | 현재 구현 | AI가 채택하지 않아 staging에 남는 source item이다. 최종 item으로 저장하지 않으며 retention cleanup이 정리한다. |

## Payload 타입

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 아이템 페이로드 | Timeline Item Payload | 현재 구현 | HTTP input/enrich에서 쓰는 sealed payload 공통 interface다. |
| 사진 페이로드 | Photo Payload | 현재 구현 | final JSON은 `filename`, `clientPhotoUri`, 좌표, nullable 설명, 서버 지오코딩 enrich(`address`·`places`)와 서버가 만든 `photoUrl`을 담는다. `address`/`places`는 좌표가 있는 draft 사진에만 채워진다 — Event PATCH와 Event 생성 POST의 수동 PHOTO 입력은 enrich 경로를 타지 않아 두 필드가 없고, `filename`·`clientPhotoUri`·좌표만 받아 `description=null`로 저장한다. 해당 입력에는 `photoUrl`도 없으며 서버가 subjectId와 filename에서 생성한다. |
| 일정 페이로드 | Calendar Payload | 현재 구현 | 일정 제목, 위치 텍스트, 설명, 종일 여부를 담는다. |
| 머문 곳 페이로드 | Stay Payload | 현재 구현 | 필수 좌표와 서버 파생 주소·주변 장소·머문 시간 텍스트를 담는다. |
| 이동 페이로드 | Movement Payload | 현재 구현 | `start`/`end` endpoint, `transports`, `distanceMeters`를 담는다. |
| 이동 끝점 | Movement Endpoint | 현재 구현 | 출발·도착의 필수 좌표와 서버 파생 주소·주변 장소를 담는 중첩 값이다. |
| 이동수단 | transports | 현재 구현 | 단일 문자열 이동수단 분류다. |
| 주소 | address | 현재 구현 | 서버가 reverse geocoding한 nullable 주소다. 지번 우선, 없으면 도로명이며 client 값은 무시한다(#627). #627 전 저장본은 도로명 우선이라 두 형식이 공존한다. JSON key 생략(NON_NULL)은 noop 미연동, 정상 조회했으나 주소 부재, 허용된 지오코딩 실패 좌표 세 경우 모두 가능하다 — wire에 실패 marker는 없고 내부 구분은 서버 outcome/metric이 담당한다. |
| 주변 장소 목록 | places | 현재 구현 | 거리순 주변 장소(`NearbyPlace` — `{name, latitude, longitude}`, 좌표 필수) 배열이다(#620). 저장본에는 #620 이전에 저장된 이름 문자열 원소가 남아 있다. NULL은 noop으로 JSON key 생략, 빈 배열은 정상 조회했으나 장소 없음 또는 허용된 지오코딩 실패 좌표다(wire 구분 없음). client 값은 무시한다. |
| 주변 장소 | Nearby Place | 현재 구현 | 주변 장소 목록의 원소(`NearbyPlace`)다. 이름과 그 장소의 좌표를 갖는다 — keyword 검색 장소는 카카오 장소 좌표, 건물명은 조회한 관측 좌표다. Event의 장소 후보와 다른 개념이다. |
| 머문 시간 텍스트 | durationText | 현재 구현 | 서버가 `startAt/endAt`으로 계산한 텍스트다. client 값은 받지 않는다. |
| 건강 페이로드 | Health Payload | 현재 구현 | 걸음 수 지표와 단위 포함 text `value`를 담는다. 측정 구간은 item envelope에 있다. |
| 건강 지표 | Health Metric | 현재 구현 | 신규 입력은 걸음 수 `STEPS` 하나만 허용한다. 기존 staging/final payload는 `JsonNode`로 읽으므로 과거 JSON 조회에는 enum 역직렬화를 요구하지 않는다. |
| 알림 페이로드 | Notification Payload | 현재 구현 | `appName`, `title`, `text`를 담으며 title/text 중 하나 이상이 필요하다. |

## 사진 업로드와 서빙

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 파일명 | filename | 현재 구현 | DB에 저장하는 `{uuidv7}.{jpg|png|webp}` 형식의 최소 사진 식별자다. |
| 클라이언트 사진 URI | clientPhotoUri | 현재 구현 | 기기 로컬 URI다. 서버는 해석하지 않고 저장·echo하며 `photoUrl`과 다른 layer다. storage redaction에서 원문을 보존하는 유일한 제외 필드지만, AI 입력 조회 응답에서는 값 전체를 `[REDACTED_DEVICE_URI]` 고정 token으로 치환한다(DB·앱 응답은 원문). |
| 전체 객체 키 | Full Object Key | 현재 구현 | 서버가 `{hex(SHA-256(subjectId canonical 16 bytes))}/photos/{filename}`으로 파생하는 S3 key다. 활성 PHOTO payload에는 filename만 저장한다. orphan 스위퍼는 저장된 `photoUrl` path에서 이 key를 복원해 S3 삭제를 요청한다(#551). |
| 사진 URL | photoUrl | 현재 구현 | `https://{cdnDomain}/{full object key}` 형태로 materialize해 payload에 저장한다. CDN domain·key 규칙 변경에는 backfill이 필요하다. |
| presigned 업로드 발급 | Presigned Upload | 현재 구현 | content type과 length를 서명에 묶은 PUT URL과 filename을 발급한다. |

## AI 타임라인 이벤트 생성

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| AI 접수 요청 | AI Dispatch Request | 현재 구현 | `POST /v1/timeline` body(`taskId`·`taskToken`·`dailyRecordId`·offset `window`)다. source item은 싣지 않고 AI가 토큰으로 입력 조회 API를 호출한다. 필드명은 AI 규격이 명명 권위인 contract fixture다. |
| AI 작업 입력 | AI Task Input | 현재 구현 | 서버가 소유하는 정규 AI 입력이다(`GET /s/api/{v}/timeline/drafts/{taskId}/input`). 기록 날짜·timezone·타임라인 윈도우·source item과 task owner의 User Memory(치환본, 없으면 null)를 담고 DB 식별자와 사용자 ID는 노출하지 않으며, 시각은 record timezone offset ISO-8601이다. |
| AI 생성 결과 | AI Result | 현재 구현 | AI가 만든 Event, Event별 nullable 질문·장소(`place`)·주소(`address`)·대표 좌표·장소 후보와 각 Event가 채택한 `rawId` 목록이다(`POST .../result`). `place`는 AI가 Event 단위로 고른 단수 장소명이라 source item payload의 복수 `places`와 이름·의미가 다르다. 서버가 검증·정규화해 Event/Item/junction으로 저장하고 채택 source를 삭제한다. confidence·추론 설명 등 저장하지 않는 출력은 계약에 없다. |

## 비동기 작성 작업

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 작성 작업 | Draft Task | 현재 구현 | DRAFT daily record를 비동기로 만드는 작업 resource다. POST가 즉시 반환하고 상태는 Redis에 둔다. |
| 작업 ID | Task ID | 현재 구현 | UUIDv7 작업 식별자다. polling URL과 callback path에 사용한다. |
| 작업 상태 | Task Status | 현재 구현 | `PROCESSING`, `SUCCESS`, `FAILED` 중 하나다. |
| AI 작성 콜백 | AI Draft Callback | 현재 구현 | 결과 저장을 마친 뒤(또는 실패했을 때) 보내는 status-only 알림이다. body는 `{status,errorCode,error}`이고 `errorCode`는 AI 자체 실패 코드(양수 JSON integer)다 — 이벤트 0건 `1211`만 FAILED `-1022`, 그 밖은 `-1008`로 저장한다(#658). 서버는 Redis terminal 저장(native `SET XX PX 24h`)과 완료 푸시만 한다. SUCCESS는 `CALLBACK_PENDING`, FAILED는 결과 저장 전 stage에서만 받되 결과 선점(`claimedAt`) 중에는 `-1017`로 거절하며, 같은 terminal 재전송은 200·상충은 `-1017`, write 시점 만료는 `-1001`이다. |
| 작업 토큰 | Task Token | 현재 구현 | 서버간 각 단계가 현재 요청을 인증하는 opaque 256-bit bearer token이다. dispatch가 최초 token을 전달하고 입력·결과 성공 응답이 다음 token을 body로 반환한다. 원문은 저장·로그하지 않고 Redis task에 현재 SHA-256 hash만 보존해 매 요청 검증한다. |
| 접수 경로 | Dispatch Route | 현재 구현 | draft task의 AI 접수를 언제·어디서 하는지(#515, `TimelineDispatchSubmitter`, `app.ai.dispatch.timeline.route`)다. `inline`(기본)은 요청 스레드에서 바로 접수하고, `queue`는 접수 대기열에 적재해 worker가 접수한다. 누구에게 보내는지(`app.ai.mode`)와 독립이다. |
| 접수 대기열 | Dispatch Queue | 현재 구현 | `queue` 경로의 SQS Standard 대기열(#515)이다. 메시지에는 식별자·offset window만 싣고 token을 싣지 않는다. TIMELINE 전용이며 User Memory는 쓰지 않는다. |
| 접수 대기 예산 | Dispatch Queue Wait Budget | 현재 구현 | 적재된 task가 worker의 접수를 기다릴 수 있는 상한(#515, `DISPATCH_QUEUE_WAIT_BUDGET`, 60s, `processingStartedAt` 기준)이다. 넘기면 접수하지 않고 미접수 확정으로 종결한다. 큐 경로의 처리 기한·PROCESSING TTL은 이만큼 길다. |
| 세션 생성 limiter | Session Creation Rate Limiter | 현재 구현 | AgentCore 새 세션 생성률(계정·리전 25 TPS)을 인스턴스 합산으로 지키는 Redis 250ms 창 카운터(#515)다. TIMELINE worker와 User Memory 배치가 접수 전에 허가를 받는다. |
| 처리 단계 | Process Stage | 현재 구현 | PROCESSING task의 서버간 처리 순서를 제한하는 Redis 내부 상태다. 큐 경로는 `DISPATCH_PENDING`(적재 뒤 접수 전, 원문 없는 token의 hash)에서 시작해 worker가 접수 직전에 `INPUT_PENDING`으로 전이한다(#515). `INPUT_PENDING → RESULT_PENDING → CALLBACK_PENDING`이며 외부 polling status에는 노출하지 않는다. token hash와 함께 native `SET XX KEEPTTL` write로 전이한다 — 최초 PROCESSING 만료 시각을 보존하고 만료 task를 부활시키지 않는다. |
| 타임라인 윈도우 | Timeline Window | 현재 구현 | 클라이언트가 draft 요청에 지정한 AI 이벤트 생성 범위(`timelineWindow.startTime/endTime`)다. 서버는 필수값과 `startTime < endTime`만 검증하고, Redis에는 local 원본을 보존하며 AI 입력 조회 응답에서 record timezone 기반 offset ISO(`window.startAt/endAt`)로 변환해 내보낸다. 기록 날짜·기록 시각과 독립이며 상호 정합성은 검증하지 않는다. |
| 작업 시작 시각 | Processing Started At | 현재 구현 | 전처리(검증·dedupe·enrich·선생성+staging 커밋)를 마치고 Redis PROCESSING task를 저장하기 직전에 캡처하는 Server 절대 시각(`processingStartedAt`, UTC Instant)이다. `recordAt`(클라 기록 시각)과 무관하고 PROCESSING 전용이다 — terminal 전이 시 폐기한다. |
| subject별 진행 작업 index | Subject Processing Index | 현재 구현 | subject별 진행 중 draft 작업 조회 보조 sorted set(`timeline:draft-task:user:{canonicalUuid(subjectId)}:processing`, member=taskId, score=작업 시작 시각 epoch ms)이다. task JSON의 status/owner가 유일한 권위이며 index는 후보일 뿐이다 — 최초 PROCESSING 생성 때 ZADD(+PEXPIRE 5분 — PROCESSING TTL), terminal 전이 때 ZREM하며(중간 stage write는 index 무명령) 실패 시 같은 의도의 명령을 한 번 재시도한다. 목록 API도 후보마다 JSON을 검증하고 만료·terminal·타인 소유 member를 lazy 정리한다. key TTL은 새 task 생성마다 5분으로 다시 걸리는 inactivity cleanup이다. |
| 작업 대기 경과 시간 | Elapsed Seconds | 현재 구현 | PROCESSING polling 응답의 `elapsedSeconds`(완료된 초, 0 이상 int64)다. 작업 시작 시각부터 polling 관측 시각까지다. SUCCESS/FAILED에서는 필드를 생략한다. |
| 처리 기한 | Processing Deadline | 현재 구현 | draft task가 결과·실패를 보고해야 하는 기한(`TimelineTaskService.PROCESSING_DEADLINE`, 3분)이다(#593). 유실 타이머 TTL이며 AI 접수 대기 상한은 그 절반 미만이어야 한다. task key 수명인 PROCESSING TTL(5분)과 구분한다 — key는 기한 뒤에도 남아 유실 처리가 task를 읽는다. |
| 유실 타이머 | Loss Timer | 현재 구현 | 크레딧을 차감한 draft task의 유실을 감지하는 값 없는 Redis key다(#565, `timeline:draft-task:loss-timer:{taskId}`, TTL = 처리 기한 3분 — timeline 소유). 결과 저장·환불로 정상 종결한 경로가 지우므로 만료(keyspace `expired` 알림)는 결과도 실패 보고도 없이 끝난 task에서만 온다. |
| 유실 처리 | Loss Handling | 현재 구현 | 유실 타이머 만료를 받은 서버들 중 유실 처리 잠금(`timeline:draft-task:loss-lock:{taskId}`, `SET NX` 3분)을 잡은 한 대가 크레딧을 환불(`TIMEOUT`)하고, 환불이 실제로 일어났고 task가 남아 있을 때만 빈 DRAFT를 soft delete하고 PROCESSING task를 FAILED(`-1008`)로 종결한 뒤 FAILED 완료 push를 보내는 처리다(`TimelineTaskLossHandler`, #593). task가 이미 없으면 환불과 로그만 남긴다. |

## 저장 규칙

| 규칙 | 상태 | 설명 |
|---|---|---|
| Daily Record 유일성 | 현재 구현 | 활성 행(`deleted_at` NULL)만 `(subject_id, record_date)` 유일하다 — V11 생성 컬럼 `active_marker`(활성 1, 삭제 NULL) unique. 삭제 행은 같은 날짜에 여럿 남을 수 있다(#568). |
| 이벤트-아이템 관계 | 현재 구현 | Event↔Item은 `timeline_event_items` junction N:M이다. 한 Item이 같은 Daily Record의 여러 Event에 공유될 수 있다(same-record 규칙은 DB 제약이 아니라 writer 계약). |
| 삭제(soft delete) | 현재 구현 | Event·DailyRecord 삭제 API는 행을 지우지 않고 `deleted_at`을 찍는다(#568). 앱 조회에서는 없는 것과 같고, 행은 분석용으로 회원 탈퇴 시까지 남는다. 같은 UPDATE에서 Event `place`·`address`·좌표, record `emotion_type`을 지우고, 같은 transaction에서 장소 후보를 hard delete한다. record 삭제는 하위 활성 Event에 같은 `deleted_at`을 찍는다. junction·Item은 남는다. 삭제된 Event에만 연결된 Item은 orphan 스위퍼가 고아로 정리한다(#569). "활성" = `deleted_at` NULL. |
| Cascade 삭제 | 현재 구현 | Daily Record·Timeline Event 행의 hard delete(계정 삭제·테스트 정리)에서 자기 junction과 장소 후보가 DB FK `ON DELETE CASCADE`로 삭제된다. 삭제 API는 soft delete라 cascade가 일어나지 않는다. |
| orphan 스위퍼 | 현재 구현 | 활성 Event 연결이 없는 final Item(junction 0 또는 soft delete된 Event에만 연결, #569 — 이것이 "고아"의 정의다)을 하루 1회(03:30 KST) 수렴시키는 스케줄 작업. non-PHOTO와 object key를 복원할 수 없는 손상 PHOTO는 즉시 hard delete하고, 유효 PHOTO는 전용 executor로 S3 삭제를 요청해 `Deleted`로 확인된 Item만 지운다(#551 — 실패하면 Item이 남아 다음 실행이 다시 요청). |
| Event-Item 연결 해제 | 현재 구현 | DELETE items API가 Event와 PHOTO Item의 junction 한 줄만 직접 DELETE로 지운다(Event·shared Item 유지, 연결된 non-PHOTO는 400 거절, 미연결·없음·비소유는 404 은닉, 같은 junction 동시 해제의 후발 요청은 영향 행 0 → 404). Item은 분류·삭제하지 않는다 — 마지막 참조였으면 고아로 남아 orphan 스위퍼가 S3 사진과 함께 정리한다(#551). |
| Daily Record 선생성 | 현재 구현 | draft POST가 DailyRecord find-or-create(+recordAt/timezone 갱신)와 source 저장을 한 트랜잭션으로 AI dispatch 전에 커밋한다. |
| AI 결과 단일 트랜잭션 | 현재 구현 | retry receipt에 선점 표식(`claimedAt`)을 남긴 요청이 서버 결과 검증 후 Event/Item/junction 저장과 accepted source 삭제를 하나의 DB transaction으로 commit하고, commit 뒤 한 번의 native write로 callback token hash와 Redis `CALLBACK_PENDING`으로 회전한다. 저장 실패는 가능한 경우 최초 `RESULT_PENDING` snapshot으로 복구한다. |
| Event 편집 단일 트랜잭션 | 현재 구현 | Event PATCH는 Event 필드·선택적 memo 수정과 수동 PHOTO Item/junction 추가를 하나의 DB transaction으로 commit한다. 수동 Event 생성도 Event와 optional PHOTO Item/junction을 하나의 transaction으로 commit한다. 수동 PHOTO는 두 경로 모두 대상 Event에 같은 rawId가 있으면 오류 없이 건너뛰고, 아니면 새 Item이다(#502). |
| AI 호출 위치 | 현재 구현 | AI dispatch는 DB transaction 밖이며 접수(202) 확인까지 동기다. 접수 경로가 `inline`이면 요청 스레드, `queue`면 대기열 worker 스레드에서 호출한다(#515). User Memory는 04:30 배치 스레드다. |
| 추가 데이터 처리 | 현재 구현 | 같은 날짜 신규 source item은 기존 event/item/title/subtitle/memo를 재구성하지 않고 새 event로 append한다(append-only). |
| rawId 중복 제외 | 현재 구현 | 기존 final item(junction 경유 조회)과 request 안의 중복 rawId는 신규 task 대상에서 제외하고, 결과 저장 transaction이 write 직전 재검사한다. |
| startAt 충돌 회피 | 현재 구현 | 정확한 충돌은 +10분씩 미는 best-effort이며 DB unique constraint는 없다(적용 주체는 서버 결과 저장 transaction). |

## 사용자와 인증

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 사용자 | User | 현재 구현 | 소셜 로그인 사용자다. `(provider, provider_user_id)`로 식별하며 email 병합은 하지 않는다. `ACTIVE` 행의 provider identity는 non-null invariant이고, NULL은 탈퇴 행의 identity release뿐이다(#305). |
| 회원 상태 | User Status | 현재 구현 | `UserStatus` enum — `ACTIVE`, `WITHDRAWAL_PENDING` 두 값이다. `ACTIVE → WITHDRAWAL_PENDING` 단방향 조건부 UPDATE 전이만 있고 되돌리는 경로는 없다(재가입은 새 행). #302는 **완전 소거**로 확정돼 물리 삭제가 끝나면 회원 행 자체를 지운다 — `WITHDRAWN` tombstone 상태는 두지 않는다. |
| 회원 탈퇴 | Member Withdrawal | 현재 구현 | `DELETE /a/api/{v}/user`(#305) — 단일 DB transaction으로 상태 전이·탈퇴 시각·provider identity release·전체 push 마스터 OFF·일일 알림 OFF·삭제 작업 접수를 commit하고 202를 반환한다. **행은 지우지 않는다**(#367 — refresh·FID·설정 2행 모두 보존, 물리 삭제는 #302 소유). 202는 논리 탈퇴와 접수이지 물리 삭제 완료(#302)가 아니다. 이후 이 회원의 `/a/api` 접근·token/refresh 발급은 ACTIVE 검사로 401에 수렴한다(#429·#441 — 필터·발급·회전 모두 commit 후 캐시 evict부터, in-flight 산물의 한시 잔존은 authentication.md "탈퇴 차단 정책"). |
| 계정 삭제 작업 | Account Erasure Job | 현재 구현 | 탈퇴가 `account_erasure_jobs`에 durable하게 남기는 userId-only `PENDING` 행이다(회원당 1행 UNIQUE, users FK RESTRICT, subjectId 미저장). #302 worker가 접수일 D 기준 D+3~D+5에 소비할 때까지 유지되며, 행이 남아 있는 동안 previous HMAC key retire·두 번째 rotation을 금지한다. 상태는 `PENDING → (행 삭제)`와 `MANUAL_REVIEW`이고 완료 상태는 없다(완료 = 행 삭제). |
| 로그인 제공자 | Provider | 현재 구현 | `GOOGLE` 또는 `KAKAO`다. |
| 제공자 사용자 ID | Provider User ID | 현재 구현 | OIDC ID token의 `sub`다. provider 안에서 사용자를 식별한다. |
| 닉네임 | Nickname | 현재 구현 | nullable 프로필 표시용 값이다. 식별자가 아니다. Kakao는 id_token `nickname` claim을 저장하고 재로그인 시 non-null 값만 `status=ACTIVE` 조건부 nickname-only UPDATE로 갱신한다(#305 — 탈퇴 행 부활 방지, 영향 0행은 갱신 폐기). Google은 full name을 저장하는 기존 동작이며 재로그인 갱신은 없다. |
| 사용자 메모리 | User Memory | 부분 구현 | 사용자별로 누적되는 요약 문서다. 신규 가입 transaction에서 schemaVersion `"1.0"`의 빈 문서를 생성하고(#536, 초기값은 persistence 문서), AI가 갱신한다. 초기화 이후 서버는 내부 구조·필드·버전을 해석하지 않는 opaque JSON으로 보존한다(단 AI 결과 저장 직전 textual leaf만 v1 privacy 치환 — 구조·필드 집합 불변). `user_memories` 테이블의 `subject_id` PK로 subject당 1행을 보존하며 `User` 조회가 문서를 끌고 오지 않는다. 하루 기록 저장과 메모리 교체는 서로 다른 transaction이고, pending/guard/task와 DB 조회·저장은 모두 subjectId 기준이다. 부분 병합과 앱 노출 API는 없다. |
| 액세스 토큰 | Access Token | 현재 구현 | HS256 JWT(`iss/sub/iat/exp`)다. `/a/api` bearer token으로 request filter가 검증해 `Long` userId principal을 만든다. subject는 DB 행의 userId만 담고, 회원 존재·ACTIVE 판정은 인증 필터의 `isActive` 검사가 담당한다. |
| 리프레시 토큰 | Refresh Token | 현재 구현 | access 재발급용 opaque random token이다. DB에는 SHA-256 hex hash만 저장한다. |
| 회전 | Rotation | 현재 구현 | refresh token을 사용할 때 새 token으로 교체하고 이전 token을 `ROTATED`로 만든다. |
| 재사용 탐지 | Reuse Detection | 현재 구현 | `ROTATED`/`REVOKED` token 재제시 때 사용자의 refresh token 전체를 폐기한다. |
| 앱 인증 코드 | App Code | 현재 구현 | 로그인 성공 후 앱 handoff용 60초 one-time code다. Redis에는 hash key로만 저장하고 GETDEL로 소비한다. |
| 앱 검증값 | App Verifier / App Challenge | 현재 구현 | verifier와 `base64url(sha256(verifier))` challenge로 app-code 교환을 로그인 시작 주체에 바인딩한다. |
| 인증 사용자 API | Authenticated API | 현재 구현 | `/a/api/{version}`은 bearer 인증 강제 영역이다. 무토큰/무효 토큰과 비활성 회원(없음/`WITHDRAWAL_PENDING` — 요청마다 ACTIVE 검사, #305; #429부터 공유 Redis 캐시 경유·miss만 users PK 조회)은 401 `-2001`이다. JWT filter의 raw `Long userId` principal은 유지하되, 콘텐츠·push API는 `@CurrentSubject` MVC resolver가 Java `UUID subjectId`로 해석해 controller/service에 주입한다. |
| 작업 소유자 | Task Owner | 현재 구현 | Redis draft task에 필수로 보존되는 UUIDv4 subject다. 폴링 소유권 대조, 콜백 terminal 전이·완료 push 대상 조회의 기준이다. raw userId/FID는 task에 보존하지 않는다. |
| 콘텐츠 주체 | Subject (`subjectId`) | 현재 구현 | 인증 userId와 분리된 콘텐츠·push 소유 UUIDv4다. 별도 value type 없이 Java `UUID`를 쓰고, DB와 Redis는 canonical lowercase 36자 문자열을 사용한다. 로그·예외에는 userId·lookup key와 함께 남기지 않는다. DailyRecord·staging·User Memory·push·Redis task/queue/guard·PHOTO namespace의 owner authority다. |
| 주체 매핑 | Subject Mapping | 현재 구현 | `user_subject_links` 행 — HMAC-SHA-256 lookup key(BINARY(32) PK)로 userId를 subject로 해석한다. `SubjectMappingService`만 접근하며, 신규 사용자 생성 transaction에서만 만들어지고 일반 경로(`getRequired`)는 누락을 자동 생성 없이 내부 불변식 위반으로 fail-closed한다. HMAC key rotation은 PK·version 원자 교체이고 subject는 불변이다. |

## 약관과 동의

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 약관 문서 | Term Document | 현재 구현 | 약관 한 버전의 불변 행(`term_documents`, PK `(term_type, version)`)이다. 종류·버전·제목·**게시 URL**을 담고 원문 본문은 담지 않는다 — 본문은 약관 원문 page(Term Content Page)가 소유한다. 개정은 UPDATE가 아니라 새 행 INSERT다(UPDATE하면 그 버전에 동의한 이력이 소급 변조된다). 게시된 버전·URL을 수정·삭제하는 API는 없고 관리자 등록은 원문 page 게시 확인 후 상위 버전을 기존 Repository의 native INSERT로 등록한다. |
| 약관 종류 | Term Type | 현재 구현 | `TermType` enum 6종 — `TERMS_OF_SERVICE`(이용약관)·`SENSITIVE_INFORMATION_CONSENT`(민감정보)·`THIRD_PARTY_PROVISION_CONSENT`(제3자 제공)·`CROSS_BORDER_TRANSFER_CONSENT`(국외 이전)·`LOCATION_BASED_SERVICE_TERMS`(위치약관)·`PRIVACY_POLICY`(개인정보 처리방침)다. 6종 모두 같은 catalog와 반복 `termTypes` 공개 조회를 쓰며 enum에는 stage·순서·필수/고지 분류 속성이 없다. 공개 응답 순서는 클라이언트 요청 순서이고, 동의 대상 분류는 `TermAgreementService`(#434)의 상수가 소유하며 개인정보 처리방침은 상시 공개만 한다. 기동 seed 검사는 동의 대상과 무관하게 전체 종류를 확인한다. 게시 URL은 정책이 아니라 게시 사실이라 문서 행이 소유한다. |
| 약관 버전 | Term Version | 현재 구현 | canonical `major.minor` 문자열(`^[1-9][0-9]*[.](0\|[1-9][0-9]*)$`, 최대 64자)이다. 별도 값 객체 없이 DB/API 문자열을 유지한다. `TermDocumentId`가 키 생성·동의 등록 입력의 형식을 검증하고 DB CHECK가 저장 값을 보장한다. 조회 중 형식 재검증 없이 `TermDocument.isNewerThan`이 `BigInteger` segment로 비교한다(`1.9 < 1.10 < 2.0`). 컬럼은 exact-match `utf8mb4_bin`이고 클라이언트는 조회 응답의 `(termType, version)`을 동의 등록에 그대로 회신한다. 두 자리는 개정의 경중도 뜻한다 — major 상향은 재동의 개정, minor 상향은 경미 개정이다(#453). |
| 약관 원문 page | Term Content Page | 현재 구현 | 랜딩페이지 저장소의 `public/terms/{slug}/{version}.html`에서 직접 관리하는 버전별 HTML이며(#470 — Server 저장소에는 원문·생성기가 없다), 랜딩페이지(Vercel)가 `/terms/{slug}/{version}`에서 1년 `immutable` cache header와 함께 로그인 없이 전달한다(#418 — Server에는 원문 route가 없다). 약관 DB·API는 원문을 저장·동적 렌더링·proxy하지 않고 문서 행의 `content_url`만 다루며 요청·기동 중 HTTP 조회도 하지 않는다(게시 여부는 게시 게이트가 확인). 게시된 버전 page의 내용은 수정·재사용·삭제하지 않고 개정은 새 version·새 URL로 게시한다 — 이력 재현의 근거는 URL 문자열이 아니라 그 문서 행이 가리키는 원문이라, 호스팅 이전은 새 행이 아니라 기존 행의 content_url 갱신으로 한다(#418). 현재 게시 규약은 `https://www.laimory.app/terms/{종류}/{version}`이지만 이는 운영 규약이지 catalog가 역산하거나 강제하는 형식이 아니다(catalog readiness는 https 절대 URI인지만 검사). |
| 현재 문서 | Current Term Document | 현재 구현 | 같은 종류의 canonical 버전 중 major, minor를 숫자로 비교한 가장 큰 행이다. 엔티티 후보를 한 DB query로 읽고 `TermDocument.selectCurrent`가 `isNewerThan`으로 종류별 maximum을 선택한다. 요청 경로(공개 조회·동의 검증·initializer)는 `TermCatalogService`가 공유 Redis 캐시에 적재한 전 종류 current를 쓰고(#491), 관리자 등록의 상위 버전 검사만 DB를 직접 읽는다. 요약이 필요하면 선택 후 변환하고 별도 요약 후보 쿼리는 두지 않는다. 관리자 등록의 새 상위 버전 INSERT는 예약 시각 없이 commit 뒤 캐시 evict로 다음 요청부터 current가 된다. |
| 약관 동의 | Term Agreement | 현재 구현 | 회원이 특정 약관 버전에 동의한 이력 행(`term_agreements`, PK `(user_id, term_type, version)`)이다. owner는 인증 회원 raw `user_id`다(콘텐츠 subject 아님). `(term_type, version)` 복합 FK가 불변 문서를 가리키며 이 행이 "언제 어떤 버전에 동의했는지"의 권위 기록이다. |
| 수락 시각 | Accepted At | 현재 구현 | 서버가 동의 batch transaction에서 한 번 캡처한 KST 벽시계다(클라이언트 입력 아님). 같은 버전 재동의는 멱등이며 최초 수락 시각을 덮어쓰지 않는다. |
| 재동의 개정 / 경미 개정 | Major Revision / Minor Revision | 현재 구현 | 약관 개정의 경중이다(#453). 재동의 개정은 major를 올린 버전(`1.3` → `2.0`)으로 동의 대상 약관의 전 회원에게 재동의를 요구하고, 경미 개정은 minor만 올린 버전(`1.0` → `1.1`)으로 같은 major의 기존 동의를 그대로 인정한다. 경중은 별도 컬럼 없이 등록 시 운영자가 고르는 버전 번호가 정하며, 관리자 등록 화면이 이 규칙을 안내한다. 경미 개정도 동의 등록은 current exact-match라 과거 동의를 새 버전으로 승계·복사하지 않는다. |
| 동의 필요 약관 | Agreement Required Terms | 현재 구현 | 지금 현재 버전과 같은 major의 동의가 없는 동의 대상 약관이다(#434·#453 — minor 개정은 재동의를 요구하지 않는다). 대상은 고지 전용 `PRIVACY_POLICY`를 제외한 5종 전부이고 그 분류는 `TermAgreementService`의 상수 한 곳이 소유한다(`TermType`에 속성 없음). 최초 동의와 재동의를 구분하지 않으며, current 문서가 없는 종류는 그 종류만 판정에서 빠진다(종류별 fail-open). 앱 초기화 응답이 `(termType, version)` 목록으로 알려주고 진행 차단은 클라이언트 책임이다 — 서버는 이 판정으로 요청을 막지 않는다. |
| catalog 준비 상태 | Term Catalog Readiness | 현재 구현 | `TermCatalogReadiness`가 기동 시 raw catalog를 한 번 조회해 전체 `TermType`의 seed 존재·종류 literal·HTTPS URL 형식을 검사한다. 버전 형식은 쓰기 경계와 DB CHECK가 보장하므로 재검증하지 않는다. 빈 catalog는 WARN, 잘못된 seed나 조회 실패는 ERROR, 정상은 INFO 로그로 알리되 기동·공개 조회는 막지 않는다. 별도 metric·단계별 준비 상태·상태 전이 관리는 없다. |

## 공지사항

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 공지 | Notice | 현재 구현 | 관리자가 등록하는 공지 한 건(`notices`, PK `notice_id`)이다. 제목과 게시된 원문 page의 주소(`content_url`)만 담는다 — 원문(이미지·서식 포함)은 그 page가 소유하고 서버는 본문을 저장·반환하지 않는다(약관 문서와 같은 구조). 앱은 공개 목록·단건 조회만 하고(단건은 팝업 탭 시 원문 URL용, #553·#560) 등록·수정·숨김·팝업 지정·썸네일 지정은 localhost 관리자 웹이 한다(#517). 약관과 달리 버전·불변 계약이 없어 수정은 기존 행의 제목·URL 전체 교체다. 썸네일(`thumbnail_filename`, #560)은 앱 시작 팝업용 이미지로, 관리자 웹이 presigned PUT으로 올리고 응답에는 무서명 CDN URL(`thumbnailUrl`)로 싣는다 — 교체만 있고 제거는 없다. |
| 노출 상태 | Hidden | 현재 구현 | `hidden` boolean 하나가 노출을 제어한다. 등록 즉시 노출(false)이고 예약 게시·고정(핀)은 없다. 숨김(true)이 삭제 역할이라 hard delete 경로가 없으며 다시 노출할 수 있다. 공개 API는 숨김 행을 없는 것과 같이 다룬다(목록 제외, 상세 404). |
| 팝업 공지 | Popup Notice | 현재 구현 | 앱 시작 시 팝업으로 띄울 공지다(`notices.popup`, #553). 관리자가 공지별로 지정·해제하며 여러 건이 동시에 지정될 수 있다. 숨김과 독립이라 숨긴 팝업 공지는 지정이 남은 채 팝업에서 빠지고 다시 노출하면 복귀한다. 썸네일이 있어야 지정할 수 있다(#560). 이니셜라이저는 앱이 WebView 없이 그릴 id·제목·썸네일 URL(`popupNotices`)을 주고, 원문 URL은 탭 시 공지 단건 조회가 준다. 이미 본 팝업의 재노출 방지는 앱이 id로 기억하며, 같은 id는 제목·썸네일이 바뀌어도 같은 팝업이다. |
| 게시 시각 | Published At | 현재 구현 | 공개 응답의 `publishedAt`이며 값은 행의 `created_at`(Asia/Seoul 벽시계)이다. 별도 게시 시각 컬럼을 두지 않는다. |

## 문의사항

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 문의 | Inquiry | 현재 구현 | 로그인 사용자가 앱에서 접수한 한 건(`inquiries`, PK `inquiry_id`)이다. owner는 콘텐츠 subject이고 답장 이메일·제목(`title`, 최대 100자)·내용(`description`, 최대 2,000자)을 담는다(#530 — 이전의 단일 `body`를 나눴다)(분류·채널 축은 두지 않는다 — 규모 대비 과해서 뺀 결정). 접수 후 수정 API는 없다. 앱은 "내 문의" 목록·상세로 자기 입력 내용과 문의 상태를 조회한다(#529). 답변은 서버에 저장하지 않는다 — 관리자가 이메일로 직접 회신한다. 탈퇴 삭제(#302)가 email PII를 포함해 행째 지운다. |
| 답장 이메일 | Reply Email | 현재 구현 | 문의마다 사용자가 입력하는 답장 주소(`email`, 최대 255자)다. 회원 이메일(`users.email` — 구글 로그인 회원만, 서비스 운영 안내 전용)과 별개로 문의가 자체 소유한다. 형식은 HTTP 경계 Bean Validation(`@Email`)이 검사한다. |
| 문의 첨부 | Inquiry Attachment | 현재 구현 | 문의 한 건의 첨부 사진(`inquiry_attachments`, 최대 3장, 요청 순서 = PK 순서 — #530에서 `position` 컬럼 제거)이다. 사진과 같은 presigned PUT 흐름·타입·크기 규칙을 쓰되 S3 key는 `{sha256(subject)}/inquiries/{filename}`로 사진 prefix와 분리된다. 앱 소유자(`attachmentUrls`)와 관리자(`viewUrl`) 모두 사진과 같은 무서명 CloudFront 고정 URL로 열람한다(#529). 접수 시 S3 실존은 확인하지 않는다(승인된 결정). |
| 처리됨 | Answered | 현재 구현 | 관리자가 이메일 답장을 보낸 뒤 표시하는 `answered_at`(KST 벽시계, null=미처리)이다. 답장 발송 여부의 유일한 기록이며 서버는 이메일을 보내지 않는다. 해제할 수 있다. 앱에는 문의 상태 `ANSWERED`(해제 시 `RECEIVED`)로 그대로 보인다(#529). |
| 문의 상태 | Inquiry Status | 현재 구현 | 앱에 보이는 문의 처리 상태 `InquiryStatus`(#529)다. 저장 컬럼이 아니라 `answered_at`에서 서버가 파생한다 — `RECEIVED`(접수됨, 미처리)·`ANSWERED`(답변 완료, 입력 이메일 확인). 처리됨 해제 시 `RECEIVED`로 되돌아가며 클라이언트가 `answeredAt`으로 따로 판정하지 않는다. |

## 크레딧

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 크레딧 | Credit | 현재 구현 | 기능 사용량을 제한하는 subject별 범용 재화다(#548 — 타임라인 전용이 아니라 이름에 timeline을 넣지 않는다). 가입 transaction이 30을 한 번 지급하고, Google Play 연동 활성화 시 소모성 상품으로 충전한다. 운영자가 불편 보상으로 `remaining`을 운영 SQL로 직접 늘린 적이 있고(2026-12-01, `modified_by='ops-grant-…'`, 이력 행 없음), 그 사실을 알리는 푸시만 관리자 웹이 보낸다(#679 크레딧 보상 통지). 지급량이 60이던 시기의 가입자(V6 backfill 대상 포함)는 60을 받았고, 지급량 변경은 이미 행이 있는 subject의 잔액을 바꾸지 않는다(회수·재지급 없음). `subject_credits`(PK `subject_id`)에 subject당 1행이며 저장 컬럼은 `remaining`, 앱 응답 필드는 `remainingCredits`다(`GET /a/api/{version}/credit`). 현재 소비처는 타임라인 하나다 — draft 요청 시 크레딧 비용만큼 조건부로 차감하고(잔액이 비용보다 적으면 403 `-1021`), 생성이 실패하면 환불한다(#565). 기능 사용 이력과 구매 내역은 분리한다. |
| 결제용 계정 식별자 | Google Play account ID | 현재 구현 | 상점 최초 조회 때 발급하는 임의 UUID다. 앱은 `obfuscatedAccountId`로 받아 결제에 전달한다. Google 로그인 ID나 내부 subject를 노출하지 않는다. |
| 구매 소비 | Google Play consume | 현재 구현 | 지급 커밋 후 Google에 구매 완료를 알리고 동일 상품 재구매를 허용하는 처리다. 타임라인의 크레딧 사용 확정과 별개다. |
| 크레딧 이력 | Credit History | 현재 구현 | 크레딧 사용 1건의 기록(#565, `credit_histories`·`CreditHistory`) — 무엇에 썼나(`cost_type`)와 대상 id(`reference_id`, 타임라인 생성이면 taskId), 차감한 양(`amount` — 환불액의 권위), 상태, 환불 사유를 담는다. 상태(`CreditHistoryStatus`): 차감됨 `CHARGED` → 소비됨 `CONSUMED`(결과 저장) 또는 환불됨 `REFUNDED`(생성 실패·유실), 전이는 한 번. 환불 사유(`CreditRefundReason`): `AI_FAILED`·`TIMEOUT`(유실)·`DISPATCH_REJECTED`·`TASK_SAVE_FAILED`. 범용 원장이 아니다. |
| 크레딧 비용 | Credit Cost | 현재 구현 | 크레딧을 소비하는 기능 1회의 소비량이다(#555). DB `credit_costs`의 기능 종류(`CreditCostType`)별 행이 단일 기준이고(#558 — 현재 `TIMELINE_CREATION` = 1, 0은 무료), 공개 `GET /api/{version}/credit/costs`가 `{"timelineCreation": n}`로 앱에 알린다. 앱은 하드코딩하지 않으며 값 변경은 새 Flyway migration의 `UPDATE`로만 한다. |

## 푸시 알림

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 푸시 등록 | Push Registration | 현재 구현 | subject 하나의 활성 앱 설치(FID) 하나를 나타내는 `push_registrations` 행이다. `subject_id`가 owner authority이고 FID 하나는 한 시점 단일 owner다(계정 전환 시 현재 인증 subject로 원자 재결합). callback은 draft task의 subject로 현재 FID를 조회한다. |
| Firebase 설치 ID | Firebase Installation ID (FID) | 현재 구현 | FCM 발송 target인 대소문자 구분 opaque 식별자다(Admin SDK 9.10.0에서 deprecated registration token을 대체). 서버는 trim·형식 재작성 없이 저장·비교하고, 원문을 URL·로그·예외 메시지에 남기지 않는다(body 수신 + access log 마스킹). |
| 타임라인 완료 푸시 | Timeline Completion Push | 현재 구현 | callback이 처음 확정한 terminal(`SUCCESS`/`FAILED`) 뒤 비동기 best-effort로 보내는 완료 신호다. 일반 문구 notification + data(`taskId`,`status`)뿐이며(FAILED 문구는 저장한 실패 분류로 고른다 — 이벤트 0건 전용, #658) 결과의 권위 원천이 아니다 — 앱은 push를 받으면 polling API로 결과를 조회한다. Source Item의 알림 페이로드(`NotificationPayload`)와는 무관한 별개 개념이다. |

| subject 설정 | Subject Preference | 현재 구현 | subject당 한 행인 subject 축 설정 버킷(`subject_preferences`)이다. worker·배치나 앱 시작 경로가 subject만 들고 읽어야 하는 설정을 한 행에 모으는 자리이며, 지금 담긴 값은 예정 알림 마스터와 온보딩 완료 여부다. |
| 예정 알림 마스터 | Push Enabled | 현재 구현 | subject별 예정 알림 전체 스위치(`subject_preferences.push_enabled`, 기본 ON)다. OFF는 예정 알림 발송만 막고 일일 알림 설정값은 보존한다. 타임라인 완료 통지는 사용자가 시작한 작업의 결과라 이 스위치를 따르지 않는다. 회원 탈퇴 transaction은 이 행을 지우지 않고 false로만 바꾼다(#367). |
| 앱 초기화 | App Initializer | 현재 구현 | 앱이 시작할 때 인증 사용자별 초기 상태를 한 번에 받는 조회다(`GET /a/api/{version}/initializer`, #382). 담긴 값은 온보딩 완료 여부(최상위 평면, 저장값 그대로)와 동의 필요 약관 목록(`terms.agreementRequired`, #434 — 현재 문서와 동의 이력의 조회 판정), 팝업 공지 목록(`popupNotices`, #553·#560 — 최상위 평면, 원소는 id·제목·썸네일 URL)이며 조회가 값을 바꾸지 않는다. 그룹(depth)은 미래에도 여러 field를 가질 도메인에만 만든다. "초기화"는 데이터를 지우거나 기본값으로 되돌리는 뜻이 아니다 — 앱 시작 상태 조회를 가리킨다. |
| 온보딩 완료 상태 | Onboarding Completed | 현재 구현 | 사용자가 앱 온보딩을 마쳤는지의 단일 권위(`subject_preferences.onboarding_completed`, 기본 false)다. 약관 동의 이력·기록 존재 여부로 계산하거나 동기화하지 않으며 약관 개정도 이 값을 되돌리지 않는다. 논리 탈퇴는 값을 보존하고, 재가입은 새 subject의 기본값을 쓴다. |
| 온보딩 완료 기록 | Complete Onboarding | 현재 구현 | 온보딩 완료 상태를 `true`로 바꾸는 단방향 멱등 command다(`POST /a/api/{version}/onboarding/complete`, #382). request body가 없고(대상은 인증 subject 자신), 반복 호출도 같은 200으로 성공한다. 되돌리는 짝 API는 없다. |
| 일일 알림 설정 | Daily Notification Preference | 현재 구현 | subject의 일일 알림 ON/OFF와 occurrence 스케줄 상태(`daily_notification_preferences`)다. subject당 한 행이며 알림 종류 판별자가 없다(#321) — 발송 시각은 컬럼이 아니라 애플리케이션 상수가 소유하고, 두 번째 일일 알림은 이 테이블이 아니라 새 테이블로 간다. |
| 일일 리마인더 | Daily Reminder | 현재 구현 | 전체 사용자에게 매일 21:00(`Asia/Seoul`) 일괄 발송하는 예정 알림이다(#318). 기본 ON/21:00이고 사용자는 끄기만 할 수 있으며 시각은 서버 고정이라 사용자가 고르지 않는다(별도 법정 동의 절차 없음 — 정보성 통지, 수신거부 수단은 일일 알림 OFF). |
| occurrence | Occurrence | 현재 구현 | 예정 알림의 발송 기회 하나(`next_due_at`)다. worker는 occurrence당 한 번 claim하며(발송 성공·실패와 무관하게 다음 미래 occurrence로 전진 — 예정 시각이 지났다고 건너뛰지 않는다), 하루 1회 캡은 두지 않는다 — 껐다 켜서 오늘 시각이 다시 미래가 되면 같은 날 다시 올 수 있다. |

## 개인정보 치환

| 한글명 | 영문명 | 상태 | 설명 |
|---|---|---|---|
| 개인정보 치환기 | Privacy Redactor | 현재 구현 | v1 금지 유형을 고정 token으로 바꾸는 상태 없는 공용 component(`common.privacy.PrivacyRedactor`)다. 저장(draft staging·AI 결과·User Memory)과 AI 전달 경계가 같은 인스턴스를 공유한다. 원문·매치 문자열을 예외·로그·metric에 담지 않고 유형별 occurrence 수만 집계하며, 기존 token literal을 보호해 멱등이다. 길이 상한 경계(Event text 255자·memo 500자)에서는 token literal을 중간에서 자르지 않는 token-aware bounded 치환을 쓴다(원문 fallback 없음). |
| 치환 토큰 | Redaction Token | 현재 구현 | `RedactionType`이 소유하는 `[REDACTED_*]` literal 11종(PHONE·EMAIL·RRN·FOREIGNER_ID·PASSPORT·DRIVER_LICENSE·CARD·ACCOUNT·SECRET·SOCIAL_ID·DEVICE_URI)이다. 저장·AI 전달 경계가 공유하는 계약 문자열이라 enum에서만 정의한다. `DEVICE_URI`는 텍스트 자동 탐지가 없는 상수 전용 유형으로, AI 입력 조회의 `clientPhotoUri` 값 치환에만 쓴다. |

## 사용 금지 표현

이 표는 구현 상태가 아니라 항상 적용되는 naming 규범이다.

| 금지 표현 | 대신 사용할 표현 |
|---|---|
| Timeline Card / 타임라인 카드 | Timeline Event / 타임라인 이벤트 |
| Card Suggestion | Timeline Event Suggestion |
| AI Direct-Write / AI 직접 저장 | AI Result + 서버 결과 저장 transaction(AI는 DB에 직접 쓰지 않는다) |
| `timeline_card_id` | `timeline_event_id` |
| Candidate | Source Item |
| Raw Timeline Item | Source Item |
| Card Item | Timeline Item |
| Display Text | Title 또는 Subtitle |
| Metadata Map | Typed Payload |
| `Map<String, Object> payload` | `TimelineItemPayload` |
| photoUri / 사진 URI(서버 사진 식별자) | `filename` 또는 `photoUrl`; 기기 로컬 URI는 `clientPhotoUri` |
| Push Token / Registration Token / Device Token(FCM 발송 target 의미) | Firebase Installation ID (FID) |
| `NotificationPayload`(푸시 메시지 의미) | Timeline Completion Push; `NotificationPayload`는 Source Item 알림 페이로드 전용 |
| 세션 토큰 / Session Token | Access Token 또는 Refresh Token |
| 소셜 토큰(자체 token 의미) | Access Token / Refresh Token; provider 발급물은 ID token 등으로 명시 |
| 인가 코드 / Authorization Code(자체 handoff 의미) | App Code; Authorization Code는 OAuth provider code만 의미 |

## Known Gaps

부분 구현·미구현·목표 계약 상태는 해당 설명에 빠진 동작을 명시한다. 새 목표 용어를 추가할 때
구현된 것처럼 표현하지 않는다.
실 AI(Laimory-AI)의 서버간 입력·결과 호출 구현은 별도 저장소 진행분이다.
같은 날짜 draft·수동 PHOTO 추가·삭제 사이의 공통 admission/직렬화와 경합 정합성 보장은 미구현이다.

## Update When

domain model, enum, payload, AI/auth 계약, 상태 전이 또는 naming 규범이 바뀔 때 전체 관련 항목을
코드와 다시 대조한다.

## Validation

```bash
rg -n 'Timeline Card|Card Suggestion|timeline_card_id|Card Item' src .agents/knowledge
./gradlew test
```
