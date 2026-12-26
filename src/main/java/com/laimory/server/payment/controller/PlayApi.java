package com.laimory.server.payment.controller;

import com.laimory.server.common.ApiResponse;
import com.laimory.server.common.ApiUrls;
import com.laimory.server.payment.dto.CreditStore;
import com.laimory.server.payment.dto.PlayPurchaseRequest;
import com.laimory.server.payment.dto.PlayPurchaseResponse;
import com.laimory.server.user.CurrentSubject;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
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

    @Operation(summary = "크레딧 상점 조회", description = "sections 순서대로 표시하고 가격은 Google Play에서 조회한다.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "상점 화면", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "-2001 인증 필요")
    })
    @GetMapping("/credit/store")
    ResponseEntity<ApiResponse<CreditStore>> store(@PathVariable String applicationVersion,
            @Parameter(hidden = true) @CurrentSubject UUID subjectId);

    @Operation(summary = "Google Play 구매 검증과 지급", description = "같은 계정의 동일 토큰 재요청은 기존 지급량과 현재 잔액을 반환한다.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "지급 결과", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "-4002 취소·무효"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "-2001 인증 필요"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "-4003 계정 미확인"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "-4001 대기 / -4005 최종 거절"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "-4004 구매 확인 재시도")
    })
    @PostMapping("/payments/google-play")
    ResponseEntity<ApiResponse<PlayPurchaseResponse>> purchase(@PathVariable String applicationVersion,
            @Parameter(hidden = true) @CurrentSubject UUID subjectId, @Valid @RequestBody PlayPurchaseRequest request);
}
