package com.laimory.server.push.service;

import com.laimory.server.push.PushMessage;
import com.laimory.server.push.PushMessageSender;
import com.laimory.server.push.PushMessageType;
import com.laimory.server.push.PushMetrics;
import com.laimory.server.push.PushSendResult;
import com.laimory.server.push.dto.CreditCompensationPushResponse;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 운영자가 지정한 subject에게 크레딧 보상 지급 통지를 1회 보낸다(#679). 크레딧 지급 자체는 하지 않는다 —
 * 지급은 운영 SQL이 먼저 끝낸 상태다.
 *
 * <p>발송 대상은 예정 알림 마스터가 ON인 subject의 활성 FID다. 운영자가 시작한 통지라 사용자가 직접 시작한
 * 작업의 결과 통지(타임라인 완료)와 달리 마스터를 따른다 — 마스터 OFF·행 없음(탈퇴 대기 포함)은 제외한다.
 * 같은 요청을 다시 보내면 다시 발송된다(중복 방지는 관리자 웹의 확인 대화상자로 대신한다).
 *
 * <p>subject마다 따로 발송한다 — 운영자가 손으로 고른 소수 대상이라 호출 수보다 subject별 결과를 정확히
 * 돌려주는 쪽이 중요하다. 결과의 subject 목록은 관리자 응답(과 그 access log)에만 실리고, 이 클래스의 로그에는
 * FID·subjectId 없이 개수만 남긴다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CreditCompensationPushNotifier {

    private final SubjectPreferenceService subjectPreferenceService;
    private final PushRegistrationService pushRegistrationService;
    private final PushMessageSender pushMessageSender;
    private final PushMetrics pushMetrics;
    private final Clock clock;

    /** 지정한 subject들에게 보상 지급 통지를 보낸다. 같은 subject가 여러 번 들어와도 한 번만 처리한다. */
    public CreditCompensationPushResponse notifyAll(Collection<UUID> requestedSubjectIds) {
        List<UUID> subjectIds = List.copyOf(new LinkedHashSet<>(requestedSubjectIds));
        Map<UUID, Boolean> masters = subjectPreferenceService.findPushEnabledBySubjectIds(subjectIds);
        // snapshot은 FID 조회보다 먼저 캡처한다 — 이후 같은 FID로 갱신된 재등록이 무효 정리에서 보호된다.
        LocalDateTime snapshotAt = LocalDateTime.now(clock);

        PushMessage message = PushMessage.creditCompensation();
        List<UUID> accepted = new ArrayList<>();
        List<UUID> failed = new ArrayList<>();
        List<UUID> noDevice = new ArrayList<>();
        List<UUID> pushDisabled = new ArrayList<>();
        List<String> invalidTargets = new ArrayList<>();
        int targets = 0;
        int acceptedTargets = 0;
        for (UUID subjectId : subjectIds) {
            if (!Boolean.TRUE.equals(masters.get(subjectId))) {
                pushDisabled.add(subjectId);
                continue;
            }
            List<String> fids = pushRegistrationService.findFirebaseInstallationIds(subjectId);
            if (fids.isEmpty()) {
                noDevice.add(subjectId);
                continue;
            }
            PushSendResult result = pushMessageSender.send(message, fids);
            pushMetrics.record(PushMessageType.CREDIT_COMPENSATION, result);
            targets += fids.size();
            acceptedTargets += result.successCount();
            invalidTargets.addAll(result.invalidFirebaseInstallationIds());
            (result.successCount() > 0 ? accepted : failed).add(subjectId);
        }

        log.info("credit compensation push result: requestedSubjects={} acceptedSubjects={} failedSubjects={} "
                        + "noDeviceSubjects={} pushDisabledSubjects={} targets={} acceptedTargets={} invalidTargets={}",
                subjectIds.size(), accepted.size(), failed.size(), noDevice.size(), pushDisabled.size(),
                targets, acceptedTargets, invalidTargets.size());
        if (!invalidTargets.isEmpty()) {
            pushRegistrationService.removeInvalidRegistrations(invalidTargets, snapshotAt);
        }
        return new CreditCompensationPushResponse(subjectIds.size(), targets, acceptedTargets,
                accepted, failed, noDevice, pushDisabled);
    }
}
