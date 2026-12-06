package com.jdr1128.shopping.domain.payment.repository;

import com.jdr1128.shopping.domain.payment.entity.Payment;
import com.jdr1128.shopping.domain.payment.entity.PaymentStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment, Long> {


    @Query("""
            select distinct p.payId
            from Payment p, OrderProduct item
            where item.order = p.order
            and item.product.productId = :productId
            and (:currentPayId is null or p.payId <> :currentPayId)
            and p.payStatus = :status
            """)
    /*특정 상품이 포함된 주문에서, 지정한 상태의 결제 ID 조회*/
    List<Long> findOtherPaymentsForStock(@Param("productId") Long productId,
            @Param("currentPayId") Long currentPayId, @Param("status") PaymentStatus status);

    interface ProductPaymentStock {
        Long getPayId();
        PaymentStatus getStatus();
        Long getQuantity();
    }

    @Query("""
            select p.payId as payId, p.payStatus as status, sum(item.amount) as quantity
            from Payment p, OrderProduct item
            where item.order = p.order and item.product.productId = :productId
            group by p.payId, p.payStatus order by p.payId
            """)
    List<ProductPaymentStock> findProductPaymentStock(@Param("productId") Long productId);

    interface ExpirationCandidate {
        Long getPayId();
        Long getMemberId();
    }

    @Query("""
            select p.payId as payId, p.order.member.memberId as memberId
            from Payment p where p.payStatus = :status and p.createdAt <= :cutoff
              and p.payId > :afterId order by p.payId
            """)
    List<ExpirationCandidate> findExpirationCandidates(@Param("status") PaymentStatus status,
            @Param("cutoff") LocalDateTime cutoff, @Param("afterId") Long afterId, Pageable page);

    @Query("""
            select p.payId from Payment p where p.payStatus = :status
              and p.payId > :afterId order by p.payId
            """)
    List<Long> findPaymentIdsByStatus(@Param("status") PaymentStatus status,
            @Param("afterId") Long afterId, Pageable page);

    boolean existsByOrder_OrderId(Long paymentId);


    //같은 결제(사용자가 같은 주문 정보로 결제 요청을 여러번 보냄 등) 요청이 동시에 상태를 바꾸지 못하도록
    @Lock(LockModeType.PESSIMISTIC_WRITE) //비관적 락
    @Query("""
            select p
            from Payment p
            where p.payId = :payId
            and p.order.member.memberId = :memberId
            """)
    Optional<Payment> findMyPaymentForUpdate(
            @Param("memberId") Long memberId,
            @Param("payId") Long payId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.payId = :payId")
    Optional<Payment> findPaymentForUpdate(@Param("payId") Long payId);

    Optional<Payment> findByPayIdAndOrder_Member_MemberId(
            Long paymentId,
            Long memberId
    );

    Optional<Payment> findByOrder_OrderIdAndOrder_Member_MemberId(
            Long orderId,
            Long memberId
    );
}
