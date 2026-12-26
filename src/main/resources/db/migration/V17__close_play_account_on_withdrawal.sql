-- 탈퇴 후 물리 삭제 전까지 미발급과 발급 차단을 구분한다.
ALTER TABLE subject_credits
    ADD COLUMN google_play_account_closed BOOLEAN NOT NULL DEFAULT FALSE;
