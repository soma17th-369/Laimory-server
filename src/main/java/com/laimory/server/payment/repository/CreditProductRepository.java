package com.laimory.server.payment.repository;

import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class CreditProductRepository {

    public record Product(String productId, String purchaseOptionId, int baseCredits, String description) {}

    private static final String SELECT =
            "SELECT product_id, purchase_option_id, base_credits, description FROM credit_products ";
    private final JdbcClient jdbc;

    public List<Product> forSale() {
        return jdbc.sql(SELECT + "WHERE active = TRUE ORDER BY display_order, product_id")
                .query(Product.class).list();
    }

    /** 판매 중단 전에 결제를 시작한 주문도 지급한다. */
    public Optional<Product> find(String productId) {
        return jdbc.sql(SELECT + "WHERE product_id = ?").param(productId).query(Product.class).optional();
    }
}
