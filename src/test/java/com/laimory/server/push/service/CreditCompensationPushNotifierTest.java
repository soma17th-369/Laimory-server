package com.laimory.server.push.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.laimory.server.push.PushMessage;
import com.laimory.server.push.PushMessageSender;
import com.laimory.server.push.PushMessageType;
import com.laimory.server.push.PushMetrics;
import com.laimory.server.push.PushSendResult;
import com.laimory.server.push.dto.CreditCompensationPushResponse;
import com.laimory.server.testsupport.TestSubjects;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 크레딧 보상 지급 통지(#679) — 운영자가 지정한 subject를 결과별로 나누고, 마스터 ON인 subject의 활성 FID에만
 * 보낸다. 인프라 0.
 */
@ExtendWith(MockitoExtension.class)
class CreditCompensationPushNotifierTest {

    private static final UUID SUBJECT_A = TestSubjects.id(61L);
    private static final UUID SUBJECT_B = TestSubjects.id(62L);
    private static final UUID SUBJECT_C = TestSubjects.id(63L);
    private static final UUID SUBJECT_D = TestSubjects.id(64L);
    private static final UUID SUBJECT_E = TestSubjects.id(65L);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T05:00:00Z"), ZoneOffset.UTC);

    @Mock
    private SubjectPreferenceService subjectPreferenceService;
    @Mock
    private PushRegistrationService pushRegistrationService;
    @Mock
    private PushMessageSender pushMessageSender;
    @Mock
    private PushMetrics pushMetrics;

    private CreditCompensationPushNotifier notifier() {
        return new CreditCompensationPushNotifier(subjectPreferenceService, pushRegistrationService,
                pushMessageSender, pushMetrics, CLOCK);
    }

    @Test
    void sortsEverySubjectIntoExactlyOneOutcome() {
        // A 수락, B 설치는 있으나 FCM 거절, C 설치 없음, D 마스터 OFF, E 설정 행 없음(탈퇴 처리 등).
        when(subjectPreferenceService.findPushEnabledBySubjectIds(
                List.of(SUBJECT_A, SUBJECT_B, SUBJECT_C, SUBJECT_D, SUBJECT_E)))
                .thenReturn(Map.of(SUBJECT_A, true, SUBJECT_B, true, SUBJECT_C, true, SUBJECT_D, false));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_A)).thenReturn(List.of("fid-a"));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_B)).thenReturn(List.of("fid-b"));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_C)).thenReturn(List.of());
        when(pushMessageSender.send(PushMessage.creditCompensation(), List.of("fid-a")))
                .thenReturn(new PushSendResult(1, 1, 0, List.of()));
        when(pushMessageSender.send(PushMessage.creditCompensation(), List.of("fid-b")))
                .thenReturn(new PushSendResult(1, 0, 1, List.of()));

        CreditCompensationPushResponse response =
                notifier().notifyAll(List.of(SUBJECT_A, SUBJECT_B, SUBJECT_C, SUBJECT_D, SUBJECT_E));

        assertThat(response).isEqualTo(new CreditCompensationPushResponse(5, 2, 1,
                List.of(SUBJECT_A), List.of(SUBJECT_B), List.of(SUBJECT_C), List.of(SUBJECT_D, SUBJECT_E)));
        verify(pushRegistrationService, never()).findFirebaseInstallationIds(SUBJECT_D);
        verify(pushRegistrationService, never()).findFirebaseInstallationIds(SUBJECT_E);
    }

    @Test
    void recordsDeliveryMetricsUnderCompensationGroupPerSend() {
        when(subjectPreferenceService.findPushEnabledBySubjectIds(any())).thenReturn(Map.of(SUBJECT_A, true));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_A)).thenReturn(List.of("fid-a1", "fid-a2"));
        when(pushMessageSender.send(any(), anyList())).thenReturn(new PushSendResult(2, 2, 0, List.of()));

        notifier().notifyAll(List.of(SUBJECT_A));

        verify(pushMetrics).record(PushMessageType.CREDIT_COMPENSATION, new PushSendResult(2, 2, 0, List.of()));
    }

    @Test
    void subjectWithAnyAcceptedDeviceCountsAsAccepted() {
        when(subjectPreferenceService.findPushEnabledBySubjectIds(any())).thenReturn(Map.of(SUBJECT_A, true));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_A)).thenReturn(List.of("fid-new", "fid-old"));
        when(pushMessageSender.send(any(), anyList())).thenReturn(new PushSendResult(2, 1, 1, List.of()));

        CreditCompensationPushResponse response = notifier().notifyAll(List.of(SUBJECT_A));

        // 기기 두 대 중 한 대만 받아도 그 사람에게는 도달 경로가 있다 — 실패 목록이 아니라 수락 목록이다.
        assertThat(response.acceptedSubjectIds()).containsExactly(SUBJECT_A);
        assertThat(response.failedSubjectIds()).isEmpty();
        assertThat(response.targets()).isEqualTo(2);
        assertThat(response.accepted()).isEqualTo(1);
    }

    @Test
    void repeatedSubjectIdIsSentOnce() {
        when(subjectPreferenceService.findPushEnabledBySubjectIds(List.of(SUBJECT_A))).thenReturn(Map.of(SUBJECT_A, true));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_A)).thenReturn(List.of("fid-a"));
        when(pushMessageSender.send(any(), anyList())).thenReturn(new PushSendResult(1, 1, 0, List.of()));

        CreditCompensationPushResponse response = notifier().notifyAll(List.of(SUBJECT_A, SUBJECT_A));

        // 운영자가 같은 ID를 두 줄 붙여넣어도 같은 기기에 두 번 가지 않는다.
        verify(pushMessageSender).send(PushMessage.creditCompensation(), List.of("fid-a"));
        assertThat(response.requestedSubjects()).isEqualTo(1);
    }

    @Test
    void sendsNothingWhenNoSubjectHasMasterEnabled() {
        when(subjectPreferenceService.findPushEnabledBySubjectIds(any())).thenReturn(Map.of(SUBJECT_A, false));

        CreditCompensationPushResponse response = notifier().notifyAll(List.of(SUBJECT_A));

        assertThat(response.pushDisabledSubjectIds()).containsExactly(SUBJECT_A);
        verify(pushMessageSender, never()).send(any(), anyList());
    }

    @Test
    void removesInvalidRegistrationsReportedBySenderAsOfLookupSnapshot() {
        when(subjectPreferenceService.findPushEnabledBySubjectIds(any()))
                .thenReturn(Map.of(SUBJECT_A, true, SUBJECT_B, true));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_A)).thenReturn(List.of("fid-dead-a"));
        when(pushRegistrationService.findFirebaseInstallationIds(SUBJECT_B)).thenReturn(List.of("fid-dead-b"));
        when(pushMessageSender.send(PushMessage.creditCompensation(), List.of("fid-dead-a")))
                .thenReturn(new PushSendResult(1, 0, 1, List.of("fid-dead-a")));
        when(pushMessageSender.send(PushMessage.creditCompensation(), List.of("fid-dead-b")))
                .thenReturn(new PushSendResult(1, 0, 1, List.of("fid-dead-b")));

        notifier().notifyAll(List.of(SUBJECT_A, SUBJECT_B));

        // 무효 등록은 발송 뒤 한 번에, FID 조회 전 snapshot 기준으로만 지운다.
        verify(pushRegistrationService).removeInvalidRegistrations(
                List.of("fid-dead-a", "fid-dead-b"), LocalDateTime.of(2026, 12, 1, 5, 0));
    }
}
