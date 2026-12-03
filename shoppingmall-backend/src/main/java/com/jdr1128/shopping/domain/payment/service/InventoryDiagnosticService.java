package com.jdr1128.shopping.domain.payment.service;

import com.jdr1128.shopping.domain.payment.dto.InventoryDiagnosticResponse;
import com.jdr1128.shopping.domain.payment.repository.PaymentRepository;
import com.jdr1128.shopping.domain.product.expection.ProductNotFoundException;
import com.jdr1128.shopping.domain.product.repository.ProductRepository;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.jdr1128.shopping.domain.payment.dto.InventoryDiagnosticResponse.*;

@Service
public class InventoryDiagnosticService {
    private final ProductRepository products;
    private final PaymentRepository payments;
    private final StockReservationService reservations;
    private final StringRedisTemplate redis;

    public InventoryDiagnosticService(ProductRepository products, PaymentRepository payments,
                                      StockReservationService reservations, StringRedisTemplate redis) {
        this.products = products;
        this.payments = payments;
        this.reservations = reservations;
        this.redis = redis;
    }

    @Transactional(readOnly = true)
    public InventoryDiagnosticResponse inspect(Long productId) {
        Instant observedAt = Instant.now();
        int dbStock = products.findById(productId).orElseThrow(ProductNotFoundException::new).getStock();
        String rawStock = reservations.getAvailableStock(productId);
        Integer available = parseStock(rawStock);
        RedisStockState stockState = rawStock == null ? RedisStockState.MISSING
                : available == null ? RedisStockState.INVALID : RedisStockState.PRESENT;

        List<PaymentFinding> findings = new ArrayList<>();
        long active = 0;
        long pending = 0;
        boolean unverified = false;
        boolean recoveryPending = false;
        for (var payment : payments.findProductPaymentStock(productId)) {
            var fields = redis.<String, String>opsForHash()
                    .multiGet("reservation:" + payment.getPayId(), List.of("status", "items", "refund_pending"));
            String status = fields.get(0);
            Finding finding = classify(payment, status, "1".equals(fields.get(2)));
            if (finding == null) continue;
            if ((finding == Finding.ACTIVE_RESERVATION || finding == Finding.RETURN_PENDING
                    || finding == Finding.CONFIRMATION_PENDING)
                    && !matchesQuantity(fields.get(1), productId, payment.getQuantity())) {
                finding = Finding.UNVERIFIED;
            }

            findings.add(new PaymentFinding(payment.getPayId(), payment.getStatus(), status, payment.getQuantity(), finding));
            switch (finding) {
                case ACTIVE_RESERVATION -> active += payment.getQuantity();
                case RETURN_PENDING -> {
                    pending += payment.getQuantity();
                    recoveryPending = true;
                }
                case CONFIRMATION_PENDING -> recoveryPending = true;
                case LEGACY_CANCELLATION, UNVERIFIED -> unverified = true;
            }
        }

        Long expected = unverified ? null : dbStock - active - pending;
        Long difference = available == null || expected == null ? null : available - expected;
        Diagnosis diagnosis;
        if (stockState == RedisStockState.MISSING) diagnosis = Diagnosis.REDIS_KEY_MISSING;
        else if (stockState == RedisStockState.INVALID || unverified) diagnosis = Diagnosis.REVIEW_REQUIRED;
        else if (difference != 0) diagnosis = Diagnosis.MISMATCH;
        else diagnosis = recoveryPending ? Diagnosis.RECOVERY_PENDING : Diagnosis.MATCH;

        return new InventoryDiagnosticResponse(productId, observedAt, dbStock, available, stockState,
                active, pending, expected, difference, diagnosis, findings);
    }

    private Finding classify(PaymentRepository.ProductPaymentStock payment, String status, boolean refundPending) {
        boolean confirming = "CONFIRMING".equals(status);
        boolean reserved = confirming || "ACTIVE".equals(status);
        boolean confirmed = "CONFIRMED".equals(status);
        return switch (payment.getStatus()) {
            case READY -> reserved ? Finding.ACTIVE_RESERVATION : Finding.UNVERIFIED;
            case FAILED -> reserved ? Finding.RETURN_PENDING
                    : "RELEASED".equals(status) ? null : Finding.UNVERIFIED;
            case COMPLETE -> confirming ? Finding.CONFIRMATION_PENDING : confirmed ? null : Finding.UNVERIFIED;
            case CANCELLED -> {
                if ("REFUNDED".equals(status)) yield null;
                if (!refundPending) yield Finding.LEGACY_CANCELLATION;
                yield confirmed || confirming ? Finding.RETURN_PENDING : Finding.UNVERIFIED;
            }
        };
    }

    private boolean matchesQuantity(String items, Long productId, long quantity) {
        if (items == null || quantity <= 0) return false;
        String prefix = productId + ":";
        return Arrays.stream(items.split(",", -1)).filter(item -> item.startsWith(prefix)).toList()
                .equals(List.of(prefix + quantity));
    }

    private Integer parseStock(String value) {
        if (value == null || !value.matches("0|[1-9][0-9]*")) return null;
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
