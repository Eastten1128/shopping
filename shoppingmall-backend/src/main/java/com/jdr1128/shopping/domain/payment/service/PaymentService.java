package com.jdr1128.shopping.domain.payment.service;

import java.util.Optional;
import com.jdr1128.shopping.domain.order.exception.OrderNotFoundException;
import com.jdr1128.shopping.domain.member.entity.Member;
import com.jdr1128.shopping.domain.order.entity.Order;
import com.jdr1128.shopping.domain.order.entity.OrderProduct;
import com.jdr1128.shopping.domain.order.entity.OrderStatus;
import com.jdr1128.shopping.domain.order.repository.OrderProductRepository;
import com.jdr1128.shopping.domain.order.repository.OrderRepository;
import com.jdr1128.shopping.domain.payment.dto.PaymentRequest;
import com.jdr1128.shopping.domain.payment.dto.PaymentResponse;
import com.jdr1128.shopping.domain.payment.entity.Payment;
import com.jdr1128.shopping.domain.payment.exception.AlreadyPaidException;
import com.jdr1128.shopping.domain.payment.exception.PaymentCancelException;
import com.jdr1128.shopping.domain.payment.exception.PaymentNotFoundException;
import com.jdr1128.shopping.domain.payment.repository.PaymentRepository;
import com.jdr1128.shopping.domain.product.entity.Product;
import com.jdr1128.shopping.domain.product.repository.ProductRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.jdr1128.shopping.global.exception.BusinessException;
import com.jdr1128.shopping.global.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly=true)
public class PaymentService {

    @Value("${payment.reservation-timeout-minutes:15}")
    private long reservationTimeoutMinutes;

    LocalDateTime expirationCutoff() {
        return LocalDateTime.now().minusMinutes(reservationTimeoutMinutes);
    }

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final OrderProductRepository orderProductRepository;
    private final ProductRepository productRepository;
    private final StockReservationService stockReservationService;

    private static final Logger log =
            LoggerFactory.getLogger(PaymentService.class);

    public PaymentService(
            PaymentRepository paymentRepository,
            OrderRepository orderRepository,
            OrderProductRepository orderProductRepository,
            ProductRepository productRepository,
            StockReservationService stockReservationService
    ) {
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.orderProductRepository = orderProductRepository;
        this.productRepository = productRepository;
        this.stockReservationService = stockReservationService;
    }

    //Ready 결제 생성
    @Transactional
    public PaymentResponse createPayment(
            Long memberId,
            Long orderId,
            PaymentRequest request
    ) {
        //주문 가져오기
        Order order = orderRepository.findMyOrderForUpdate(orderId, memberId)
                .orElseThrow(PaymentNotFoundException::new);

        //주문의 Status == 결제완료 or 이미 그 주문의 결제내역이 존재하면 Exception
        if (order.isPaid() || paymentRepository.existsByOrder_OrderId(orderId)) {
            throw new AlreadyPaidException();
        }

        // 결제는 ORDERED 상태에서만
        if (order.getOrderStatus() != OrderStatus.ORDERED) {
            throw new PaymentCancelException();
        }

        //Payment 생성
        Payment payment = new Payment(
                order,
                request.getCardCompany(),
                request.getCardNumber(),
                order.getTotalOrderPrice()
        );

        //결제 완료시 paymentStatus -> COMPLETE, OrderStatus -> PAY
        //결제 실패시 PaymentStatus -> FAIL, OrderStatus -> FAIL, 재고 복구
        /*
        if (request.isPaymentSuccess()){
            payment.complete();
            order.pay();
        } else{
            payment.fail();
            order.fail();
            restoreStock(order.getOrderId());
        }
         */

        //Payment READY 생성
        Payment savedPayment = paymentRepository.save(payment);
        return PaymentResponse.from(savedPayment);
    }

    //Ready 결제 -> Complete 전환
    @Transactional
    public PaymentResponse confirmPayment(Long memberId, Long paymentId) {

        // 결제 행 Lock 걸고 결제행 찾기
        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (payment.isReady() && !payment.getCreatedAt().isAfter(expirationCutoff())) {
            throw new BusinessException(ErrorCode.PAYMENT_EXPIRED);
        }

        Map<Long, Integer> quantities = orderQuantities(payment.getOrder().getOrderId());
        String canonicalItems = canonicalItems(quantities);

        // 3. 이미 DB 확정된 결제는 다시 차감하지 않음
        if (payment.isComplete()) {
            registerConfirmAfterCommit(paymentId, canonicalItems);
            return PaymentResponse.from(payment);
        }
        //준비 상태가 아닌 경우 예외 처리
        if (!payment.isReady()
                || payment.getOrder().getOrderStatus() != OrderStatus.ORDERED) {
            throw new PaymentCancelException();
        }

        // 4. 예약을 확정 처리 중으로 보호
        stockReservationService.beginConfirm(paymentId, canonicalItems);

        // 5. 상품 ID순으로 잠그고 DB 실재고 차감
        for (Map.Entry<Long, Integer> entry : quantities.entrySet()) {
            Product product = productRepository
                    .findActiveProductForUpdate(entry.getKey())
                    .orElseThrow(() ->
                            new IllegalStateException("확정할 상품이 없습니다."));

            product.decreaseStock(entry.getValue());
        }

        //결제 완료
        payment.complete();
        //주문도 PAID 확정
        payment.getOrder().pay();

        // 실제 DB 커밋 이후 Redis 확정 반영
        registerConfirmAfterCommit(paymentId, canonicalItems);
        return PaymentResponse.from(payment);
    }

    @Transactional
    public void retryConfirmation(Long payId) {
        if (!stockReservationService.isConfirming(payId)) return;
        var payment = paymentRepository.findPaymentForUpdate(payId).orElse(null);
        if (payment == null || !payment.isComplete() || !stockReservationService.isConfirming(payId)) return;
        stockReservationService.completeConfirm(payId, canonicalItems(orderQuantities(payment.getOrder().getOrderId())));
    }

    private Map<Long, Integer> orderQuantities(Long orderId) {
        // 결제 내 주문 상품을 합산 정렬
        Map<Long, Integer> quantities = new TreeMap<>();

        List<OrderProduct> orderProducts = orderProductRepository
                .findByOrder_OrderId(orderId);

        for (OrderProduct item : orderProducts) {
            if (item.getAmount() <= 0 ){
                throw new IllegalStateException("잘못된 주문 수량");
            }

            quantities.merge(
                    item.getProduct().getProductId(),
                    item.getAmount(),
                    Math::addExact
            );
        }

        if (quantities.isEmpty()) {
            throw new IllegalStateException("확정할 주문 상품이 없습니다.");
        }

        return quantities;
    }

    private String canonicalItems(Map<Long, Integer> quantities) {
        return quantities.entrySet().stream()
                .map(entry -> entry.getKey() + ":" + entry.getValue())
                .collect(Collectors.joining(","));
    }

    //Ready 결제 -> FAILED 전환
    @Transactional
    public PaymentResponse failPayment(Long memberId, Long paymentId){
        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        //이미 결제 취소된 경우 response 리턴
        if (payment.isFailed()){
            return PaymentResponse.from(payment);
        }
        //payment -> READY가 아닌 경우 Exception
        if (!payment.isReady()) {
            throw new PaymentCancelException();
        }

        //결제 요청 -> 임시 제고 차감 -> 결제 실패 -> 재고 복구 redis

        //payment 및 해당 Order fail
        payment.fail();
        payment.getOrder().fail();

        return PaymentResponse.from(payment);
    }


    @Transactional
    public boolean expirePayment(Long memberId, Long payId, LocalDateTime cutoff) {
        var payment = paymentRepository.findMyPaymentForUpdate(memberId, payId).orElse(null);
        if (payment == null || payment.getCreatedAt().isAfter(cutoff)) return false;
        if (payment.isReady()) {
            payment.fail();
            if (payment.getOrder().getOrderStatus() == OrderStatus.ORDERED) {
                payment.getOrder().fail();
            }
        }
        return payment.isFailed();
    }

    @Transactional
    public Optional<Long> cancelOrderOrFindPayment(Long memberId, Long orderId) {
        Order order = orderRepository.findMyOrderForUpdate(orderId, memberId)
                .orElseThrow(OrderNotFoundException::new);
        var payment = paymentRepository.findByOrder_OrderIdAndOrder_Member_MemberId(orderId, memberId);
        if (payment.isPresent()) return payment.map(Payment::getPayId);
        if (!order.isCanceled()) {
            if (order.getOrderStatus() != OrderStatus.ORDERED) throw new AlreadyPaidException();
            order.cancel();
        }
        return Optional.empty();
    }

    @Transactional
    public void cancelReservedPayment(Long memberId, Long payId) {
        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, payId)
                .orElseThrow(PaymentNotFoundException::new);
        if (payment.isFailed() && payment.getOrder().isCanceled()) return;
        if (!payment.isReady()) throw new PaymentCancelException();
        payment.fail();
        payment.getOrder().cancel();
    }

    public Long getMyPaymentId(Long memberId, Long orderId) {
        return paymentRepository.findByOrder_OrderIdAndOrder_Member_MemberId(orderId, memberId)
                .map(Payment::getPayId)
                .orElseThrow(PaymentNotFoundException::new);
    }

    //결제 정보 조회
    public PaymentResponse getPayment(
            Long memberId,
            Long payId
    ) {
        Payment payment = paymentRepository.findByPayIdAndOrder_Member_MemberId(payId, memberId)
                .orElseThrow(PaymentNotFoundException::new);

        return PaymentResponse.from(payment);
    }

    //결제 취소
    @Transactional
    public PaymentResponse cancelPayment(
            Long memberId,
            Long payId
    )
    {

        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, payId)
                .orElseThrow(PaymentNotFoundException::new);
        if (payment.isCancelled()) return PaymentResponse.from(payment);
        if (!payment.isComplete()) throw new PaymentCancelException();

        var orderProducts = orderProductRepository.findByOrder_OrderId(payment.getOrder().getOrderId());
        Map<Long, Integer> quantities = new TreeMap<>();
        for (OrderProduct item : orderProducts) {
            quantities.merge(item.getProduct().getProductId(), item.getAmount(), Math::addExact);
        }
        for (var entry : quantities.entrySet()) {
            Product product = productRepository.findProductForUpdate(entry.getKey())
                    .orElseThrow(com.jdr1128.shopping.domain.product.expection.ProductNotFoundException::new);
            product.increaseStock(entry.getValue());
        }
        stockReservationService.prepareCancellation(payId);
        payment.cancel();
        payment.getOrder().cancel();
        return PaymentResponse.from(payment);
    }

    private void registerConfirmAfterCommit(
            Long paymentId,
            String canonicalItems
    ) {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            stockReservationService.completeConfirm(
                                    paymentId,
                                    canonicalItems
                            );
                        } catch (Exception e) {
                            log.error(
                                    "DB 결제 완료 후 Redis 확정 재처리 필요: paymentId={}",
                                    paymentId,
                                    e
                            );
                        }
                    }
                }
        );
    }
}
