package com.fintech.payout;

import com.fintech.platform.security.AuthPrincipal;
import com.fintech.platform.web.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/payouts")
public class PayoutController {

    public record InitiatePayoutRequest(
            @NotNull @DecimalMin("0.01") BigDecimal amount,
            @NotBlank String transferMode,
            String remarks,
            String latitude,
            String longitude
    ) {}

    private final PayoutService payouts;

    public PayoutController(PayoutService payouts) {
        this.payouts = payouts;
    }

    @GetMapping("/eligibility")
    @PreAuthorize("hasAuthority('wallet.view')")
    public ApiResponse<Map<String, Object>> eligibility(@AuthenticationPrincipal AuthPrincipal me) {
        return ApiResponse.ok(payouts.checkEligibility(me));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('wallet.view')")
    public ApiResponse<Map<String, Object>> initiate(
            @AuthenticationPrincipal AuthPrincipal me,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody InitiatePayoutRequest body) {
        return ApiResponse.ok(payouts.initiatePayout(
                me,
                body.amount(),
                body.transferMode(),
                body.remarks(),
                body.latitude(),
                body.longitude(),
                idempotencyKey));
    }

    @GetMapping("/quote")
    @PreAuthorize("hasAuthority('wallet.view')")
    public ApiResponse<Map<String, Object>> quote(@AuthenticationPrincipal AuthPrincipal me,
            @RequestParam BigDecimal amount) {
        return ApiResponse.ok(payouts.quote(me.userId(), amount));
    }

    @GetMapping("/history")
    @PreAuthorize("hasAuthority('wallet.view')")
    public ApiResponse<List<Map<String, Object>>> history(@AuthenticationPrincipal AuthPrincipal me) {
        return ApiResponse.ok(payouts.history(me));
    }
}

