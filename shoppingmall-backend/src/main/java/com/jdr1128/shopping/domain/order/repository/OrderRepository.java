package com.jdr1128.shopping.domain.order.repository;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;
import com.jdr1128.shopping.domain.order.entity.Order;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Integer> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select o
            from Order o
            where o.orderId = :orderId
            and o.member.memberId = :memberId
            """)
    Optional<Order> findMyOrderForUpdate(@Param("orderId") Long orderId,
            @Param("memberId") Long memberId);

    List<Order> findByMember_MemberIdOrderByOrderDateDesc(Long memberId);

    Optional<Order> findByOrderIdAndMember_MemberId(Long orderId, Long memberId);
}
