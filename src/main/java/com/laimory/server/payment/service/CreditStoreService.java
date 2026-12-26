package com.laimory.server.payment.service;

import com.laimory.server.credit.service.CreditService;
import com.laimory.server.payment.dto.CreditStore;
import com.laimory.server.payment.dto.CreditStore.Balance;
import com.laimory.server.payment.dto.CreditStore.Item;
import com.laimory.server.payment.dto.CreditStore.Notice;
import com.laimory.server.payment.dto.CreditStore.Products;
import com.laimory.server.payment.dto.CreditStore.Section;
import com.laimory.server.payment.repository.CreditProductRepository;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class CreditStoreService {
    private final CreditService credits;
    private final CreditProductRepository products;

    public CreditStore store(String version, UUID subject) {
        String account = credits.playAccount(subject);
        var balance = new Balance("보유 크레딧", credits.getCredit(version, subject).remainingCredits(),
                credits.getCosts(version).timelineCreation());
        var items = products.forSale().stream()
                .map(p -> new Item(p.productId(), p.purchaseOptionId(), null, p.baseCredits(), 0, p.baseCredits(),
                        p.description(), null, false, null))
                .toList();
        return new CreditStore("크레딧 충전", account, List.of(
                new Section("balance", "BALANCE", balance, null),
                new Section("regular", "PRODUCT_LIST", new Products("충전 상품", items), null),
                new Section("notice", "NOTICE", new Notice("구매 안내", List.of("Google Play를 통해 결제됩니다.")), null)));
    }
}
