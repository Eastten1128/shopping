package com.jdr1128.shopping.domain.order.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderProductTest {

    @Test
    @DisplayName("주문상품 생성 시 주문 당시 가격을 저장한다")
    void storesOrderPriceSnapshotWhenCreated() {
        OrderProduct orderProduct = new OrderProduct(null, null, "테스트 상품", 3, 30000);

        assertThat(orderProduct.getAmount()).isEqualTo(3);
        assertThat(orderProduct.getPrice()).isEqualTo(30000);
        assertThat(orderProduct.getOrderPrice()).isEqualTo(90000);
    }
}
