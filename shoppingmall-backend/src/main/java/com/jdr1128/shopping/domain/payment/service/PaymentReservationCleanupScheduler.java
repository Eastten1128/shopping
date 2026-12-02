package com.jdr1128.shopping.domain.payment.service;

import com.jdr1128.shopping.domain.payment.entity.PaymentStatus;
import com.jdr1128.shopping.domain.payment.repository.PaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.function.Consumer;

@Component
public class PaymentReservationCleanupScheduler {
    private static final PageRequest BATCH = PageRequest.of(0, 100);
    private static final Logger log = LoggerFactory.getLogger(PaymentReservationCleanupScheduler.class);
    private final PaymentRepository payments;
    private final PaymentService paymentService;
    private final StockReservationService reservations;

    public PaymentReservationCleanupScheduler(PaymentRepository payments, PaymentService paymentService,
                                              StockReservationService reservations) {
        this.payments = payments;
        this.paymentService = paymentService;
        this.reservations = reservations;
    }

    @Scheduled(fixedDelayString = "${payment.reservation-cleanup-delay-ms:60000}",
            initialDelayString = "${payment.reservation-cleanup-delay-ms:60000}")
    public void cleanup() {
        retryPayments(PaymentStatus.FAILED, this::releaseReservation);
        retryPayments(PaymentStatus.CANCELLED, this::releaseCancelledReservation);
        retryPayments(PaymentStatus.COMPLETE, paymentService::retryConfirmation);
        expireReadyPayments();
    }

    private void retryPayments(PaymentStatus status, Consumer<Long> retry) {
        long afterId = 0;
        while (true) {
            var paymentIds = payments.findPaymentIdsByStatus(status, afterId, BATCH);
            if (paymentIds.isEmpty()) return;
            for (Long payId : paymentIds) {
                afterId = payId;
                try {
                    retry.accept(payId);
                } catch (RuntimeException e) {
                    log.warn("결제 예약 재처리 실패: paymentId={}, status={}", payId, status, e);
                }
            }
        }
    }

    private void releaseCancelledReservation(Long payId) {
        if (reservations.hasPendingCancellation(payId)) {
            reservations.releaseCancelledPayment(payId);
        }
    }

    private void expireReadyPayments() {
        var cutoff = paymentService.expirationCutoff();
        long afterId = 0;
        while (true) {
            var candidates = payments.findExpirationCandidates(PaymentStatus.READY, cutoff, afterId, BATCH);
            if (candidates.isEmpty()) return;
            for (var candidate : candidates) {
                afterId = candidate.getPayId();
                try {
                    expire(candidate, cutoff);
                } catch (RuntimeException e) {
                    log.warn("결제 예약 만료 재처리 필요: paymentId={}", afterId, e);
                }
            }
        }
    }

    private void expire(PaymentRepository.ExpirationCandidate candidate, LocalDateTime cutoff) {
        Long payId = candidate.getPayId();
        if (paymentService.expirePayment(candidate.getMemberId(), payId, cutoff)) {
            releaseReservation(payId);
        }
    }

    private void releaseReservation(Long payId) {
        if (reservations.hasUnreleasedReservation(payId)) {
            reservations.releaseFailedPayment(payId);
        }
    }
}
