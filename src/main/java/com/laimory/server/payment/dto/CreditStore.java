package com.laimory.server.payment.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record CreditStore(String title,
                          @Schema(description = "결제창의 setObfuscatedAccountId에 전달한다. 계정 전환 시 폐기한다.")
                          String obfuscatedAccountId, List<Section> sections) {

    @Schema(name = "CreditStoreSection", requiredProperties = {"id", "type", "data"})
    public record Section(
            @Schema(description = "화면 내 고유 키. 같은 type의 섹션이 여러 개 올 수 있다.") String id,
            @Schema(description = "BALANCE, PRODUCT_LIST, NOTICE, BANNER. 알 수 없는 타입은 건너뛴다.") String type,
            @Schema(oneOf = {Balance.class, Products.class, Notice.class, Banner.class}) Object data,
            @Schema(description = "배너에만 선택적으로 포함한다. 지원하지 않는 동작은 무시한다.")
            @JsonInclude(JsonInclude.Include.NON_NULL) Action action) {}

    @Schema(name = "CreditStoreBalance", description = "BALANCE · 잔액은 음수일 수 있고 비용은 0일 수 있다.",
            requiredProperties = {"title", "remainingCredits", "timelineCreationCost"})
    public record Balance(String title, int remainingCredits, int timelineCreationCost) {}

    @Schema(name = "CreditStoreProducts", description = "PRODUCT_LIST · 판매 상품이 없으면 items는 빈 배열이다.",
            requiredProperties = {"title", "items"})
    public record Products(String title, List<Item> items) {}

    @Schema(name = "CreditStoreNotice", description = "NOTICE · 안내 문구를 순서대로 표시한다.",
            requiredProperties = {"title", "items"})
    public record Notice(String title, @ArraySchema(minItems = 1) List<String> items) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "CreditStoreItem", description = "totalCredits는 baseCredits와 bonusCredits의 합이다. "
            + "description, badge, event가 null이면 해당 표시를 생략한다.")
    public record Item(
            String productId,
            @Schema(types = {"string", "null"}, description = "Play 구매 옵션 ID. 옵션 ID가 없는 상품은 null이다.")
            String purchaseOptionId,
            @Schema(types = {"string", "null"}, description = "해당 옵션의 할인 오퍼 ID. 일반 판매는 null이다.")
            String offerId,
            int baseCredits, int bonusCredits, int totalCredits,
            @Schema(types = {"string", "null"}) String description,
            @Schema(types = {"string", "null"}) String badge,
            boolean highlighted, Event event) {}

    @Schema(name = "CreditStoreEvent", types = {"object", "null"},
            description = "향후 이벤트 표시용. endsAt에는 시간대가 포함된다.")
    public record Event(String name, OffsetDateTime endsAt) {}

    @Schema(name = "CreditStoreBanner", description = "BANNER · 향후 이벤트용. targetSectionId는 연결된 상품 목록의 id다.",
            requiredProperties = {"title", "imageUrl"})
    public record Banner(String title, String description, String imageUrl, OffsetDateTime endsAt,
                         String targetSectionId) {}

    @Schema(name = "CreditStoreAction", description = "OPEN_WEB은 앱에서 허용한 HTTPS 주소만 연다.")
    public record Action(String type, String url) {}
}
