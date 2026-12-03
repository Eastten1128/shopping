package com.jdr1128.shopping.domain.payment.dto;

import com.jdr1128.shopping.domain.payment.entity.PaymentStatus;

import java.time.Instant;
import java.util.List;

public record InventoryDiagnosticResponse(
        Long productId,
        Instant observedAt,
        int dbStock,
        Integer redisAvailableStock,
        RedisStockState redisStockState,
        long activeReservedQuantity,
        long pendingReturnQuantity,
        Long expectedRedisAvailableStock,
        Long difference,
        Diagnosis diagnosis,
        List<PaymentFinding> paymentFindings
) {
    public enum RedisStockState { PRESENT, MISSING, INVALID }
    public enum Diagnosis { MATCH, RECOVERY_PENDING, MISMATCH, REDIS_KEY_MISSING, REVIEW_REQUIRED }
    public enum Finding { ACTIVE_RESERVATION, RETURN_PENDING, CONFIRMATION_PENDING, LEGACY_CANCELLATION, UNVERIFIED }

    public record PaymentFinding(Long payId, PaymentStatus paymentStatus, String reservationStatus,
                                 long quantity, Finding finding) {}
}
