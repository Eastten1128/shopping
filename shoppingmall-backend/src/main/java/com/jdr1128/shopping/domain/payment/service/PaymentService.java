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
import com.jdr1128.shopping.domain.product.expection.ProductNotFoundException;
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

    //결제 만료 시간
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

    /*Ready 결제 생성*/
    @Transactional
    public PaymentResponse createPayment(
            Long memberId,
            Long orderId,
            PaymentRequest request
    ) {
        //주문 가져오기
        Order order = orderRepository.findMyOrderForUpdate(orderId, memberId)
                .orElseThrow(PaymentNotFoundException::new);

        // 주문의 Status == 결제완료 or 이미 그 주문의 결제내역이 존재하면 Exception
        if (order.isPaid() || paymentRepository.existsByOrder_OrderId(orderId)) {
            throw new AlreadyPaidException();
        }

        // 결제는 ORDERED 상태에서만
        if (order.getOrderStatus() != OrderStatus.ORDERED) {
            throw new PaymentCancelException();
        }

        // Payment 생성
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

        //Payment 생성해서 DB에 Ready로 올려놓음
        Payment savedPayment = paymentRepository.save(payment);
        return PaymentResponse.from(savedPayment);
    }

    /* 결제 Ready -> Complete 전환 */
    @Transactional
    public PaymentResponse confirmPayment(Long memberId, Long paymentId) {

        // 결제 행 Lock 걸고 결제행 찾기
        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        //만료 시간이 지난 결제를 다시 시도하는 경우 Exception
        if (payment.isReady() && !payment.getCreatedAt().isAfter(expirationCutoff())) {
            throw new BusinessException(ErrorCode.PAYMENT_EXPIRED);
        }

        //각 결제상품들을 정렬 및 품목별로 합산
        Map<Long, Integer> quantities = orderQuantities(payment.getOrder().getOrderId());
        //redis문 생성
        String canonicalItems = canonicalItems(quantities);

        // 이미 DB 확정된 결제는 다시 차감하지 않음
        if (payment.isComplete()) {
            registerConfirmAfterCommit(paymentId, canonicalItems);
            return PaymentResponse.from(payment);
        }

        //준비 상태가 아닌 경우 예외 처리
        if (!payment.isReady()
                || payment.getOrder().getOrderStatus() != OrderStatus.ORDERED) {
            throw new PaymentCancelException();
        }

        // ACTIVE 된 Payment 검증
        stockReservationService.beginConfirm(paymentId, canonicalItems);

        // 상품 ID순으로 잠그고 DB 실재고 차감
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

    /*DB 결제는 완료됐지만 Redis 예약이 CONFIRMING에 멈춘경우 복구*/
    @Transactional
    public void retryConfirmation(Long payId) {
        //CONFIRMING 검증
        if (!stockReservationService.isConfirming(payId)) return;
        // 재시도
        var payment = paymentRepository.findPaymentForUpdate(payId).orElse(null);
        if (payment == null || !payment.isComplete() || !stockReservationService.isConfirming(payId)) return;
        stockReservationService.completeConfirm(payId, canonicalItems(orderQuantities(payment.getOrder().getOrderId())));
    }

    /*주문한 상품의 수량을 합산하여 정렬하는 메소드*/
    // 결제 내 주문 TreeMap으로 합산 정렬
    private Map<Long, Integer> orderQuantities(Long orderId) {

        //정렬을 위해 트리맵 생성
        Map<Long, Integer> quantities = new TreeMap<>();

        // orderId로 OrderProduct DB행 가져오기
        List<OrderProduct> orderProducts = orderProductRepository
                .findByOrder_OrderId(orderId);

        // 각 상품들에 대해
        for (OrderProduct item : orderProducts) {
            if (item.getAmount() <= 0 ){ //재고가 0이하면 Exception
                throw new IllegalStateException("잘못된 주문 수량");
            }

            //각 상품들을 treemap에 merge
            quantities.merge(
                    item.getProduct().getProductId(), //key: productId
                    item.getAmount(), //value: amount
                    Math::addExact //addExact
            );
        }

        //주문이 없는 경우 Exception
        if (quantities.isEmpty()) {
            throw new IllegalStateException("확정할 주문 상품이 없습니다.");
        }

        //TreeMap 결과 return
        return quantities;
    }

    /*TreeMap 객체로 받은 상품의 수량으로 Redis 문법 String 생성 */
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


    /*TTL 만료된 결제를 FAILED로  */
    @Transactional
    public boolean expirePayment(Long memberId, Long payId, LocalDateTime cutoff) {
        var payment = paymentRepository.findMyPaymentForUpdate(memberId, payId).orElse(null);
        //TTL 검증 (만료 시 false)
        if (payment == null || payment.getCreatedAt().isAfter(cutoff)) return false;
        // FAILED 처리
        if (payment.isReady()) {
            payment.fail();
            if (payment.getOrder().getOrderStatus() == OrderStatus.ORDERED) {
                payment.getOrder().fail();
            }
        }
        return payment.isFailed();
    }

    /**/
    @Transactional
    public Optional<Long> cancelOrderOrFindPayment(Long memberId, Long orderId) {
        Order order = orderRepository.findMyOrderForUpdate(orderId, memberId)
                .orElseThrow(OrderNotFoundException::new);
        var payment = paymentRepository.findByOrder_OrderIdAndOrder_Member_MemberId(orderId, memberId);
        if (payment.isPresent()) {
            return payment.map(Payment::getPayId);
        }
        if (!order.isCanceled()) {
            if (order.getOrderStatus() != OrderStatus.ORDERED) throw new AlreadyPaidException();
            order.cancel();
        }
        return Optional.empty();
    }

    /*재고는 예약됐지만 아직 확정되지 않은 결제를 취소*/
    @Transactional
    public void cancelReservedPayment(Long memberId, Long payId) {
        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, payId)
                .orElseThrow(PaymentNotFoundException::new);
        //payment의 Status와 Order의 Status가 이미 취소됐으면 탈출
        if (payment.isFailed() && payment.getOrder().isCanceled()) return;
        // Ready 상태가 아닌 결제면 Exception
        if (!payment.isReady()) throw new PaymentCancelException();

        //취소 전환
        payment.fail();
        payment.getOrder().cancel();
    }

    /*GET paymentId*/
    public Long getMyPaymentId(Long memberId, Long orderId) {
        return paymentRepository.findByOrder_OrderIdAndOrder_Member_MemberId(orderId, memberId)
                .map(Payment::getPayId)
                .orElseThrow(PaymentNotFoundException::new);
    }

    /*결제 정보 조회*/
    public PaymentResponse getPayment(
            Long memberId,
            Long payId
    ) {
        Payment payment = paymentRepository.findByPayIdAndOrder_Member_MemberId(payId, memberId)
                .orElseThrow(PaymentNotFoundException::new);
        return PaymentResponse.from(payment);
    }

    /*결제 취소*/
    @Transactional
    public PaymentResponse cancelPayment(
            Long memberId,
            Long payId
    )
    {
        //결제 찾기 (DB 비관적 락)
        Payment payment = paymentRepository.findMyPaymentForUpdate(memberId, payId)
                .orElseThrow(PaymentNotFoundException::new);
        // 이미 취소된 결제 -> 리턴
        if (payment.isCancelled()) return PaymentResponse.from(payment);
        // complete되지 않은 결제인 경우 -> 예외처리
        if (!payment.isComplete()) throw new PaymentCancelException();

        // 생성된 주문의 주문상품들
        var orderProducts = orderProductRepository.findByOrder_OrderId(payment.getOrder().getOrderId());

        //각 상품들에 대하여 Treemap으로 product_Id정렬
        //정렬로 인해 circular wait를 방지하여 데드락 방지
        Map<Long, Integer> quantities = new TreeMap<>();
        for (OrderProduct item : orderProducts) {
            quantities.merge(item.getProduct().getProductId(), item.getAmount(), Math::addExact);
        }
        //각 quantities 의 entry들에 대하여 상품이 존재하면(중간에 없어진 상품이 없는애들) 수량 증가
        for (var entry : quantities.entrySet()) {
            Product product = productRepository.findProductForUpdate(entry.getKey())
                    .orElseThrow(ProductNotFoundException::new);
            product.increaseStock(entry.getValue());
        }
        //Redis cancel 수행
        stockReservationService.prepareCancellation(payId);
        //다 마치면 주문 취소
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
