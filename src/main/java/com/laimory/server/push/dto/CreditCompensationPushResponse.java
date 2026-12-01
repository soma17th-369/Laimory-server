package com.laimory.server.push.dto;

import java.util.List;
import java.util.UUID;

/**
 * 크레딧 보상 지급 통지 발송 결과(#679, 관리자 전용). 요청한 subject를 결과별로 한 번씩 나눠 담아, 운영자가 화면과
 * access log만으로 누가 빠졌는지 확인하게 한다. FID는 담지 않는다.
 *
 * <p>"수락"은 FCM이 받아들였다는 뜻이며 기기 표시 보장이 아니다(기기 알림 권한·앱 실행 중 수신은 서버가 모른다).
 *
 * @param requestedSubjects     요청한 subject 수(중복 제거 후) — 아래 네 목록 크기의 합과 같다
 * @param targets               발송한 설치(FID) 수
 * @param accepted              FCM이 수락한 설치 수
 * @param acceptedSubjectIds    설치 하나 이상이 수락된 subject
 * @param failedSubjectIds      설치가 있었지만 모두 FCM이 거절한 subject
 * @param noDeviceSubjectIds    알림은 켜져 있지만 등록된 설치가 없는 subject
 * @param pushDisabledSubjectIds 예정 알림 마스터가 OFF이거나 설정 행이 없는 subject(탈퇴 대기 포함)
 */
public record CreditCompensationPushResponse(
        int requestedSubjects,
        int targets,
        int accepted,
        List<UUID> acceptedSubjectIds,
        List<UUID> failedSubjectIds,
        List<UUID> noDeviceSubjectIds,
        List<UUID> pushDisabledSubjectIds
) {
    public CreditCompensationPushResponse {
        acceptedSubjectIds = List.copyOf(acceptedSubjectIds);
        failedSubjectIds = List.copyOf(failedSubjectIds);
        noDeviceSubjectIds = List.copyOf(noDeviceSubjectIds);
        pushDisabledSubjectIds = List.copyOf(pushDisabledSubjectIds);
    }
}
