package com.jdr1128.shopping.domain.payment.service;


import com.jdr1128.shopping.domain.order.exception.OutOfStockException;
import com.jdr1128.shopping.domain.order.repository.OrderProductRepository;
import com.jdr1128.shopping.domain.payment.dto.PaymentRequest;
import com.jdr1128.shopping.domain.payment.dto.PaymentResponse;
import com.jdr1128.shopping.domain.payment.dto.ReservationItem;
import com.jdr1128.shopping.domain.payment.repository.PaymentRepository;
import com.jdr1128.shopping.domain.payment.entity.PaymentStatus;
import com.jdr1128.shopping.domain.product.entity.Product;
import com.jdr1128.shopping.domain.product.entity.ProductStatus;
import com.jdr1128.shopping.domain.product.expection.ProductNotFoundException;
import com.jdr1128.shopping.domain.product.repository.ProductRepository;
import com.jdr1128.shopping.global.exception.BusinessException;
import com.jdr1128.shopping.global.exception.ErrorCode;
import org.springframework.transaction.annotation.Isolation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/*DB 결제 생성과 Redis 재고 예약의 실행 순서 조율*/
@Service
public class PaymentFacade {

    private static final Logger log =
            LoggerFactory.getLogger(PaymentFacade.class);

    private final PaymentService paymentService;
    private final OrderProductRepository orderProductRepository;
    private final StockReservationService stockReservationService;

    private final ProductRepository productRepository;
    private final PaymentRepository paymentRepository;

    public PaymentFacade(
            PaymentService paymentService,
            OrderProductRepository orderProductRepository,
            StockReservationService stockReservationService,
            ProductRepository productRepository,
            PaymentRepository paymentRepository
    ) {
        this.productRepository = productRepository;
        this.paymentRepository = paymentRepository;
        this.paymentService = paymentService;
        this.orderProductRepository = orderProductRepository;
        this.stockReservationService = stockReservationService;
    }

    /*결제 생성 및 Redis 재고 예약*/
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentResponse createPayment(
            Long memberId,
            Long orderId,
            PaymentRequest request
    ) {
        //기존 서비스에서 주문 소유자 상태 검증 및 결제 생성 - DB 단
        PaymentResponse response = paymentService.createPayment(memberId, orderId, request);

        //DB에 저장된 주문 상품으로 예약 목록 생성
        List<ReservationItem> items = orderProductRepository.findByOrder_OrderId(orderId)
                .stream()
                .map(item -> new ReservationItem(
                        item.getProduct().getProductId(),
                        item.getAmount()
                )).toList();

        if (items.isEmpty()) {
            throw new IllegalStateException("예약할 주문 상품이 없습니다.");
        }

        Long paymentId = response.getPayId();
        items.stream().map(ReservationItem::productId).distinct().sorted()
                .forEach(productId -> lockProductForReservation(productId, paymentId));

        // Redis 호출 전에 DB 롧백 시 정리할 작업 등록
        registerRollbackCleanup(paymentId);

        //Redis 단애서 예약
        stockReservationService.reserve(paymentId, items);
        return response;
    }

    /**/
    private void lockProductForReservation(Long productId, Long payId) {
        Product product = productRepository.findActiveProductForUpdate(productId)
                .orElseThrow(ProductNotFoundException::new);
        //미판매상품 Exception
        if (product.getProductStatus() != ProductStatus.SELLING) {
            throw new OutOfStockException();
        }
        
        //이미 생성된 Redis 키면 return
        if (stockReservationService.getAvailableStock(productId) != null) return;

        // 예약이 남은 상품은 DB 실재고로 덮으면 이미 예약된 수량까지 판매하게 된다.
        if (!paymentRepository.findOtherPaymentsForStock(productId, payId, PaymentStatus.READY).isEmpty()
                || paymentRepository.findOtherPaymentsForStock(productId, payId, PaymentStatus.FAILED)
                        .stream().anyMatch(stockReservationService::hasUnreleasedReservation)
                || paymentRepository.findOtherPaymentsForStock(productId, payId, PaymentStatus.CANCELLED)
                        .stream().anyMatch(stockReservationService::hasPendingCancellation)) {
            throw new BusinessException(ErrorCode.STOCK_RECONCILIATION_REQUIRED);
        }
        //Redis 키 생성
        stockReservationService.initializeIfAbsent(productId, product.getStock());
    }

    public PaymentResponse confirmPayment(Long memberId, Long payId) {
        try {
            return paymentService.confirmPayment(memberId, payId);
        } catch (OutOfStockException e) {
            // 확정 트랜잭션이 롤백된 뒤 실패 상태를 별도로 커밋한다.
            failPayment(memberId, payId);
            throw e;
        }
    }

    /*DB, Redis 결제 cancelled*/
    public PaymentResponse cancelPayment(Long memberId, Long payId) {
        PaymentResponse cancelled = paymentService.cancelPayment(memberId, payId);
        stockReservationService.releaseCancelledPayment(payId);
        return cancelled;
    }

    /*DB, Redis Order cancelled*/
    public void cancelOrder(Long memberId, Long orderId) {
        paymentService.cancelOrderOrFindPayment(memberId, orderId).ifPresent(payId -> {
            // 주문 잠금을 해제한 뒤 확정과 같은 결제 행 잠금을 획득한다.
            paymentService.cancelReservedPayment(memberId, payId);
            if (stockReservationService.hasUnreleasedReservation(payId)) {
                stockReservationService.releaseFailedPayment(payId);
            }
        });
    }

    /* */
    public PaymentResponse failPayment(Long memberId, Long payId) {
        PaymentResponse failed = paymentService.failPayment(memberId, payId);
        // FAILED 커밋을 확인한 뒤에만 확정 중이던 예약까지 반환한다.
        stockReservationService.releaseFailedPayment(payId);
        return failed;
    }

    /*DB 롤백 시 정리 작업*/
    private void registerRollbackCleanup(Long paymentId){
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {

                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK){
                            releaseAfterRollback(paymentId);
                        }
                        else if(status == STATUS_UNKNOWN) {
                            // 커밋되었을 수도 있으므로 임의로 반환하지 않는다.
                            log.error(
                                    "결제 트랜잭션 결과 확인 필요: paymentId={}", paymentId
                            );
                        }
                    }
                }
        );
    }
    private void releaseAfterRollback(Long paymentId){
        try {
            stockReservationService.releaseAfterCreationRollback(paymentId);
        } catch (Exception e) {
            // 정리 실패가 원래 결제 생성 오류를 덮어쓰지 않도록 기록
            log.error(
                    "롤백 후 예약 정리 확인 필요: paymentId={}", paymentId, e
            );
        }
    }

}
