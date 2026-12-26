package com.laimory.server.common.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AccessLogBodyMaskerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AccessLogBodyMasker masker = new AccessLogBodyMasker(objectMapper);

    @Test
    void recursivelyMasksSecretAliasesAndValuesRegardlessOfType() throws Exception {
        String rawSecret = "RAW_REFRESH_TOKEN_152_NEVER_LOG";
        String body = """
                {"Password":123,"nested":[{"app-code":true,"refresh_token":"%s","safe":"kept"}]}
                """.formatted(rawSecret);

        String masked = maskRequest("/api/v1/test", body);
        JsonNode json = objectMapper.readTree(masked);

        assertThat(json.get("Password").asText()).isEqualTo("***");
        assertThat(json.at("/nested/0/app-code").asText()).isEqualTo("***");
        assertThat(json.at("/nested/0/refresh_token").asText()).isEqualTo("***");
        assertThat(json.at("/nested/0/safe").asText()).isEqualTo("kept");
        assertThat(masked).doesNotContain(rawSecret);
    }

    @Test
    void masksFirebaseInstallationIdAliasesWithoutRawValue() throws Exception {
        // FID는 민감 opaque 식별자 — push 등록 body(중첩·표기 변형 포함)에서 원문이 남으면 안 된다.
        String rawFid = "RAW_FID_174_NEVER_LOG";
        String body = """
                {"firebaseInstallationId":"%s","nested":{"firebase_installation_id":"%s"},
                 "list":[{"firebase-installation-id":"%s"}],"safe":"kept"}
                """.formatted(rawFid, rawFid, rawFid);

        String masked = maskRequest("/a/api/v1/push-registrations", body);
        JsonNode json = objectMapper.readTree(masked);

        assertThat(json.get("firebaseInstallationId").asText()).isEqualTo("***");
        assertThat(json.at("/nested/firebase_installation_id").asText()).isEqualTo("***");
        assertThat(json.at("/list/0/firebase-installation-id").asText()).isEqualTo("***");
        assertThat(json.get("safe").asText()).isEqualTo("kept");
        assertThat(masked).doesNotContain(rawFid);
    }

    @Test
    void supportsRootArrayAndScalarJson() {
        assertThat(maskRequest("/api/v1/test", "[1,true,{\"safe\":\"ok\"}]"))
                .isEqualTo("[1,true,{\"safe\":\"ok\"}]");
        assertThat(maskRequest("/api/v1/test", "\"plain root value\""))
                .isEqualTo("\"plain root value\"");
    }

    @Test
    void masksXAmzValueCaseInsensitively() {
        String masked = maskRequest("/api/v1/test",
                "{\"url\":\"https://upload.example/path?x-aMz-Signature=never-log\"}");

        assertThat(masked).isEqualTo("{\"url\":\"***\"}");
    }

    @ParameterizedTest
    @MethodSource("authBodies")
    void authBodiesAreFullyMaskedBeforeJsonParsing(String path, String body) {
        ObjectMapper unusedMapper = mock(ObjectMapper.class);
        AccessLogBodyMasker authMasker = new AccessLogBodyMasker(unusedMapper);
        MockHttpServletRequest request = jsonRequest(path, body);

        assertThat(authMasker.maskRequest(request, bytes(body), false))
                .isEqualTo(AccessLogBodyMasker.MASKED_AUTH_BODY);
        verifyNoInteractions(unusedMapper);
    }

    private static Stream<Arguments> authBodies() {
        return Stream.of(
                Arguments.of("/api/v1/auth/token", "{\"appCode\":\"secret\"}"),
                Arguments.of("/api/v12/auth/refresh", "[\"secret\"]"),
                Arguments.of("/api/v3/auth/logout", "\"secret\""),
                Arguments.of("/api/v1/auth/token", "{broken-json")
        );
    }

    @ParameterizedTest
    @MethodSource("privacyRequestPaths")
    void privacyRequestBodiesKeepOnlyAllowlistedSkeleton(String method, String path) {
        // 전 request 경로 공통 규칙(#312) — allowlist 밖 필드는 타입 무관 MASK, 목록 필드(status)만 남는다.
        String raw = "{\"memo\":\"RAW_PRIVACY_281_NEVER_LOG\",\"status\":\"FAILED\"}";
        MockHttpServletRequest request = jsonRequest(method, path, raw);

        assertThat(masker.maskRequest(request, bytes(raw), false))
                .isEqualTo("{\"memo\":\"***\",\"status\":\"FAILED\"}")
                .doesNotContain("RAW_PRIVACY_281_NEVER_LOG");
    }

    private static Stream<Arguments> privacyRequestPaths() {
        return Stream.of(
                Arguments.of("POST", "/a/api/v1/timeline/drafts"),
                Arguments.of("POST", "/a/api/v1/timeline/drafts/check"),
                Arguments.of("PATCH", "/a/api/v12/timeline/events/42"),
                Arguments.of("PUT", "/a/api/v1/timeline/events/42/memo"),
                Arguments.of("PUT", "/a/api/v1/timeline/events/42/place"),
                Arguments.of("POST", "/a/api/v1/timeline/daily-records/2026-07-08/events"),
                Arguments.of("POST", "/s/api/v1/timeline/drafts/task-281/result"),
                Arguments.of("POST", "/s/api/v1/timeline/drafts/task-281/callback"),
                Arguments.of("POST", "/s/api/v2/user-memory/updates/task-281/result"),
                Arguments.of("POST", "/t/api/v1/timeline/test"),
                Arguments.of("POST", "/a/api/v1/inquiries"));
    }

    @Test
    void inquiryRequestAndAdminResponsesMaskEmailTitleDescriptionAndFilenames() throws Exception {
        // #518·#530 접수 body는 답장 email과 문의 제목·내용 원문이다 — 구조 필드(ID·처리 시각)만 남고 나머지는
        // allowlist 밖이라 마스크다.
        String rawEmail = "RAW_EMAIL_518_NEVER_LOG@example.com";
        String rawTitle = "RAW_INQUIRY_TITLE_530_NEVER_LOG";
        String rawDescription = "RAW_INQUIRY_DESCRIPTION_530_NEVER_LOG";
        String requestBody = "{\"email\":\"" + rawEmail + "\",\"title\":\"" + rawTitle + "\","
                + "\"description\":\"" + rawDescription + "\","
                + "\"attachmentFilenames\":[\"0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a6.jpg\"]}";

        JsonNode maskedRequest = objectMapper.readTree(maskRequest("POST", "/a/api/v1/inquiries", requestBody));

        assertThat(maskedRequest.get("email").asText()).isEqualTo("***");
        assertThat(maskedRequest.get("title").asText()).isEqualTo("***");
        assertThat(maskedRequest.get("description").asText()).isEqualTo("***");
        assertThat(maskedRequest.get("attachmentFilenames").asText()).isEqualTo("***");
        assertThat(maskedRequest.toString()).doesNotContain(rawEmail).doesNotContain(rawTitle)
                .doesNotContain(rawDescription);

        // 구 필드명 body는 타입 무관 마스크다 — JSON number/boolean로 보낸 원문(전화번호 등)도 남지 않는다.
        JsonNode maskedNumberBody = objectMapper.readTree(maskRequest("POST", "/a/api/v1/inquiries",
                "{\"email\":\"" + rawEmail + "\",\"body\":821012345678}"));
        assertThat(maskedNumberBody.get("body").asText()).isEqualTo("***");
        assertThat(maskedNumberBody.toString()).doesNotContain("821012345678");
        JsonNode maskedBooleanBody = objectMapper.readTree(maskRequest("POST", "/a/api/v1/inquiries",
                "{\"email\":\"" + rawEmail + "\",\"body\":true}"));
        assertThat(maskedBooleanBody.get("body").asText()).isEqualTo("***");
        // presign 발급은 메타(contentType·size)뿐이라 skeleton 대상이 아니다 — 기존 field-level 규칙 유지.
        assertThat(maskRequest("POST", "/a/api/v1/inquiries/attachment-uploads",
                "{\"attachments\":[{\"contentType\":\"image/jpeg\",\"size\":1024}]}"))
                .contains("\"contentType\":\"image/jpeg\"").contains("\"size\":1024");

        String listBody = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":[{\"inquiryId\":5,"
                + "\"email\":\"" + rawEmail + "\",\"title\":\"" + rawTitle + "\","
                + "\"description\":\"" + rawDescription + "\","
                + "\"answeredAt\":\"2026-09-24T10:00:00\",\"createdAt\":\"2026-09-23T09:00:00\"}]}";
        JsonNode maskedList = objectMapper.readTree(masker.maskResponse(
                new MockHttpServletRequest("GET", "/admin/api/inquiries"), jsonResponse(), bytes(listBody), false));
        assertThat(maskedList.at("/body/0/inquiryId").asLong()).isEqualTo(5);
        assertThat(maskedList.at("/body/0/answeredAt").asText()).isEqualTo("2026-09-24T10:00:00");
        assertThat(maskedList.at("/body/0/email").asText()).isEqualTo("***");
        assertThat(maskedList.at("/body/0/title").asText()).isEqualTo("***");
        assertThat(maskedList.at("/body/0/description").asText()).isEqualTo("***");
        assertThat(maskedList.toString()).doesNotContain(rawEmail).doesNotContain(rawTitle)
                .doesNotContain(rawDescription);

        String detailBody = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"inquiry\":{\"inquiryId\":5,"
                + "\"email\":\"" + rawEmail + "\",\"title\":\"" + rawTitle + "\","
                + "\"description\":\"" + rawDescription + "\"},"
                + "\"attachments\":[{\"filename\":\"a.jpg\",\"viewUrl\":\"https://s3/x?X-Amz-Signature=RAW_SIG\"}]}}";
        String maskedDetail = masker.maskResponse(
                new MockHttpServletRequest("GET", "/admin/api/inquiries/5"), jsonResponse(), bytes(detailBody), false);
        assertThat(maskedDetail).doesNotContain(rawEmail).doesNotContain(rawTitle)
                .doesNotContain(rawDescription).doesNotContain("RAW_SIG");
        // 처리됨 토글 PUT은 시각·boolean뿐이라 대상이 아니다.
        assertThat(maskRequest("PUT", "/admin/api/inquiries/5/answered", "{\"answered\":true}"))
                .isEqualTo("{\"answered\":true}");
    }

    @Test
    void creditCompensationPushKeepsSubjectIdsAsAuditTrail() throws Exception {
        // #679 운영자 보상 통지는 누구에게 보냈고 누가 빠졌는지가 이 access log에만 남는다(push 로그는 개수만) —
        // subject ID는 가명 식별자라 마스크하지 않는다.
        String subject = "00000000-0000-4000-8000-000000000679";
        String request = "{\"subjectIds\":[\"" + subject + "\"]}";
        assertThat(maskRequest("POST", "/admin/api/push/credit-compensation", request)).isEqualTo(request);

        String response = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"requestedSubjects\":1,"
                + "\"targets\":1,\"accepted\":0,\"acceptedSubjectIds\":[],\"failedSubjectIds\":[\"" + subject + "\"],"
                + "\"noDeviceSubjectIds\":[],\"pushDisabledSubjectIds\":[]}}";
        JsonNode masked = objectMapper.readTree(masker.maskResponse(
                new MockHttpServletRequest("POST", "/admin/api/push/credit-compensation"), jsonResponse(),
                bytes(response), false));
        assertThat(masked.at("/body/failedSubjectIds/0").asText()).isEqualTo(subject);
        assertThat(masked.at("/body/accepted").asInt()).isZero();
    }

    @Test
    void myInquiryResponsesKeepIdStatusAndAnsweredAtOnly() throws Exception {
        // #529 앱 목록은 inquiries wrapper 아래 원소의 ID·상태·처리 시각만 남고, 상세는 답장 email·제목·내용·
        // 첨부 CDN URL(subject hash 포함)이 마스크다.
        String rawEmail = "RAW_EMAIL_529_NEVER_LOG@example.com";
        String rawTitle = "RAW_INQUIRY_TITLE_529_NEVER_LOG";
        String rawDescription = "RAW_INQUIRY_DESCRIPTION_529_NEVER_LOG";
        String rawUrl = "https://cdn.example/RAW_SUBJECT_HASH_529/inquiries/a.jpg";

        String listBody = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"inquiries\":[{\"inquiryId\":5,"
                + "\"title\":\"" + rawTitle + "\",\"status\":\"ANSWERED\","
                + "\"createdAt\":\"2026-09-23T09:00:00\",\"answeredAt\":\"2026-09-24T10:00:00\"}]}}";
        JsonNode maskedList = objectMapper.readTree(masker.maskResponse(
                new MockHttpServletRequest("GET", "/a/api/v1/inquiries"), jsonResponse(), bytes(listBody), false));
        assertThat(maskedList.at("/body/inquiries/0/inquiryId").asLong()).isEqualTo(5);
        assertThat(maskedList.at("/body/inquiries/0/status").asText()).isEqualTo("ANSWERED");
        assertThat(maskedList.at("/body/inquiries/0/answeredAt").asText()).isEqualTo("2026-09-24T10:00:00");
        assertThat(maskedList.at("/body/inquiries/0/title").asText()).isEqualTo("***");
        assertThat(maskedList.toString()).doesNotContain(rawTitle);

        String detailBody = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"inquiryId\":5,"
                + "\"title\":\"" + rawTitle + "\",\"status\":\"RECEIVED\",\"email\":\"" + rawEmail + "\","
                + "\"description\":\"" + rawDescription + "\",\"attachmentUrls\":[\"" + rawUrl + "\"],"
                + "\"createdAt\":\"2026-09-23T09:00:00\",\"answeredAt\":null}}";
        JsonNode maskedDetail = objectMapper.readTree(masker.maskResponse(
                new MockHttpServletRequest("GET", "/a/api/v1/inquiries/5"), jsonResponse(), bytes(detailBody), false));
        assertThat(maskedDetail.at("/body/inquiryId").asLong()).isEqualTo(5);
        assertThat(maskedDetail.at("/body/status").asText()).isEqualTo("RECEIVED");
        assertThat(maskedDetail.toString()).doesNotContain(rawEmail).doesNotContain(rawTitle)
                .doesNotContain(rawDescription).doesNotContain("RAW_SUBJECT_HASH_529");
    }

    @Test
    void aiTestPathMasksInputAndResultOnBothDirections() throws Exception {
        // #394 dev 테스트 경로는 staging을 거치지 않아 request에 사용자 원문이 그대로 실린다 —
        // 구조 필드(window·taskId·recordDate 등)만 남고 payload·userMemory·Event 텍스트는 마스크여야 한다.
        String rawInput = "RAW_AI_TEST_394_NEVER_LOG";
        String requestBody = "{\"recordDate\":\"2026-06-20\",\"recordTimeZone\":\"Asia/Seoul\","
                + "\"window\":{\"startAt\":\"2026-06-20T00:00:00+09:00\",\"endAt\":\"2026-06-21T00:00:00+09:00\"},"
                + "\"userMemory\":{\"summary\":\"" + rawInput + "\"},"
                + "\"sourceItems\":[{\"rawId\":\"6b5f2d3e-9c1a-4f88-9a2b-2f0d5c7e1a34\",\"itemType\":\"STAY\","
                + "\"startAt\":\"2026-06-20T12:00:00+09:00\",\"endAt\":null,"
                + "\"payload\":{\"places\":[\"" + rawInput + "\"]}}]}";

        JsonNode maskedRequest = objectMapper.readTree(
                maskRequest("POST", "/t/api/v1/timeline/test", requestBody));

        assertThat(maskedRequest.get("recordDate").asText()).isEqualTo("2026-06-20");
        assertThat(maskedRequest.at("/window/startAt").asText()).isEqualTo("2026-06-20T00:00:00+09:00");
        assertThat(maskedRequest.at("/sourceItems/0/rawId").asText())
                .isEqualTo("6b5f2d3e-9c1a-4f88-9a2b-2f0d5c7e1a34");
        assertThat(maskedRequest.at("/sourceItems/0/itemType").asText()).isEqualTo("STAY");
        assertThat(maskedRequest.get("userMemory").asText()).isEqualTo("***");
        assertThat(maskedRequest.at("/sourceItems/0/payload").asText()).isEqualTo("***");
        assertThat(maskedRequest.toString()).doesNotContain(rawInput);

        String rawEventText = "RAW_AI_EVENT_394_NEVER_LOG";
        String responseBody = "{\"taskId\":\"0198f2a1-7c3d-7000-8b2e-1f4a9c05d6e7\",\"timedOut\":true,"
                + "\"events\":[{"
                + "\"eventType\":\"MEAL\",\"title\":\"" + rawEventText + "\",\"subtitle\":null,"
                + "\"question\":\"" + rawEventText + "\",\"place\":\"" + rawEventText + "\","
                + "\"sourceRawIds\":[\"6b5f2d3e-9c1a-4f88-9a2b-2f0d5c7e1a34\"]}]}";

        JsonNode maskedResponse = objectMapper.readTree(masker.maskResponse(
                new MockHttpServletRequest("POST", "/t/api/v1/timeline/test"),
                jsonResponse(), bytes(responseBody), false));

        // 상관키 taskId는 로그에 남아야 AI 로그·Langfuse와 이어진다.
        assertThat(maskedResponse.get("taskId").asText()).isEqualTo("0198f2a1-7c3d-7000-8b2e-1f4a9c05d6e7");
        // timedOut은 사용자 값이 아닌 boolean 신호라 그대로 남는다(#394에서 헤더 대신 body로 옮겼다).
        assertThat(maskedResponse.get("timedOut").booleanValue()).isTrue();
        assertThat(maskedResponse.at("/events/0/eventType").asText()).isEqualTo("MEAL");
        assertThat(maskedResponse.at("/events/0/title").asText()).isEqualTo("***");
        assertThat(maskedResponse.at("/events/0/question").asText()).isEqualTo("***");
        assertThat(maskedResponse.at("/events/0/place").asText()).isEqualTo("***");
        assertThat(maskedResponse.toString()).doesNotContain(rawEventText);
    }

    @ParameterizedTest
    @MethodSource("privacyResponsePaths")
    void privacyResponseBodiesKeepOnlyAllowlistedSkeleton(String path) {
        // 응답은 ApiResponse envelope 구조(header.code·body)만 남고 원문 필드는 MASK다.
        String raw = "{\"header\":{\"code\":0,\"message\":\"정상 처리\"},"
                + "\"body\":{\"title\":\"RAW_PRIVACY_281_NEVER_LOG\"}}";

        String masked = masker.maskResponse(
                new MockHttpServletRequest("GET", path), jsonResponse(), bytes(raw), false);

        assertThat(masked)
                .isEqualTo("{\"header\":{\"code\":0,\"message\":\"***\"},\"body\":{\"title\":\"***\"}}")
                .doesNotContain("RAW_PRIVACY_281_NEVER_LOG");
    }

    private static Stream<String> privacyResponsePaths() {
        return Stream.of(
                "/a/api/v1/timeline/drafts/task-281",          // draft polling(전체 상태 — SUCCESS만이 아님)
                "/a/api/v1/timeline/daily-records",
                "/a/api/v3/timeline/daily-records/2026-08-11",
                "/a/api/v1/timeline/daily-records/by-id/42",
                "/a/api/v1/timeline/events/42",
                "/api/v1/terms",                               // 약관 목록(공개 조회)
                "/a/api/v1/terms/agreements",                  // 약관 동의 이력
                "/admin/api/inquiries",                        // 관리자 문의 목록(#518)
                "/admin/api/inquiries/42",                     // 관리자 문의 상세(#518)
                "/a/api/v1/inquiries",                         // 앱 내 문의 목록(#529)
                "/a/api/v1/inquiries/42");                     // 앱 내 문의 상세(#529)
    }

    @Test
    void unparseablePrivacyBodiesFallBackToPlaceholder() {
        // skeleton은 파싱 성공 시에만 — 파싱 불가 body는 형태 정보도 남기지 않는 고정 placeholder다.
        // malformed JSON도 [unavailable...]이 아닌 같은 placeholder
        assertThat(maskRequest("POST", "/a/api/v1/timeline/drafts", "{RAW_PRIVACY_281_NEVER_LOG"))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);

        // 비JSON body도 null이 아닌 placeholder
        MockHttpServletRequest nonJson = new MockHttpServletRequest("PUT", "/a/api/v1/timeline/events/1/memo");
        nonJson.setContentType("text/plain");
        assertThat(masker.maskRequest(nonJson, bytes("raw text memo"), false))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);

        // 캡처 상한 초과(truncate)도 [too large...]가 아닌 placeholder
        assertThat(masker.maskRequest(
                jsonRequest("POST", "/s/api/v1/timeline/drafts/task-281/result", "{}"), bytes("{}"), true))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);
        assertThat(masker.maskResponse(new MockHttpServletRequest("GET", "/a/api/v1/timeline/drafts/task-281"),
                jsonResponse(), bytes("{}"), true))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);

        // 미열람(empty) body도 null이 아닌 placeholder — body 존재 형태 정보도 남기지 않는다
        assertThat(masker.maskRequest(
                jsonRequest("POST", "/a/api/v1/timeline/drafts", "{}"), new byte[0], false))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);
    }

    @Test
    void draftCreationRequestKeepsStructureAndCollapsesPayload() throws Exception {
        String raw = """
                {"recordDate":"2026-07-08","recordAt":"2026-07-09T09:12:34","recordTimeZone":"Asia/Seoul",
                 "timelineWindow":{"startTime":"2026-07-08T00:00","endTime":"2026-07-09T00:00"},
                 "sourceItems":[{"itemType":"NOTIFICATION","rawId":"0190a1b2-0001-7000-8000-000000000001",
                 "startAt":"2026-07-08T09:05:00","endAt":null,
                 "payload":{"appName":"KakaoTalk","title":"RAW_PRIVACY_312_NEVER_LOG","text":"점심 뭐 먹지"}}]}
                """;

        String masked = maskRequest("POST", "/a/api/v1/timeline/drafts", raw);
        JsonNode json = objectMapper.readTree(masked);

        assertThat(json.get("recordDate").asText()).isEqualTo("2026-07-08");
        assertThat(json.get("recordTimeZone").asText()).isEqualTo("Asia/Seoul");
        assertThat(json.at("/timelineWindow/startTime").asText()).isEqualTo("2026-07-08T00:00");
        assertThat(json.at("/sourceItems/0/itemType").asText()).isEqualTo("NOTIFICATION");
        assertThat(json.at("/sourceItems/0/rawId").asText())
                .isEqualTo("0190a1b2-0001-7000-8000-000000000001");
        assertThat(json.at("/sourceItems/0/endAt").isNull()).isTrue();
        // payload는 내부 필드명 포함 subtree째 붕괴한다.
        assertThat(json.at("/sourceItems/0/payload").asText()).isEqualTo("***");
        assertThat(masked).doesNotContain("RAW_PRIVACY_312_NEVER_LOG", "KakaoTalk", "점심");
    }

    @Test
    void callbackRequestKeepsStatusCodesAndMasksErrorText() {
        // FAILED 진단 축(status·errorCode)은 남고, AI 자유 텍스트 error는 숫자·null이 아니라서 MASK다.
        assertThat(maskRequest("POST", "/s/api/v1/timeline/drafts/task-312/callback",
                "{\"status\":\"FAILED\",\"errorCode\":-1008,\"error\":\"boom RAW_PRIVACY_312_NEVER_LOG\"}"))
                .isEqualTo("{\"status\":\"FAILED\",\"errorCode\":-1008,\"error\":\"***\"}");

        // 숫자·null은 그대로 — 실제 null이 "마스킹된 민감값"처럼 오독되지 않는다. userMemory 원문은 붕괴.
        assertThat(maskRequest("POST", "/s/api/v2/user-memory/updates/task-312/result",
                "{\"status\":\"SUCCESS\",\"userMemory\":{\"tone\":\"소중한 하루\"},\"errorCode\":null,\"error\":null}"))
                .isEqualTo("{\"status\":\"SUCCESS\",\"userMemory\":\"***\",\"errorCode\":null,\"error\":null}");
    }

    @Test
    void pollingResponseKeepsEnvelopeStatusAndNumericError() {
        assertThat(maskGetResponse("/a/api/v1/timeline/drafts/task-312",
                "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":"
                        + "{\"status\":\"PROCESSING\",\"result\":null,\"error\":null,\"elapsedSeconds\":42}}"))
                .isEqualTo("{\"header\":{\"code\":0,\"message\":\"***\"},\"body\":"
                        + "{\"status\":\"PROCESSING\",\"result\":null,\"error\":null,\"elapsedSeconds\":42}}");

        // FAILED의 numeric error code는 진단 축이라 남는다.
        assertThat(maskGetResponse("/a/api/v1/timeline/drafts/task-312",
                "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"status\":\"FAILED\",\"result\":null,\"error\":-1008}}"))
                .isEqualTo("{\"header\":{\"code\":0,\"message\":\"***\"},\"body\":"
                        + "{\"status\":\"FAILED\",\"result\":null,\"error\":-1008}}");
    }

    @Test
    void dailyRecordResponseKeepsStructureAndMasksUserContent() throws Exception {
        String raw = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"dailyRecordId\":42,"
                + "\"recordDate\":\"2026-07-08\",\"emotionType\":\"HAPPY\",\"events\":[{"
                + "\"timelineEventId\":7,\"eventType\":\"MEAL\",\"startAt\":\"2026-07-08T12:00:00\","
                + "\"endAt\":null,\"title\":\"RAW_TITLE_312_NEVER_LOG\",\"subtitle\":null,"
                + "\"question\":\"오늘 점심 어땠나요?\",\"memo\":\"강남에서 점심\",\"items\":[{"
                + "\"timelineItemId\":9,\"itemType\":\"STAY\",\"rawId\":\"0190a1b2-0001-7000-8000-000000000002\","
                + "\"startAt\":\"2026-07-08T12:00:00\",\"endAt\":null,\"payload\":{\"address\":\"서울 강남구\"}}]}]}}";

        String masked = maskGetResponse("/a/api/v1/timeline/daily-records/2026-07-08", raw);
        JsonNode body = objectMapper.readTree(masked).get("body");

        assertThat(body.get("dailyRecordId").asInt()).isEqualTo(42);
        assertThat(body.get("emotionType").asText()).isEqualTo("HAPPY");
        assertThat(body.at("/events/0/eventType").asText()).isEqualTo("MEAL");
        assertThat(body.at("/events/0/title").asText()).isEqualTo("***");
        // allowlist 밖 필드는 null-여부도 숨긴다(타입 무관 MASK).
        assertThat(body.at("/events/0/subtitle").asText()).isEqualTo("***");
        assertThat(body.at("/events/0/items/0/timelineItemId").asInt()).isEqualTo(9);
        assertThat(body.at("/events/0/items/0/payload").asText()).isEqualTo("***");
        assertThat(masked).doesNotContain("RAW_TITLE_312_NEVER_LOG", "점심", "강남");
    }

    @Test
    void termsResponseMasksTitleAndContentUrlButKeepsStructure() {
        // 응답에 법률 원문은 더 이상 없지만(#320) title·contentUrl은 allowlist 밖이라 그대로 마스크된다 —
        // 실제 URL 값이 log preview에 남지 않는다(종류·버전은 구조 필드로 남아 추적에 충분하다).
        String raw = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"terms\":[{"
                + "\"termType\":\"TERMS_OF_SERVICE\",\"version\":\"1.0\",\"title\":\"이용약관\","
                + "\"contentUrl\":\"https://www.laimory.app/terms/terms-of-service/1.0\"}]}}";

        assertThat(maskGetResponse("/api/v1/terms", raw))
                .isEqualTo("{\"header\":{\"code\":0,\"message\":\"***\"},\"body\":{\"terms\":[{"
                        + "\"termType\":\"TERMS_OF_SERVICE\",\"version\":\"1.0\",\"title\":\"***\","
                        + "\"contentUrl\":\"***\"}]}}")
                .doesNotContain("laimory.app");
    }

    @Test
    void agreementHistoryResponseMasksContentUrl() {
        String raw = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"agreements\":[{"
                + "\"termType\":\"SENSITIVE_INFORMATION_CONSENT\",\"version\":\"1.0\",\"title\":\"민감정보 처리 동의\","
                + "\"contentUrl\":\"https://www.laimory.app/terms/sensitive-information-consent/1.0\","
                + "\"acceptedAt\":\"2026-09-02T09:30:00\"}]}}";

        assertThat(maskGetResponse("/a/api/v1/terms/agreements", raw))
                .isEqualTo("{\"header\":{\"code\":0,\"message\":\"***\"},\"body\":{\"agreements\":[{"
                        + "\"termType\":\"SENSITIVE_INFORMATION_CONSENT\",\"version\":\"1.0\",\"title\":\"***\","
                        + "\"contentUrl\":\"***\","
                        + "\"acceptedAt\":\"2026-09-02T09:30:00\"}]}}")
                .doesNotContain("laimory.app");
    }

    @Test
    void manualEventCreateRequestAndResponseKeepStructureAndMaskUserText() {
        // #326 수동 Event 생성 — request의 title/subtitle/memo와 이를 echo하는 response에서 원문이 남지 않는다.
        assertThat(maskRequest("POST", "/a/api/v1/timeline/daily-records/2026-07-08/events",
                "{\"eventType\":\"REST\",\"title\":\"RAW_TITLE_326_NEVER_LOG\",\"subtitle\":\"성수동\","
                        + "\"startAt\":\"2026-07-08T14:00:00\",\"endAt\":null,\"memo\":\"RAW_MEMO_326_NEVER_LOG\"}"))
                .isEqualTo("{\"eventType\":\"REST\",\"title\":\"***\",\"subtitle\":\"***\","
                        + "\"startAt\":\"2026-07-08T14:00:00\",\"endAt\":null,\"memo\":\"***\"}")
                .doesNotContain("RAW_TITLE_326_NEVER_LOG", "RAW_MEMO_326_NEVER_LOG", "성수동");

        String rawResponse = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"timelineEventId\":11,"
                + "\"eventType\":\"REST\",\"startAt\":\"2026-07-08T14:00:00\",\"endAt\":null,"
                + "\"title\":\"RAW_TITLE_326_NEVER_LOG\",\"subtitle\":null,\"question\":null,\"place\":null,"
                + "\"address\":null,\"memo\":\"RAW_MEMO_326_NEVER_LOG\",\"items\":[]}}";
        assertThat(masker.maskResponse(
                new MockHttpServletRequest("POST", "/a/api/v1/timeline/daily-records/2026-07-08/events"),
                jsonResponse(), bytes(rawResponse), false))
                // allowlist 밖 필드는 null-여부도 숨긴다(타입 무관 MASK) — 수동 생성의 question/place/address null 포함.
                .isEqualTo("{\"header\":{\"code\":0,\"message\":\"***\"},\"body\":{\"timelineEventId\":11,"
                        + "\"eventType\":\"REST\",\"startAt\":\"2026-07-08T14:00:00\",\"endAt\":null,"
                        + "\"title\":\"***\",\"subtitle\":\"***\",\"question\":\"***\",\"place\":\"***\","
                        + "\"address\":\"***\",\"memo\":\"***\",\"items\":[]}}")
                .doesNotContain("RAW_TITLE_326_NEVER_LOG", "RAW_MEMO_326_NEVER_LOG");
    }

    @Test
    void manualEventCreatePhotosKeepStructureAndCollapsePayload() throws Exception {
        // #361 photosToAdd — request의 rawId/시각 구조 필드는 남고 payload subtree(filename·URI·좌표)는 붕괴한다.
        String rawRequest = """
                {"eventType":"REST","title":"RAW_TITLE_361_NEVER_LOG","subtitle":null,
                 "startAt":"2026-07-08T14:00:00","endAt":null,
                 "photosToAdd":[{"rawId":"0190a1b2-0001-7000-8000-000000000001",
                 "startAt":"2026-07-08T14:05:00","endAt":null,
                 "payload":{"filename":"RAW_FILE_361_NEVER_LOG.jpg","clientPhotoUri":"content://media/1001",
                 "latitude":37.5665,"longitude":126.978}}]}
                """;
        JsonNode maskedRequest = objectMapper.readTree(
                maskRequest("POST", "/a/api/v1/timeline/daily-records/2026-07-08/events", rawRequest));

        assertThat(maskedRequest.at("/photosToAdd/0/rawId").asText())
                .isEqualTo("0190a1b2-0001-7000-8000-000000000001");
        assertThat(maskedRequest.at("/photosToAdd/0/startAt").asText()).isEqualTo("2026-07-08T14:05:00");
        assertThat(maskedRequest.at("/photosToAdd/0/endAt").isNull()).isTrue();
        assertThat(maskedRequest.at("/photosToAdd/0/payload").asText()).isEqualTo("***");
        assertThat(maskedRequest.toString())
                .doesNotContain("RAW_FILE_361_NEVER_LOG", "content://media/1001", "37.5665");

        // response의 items — timelineItemId/itemType/rawId는 남고 payload(photoUrl 포함)는 붕괴한다.
        String rawResponse = "{\"header\":{\"code\":0,\"message\":\"\"},\"body\":{\"timelineEventId\":11,"
                + "\"eventType\":\"REST\",\"startAt\":\"2026-07-08T14:00:00\",\"endAt\":null,"
                + "\"title\":\"RAW_TITLE_361_NEVER_LOG\",\"subtitle\":null,\"question\":null,\"place\":null,"
                + "\"address\":null,\"memo\":null,\"items\":[{\"timelineItemId\":21,\"itemType\":\"PHOTO\","
                + "\"rawId\":\"0190a1b2-0001-7000-8000-000000000001\",\"startAt\":\"2026-07-08T14:05:00\","
                + "\"endAt\":null,\"payload\":{\"filename\":\"RAW_FILE_361_NEVER_LOG.jpg\","
                + "\"photoUrl\":\"https://cdn.example/RAW_URL_361_NEVER_LOG.jpg\"}}]}}";
        JsonNode maskedResponse = objectMapper.readTree(masker.maskResponse(
                new MockHttpServletRequest("POST", "/a/api/v1/timeline/daily-records/2026-07-08/events"),
                jsonResponse(), bytes(rawResponse), false));

        assertThat(maskedResponse.at("/body/items/0/timelineItemId").asInt()).isEqualTo(21);
        assertThat(maskedResponse.at("/body/items/0/itemType").asText()).isEqualTo("PHOTO");
        assertThat(maskedResponse.at("/body/items/0/rawId").asText())
                .isEqualTo("0190a1b2-0001-7000-8000-000000000001");
        assertThat(maskedResponse.at("/body/items/0/payload").asText()).isEqualTo("***");
        assertThat(maskedResponse.toString())
                .doesNotContain("RAW_FILE_361_NEVER_LOG", "RAW_URL_361_NEVER_LOG", "RAW_TITLE_361_NEVER_LOG");
    }

    @Test
    void aiInputResponseKeepsStructureAndMasksUserMemoryAndPayload() throws Exception {
        // #258 입력 조회 응답에 사용자 프로필 전체(userMemory)가 실린다 — 구조 필드만 남고 원문은 붕괴한다.
        String raw = "{\"taskId\":\"0190a1b2-0001-7000-8000-000000000009\",\"recordDate\":\"2026-07-08\","
                + "\"recordTimeZone\":\"Asia/Seoul\",\"window\":{\"startAt\":\"2026-07-08T00:00:00+09:00\","
                + "\"endAt\":\"2026-07-09T00:00:00+09:00\"},"
                + "\"userMemory\":{\"basicProfile\":\"RAW_MEMORY_258_NEVER_LOG\"},"
                + "\"sourceItems\":[{\"rawId\":\"0190a1b2-0001-7000-8000-000000000001\",\"itemType\":\"STAY\","
                + "\"startAt\":\"2026-07-08T12:00:00+09:00\",\"endAt\":null,"
                + "\"payload\":{\"address\":\"RAW_ADDRESS_258_NEVER_LOG\"}}],"
                + "\"taskToken\":\"RAW_TOKEN_258_NEVER_LOG\"}";

        JsonNode masked = objectMapper.readTree(
                maskGetResponse("/s/api/v1/timeline/drafts/0190a1b2-0001-7000-8000-000000000009/input", raw));

        assertThat(masked.get("taskId").asText()).isEqualTo("0190a1b2-0001-7000-8000-000000000009");
        assertThat(masked.get("recordDate").asText()).isEqualTo("2026-07-08");
        assertThat(masked.at("/sourceItems/0/rawId").asText()).isEqualTo("0190a1b2-0001-7000-8000-000000000001");
        assertThat(masked.at("/sourceItems/0/itemType").asText()).isEqualTo("STAY");
        assertThat(masked.get("userMemory").asText()).isEqualTo("***");
        assertThat(masked.at("/sourceItems/0/payload").asText()).isEqualTo("***");
        assertThat(masked.get("taskToken").asText()).isEqualTo("***");
        assertThat(masked.toString()).doesNotContain(
                "RAW_MEMORY_258_NEVER_LOG", "RAW_ADDRESS_258_NEVER_LOG", "RAW_TOKEN_258_NEVER_LOG");
    }

    @Test
    void manualEventCreatePathDoesNotCaptureOtherMethodsOrEmotionPut() {
        // 같은 날짜 계열 경로의 다른 method는 오매칭하지 않는다 — 감정 PUT body는 enum뿐이라 대상이 아니다.
        assertThat(maskRequest("PUT", "/a/api/v1/timeline/daily-records/2026-07-08/emotion",
                "{\"emotionType\":\"HAPPY\"}"))
                .isEqualTo("{\"emotionType\":\"HAPPY\"}");
        assertThat(maskRequest("GET", "/a/api/v1/timeline/daily-records/2026-07-08/events", "{\"safe\":\"kept\"}"))
                .isEqualTo("{\"safe\":\"kept\"}");
        assertThat(masker.maskResponse(
                new MockHttpServletRequest("GET", "/a/api/v1/timeline/daily-records/2026-07-08/events"),
                jsonResponse(), bytes("{\"safe\":\"kept\"}"), false))
                .isEqualTo("{\"safe\":\"kept\"}");
    }

    @Test
    void shapeGuardMasksNonStructuralTextEvenInSafeFields() {
        // 클라 버그로 구조 필드에 원문이 실려도 공백·비ASCII·장문(>64자)은 통과하지 못한다.
        assertThat(maskRequest("POST", "/a/api/v1/timeline/drafts",
                "{\"rawId\":\"오늘 강남 RAW_PRIVACY_312_NEVER_LOG\",\"recordDate\":\"2026-07-08\","
                        + "\"sourceRawIds\":[\"0190a1b2-0001-7000-8000-000000000001\",\"두 단어\"],"
                        + "\"status\":\"" + "a".repeat(65) + "\"}"))
                .isEqualTo("{\"rawId\":\"***\",\"recordDate\":\"2026-07-08\","
                        + "\"sourceRawIds\":[\"0190a1b2-0001-7000-8000-000000000001\",\"***\"],\"status\":\"***\"}");
    }

    @Test
    void methodDistinguishesPrivacyTargetsOnSamePath() {
        // 같은 경로라도 method가 다르면 대상이 아니다 — 목록 GET request는 일반 규칙으로 남는다.
        assertThat(maskRequest("GET", "/a/api/v1/timeline/drafts", "{\"safe\":\"kept\"}"))
                .isEqualTo("{\"safe\":\"kept\"}");
        // response도 method 판정 — draft 생성 POST의 response(taskId 등)는 마스킹하지 않는다.
        assertThat(masker.maskResponse(new MockHttpServletRequest("POST", "/a/api/v1/timeline/drafts"),
                jsonResponse(), bytes("{\"taskId\":\"task-281\"}"), false))
                .isEqualTo("{\"taskId\":\"task-281\"}");
    }

    @Test
    void nonPrivacyPathsKeepFieldLevelMasking() {
        // presign(photo-uploads)은 대상 아님 — 기존 필드 기반 secret 마스킹이 그대로 적용된다.
        String presign = maskRequest("POST", "/a/api/v1/timeline/drafts/photo-uploads",
                "{\"filename\":\"a.jpg\",\"uploadUrl\":\"RAW_URL_281_NEVER_LOG\"}");
        assertThat(presign).contains("\"filename\":\"a.jpg\"").doesNotContain("RAW_URL_281_NEVER_LOG");

        // drafts 목록 GET response는 polling 단건과 달리 대상 아님.
        assertThat(masker.maskResponse(new MockHttpServletRequest("GET", "/a/api/v1/timeline/drafts"),
                jsonResponse(), bytes("{\"tasks\":[]}"), false))
                .isEqualTo("{\"tasks\":[]}");
    }

    @Test
    void termAgreementPostRequestKeepsFieldLevelMasking() {
        // 동의 POST request에는 약관 원문이 없고 type/version뿐 — 전체 치환 대상이 아니라 일반 JSON 규칙이다.
        assertThat(maskRequest("POST", "/a/api/v1/terms/agreements",
                "{\"agreements\":[{\"termType\":\"TERMS_OF_SERVICE\",\"version\":\"1.0\"}]}"))
                .contains("\"termType\":\"TERMS_OF_SERVICE\"")
                .contains("\"version\":\"1.0\"");
        // 같은 경로라도 GET response만 전체 치환된다(위 privacyResponsePaths 참여) — POST response는 body=null이라 대상 아님.
        assertThat(masker.maskResponse(new MockHttpServletRequest("POST", "/a/api/v1/terms/agreements"),
                jsonResponse(), bytes("{\"header\":{\"code\":0}}"), false))
                .isEqualTo("{\"header\":{\"code\":0}}");
    }

    @Test
    void authPathJudgmentPrecedesBodyChecks() {
        // 순서 교정 회귀 방지 — 비JSON content type이어도 auth 경로는 placeholder다.
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/token");
        request.setContentType("text/plain");

        assertThat(masker.maskRequest(request, bytes("appCode=RAW_SECRET_281_NEVER_LOG"), false))
                .isEqualTo(AccessLogBodyMasker.MASKED_AUTH_BODY);
    }

    @Test
    void malformedJsonUsesPlaceholderWithoutRawInput() {
        String raw = "{RAW_SECRET_152_NEVER_LOG";

        String masked = maskRequest("/api/v1/test", raw);

        assertThat(masked).isEqualTo("[unavailable: invalid or unmaskable JSON]");
        assertThat(masked).doesNotContain(raw);
    }

    @Test
    void nonJsonAndUnreadBodyAreNull() {
        MockHttpServletRequest nonJson = new MockHttpServletRequest("POST", "/api/v1/test");
        nonJson.setContentType("text/plain");

        assertThat(masker.maskRequest(nonJson, bytes("hello"), false)).isNull();

        MockHttpServletRequest unread = jsonRequest("/api/v1/test", "{\"safe\":true}");
        assertThat(masker.maskRequest(unread, new byte[0], false)).isNull();
    }

    @Test
    void overflowUsesTooLargePlaceholder() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType("application/json");

        assertThat(masker.maskResponse(new MockHttpServletRequest("GET", "/api/v1/test"), response, bytes("{}"), true))
                .isEqualTo("[too large: body exceeds 524288 bytes]");
    }

    @Test
    void responseJsonBytesAreDecodedWithoutServletFallbackCharset() {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getContentType()).thenReturn("application/json");
        when(response.getCharacterEncoding()).thenReturn(StandardCharsets.ISO_8859_1.name());

        assertThat(masker.maskResponse(new MockHttpServletRequest("GET", "/api/v1/test"),
                response, bytes("{\"title\":\"한글 일기\"}"), false))
                .isEqualTo("{\"title\":\"한글 일기\"}");
    }

    @Test
    void compactJsonIsSanitizedToBoundedTextPreview() {
        String body = "{\"safe\":\"" + "가".repeat(AccessLogBodyMasker.MAX_LOGGED_CHARS + 1000) + "\"}";

        String masked = maskRequest("/api/v1/test", body);

        assertThat(masked).hasSize(65536).endsWith("…");
    }

    @Test
    void hidesPlayIdentityAndWrappedPushEvenForMalformedBodies() {
        assertThat(maskRequest("/a/api/v1/payments/google-play", "sensitive"))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);
        assertThat(maskRequest("/s/api/v1/payments/google-play/notifications", "{\"message\":{\"data\":\"sensitive\"}}"))
                .isEqualTo(AccessLogBodyMasker.MASKED_PRIVACY_BODY);
        assertThat(maskGetResponse("/a/api/v1/credit/store", "{\"obfuscatedAccountId\":\"sensitive\"}"))
                .doesNotContain("sensitive").contains("***");
    }

    private String maskRequest(String path, String body) {
        return maskRequest("POST", path, body);
    }

    private String maskRequest(String method, String path, String body) {
        MockHttpServletRequest request = jsonRequest(method, path, body);
        return masker.maskRequest(request, bytes(body), false);
    }

    private String maskGetResponse(String path, String body) {
        return masker.maskResponse(new MockHttpServletRequest("GET", path), jsonResponse(), bytes(body), false);
    }

    private static MockHttpServletRequest jsonRequest(String path, String body) {
        return jsonRequest("POST", path, body);
    }

    private static MockHttpServletRequest jsonRequest(String method, String path, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setContentType("application/json");
        request.setCharacterEncoding(StandardCharsets.UTF_8.name());
        request.setContent(bytes(body));
        return request;
    }

    private static MockHttpServletResponse jsonResponse() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType("application/json");
        return response;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
