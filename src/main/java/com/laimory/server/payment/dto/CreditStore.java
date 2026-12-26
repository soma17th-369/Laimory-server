package com.laimory.server.payment.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.List;

public record CreditStore(String title, String obfuscatedAccountId, List<Section> sections) {

    public record Section(String id, String type, Object data,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Action action) {}
    public record Balance(String title, int remainingCredits, int timelineCreationCost) {}
    public record Products(String title, List<Item> items) {}
    public record Notice(String title, List<String> items) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(String productId, String offerId, int baseCredits, int bonusCredits, int totalCredits,
                       String description, String badge, boolean highlighted, Event event) {}
    public record Event(String name, OffsetDateTime endsAt) {}
    public record Banner(String title, String description, String imageUrl, OffsetDateTime endsAt,
                         String targetSectionId) {}
    public record Action(String type, String url) {}
}
