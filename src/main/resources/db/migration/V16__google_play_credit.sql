-- #684 기존 잔액은 보존한다. 기능 사용의 조건부 차감과 Play 환불 회수를 구분한다.
ALTER TABLE subject_credits
    DROP CHECK chk_subject_credits_remaining_non_negative,
    ADD COLUMN google_play_account_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD UNIQUE KEY uq_subject_credits_play_account (google_play_account_id);

CREATE TABLE credit_products (
    product_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    purchase_option_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NULL,
    base_credits INT NOT NULL CHECK (base_credits > 0),
    description VARCHAR(255) NULL,
    display_order INT NOT NULL,
    active BOOLEAN NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Play Console의 실제 ID·기본 옵션을 확인하고 활성화한다. 판매 종료 후에도 검증을 위해 행을 보존한다.
SET @play_created = UTC_TIMESTAMP(6) + INTERVAL 9 HOUR;
INSERT INTO credit_products (product_id, base_credits, display_order, active, created_at, updated_at)
VALUES ('credit_1', 1, 1, FALSE, @play_created, @play_created),
       ('credit_7', 7, 2, FALSE, @play_created, @play_created),
       ('credit_30', 30, 3, FALSE, @play_created, @play_created);

-- 최종 거절된 상품도 주문 단위로 기록하므로 카탈로그 FK를 걸지 않는다.
CREATE TABLE google_play_purchases (
    purchase_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    subject_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    product_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NULL,
    purchase_token_hash BINARY(32) NOT NULL,
    purchase_token_encrypted BLOB NULL,
    is_test BOOLEAN NOT NULL,
    granted_credits INT NOT NULL CHECK (granted_credits >= 0),
    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    purchased_at DATETIME(6) NOT NULL,
    granted_at DATETIME(6) NULL,
    consumed_at DATETIME(6) NULL,
    refund_requested_at DATETIME(6) NULL,
    refunded_at DATETIME(6) NULL,
    revoked_at DATETIME(6) NULL,
    account_withdrawn_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_play_purchase_token (purchase_token_hash),
    KEY ix_play_order (order_id),
    KEY ix_play_pending_consume (status, consumed_at, purchase_id),
    KEY ix_play_withdrawn (account_withdrawn_at),
    CONSTRAINT fk_play_purchase_credit FOREIGN KEY (subject_id)
        REFERENCES subject_credits(subject_id) ON DELETE SET NULL,
    CONSTRAINT chk_play_status CHECK (status IN ('GRANTED', 'REJECTED', 'REFUND_REQUESTED', 'REFUNDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
