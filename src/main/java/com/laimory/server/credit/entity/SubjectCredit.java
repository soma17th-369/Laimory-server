package com.laimory.server.credit.entity;

import com.laimory.server.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * subject의 크레딧 잔액(#548). 타임라인 전용이 아닌 범용 재화이며 subject당 한 행이다.
 *
 * <p>쓰기는 repository의 native insert-if-absent와 조건부 차감 UPDATE로 수행하므로 이 엔티티는 조회와
 * {@code ddl-auto=validate} 검증용 read model이다.
 */
@Entity
@Table(name = "subject_credits")
@Getter
public class SubjectCredit extends BaseEntity {

    @Id
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "subject_id", nullable = false, length = 36)
    private UUID subjectId;

    @Column(name = "google_play_account_id", length = 36)
    private String googlePlayAccountId;

    @Column(name = "google_play_account_closed", nullable = false)
    private boolean googlePlayAccountClosed;

    /** 일반 차감은 잔액 이내로 제한하고 Play 전액 환불 회수 시 음수를 허용한다. */
    @Column(nullable = false)
    private int remaining;

    protected SubjectCredit() {
    }
}
