package com.laimory.server.payment.controller;

/** Swagger용 예시. 실제 상품과 이벤트는 포함하지 않는다. */
final class PlayStoreExamples {
    private PlayStoreExamples() {}

    private static final String START = """
            {
              "header": {"code": 0, "message": ""},
              "body": {
                "title": "크레딧 충전",
                "obfuscatedAccountId": "00000000-0000-4000-8000-000000000000",
                "sections": [
                  {"id": "balance", "type": "BALANCE", "data": {
                    "title": "보유 크레딧", "remainingCredits": 12, "timelineCreationCost": 1
                  }},
            """;

    private static final String END = """
                  {"id": "regular", "type": "PRODUCT_LIST", "data": {
                    "title": "충전 상품", "items": [{
                      "productId": "credit_30", "purchaseOptionId": "buy-default", "offerId": null,
                      "baseCredits": 30, "bonusCredits": 0, "totalCredits": 30,
                      "description": "한 달 치", "badge": null, "highlighted": false, "event": null
                    }]
                  }},
                  {"id": "notice", "type": "NOTICE", "data": {
                    "title": "구매 안내", "items": ["Google Play를 통해 결제됩니다."]
                  }}
                ]
              }
            }
            """;

    static final String REGULAR = START + END;
    static final String PROMOTION = START + """
                  {"id": "promotion-banner", "type": "BANNER", "data": {
                    "title": "기간 한정 특가", "description": "할인과 추가 크레딧 혜택을 확인하세요.",
                    "imageUrl": "https://example.com/banner.webp", "endsAt": "2027-12-31T23:59:59+09:00",
                    "targetSectionId": "promotion"
                  }, "action": {"type": "OPEN_WEB", "url": "https://example.com/events/promotion"}},
                  {"id": "promotion", "type": "PRODUCT_LIST", "data": {
                    "title": "이벤트 상품", "items": [{
                      "productId": "credit_30", "purchaseOptionId": "buy-default", "offerId": "seasonal-sale",
                      "baseCredits": 30, "bonusCredits": 10, "totalCredits": 40,
                      "description": "한 달 치", "badge": "특가", "highlighted": true,
                      "event": {"name": "기간 한정 특가", "endsAt": "2027-12-31T23:59:59+09:00"}
                    }]
                  }},
            """ + END;
}
