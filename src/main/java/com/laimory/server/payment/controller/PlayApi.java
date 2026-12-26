package com.laimory.server.payment.controller;

import com.laimory.server.common.ApiResponse;
import com.laimory.server.common.ApiUrls;
import com.laimory.server.payment.dto.CreditStore;
import com.laimory.server.payment.dto.PlayPurchaseRequest;
import com.laimory.server.payment.dto.PlayPurchaseResponse;
import com.laimory.server.user.CurrentSubject;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

@Tag(name = "Google Play", description = "크레딧 상점과 구매 검증")
@SecurityRequirement(name = "bearerAuth")
@RequestMapping(ApiUrls.AUTHENTICATED_API_URL)
public interface PlayApi {

    @Operation(summary = "크레딧 상점 조회", description = """
            sections를 순서대로 표시한다. 모르는 필드는 무시하고 모르는 섹션만 건너뛴다.
            현재는 BALANCE, PRODUCT_LIST, NOTICE만 제공한다. 배너와 할인·보너스는 앱 개발용 예시에만 있다.

            Play에는 중복을 제거한 productId 목록으로 가격을 조회한다. 화면에서는 같은 상품의 각 행을 유지한다.
            productId, purchaseOptionId, offerId가 모두 일치하는 Play 항목의 formattedPrice를 표시하고
            같은 항목의 offerToken으로 결제한다. 지정한 오퍼를 찾을 수 없으면 해당 행을 숨기고 정가로 대체하지 않는다.
            연결된 상품이 없으면 배너도 숨긴다. 이벤트가 만료되면 상점을 다시 조회한다.
            """)
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "상점 화면",
                    useReturnTypeSchema = true, content = @Content(mediaType = "application/json",
                            schema = @Schema(ref = "#/components/schemas/ApiResponseCreditStore"),
                            examples = {
                                    @ExampleObject(name = "regular", summary = "일반 상점", value = PlayStoreExamples.REGULAR),
                                    @ExampleObject(name = "promotion", summary = "이벤트 상점 · 앱 테스트 전용",
                                            value = PlayStoreExamples.PROMOTION)
                            })),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "-2001 인증 필요")
    })
    @GetMapping("/credit/store")
    ResponseEntity<ApiResponse<CreditStore>> store(@PathVariable String applicationVersion,
            @Parameter(hidden = true) @CurrentSubject UUID subjectId);

    @Operation(summary = "Google Play 구매 검증과 지급", description = """
            PURCHASED 상태의 purchaseToken만 전송한다. 소비는 서버에서 처리한다.
            실시간 알림이 먼저 지급한 경우에도 성공이다. alreadyGranted가 true여도 remainingCredits로 잔액을 갱신한다.
            grantedCredits를 다시 더하지 않는다. 오류는 header.code로 구분한다.
            """)
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "지급 결과", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "-4002 취소·무효. 해당 구매 처리를 종료한다."),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "-2001 인증 필요"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "-4003 구매 당시 로그인 계정을 확인한다."),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description =
                    "-4001 승인 대기 후 재확인한다. -4005 지급 최종 거절 시 재시도를 중단하고 환불 확인을 안내한다."),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description =
                    "-4004 일시 장애. 재결제 없이 같은 토큰으로 검증을 재시도한다.")
    })
    @PostMapping("/payments/google-play")
    ResponseEntity<ApiResponse<PlayPurchaseResponse>> purchase(@PathVariable String applicationVersion,
            @Parameter(hidden = true) @CurrentSubject UUID subjectId, @Valid @RequestBody PlayPurchaseRequest request);
}
