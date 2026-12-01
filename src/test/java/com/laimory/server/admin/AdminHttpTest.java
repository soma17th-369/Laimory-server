package com.laimory.server.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.laimory.server.appconfig.AppConfig;
import com.laimory.server.appconfig.AppConfigController;
import com.laimory.server.appconfig.AppConfigRepository;
import com.laimory.server.appconfig.AppConfigService;
import com.laimory.server.auth.security.ApiErrorResponseWriter;
import com.laimory.server.common.error.GlobalExceptionHandler;
import com.laimory.server.common.logging.TrustedEdgeRequestFilter;
import com.laimory.server.inquiry.InquiryObjectKeys;
import com.laimory.server.inquiry.entity.Inquiry;
import com.laimory.server.inquiry.entity.InquiryAttachment;
import com.laimory.server.inquiry.repository.InquiryAttachmentRepository;
import com.laimory.server.inquiry.repository.InquiryRepository;
import com.laimory.server.inquiry.service.InquiryAttachmentService;
import com.laimory.server.inquiry.service.InquiryService;
import com.laimory.server.notice.entity.Notice;
import com.laimory.server.notice.repository.NoticeRepository;
import com.laimory.server.notice.service.NoticeService;
import com.laimory.server.notice.service.NoticeThumbnailService;
import com.laimory.server.push.dto.CreditCompensationPushResponse;
import com.laimory.server.push.service.CreditCompensationPushNotifier;
import com.laimory.server.terms.TermType;
import com.laimory.server.terms.entity.TermDocument;
import com.laimory.server.terms.repository.TermDocumentRepository;
import com.laimory.server.terms.service.TermDocumentRegistrationService;
import com.laimory.server.terms.service.TermDocumentService;
import com.laimory.server.testsupport.TestSubjects;
import com.laimory.server.timeline.photo.S3PhotoStorageService;
import java.net.CookieManager;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.session.SessionAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

/** DB를 mock하되 실제 Tomcat connector·filter·CSRF session·MVC 경계는 모두 실 HTTP로 검증한다. */
@SpringBootTest(classes = AdminHttpTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"APP_ENV=local", "APP_ADMIN_PORT=0", "management.server.port=0",
                "management.endpoint.health.group.readiness.include=readinessState", "SWAGGER_ENABLED=true",
                "photo.cdn.domain=cdn.example"})
@DirtiesContext
class AdminHttpTest {
    @LocalServerPort int mainPort;
    @LocalManagementPort int managementPort;
    @Autowired AdminServer server;
    @Autowired ObjectMapper mapper;
    @MockitoBean TermDocumentService documents;
    @MockitoBean TermDocumentRepository repository;
    @MockitoBean AppConfigRepository configs;
    @MockitoBean NoticeRepository notices;
    @MockitoBean InquiryRepository inquiries;
    @MockitoBean InquiryAttachmentRepository inquiryAttachments;
    @MockitoBean S3PhotoStorageService storage;
    @MockitoBean CreditCompensationPushNotifier creditCompensationPushes;
    private HttpClient client;
    private JsonNode csrf;

    @BeforeEach
    void setUp() throws Exception {
        client = HttpClient.newBuilder().cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(5)).build();
        AppConfig config = new AppConfig();
        config.updateVersions(1L, 2L);
        when(configs.findTop2ByOrderByAppConfigIdAsc()).thenReturn(List.of(config));
        when(documents.findAllTermGroups()).thenReturn(List.of());
        when(documents.findCurrentDocuments(any())).thenReturn(List.of());
        HttpResponse<String> bootstrap = request("GET", "/admin/api/csrf", null, null, false);
        assertThat(bootstrap.statusCode()).isEqualTo(200);
        csrf = mapper.readTree(bootstrap.body()).path("body");
        assertThat(csrf.path("token").asText()).isNotBlank();
    }

    @Test
    void onlyActualAdminPortServesPage_andPublicManagementContinue() throws Exception {
        assertThat(server.boundPort()).isPositive().isNotEqualTo(mainPort).isNotEqualTo(managementPort);
        for (String path : List.of("/admin", "/admin/", "/admin/index.html", "/admin/admin.js", "/admin/admin.css", "/admin/api/terms",
                "/admin/api/notices", "/admin/api/inquiries")) {
            assertThat(request("GET", path, null, null, false).statusCode()).as(path).isEqualTo(200);
            assertThat(raw(mainPort, path, "Host: localhost:" + server.boundPort())).as(path).startsWith("HTTP/1.1 404");
            assertThat(raw(managementPort, path, "Host: localhost:" + server.boundPort())).as(path).startsWith("HTTP/1.1 404");
        }
        assertThat(raw(mainPort, "/api/v1/intro", "Host: localhost:" + mainPort)).startsWith("HTTP/1.1 200");
        assertThat(raw(mainPort, "/readyz", "Host: localhost:" + mainPort)).startsWith("HTTP/1.1 200");
        assertThat(raw(managementPort, "/actuator/health", "Host: localhost:" + managementPort)).startsWith("HTTP/1.1 200");
        String openApi = raw(mainPort, "/v3/api-docs", "Host: localhost:" + mainPort);
        assertThat(openApi).startsWith("HTTP/1.1 200").doesNotContain("/admin");
    }

    @Test
    void spoofedAuthorityXffAndEncodedPathsDoNotBypassPortGuard() throws Exception {
        int port = server.boundPort();
        for (String host : List.of("evil.example:" + port, "localhost.evil:" + port, "localhost", "localhost:0", "127.0.0.2:" + port)) {
            assertThat(raw(port, "/admin/api/csrf", "Host: " + host)).as(host).startsWith("HTTP/1.1 404");
        }
        assertThat(raw(port, "/admin/api/csrf", "Host: 127.0.0.1:" + port)).startsWith("HTTP/1.1 200");
        assertThat(raw(port, "/admin/api/csrf", "Host: localhost:" + port, "X-Forwarded-For: 127.0.0.1")).startsWith("HTTP/1.1 404");
        assertThat(raw(port, "/admin/api/csrf", "Host: localhost:" + port, "Host: localhost:" + port)).startsWith("HTTP/1.1 400");
        assertThat(raw(port, "/admin/api/csrf")).startsWith("HTTP/1.1 400");
        for (String path : List.of("/%61dmin/api/csrf", "/admin;ignored/api/csrf", "/a/../admin/api/csrf")) {
            assertThat(raw(mainPort, path, "Host: localhost:" + port)).as(path).startsWith("HTTP/1.1 404");
        }
    }

    @Test
    void unsafeRequestsRequirePairedOriginCsrfAndJson() throws Exception {
        String json = "{\"minAppVersion\":3,\"recommendAppVersion\":5}";
        String cookie = ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies()
                .stream().map(Object::toString).collect(java.util.stream.Collectors.joining("; "));
        assertThat(rawRequest(server.boundPort(), "PUT", "/admin/api/app-config", json,
                "Host: evil.example:" + server.boundPort(), "Origin: " + origin(), "Cookie: " + cookie,
                csrf.path("headerName").asText() + ": " + csrf.path("token").asText(),
                "Content-Type: application/json")).startsWith("HTTP/1.1 404");
        for (String origin : new String[] {null, "null", "https://evil.example", "http://127.0.0.1:" + server.boundPort()}) {
            assertThat(request("PUT", "/admin/api/app-config", json, origin, true).statusCode()).isEqualTo(403);
        }
        assertThat(request("PUT", "/admin/api/app-config", json, origin(), false).statusCode()).isEqualTo(403);
        String token = csrf.path("token").asText();
        ((com.fasterxml.jackson.databind.node.ObjectNode) csrf).put("token", "invalid");
        assertThat(request("PUT", "/admin/api/app-config", json, origin(), true).statusCode()).isEqualTo(403);
        ((com.fasterxml.jackson.databind.node.ObjectNode) csrf).put("token", token);
        verifyNoInteractions(configs);
        assertThat(request("PUT", "/admin/api/app-config", json, origin(), true).statusCode()).isEqualTo(200);
        assertThat(request("GET", "/api/v1/intro", null, null, false).body()).contains("\"minAppVersion\":3");
        HttpRequest form = HttpRequest.newBuilder(URI.create(origin() + "/admin/api/app-config"))
                .header("Origin", origin()).header(csrf.path("headerName").asText(), token)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .PUT(HttpRequest.BodyPublishers.ofString("minAppVersion=8&recommendAppVersion=9")).build();
        assertThat(client.send(form, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(415);
        HttpResponse<String> preflight = request("OPTIONS", "/admin/api/app-config", null, "https://evil.example", false);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
    }

    @Test
    void inputValidation_andInsertDuplicateMapToHttpStatus() throws Exception {
        String type = TermType.values()[0].name();
        String json = "{\"termType\":\"" + type + "\",\"version\":\"2.0\",\"title\":\"new\",\"contentUrl\":\"https://example.com/doc\",\"publicationConfirmed\":true}";
        for (String bad : List.of(json.replace("2.0", "01.0"), json.replace("https:", "http:"), json.replace("true", "false"), json.replace(type, "UNSUPPORTED"))) {
            assertThat(request("POST", "/admin/api/terms", bad, origin(), true).statusCode()).isEqualTo(400);
        }
        verifyNoInteractions(repository);
        doThrow(new DataIntegrityViolationException("PK", new SQLException("duplicate", "23000", 1062)))
                .when(repository).insert(any(), any(), any(), any(), any());
        HttpResponse<String> duplicate = request("POST", "/admin/api/terms", json, origin(), true);
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(duplicate.body()).contains("-3003");
        for (String versions : List.of("{}", "{\"minAppVersion\":0,\"recommendAppVersion\":1}",
                "{\"minAppVersion\":3,\"recommendAppVersion\":2}", "{\"minAppVersion\":1.5,\"recommendAppVersion\":2}",
                "{\"minAppVersion\":1,\"recommendAppVersion\":9223372036854775808}")) {
            assertThat(request("PUT", "/admin/api/app-config", versions, origin(), true).statusCode()).isEqualTo(400);
        }
    }

    @Test
    void noticeEndpointsValidateInputAndMapNotFoundAndSuccessToHttpStatus() throws Exception {
        Notice notice = Notice.of("점검 안내", "https://example.com/notices/5");
        ReflectionTestUtils.setField(notice, "noticeId", 5L);
        when(notices.findAllByOrderByNoticeIdDesc()).thenReturn(List.of(notice));
        when(notices.save(any(Notice.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(notices.findByNoticeId(5L)).thenReturn(Optional.of(notice));
        when(notices.findByNoticeId(404L)).thenReturn(Optional.empty());

        HttpResponse<String> list = request("GET", "/admin/api/notices", null, null, false);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("\"noticeId\":5").contains("\"title\":\"점검 안내\"")
                .contains("\"contentUrl\":\"https://example.com/notices/5\"").contains("\"hidden\":false");

        for (String bad : List.of("{}", "{\"title\":\"  \",\"contentUrl\":\"https://example.com/n\"}",
                "{\"title\":\"t\",\"contentUrl\":\" \"}",
                "{\"title\":\"t\",\"contentUrl\":\"http://example.com/n\"}",
                "{\"title\":\"" + "x".repeat(256) + "\",\"contentUrl\":\"https://example.com/n\"}")) {
            assertThat(request("POST", "/admin/api/notices", bad, origin(), true).statusCode()).as(bad).isEqualTo(400);
        }
        verify(notices, never()).save(any());
        HttpResponse<String> created = request("POST", "/admin/api/notices",
                "{\"title\":\" 새 공지 \",\"contentUrl\":\"https://example.com/notices/6\"}", origin(), true);
        assertThat(created.statusCode()).isEqualTo(201);
        // 관리자 쓰기는 결과를 싣지 않는다(#528) — 저장된 행으로 trim·초기 노출 상태를 확인한다.
        assertThat(writeBody(created).isNull()).isTrue();
        ArgumentCaptor<Notice> saved = ArgumentCaptor.forClass(Notice.class);
        verify(notices).save(saved.capture());
        assertThat(saved.getValue().getTitle()).isEqualTo("새 공지");
        assertThat(saved.getValue().isHidden()).isFalse();

        assertThat(request("PUT", "/admin/api/notices/5",
                "{\"title\":\"수정\",\"contentUrl\":\"https://example.com/notices/5-r2\"}", origin(), true).statusCode()).isEqualTo(200);
        assertThat(notice.getTitle()).isEqualTo("수정");
        assertThat(notice.getContentUrl()).isEqualTo("https://example.com/notices/5-r2");
        assertThat(request("PUT", "/admin/api/notices/5/visibility", "{}", origin(), true).statusCode()).isEqualTo(400);
        assertThat(notice.isHidden()).isFalse();
        HttpResponse<String> hidden = request("PUT", "/admin/api/notices/5/visibility", "{\"hidden\":true}", origin(), true);
        assertThat(hidden.statusCode()).isEqualTo(200);
        assertThat(writeBody(hidden).isNull()).isTrue();
        assertThat(notice.isHidden()).isTrue();
        HttpResponse<String> missing = request("PUT", "/admin/api/notices/404/visibility", "{\"hidden\":true}", origin(), true);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("-404");
    }

    @Test
    void noticePopupEndpointTogglesOnlyThatNoticeAndMapsValidationAndNotFound() throws Exception {
        Notice target = Notice.of("팝업 대상", "https://example.com/notices/5");
        ReflectionTestUtils.setField(target, "noticeId", 5L);
        target.changeThumbnail("0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a6.webp");
        Notice other = Notice.of("기존 팝업", "https://example.com/notices/4");
        ReflectionTestUtils.setField(other, "noticeId", 4L);
        other.changeThumbnail("0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a7.jpg");
        other.changePopup(true);
        when(notices.findAllByOrderByNoticeIdDesc()).thenReturn(List.of(target, other));
        when(notices.findByNoticeId(5L)).thenReturn(Optional.of(target));
        when(notices.findByNoticeId(404L)).thenReturn(Optional.empty());

        HttpResponse<String> list = request("GET", "/admin/api/notices", null, null, false);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("\"noticeId\":5,").contains("\"popup\":false").contains("\"popup\":true");

        assertThat(request("PUT", "/admin/api/notices/5/popup", "{}", origin(), true).statusCode()).isEqualTo(400);
        assertThat(target.isPopup()).isFalse();
        HttpResponse<String> designated = request("PUT", "/admin/api/notices/5/popup", "{\"popup\":true}", origin(), true);
        assertThat(designated.statusCode()).isEqualTo(200);
        assertThat(writeBody(designated).isNull()).isTrue();
        // 여러 건 지정 가능 — 다른 공지의 기존 지정은 그대로다.
        assertThat(target.isPopup()).isTrue();
        assertThat(other.isPopup()).isTrue();
        assertThat(request("PUT", "/admin/api/notices/5/popup", "{\"popup\":false}", origin(), true).statusCode())
                .isEqualTo(200);
        assertThat(target.isPopup()).isFalse();
        HttpResponse<String> missing = request("PUT", "/admin/api/notices/404/popup", "{\"popup\":true}", origin(), true);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("-404");
    }

    @Test
    void noticePopupDesignationWithoutThumbnailIsBadRequest() throws Exception {
        Notice notice = Notice.of("썸네일 없음", "https://example.com/notices/5");
        ReflectionTestUtils.setField(notice, "noticeId", 5L);
        when(notices.findByNoticeId(5L)).thenReturn(Optional.of(notice));

        HttpResponse<String> rejected = request("PUT", "/admin/api/notices/5/popup", "{\"popup\":true}", origin(), true);

        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(notice.isPopup()).isFalse();
    }

    @Test
    void noticeThumbnailUploadIssuesSignedUrlUnderNoticesPrefixAndRejectsInvalidFiles() throws Exception {
        when(storage.generatePresignedPutUrl(anyString(), eq("image/webp"), eq(2048L)))
                .thenAnswer(invocation -> "https://s3.example/" + invocation.getArgument(0) + "?signed");

        HttpResponse<String> issued = request("POST", "/admin/api/notices/thumbnail-uploads",
                "{\"contentType\":\"image/webp\",\"size\":2048}", origin(), true);

        assertThat(issued.statusCode()).isEqualTo(200);
        JsonNode body = writeBody(issued);
        assertThat(body.path("filename").asText()).endsWith(".webp");
        assertThat(body.path("uploadUrl").asText())
                .isEqualTo("https://s3.example/notices/" + body.path("filename").asText() + "?signed");
        for (String bad : List.of("{}", "{\"contentType\":\"image/webp\"}", "{\"contentType\":\"image/gif\",\"size\":2048}",
                "{\"contentType\":\"image/webp\",\"size\":0}", "{\"contentType\":\"image/webp\",\"size\":10485761}")) {
            assertThat(request("POST", "/admin/api/notices/thumbnail-uploads", bad, origin(), true).statusCode())
                    .as(bad).isEqualTo(400);
        }
    }

    @Test
    void noticeThumbnailEndpointStoresFilenameShownAsCdnUrlAndMapsValidationAndNotFound() throws Exception {
        Notice notice = Notice.of("점검 안내", "https://example.com/notices/5");
        ReflectionTestUtils.setField(notice, "noticeId", 5L);
        when(notices.findByNoticeId(5L)).thenReturn(Optional.of(notice));
        when(notices.findByNoticeId(404L)).thenReturn(Optional.empty());
        when(notices.findAllByOrderByNoticeIdDesc()).thenReturn(List.of(notice));
        String filename = "0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a6.png";

        assertThat(request("PUT", "/admin/api/notices/5/thumbnail", "{\"filename\":\"../" + filename + "\"}",
                origin(), true).statusCode()).isEqualTo(400);
        assertThat(notice.getThumbnailFilename()).isNull();
        HttpResponse<String> stored = request("PUT", "/admin/api/notices/5/thumbnail",
                "{\"filename\":\"" + filename + "\"}", origin(), true);
        assertThat(stored.statusCode()).isEqualTo(200);
        assertThat(writeBody(stored).isNull()).isTrue();
        assertThat(request("GET", "/admin/api/notices", null, null, false).body())
                .contains("\"thumbnailUrl\":\"https://cdn.example/notices/" + filename + "\"");
        HttpResponse<String> missing = request("PUT", "/admin/api/notices/404/thumbnail",
                "{\"filename\":\"" + filename + "\"}", origin(), true);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("-404");
    }

    @Test
    void inquiryEndpointsListDetailWithCdnViewUrlsAndToggleAnswered() throws Exception {
        Inquiry inquiry = Inquiry.of(TestSubjects.id(3L), "user@example.com", "앱이 멈춰요",
                "사진 올리면 멈춰요");
        ReflectionTestUtils.setField(inquiry, "inquiryId", 9L);
        InquiryAttachment attachment = InquiryAttachment.of(9L, "0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a6.jpg");
        when(inquiries.findAllByOrderByInquiryIdDesc()).thenReturn(List.of(inquiry));
        when(inquiries.findByInquiryId(9L)).thenReturn(Optional.of(inquiry));
        when(inquiries.findByInquiryId(404L)).thenReturn(Optional.empty());
        when(inquiryAttachments.findByInquiryIdOrderByInquiryAttachmentIdAsc(9L)).thenReturn(List.of(attachment));

        HttpResponse<String> list = request("GET", "/admin/api/inquiries", null, null, false);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("\"inquiryId\":9")
                .contains("\"email\":\"user@example.com\"").contains("\"title\":\"앱이 멈춰요\"")
                .contains("\"answeredAt\":null")
                .doesNotContain("attachmentCount");

        HttpResponse<String> detail = request("GET", "/admin/api/inquiries/9", null, null, false);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("\"title\":\"앱이 멈춰요\"")
                .contains("\"description\":\"사진 올리면 멈춰요\"")
                .contains("\"filename\":\"0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a6.jpg\"")
                // 앱 소유자 상세와 같은 무서명 CDN URL(#529) — presigned GET 서명이 없다.
                .contains("\"viewUrl\":\"https://cdn.example/" + InquiryObjectKeys.subjectPrefix(TestSubjects.id(3L))
                        + "0199a1b2-c3d4-7e5f-8a90-b1c2d3e4f5a6.jpg\"")
                .doesNotContain("X-Amz-");
        assertThat(request("GET", "/admin/api/inquiries/404", null, null, false).statusCode()).isEqualTo(404);

        assertThat(request("PUT", "/admin/api/inquiries/9/answered", "{}", origin(), true).statusCode()).isEqualTo(400);
        assertThat(inquiry.isAnswered()).isFalse();
        HttpResponse<String> answered = request("PUT", "/admin/api/inquiries/9/answered", "{\"answered\":true}", origin(), true);
        assertThat(answered.statusCode()).isEqualTo(200);
        assertThat(inquiry.isAnswered()).isTrue();
        assertThat(writeBody(answered).isNull()).isTrue();
        assertThat(request("PUT", "/admin/api/inquiries/9/answered", "{\"answered\":false}", origin(), true).statusCode()).isEqualTo(200);
        assertThat(inquiry.isAnswered()).isFalse();
        assertThat(request("PUT", "/admin/api/inquiries/404/answered", "{\"answered\":true}", origin(), true).statusCode()).isEqualTo(404);
    }

    @Test
    void creditCompensationPushRejectsInvalidSubjectListsWithoutSending() throws Exception {
        for (String bad : List.of("{}", "{\"subjectIds\":[]}", "{\"subjectIds\":[null]}", "{\"subjectIds\":[\"not-a-uuid\"]}")) {
            assertThat(request("POST", "/admin/api/push/credit-compensation", bad, origin(), true).statusCode())
                    .as(bad).isEqualTo(400);
        }
        verifyNoInteractions(creditCompensationPushes);
    }

    @Test
    void creditCompensationPushSendsToGivenSubjectsAndReturnsOutcomePerSubject() throws Exception {
        UUID delivered = TestSubjects.id(7L);
        UUID disabled = TestSubjects.id(8L);
        when(creditCompensationPushes.notifyAll(List.of(delivered, disabled)))
                .thenReturn(new CreditCompensationPushResponse(2, 1, 1,
                        List.of(delivered), List.of(), List.of(), List.of(disabled)));
        String body = "{\"subjectIds\":[\"" + delivered + "\",\"" + disabled + "\"]}";

        HttpResponse<String> response = request("POST", "/admin/api/push/credit-compensation", body, origin(), true);

        // 운영자는 화면(과 access log)에서 누가 빠졌는지 확인한다 — 쓰기지만 결과를 돌려준다(#679).
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(writeBody(response)).isEqualTo(mapper.readTree("{\"requestedSubjects\":2,\"targets\":1,"
                + "\"accepted\":1,\"acceptedSubjectIds\":[\"" + delivered + "\"],\"failedSubjectIds\":[],"
                + "\"noDeviceSubjectIds\":[],\"pushDisabledSubjectIds\":[\"" + disabled + "\"]}"));
    }

    private String origin() { return "http://localhost:" + server.boundPort(); }

    private JsonNode writeBody(HttpResponse<String> response) throws Exception {
        JsonNode envelope = mapper.readTree(response.body());
        assertThat(envelope.has("body")).isTrue();
        return envelope.get("body");
    }

    private HttpResponse<String> request(String method, String path, String body, String origin, boolean token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(origin() + path)).timeout(Duration.ofSeconds(10));
        if (origin != null) request.header("Origin", origin);
        if (token) request.header(csrf.path("headerName").asText(), csrf.path("token").asText());
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static String raw(int port, String path, String... headers) throws Exception {
        return rawRequest(port, "GET", path, "", headers);
    }

    private static String rawRequest(int port, String method, String path, String body, String... headers) throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write((method + " " + path + " HTTP/1.1\r\n" + String.join("\r\n", headers)
                    + "\r\nContent-Length: " + body.getBytes(StandardCharsets.UTF_8).length
                    + "\r\nConnection: close\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            RedisAutoConfiguration.class, RedisRepositoriesAutoConfiguration.class, SessionAutoConfiguration.class},
            excludeName = "org.springframework.boot.autoconfigure.security.oauth2.client.servlet.OAuth2ClientAutoConfiguration")
    @Import({AdminWebConfiguration.class, AdminPageController.class, AdminApiController.class,
            TermDocumentRegistrationService.class, AppConfigService.class, AppConfigController.class,
            NoticeService.class, NoticeThumbnailService.class, InquiryService.class, InquiryAttachmentService.class,
            GlobalExceptionHandler.class, TrustedEdgeRequestFilter.class})
    static class TestApplication {
        @Bean ApiErrorResponseWriter errors(MessageSource messages, ObjectMapper mapper) {
            return new ApiErrorResponseWriter(messages, mapper);
        }
        @Bean Clock clock() {
            return Clock.systemUTC();
        }
        @Bean @Order(200) SecurityFilterChain otherRequests(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).build();
        }
    }
}
