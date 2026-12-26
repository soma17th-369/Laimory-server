package com.laimory.server.payment.repository;

import com.laimory.server.payment.google.PlayClient.Purchase;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class PlayPurchaseRepository {
    public static final int PAGE_SIZE = 100;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public enum Status { GRANTED, REJECTED, REFUND_REQUESTED, REFUNDED }
    public record Entry(UUID owner, String product, int credits, Status status) {}
    public record Pending(long id, byte[] hash, byte[] encryptedToken, String product) {}

    public Optional<Entry> lock(byte[] hash) {
        return jdbc.query("""
                SELECT subject_id, product_id, granted_credits, status FROM google_play_purchases
                WHERE purchase_token_hash = ? FOR UPDATE
                """, (rs, i) -> {
            String subject = rs.getString(1);
            return new Entry(subject == null ? null : UUID.fromString(subject), rs.getString(2),
                    rs.getInt(3), Status.valueOf(rs.getString(4)));
        }, hash).stream().findFirst();
    }

    public long record(UUID subject, Purchase purchase, byte[] hash, byte[] encryptedToken, int credits) {
        var now = LocalDateTime.now(clock);
        var keys = new GeneratedKeyHolder();
        JdbcClient.create(jdbc).sql("""
                INSERT INTO google_play_purchases
                    (subject_id, product_id, order_id, purchase_token_hash, purchase_token_encrypted,
                     is_test, granted_credits, status, purchased_at, granted_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)
                .params(subject.toString(), purchase.product(), purchase.order(), hash, encryptedToken,
                        purchase.test(), credits, credits > 0 ? "GRANTED" : "REJECTED",
                        LocalDateTime.ofInstant(purchase.completedAt(), clock.getZone()), credits > 0 ? now : null, now, now)
                .update(keys, "purchase_id");
        return keys.getKey().longValue();
    }

    public void consumed(byte[] hash) {
        var now = LocalDateTime.now(clock);
        jdbc.update("""
                UPDATE google_play_purchases SET consumed_at = ?, purchase_token_encrypted = NULL, updated_at = ?
                WHERE purchase_token_hash = ? AND status = 'GRANTED' AND consumed_at IS NULL
                """, now, now, hash);
    }

    public void refundRequested(byte[] hash) {
        var now = LocalDateTime.now(clock);
        jdbc.update("""
                UPDATE google_play_purchases SET status = 'REFUND_REQUESTED', refund_requested_at = ?, updated_at = ?
                WHERE purchase_token_hash = ? AND status = 'REJECTED'
                """, now, now, hash);
    }

    public boolean refunded(byte[] hash, boolean revoke) {
        var now = LocalDateTime.now(clock);
        return jdbc.update("""
                UPDATE google_play_purchases SET status = 'REFUNDED', refunded_at = ?, revoked_at = ?,
                    purchase_token_encrypted = NULL, updated_at = ?
                WHERE purchase_token_hash = ? AND status <> 'REFUNDED'
                """, now, revoke ? now : null, now, hash) == 1;
    }

    public record Backlog(int count, LocalDateTime oldest) {}

    public Backlog backlog() {
        return jdbc.queryForObject("""
                SELECT COUNT(*), MIN(purchased_at) FROM google_play_purchases
                WHERE status = 'GRANTED' AND consumed_at IS NULL
                """, (rs, i) -> new Backlog(rs.getInt(1), rs.getObject(2, LocalDateTime.class)));
    }

    public List<Pending> pending(long afterId) {
        return jdbc.query("""
                SELECT purchase_id, purchase_token_hash, purchase_token_encrypted, product_id
                FROM google_play_purchases WHERE status = 'GRANTED' AND consumed_at IS NULL AND purchase_id > ?
                ORDER BY purchase_id LIMIT ?
                """, (rs, i) -> new Pending(rs.getLong(1), rs.getBytes(2), rs.getBytes(3), rs.getString(4)), afterId, PAGE_SIZE);
    }

    public void detach(UUID subject, LocalDateTime withdrawnAt) {
        jdbc.update("""
                UPDATE google_play_purchases SET subject_id = NULL, account_withdrawn_at = ?, updated_at = ?
                WHERE subject_id = ?
                """, withdrawnAt, LocalDateTime.now(clock), subject.toString());
    }
}
