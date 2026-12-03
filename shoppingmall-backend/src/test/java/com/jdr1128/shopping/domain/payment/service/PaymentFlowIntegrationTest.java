package com.jdr1128.shopping.domain.payment.service;

import com.jdr1128.shopping.domain.category.entity.Category;
import com.jdr1128.shopping.domain.category.repository.CategoryRepository;
import com.jdr1128.shopping.domain.member.entity.Member;
import com.jdr1128.shopping.domain.member.entity.Role;
import com.jdr1128.shopping.domain.member.repository.MemberRepository;
import com.jdr1128.shopping.domain.order.entity.Order;
import com.jdr1128.shopping.domain.order.entity.OrderProduct;
import com.jdr1128.shopping.domain.order.entity.OrderStatus;
import com.jdr1128.shopping.domain.order.exception.OutOfStockException;
import com.jdr1128.shopping.domain.order.repository.OrderProductRepository;
import com.jdr1128.shopping.domain.order.repository.OrderRepository;
import com.jdr1128.shopping.domain.payment.dto.PaymentRequest;
import com.jdr1128.shopping.domain.payment.dto.PaymentResponse;
import com.jdr1128.shopping.domain.payment.entity.PaymentStatus;
import com.jdr1128.shopping.domain.product.entity.Product;
import com.jdr1128.shopping.domain.product.entity.ProductStatus;
import com.jdr1128.shopping.domain.product.repository.ProductRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.jdr1128.shopping.global.security.CustomUserDetails;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

// 실제 커밋과 afterCommit을 검증하므로 클래스/테스트에 @Transactional을 붙이지 않는다.
// Redis 6380은 테스트 전용 인스턴스여야 한다. MySQL 락 호환성은 별도 검증 대상이다.
@SpringBootTest(properties = {
        "spring.datasource.url=${PAYMENT_TEST_DB_URL:jdbc:h2:mem:payment-flow-test;DB_CLOSE_DELAY=-1}",
        "spring.datasource.driver-class-name=${PAYMENT_TEST_DB_DRIVER:org.h2.Driver}",
        "spring.datasource.username=${PAYMENT_TEST_DB_USERNAME:sa}",
        "spring.datasource.password=${PAYMENT_TEST_DB_PASSWORD:}",
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=6380",
        "spring.data.redis.database=0",
        "spring.data.redis.timeout=2s",
        "spring.data.redis.connect-timeout=2s"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
public class PaymentFlowIntegrationTest {

    @Autowired private com.jdr1128.shopping.domain.product.service.ProductService productService;
    @Autowired private PaymentReservationCleanupScheduler cleanupScheduler;
    @Autowired private MockMvc mvc;
    @Autowired private PaymentFacade paymentFacade;
    @Autowired private PaymentService paymentService;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private ProductRepository productRepository;
    @Autowired private MemberRepository memberRepository;
    @Autowired private CategoryRepository categoryRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderProductRepository orderProductRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    // 평소에는 실제 Lua를 실행하고, 장애 테스트에서만 최종 반영을 실패시킨다.
    @MockitoSpyBean
    private StockReservationService stockReservationService;

    private final Set<String> redisKeys = ConcurrentHashMap.newKeySet();
    private TransactionTemplate tx;
    private Fixture fixture;
    private Long extraOrderId;
    private PaymentRequest request;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(status -> {
            String suffix = UUID.randomUUID().toString();
            Member buyer = memberRepository.save(new Member(
                    "flow-buyer-" + suffix, "test-only-password",
                    "buyer-" + suffix + "@test.com", Role.USER));
            Member seller = memberRepository.save(new Member(
                    "flow-seller-" + suffix, "test-only-password",
                    "seller-" + suffix + "@test.com", Role.SELLER));
            Category category = categoryRepository.save(new Category("flow-" + suffix));
            Product productA = productRepository.save(new Product(
                    category, seller, "상품 A", 1000, 10, ProductStatus.SELLING));
            Product productB = productRepository.save(new Product(
                    category, seller, "상품 B", 2000, 5, ProductStatus.SELLING));
            Order order = orderRepository.save(new Order(
                    buyer, "테스트 구매자", "010-0000-0000",
                    "테스트 주소", "", "", 8000));
            orderProductRepository.saveAll(List.of(
                    new OrderProduct(order, productA, "상품 A", 2, 1000),
                    new OrderProduct(order, productB, "상품 B", 3, 2000)
            ));
            return new Fixture(buyer.getMemberId(), seller.getMemberId(),
                    category.getCategoryId(), productA.getProductId(),
                    productB.getProductId(), order.getOrderId());
        });
        assertThat(fixture).isNotNull();

        request = new PaymentRequest();
        ReflectionTestUtils.setField(request, "cardCompany", "test-card");
        ReflectionTestUtils.setField(request, "cardNumber", "****-1234");

        // 롤백되어 DB에 남지 않는 결제 ID도 추적해 해당 테스트의 키만 정리한다.
        doAnswer(invocation -> {
            Long paymentId = invocation.getArgument(0);
            redisKeys.add(reservationKey(paymentId));
            return invocation.callRealMethod();
        }).when(stockReservationService).reserve(anyLong(), anyList());

        putStock(fixture.productAId(), "10");
        putStock(fixture.productBId(), "5");
    }

    @AfterEach
    void tearDown() {
        try {
            if (!redisKeys.isEmpty()) {
                redisTemplate.delete(new ArrayList<>(redisKeys));
            }
        } finally {
            if (fixture != null) {
                // 실제 커밋을 했으므로 외래 키 순서대로 자신이 만든 행만 삭제한다.
                tx.executeWithoutResult(status -> {
                    if (extraOrderId != null) {
                        jdbc.update("delete from payments where order_id = ?", extraOrderId);
                        jdbc.update("delete from order_products where order_id = ?", extraOrderId);
                        jdbc.update("delete from orders where order_id = ?", extraOrderId);
                    }
                    jdbc.update("delete from payments where order_id = ?", fixture.orderId());
                    jdbc.update("delete from order_products where order_id = ?", fixture.orderId());
                    jdbc.update("delete from orders where order_id = ?", fixture.orderId());
                    jdbc.update("delete from products where product_id in (?, ?)",
                            fixture.productAId(), fixture.productBId());
                    jdbc.update("delete from categories where category_id = ?", fixture.categoryId());
                    jdbc.update("delete from members where member_id in (?, ?)",
                            fixture.buyerId(), fixture.sellerId());
                });
            }
        }
    }

    @Test
    @DisplayName("결제 생성 후 확정하면 실제 커밋과 Redis 확정이 반영된다")
    void createAndConfirm_success() {
        PaymentResponse created = createReservedPayment();

        paymentService.confirmPayment(fixture.buyerId(), created.getPayId());

        assertCompleted(created.getPayId());
    }

    @Test
    @DisplayName("동일 결제를 재확정해도 DB와 Redis 재고를 다시 차감하지 않는다")
    void confirm_twiceDoesNotDeductAgain() {
        PaymentResponse created = createReservedPayment();
        paymentService.confirmPayment(fixture.buyerId(), created.getPayId());

        PaymentResponse repeated =
                paymentService.confirmPayment(fixture.buyerId(), created.getPayId());

        assertThat(repeated.getPayStatus()).isEqualTo(PaymentStatus.COMPLETE);
        assertCompleted(created.getPayId());
    }

    @Test
    @DisplayName("Redis 재고 부족 시 결제 저장을 롤백하고 부분 예약하지 않는다")
    void create_outOfStockRollsBackPayment() {
        putStock(fixture.productBId(), "1");

        assertThatThrownBy(() ->
                paymentFacade.createPayment(fixture.buyerId(), fixture.orderId(), request))
                .isInstanceOf(OutOfStockException.class);

        assertNoPayment();
        assertDbStocks(10, 5);
        assertRedisStocks("10", "1");
        assertOrderStatus(OrderStatus.ORDERED);
        assertThat(redisKeys.stream().filter(key -> key.startsWith("reservation:")))
                .hasSize(1)
                .allSatisfy(key -> assertThat(redisTemplate.hasKey(key)).isFalse());
    }

    @Test
    @DisplayName("예약 성공 후 DB 트랜잭션이 롤백되면 보상 해제가 실행된다")
    void create_outerRollbackReleasesReservation() {
        Long paymentId = tx.execute(status -> {
            PaymentResponse created = paymentFacade.createPayment(
                    fixture.buyerId(), fixture.orderId(), request);
            assertRedisStocks("8", "2");
            status.setRollbackOnly();
            return created.getPayId();
        });

        assertThat(paymentId).isNotNull();
        assertNoPayment();
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertOrderStatus(OrderStatus.ORDERED);
        assertReservation(paymentId, "RELEASED");
    }

    @Test
    @DisplayName("두 번째 상품의 DB 재고 부족 시 첫 번째 상품 차감도 롤백된다")
    void confirm_insufficientDbStockFailsAndReleasesReservation() {
        PaymentResponse created = createReservedPayment();
        // Redis와 DB 불일치를 테스트에서만 주입한다. 변경값 1을 먼저 커밋한다.
        tx.executeWithoutResult(status -> jdbc.update(
                "update products set stock = ? where product_id = ?",
                1, fixture.productBId()));

        assertThatThrownBy(() ->
                paymentFacade.confirmPayment(fixture.buyerId(), created.getPayId()))
                .isInstanceOf(OutOfStockException.class);

        assertDbStocks(10, 1);
        assertPaymentStatus(created.getPayId(), PaymentStatus.FAILED);
        assertOrderStatus(OrderStatus.FAILED);
        assertRedisStocks("10", "5");
        assertReservation(created.getPayId(), "RELEASED");
    }

    @Test
    @DisplayName("DB 커밋 후 Redis 확정 실패는 재차 차감 없이 재시도로 복구한다")
    void confirm_redisFailureCanBeRetriedWithoutDbDeduction() {
        PaymentResponse created = createReservedPayment();
        Long paymentId = created.getPayId();
        // 다른 서비스/Repository/Lua는 실제 실행. 첫 Redis 최종 반영만 실패시킨다.
        doThrow(new IllegalStateException("테스트용 Redis 최종 반영 실패"))
                .doCallRealMethod()
                .when(stockReservationService)
                .completeConfirm(eq(paymentId), anyString());

        paymentService.confirmPayment(fixture.buyerId(), paymentId);

        assertDbStocks(8, 2);
        assertPaymentStatus(paymentId, PaymentStatus.COMPLETE);
        assertOrderStatus(OrderStatus.PAID);
        assertRedisStocks("8", "2");
        assertReservation(paymentId, "CONFIRMING");

        // 현재 구현의 요청 재시도 복구를 검증한다. 자동 재처리 기능을 의미하지 않는다.
        paymentService.confirmPayment(fixture.buyerId(), paymentId);

        assertCompleted(paymentId);
    }

    @Test
    @DisplayName("동일 결제의 동시 확정 요청은 DB 실재고를 한 번만 차감한다")
    void confirm_concurrentRequestsDeductOnce() throws Exception {
        PaymentResponse created = createReservedPayment();
        Long paymentId = created.getPayId();
        int requestCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PaymentResponse>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < requestCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("확정 시작 신호 시간 초과");
                    }
                    return paymentService.confirmPayment(fixture.buyerId(), paymentId);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

            // 작업 스레드의 예외도 반드시 회수하여 테스트 실패로 반영한다.
            for (Future<PaymentResponse> future : futures) {
                PaymentResponse response = future.get();
                assertThat(response.getPayId()).isEqualTo(paymentId);
                assertThat(response.getPayStatus()).isEqualTo(PaymentStatus.COMPLETE);
                assertThat(response.getOrderStatus()).isEqualTo(OrderStatus.PAID);
            }
            assertCompleted(paymentId);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void failedPaymentReturnsReservedStockOnlyOnce() {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.failPayment(fixture.buyerId(), payId);
        paymentFacade.failPayment(fixture.buyerId(), payId);

        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertPaymentStatus(payId, PaymentStatus.FAILED);
        assertOrderStatus(OrderStatus.FAILED);
        assertReservation(payId, "RELEASED");
    }

    @Test
    void firstPaymentInitializesMissingRedisStockFromDb() {
        redisTemplate.delete(List.of(stockKey(fixture.productAId()), stockKey(fixture.productBId())));
        PaymentResponse created = createReservedPayment();
        paymentFacade.confirmPayment(fixture.buyerId(), created.getPayId());
        assertCompleted(created.getPayId());
    }

    @Test
    void missingStockWithExistingReservationRejectsAnotherOrder() {
        createReservedPayment();
        redisTemplate.delete(stockKey(fixture.productAId()));
        tx.executeWithoutResult(transaction -> {
            Order second = orderRepository.save(new Order(memberRepository.getReferenceById(fixture.buyerId()),
                    "구매자", "010-0000-0000", "주소", "", "", 1000));
            orderProductRepository.save(new OrderProduct(second, productRepository.getReferenceById(fixture.productAId()),
                    "상품 A", 1, 1000));
            assertThatThrownBy(() -> paymentFacade.createPayment(fixture.buyerId(), second.getOrderId(), request))
                    .isInstanceOf(com.jdr1128.shopping.global.exception.BusinessException.class)
                    .hasMessageContaining("재고 예약");
            transaction.setRollbackOnly();
        });
        assertThat(redisTemplate.hasKey(stockKey(fixture.productAId()))).isFalse();
        assertDbStocks(10, 5);
    }

    @Test
    void reservationAndSellerStopUseTheSameProductLock() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var started = new CountDownLatch(1);
        try {
            Future<?> stop = tx.execute(status -> {
                createReservedPayment();
                Future<?> attempt = executor.submit(() -> {
                    started.countDown();
                    productService.deleteProduct(fixture.productAId(), fixture.sellerId(), Role.SELLER);
                });
                try {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> attempt.get(200, TimeUnit.MILLISECONDS))
                            .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return attempt;
            });
            assertThatThrownBy(() -> stop.get(5, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(com.jdr1128.shopping.global.exception.BusinessException.class);
            assertDbStocks(10, 5);
            assertRedisStocks("8", "2");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void sellerStockChangeInvalidatesCachedStockAndRejectsStaleForm() {
        var update = new com.jdr1128.shopping.domain.product.dto.ProductUpdateRequest();
        ReflectionTestUtils.setField(update, "categoryId", fixture.categoryId());
        ReflectionTestUtils.setField(update, "productName", "상품 A");
        ReflectionTestUtils.setField(update, "productStatus", ProductStatus.SELLING);
        ReflectionTestUtils.setField(update, "price", 1000);
        ReflectionTestUtils.setField(update, "stock", 1);
        ReflectionTestUtils.setField(update, "expectedStock", 10);
        productService.updateSellerProduct(fixture.productAId(), update, fixture.sellerId(), Role.SELLER);
        assertThat(redisTemplate.hasKey(stockKey(fixture.productAId()))).isFalse();
        assertThatThrownBy(() -> productService.updateSellerProduct(fixture.productAId(), update,
                fixture.sellerId(), Role.SELLER)).hasMessageContaining("재고가 변경");
        assertThatThrownBy(() -> paymentFacade.createPayment(fixture.buyerId(), fixture.orderId(), request))
                .isInstanceOf(OutOfStockException.class);
        assertDbStocks(1, 5);
        assertNoPayment();
    }

    @Test
    void stoppedProductCannotBeReservedWithAWarmRedisKey() {
        productService.deleteProduct(fixture.productAId(), fixture.sellerId(), Role.SELLER);
        putStock(fixture.productAId(), "10");
        assertThatThrownBy(() -> paymentFacade.createPayment(fixture.buyerId(), fixture.orderId(), request))
                .isInstanceOf(com.jdr1128.shopping.domain.product.expection.ProductNotFoundException.class);
        assertNoPayment();
        assertRedisStocks("10", "5");
    }

    @Test
    void expiredReservationCannotConfirmAndCleanupReleasesItOnce() {
        Long id = createReservedPayment().getPayId();
        tx.executeWithoutResult(status -> jdbc.update("update payments set created_at = ? where pay_id = ?",
                java.time.LocalDateTime.now().minusMinutes(16), id));

        assertThatThrownBy(() -> paymentFacade.confirmPayment(fixture.buyerId(), id))
                .hasMessageContaining("결제 예약 시간이");
        cleanupScheduler.cleanup();
        cleanupScheduler.cleanup();

        assertPaymentStatus(id, PaymentStatus.FAILED);
        assertOrderStatus(OrderStatus.FAILED);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(id, "RELEASED");
        productService.deleteProduct(fixture.productAId(), fixture.sellerId(), Role.SELLER);
    }

    @Test
    void cancellingUnpaidOrderDoesNotIncreaseDbStock() {
        paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId());
        paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId());

        assertNoPayment();
        assertOrderStatus(OrderStatus.CANCELLED);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertThatThrownBy(() -> paymentFacade.createPayment(fixture.buyerId(), fixture.orderId(), request))
                .isInstanceOf(com.jdr1128.shopping.domain.payment.exception.PaymentCancelException.class);
    }

    @Test
    void cancellingReservedOrderReleasesStockOnceAndPreventsConfirmation() {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId());
        paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId());

        assertPaymentStatus(payId, PaymentStatus.FAILED);
        assertOrderStatus(OrderStatus.CANCELLED);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(payId, "RELEASED");
        assertThatThrownBy(() -> paymentFacade.confirmPayment(fixture.buyerId(), payId))
                .isInstanceOf(com.jdr1128.shopping.domain.payment.exception.PaymentCancelException.class);
    }

    @Test
    void cancellingPaidOrderLeavesCompletedPaymentAndStock() {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);

        assertThatThrownBy(() -> paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId()))
                .isInstanceOf(com.jdr1128.shopping.domain.payment.exception.PaymentCancelException.class);
        assertCompleted(payId);
    }

    @Test
    void confirmationHoldingPaymentLockRejectsConcurrentCancellation() throws Exception {
        Long payId = createReservedPayment().getPayId();

        assertConcurrentCheckoutRequestLoses(
                () -> paymentFacade.confirmPayment(fixture.buyerId(), payId),
                () -> paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId()));

        assertCompleted(payId);
    }

    @Test
    void cancellationHoldingPaymentLockRejectsConcurrentConfirmation() throws Exception {
        Long payId = createReservedPayment().getPayId();

        // 취소의 DB 단계만 열어 두어 경합을 재현한다. Redis 반환은 커밋 이후 실행한다.
        assertConcurrentCheckoutRequestLoses(
                () -> paymentService.cancelReservedPayment(fixture.buyerId(), payId),
                () -> paymentFacade.confirmPayment(fixture.buyerId(), payId));
        paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId());

        assertOrderStatus(OrderStatus.CANCELLED);
        assertPaymentStatus(payId, PaymentStatus.FAILED);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(payId, "RELEASED");
    }

    @Test
    void cleanupRetriesRedisReleaseBeforeReservationExpires() {
        Long payId = createReservedPayment().getPayId();
        doThrow(new IllegalStateException("테스트용 Redis 반환 실패"))
                .doCallRealMethod()
                .when(stockReservationService).releaseFailedPayment(payId);

        assertThatThrownBy(() -> paymentFacade.cancelOrder(fixture.buyerId(), fixture.orderId()))
                .hasMessage("테스트용 Redis 반환 실패");

        assertOrderStatus(OrderStatus.CANCELLED);
        assertPaymentStatus(payId, PaymentStatus.FAILED);
        assertDbStocks(10, 5);
        assertRedisStocks("8", "2");
        assertReservation(payId, "ACTIVE");

        assertThat(jdbc.queryForObject("select created_at from payments where pay_id = ?",
                java.time.LocalDateTime.class, payId)).isAfter(paymentService.expirationCutoff());
        cleanupScheduler.cleanup();
        cleanupScheduler.cleanup();

        assertOrderStatus(OrderStatus.CANCELLED);
        assertPaymentStatus(payId, PaymentStatus.FAILED);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(payId, "RELEASED");
    }

    @Test
    void cleanupKeepsFreshReadyReservations() {
        Long payId = createReservedPayment().getPayId();
        cleanupScheduler.cleanup();

        assertOrderStatus(OrderStatus.ORDERED);
        assertPaymentStatus(payId, PaymentStatus.READY);
        assertDbStocks(10, 5);
        assertRedisStocks("8", "2");
        assertReservation(payId, "ACTIVE");
    }

    private void assertConcurrentCheckoutRequestLoses(Runnable first, Runnable second) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        try {
            Future<?> competingRequest = tx.execute(status -> {
                first.run();
                Future<?> request = executor.submit(() -> {
                    started.countDown();
                    second.run();
                });
                try {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> request.get(200, TimeUnit.MILLISECONDS))
                            .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return request;
            });

            assertThatThrownBy(() -> competingRequest.get(5, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(com.jdr1128.shopping.domain.payment.exception.PaymentCancelException.class);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void refundApiRestoresInventoryOnlyOnce() throws Exception {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        assertCompleted(payId);

        for (int attempt = 0; attempt < 2; attempt++) {
            refundViaApi(payId);
            assertDbStocks(10, 5);
            assertRedisStocks("10", "5");
            assertReservation(payId, "REFUNDED");
            assertPaymentStatus(payId, PaymentStatus.CANCELLED);
            assertOrderStatus(OrderStatus.CANCELLED);
        }
    }

    @Test
    void refundApiPreservesAnotherOrdersReservation() throws Exception {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        Long otherPayId = reserveThreeMoreUnits();
        assertRedisStocks("5", "2");

        refundViaApi(payId);
        refundViaApi(payId);
        assertDbStocks(10, 5);
        assertRedisStocks("7", "5");
        assertPaymentStatus(otherPayId, PaymentStatus.READY);
        assertThat(redisTemplate.opsForHash().get(reservationKey(otherPayId), "status")).isEqualTo("ACTIVE");

        paymentFacade.confirmPayment(fixture.buyerId(), otherPayId);
        assertDbStocks(7, 5);
        assertRedisStocks("7", "5");
    }

    @Test
    void retryingRefundAfterRedisFailureDoesNotRestoreDbStockTwice() throws Exception {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        doThrow(new IllegalStateException("테스트용 취소 재고 반환 실패"))
                .doCallRealMethod().when(stockReservationService).releaseCancelledPayment(payId);

        assertThatThrownBy(() -> paymentFacade.cancelPayment(fixture.buyerId(), payId))
                .hasMessage("테스트용 취소 재고 반환 실패");
        assertDbStocks(10, 5);
        assertRedisStocks("8", "2");
        assertPaymentStatus(payId, PaymentStatus.CANCELLED);

        refundViaApi(payId);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(payId, "REFUNDED");
    }

    @Test
    void paymentIdLookupReturnsOnlyTheOwnersPayment() throws Exception {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        var buyer = memberRepository.findById(fixture.buyerId()).orElseThrow();
        var otherMember = memberRepository.findById(fixture.sellerId()).orElseThrow();

        mvc.perform(get("/api/orders/{orderId}/payment", fixture.orderId())
                        .with(user(new CustomUserDetails(buyer))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payId").value(payId.intValue()));
        mvc.perform(get("/api/orders/{orderId}/payment", fixture.orderId())
                        .with(user(new CustomUserDetails(otherMember))))
                .andExpect(status().isNotFound());
    }

    @Test
    void cleanupRestoresCancelledPaymentWithoutApiRetryAndPreservesOtherReservation() {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        Long otherPayId = reserveThreeMoreUnits();
        failFirstRefund(payId);

        assertPaymentStatus(payId, PaymentStatus.CANCELLED);
        assertOrderStatus(OrderStatus.CANCELLED);
        assertDbStocks(10, 5);
        assertRedisStocks("5", "2");

        cleanupScheduler.cleanup();
        cleanupScheduler.cleanup();

        assertDbStocks(10, 5);
        assertRedisStocks("7", "5");
        assertReservation(payId, "REFUNDED");
        assertPaymentStatus(otherPayId, PaymentStatus.READY);
        assertThat(redisTemplate.opsForHash().get(reservationKey(otherPayId), "status")).isEqualTo("ACTIVE");
    }

    @Test
    void cleanupAndConcurrentApiRetryRefundOnlyOnce() throws Exception {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        failFirstRefund(payId);

        var bothReady = new java.util.concurrent.CyclicBarrier(2);
        doAnswer(invocation -> {
            bothReady.await(5, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).when(stockReservationService).releaseCancelledPayment(payId);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cleanup = executor.submit(cleanupScheduler::cleanup);
            Future<?> retry = executor.submit(() -> paymentFacade.cancelPayment(fixture.buyerId(), payId));
            cleanup.get(10, TimeUnit.SECONDS);
            retry.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(payId, "REFUNDED");
    }

    @Test
    void cleanupSkipsHistoricalCancellationWithoutRefundMarker() {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        failFirstRefund(payId);
        redisTemplate.opsForHash().delete(reservationKey(payId), "refund_pending");

        cleanupScheduler.cleanup();

        assertPaymentStatus(payId, PaymentStatus.CANCELLED);
        assertDbStocks(10, 5);
        assertRedisStocks("8", "2");
        assertReservation(payId, "CONFIRMED");
    }

    private void failFirstRefund(Long payId) {
        doThrow(new IllegalStateException("테스트용 취소 재고 반환 실패"))
                .doCallRealMethod().when(stockReservationService).releaseCancelledPayment(payId);
        assertThatThrownBy(() -> paymentFacade.cancelPayment(fixture.buyerId(), payId))
                .hasMessage("테스트용 취소 재고 반환 실패");
    }

    private Long reserveThreeMoreUnits() {
        extraOrderId = tx.execute(transaction -> {
            var buyer = memberRepository.getReferenceById(fixture.buyerId());
            var product = productRepository.getReferenceById(fixture.productAId());
            var order = orderRepository.save(new Order(buyer, "구매자", "010-0000-0000", "주소", "", "", 3000));
            orderProductRepository.save(new OrderProduct(order, product, "상품 A", 3, 1000));
            return order.getOrderId();
        });
        return paymentFacade.createPayment(fixture.buyerId(), extraOrderId, request).getPayId();
    }

    @Test
    void cleanupFinalizesCommittedPaymentWithoutConfirmApiRetry() {
        Long payId = confirmWithRedisFailure();

        cleanupScheduler.cleanup();
        cleanupScheduler.cleanup();

        assertCompleted(payId);
    }

    @Test
    void cancellationWaitsForConfirmationRecoveryAndRestoresInventoryOnce() throws Exception {
        Long payId = confirmWithRedisFailure();
        CountDownLatch recoveryAtRedis = new CountDownLatch(1);
        CountDownLatch allowRecovery = new CountDownLatch(1);
        CountDownLatch cancelStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            recoveryAtRedis.countDown();
            assertThat(allowRecovery.await(5, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(stockReservationService).completeConfirm(eq(payId), anyString());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cleanup = executor.submit(cleanupScheduler::cleanup);
            assertThat(recoveryAtRedis.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> cancel = executor.submit(() -> {
                cancelStarted.countDown();
                paymentFacade.cancelPayment(fixture.buyerId(), payId);
            });
            assertThat(cancelStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> cancel.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);

            allowRecovery.countDown();
            cleanup.get(10, TimeUnit.SECONDS);
            cancel.get(10, TimeUnit.SECONDS);
        } finally {
            allowRecovery.countDown();
            executor.shutdownNow();
        }
        cleanupScheduler.cleanup();
        assertRefunded(payId);
    }

    @Test
    void confirmationRecoveryRechecksStatusWhenCancellationCommitsFirst() throws Exception {
        Long payId = confirmWithRedisFailure();
        CountDownLatch cancellationAtRedis = new CountDownLatch(1);
        CountDownLatch allowCancellation = new CountDownLatch(1);
        CountDownLatch recoverySawReservation = new CountDownLatch(1);
        doAnswer(invocation -> {
            cancellationAtRedis.countDown();
            assertThat(allowCancellation.await(5, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(stockReservationService).prepareCancellation(payId);
        doAnswer(invocation -> {
            Object confirming = invocation.callRealMethod();
            recoverySawReservation.countDown();
            return confirming;
        }).when(stockReservationService).isConfirming(payId);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cancel = executor.submit(() -> paymentFacade.cancelPayment(fixture.buyerId(), payId));
            assertThat(cancellationAtRedis.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> cleanup = executor.submit(cleanupScheduler::cleanup);
            assertThat(recoverySawReservation.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> cleanup.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);

            allowCancellation.countDown();
            cancel.get(10, TimeUnit.SECONDS);
            cleanup.get(10, TimeUnit.SECONDS);
        } finally {
            allowCancellation.countDown();
            executor.shutdownNow();
        }
        assertRefunded(payId);
        org.mockito.Mockito.verify(stockReservationService, org.mockito.Mockito.times(1))
                .completeConfirm(eq(payId), anyString());
    }

    private Long confirmWithRedisFailure() {
        Long payId = createReservedPayment().getPayId();
        doThrow(new IllegalStateException("테스트용 Redis 확정 실패"))
                .doCallRealMethod().when(stockReservationService).completeConfirm(eq(payId), anyString());
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        assertPaymentStatus(payId, PaymentStatus.COMPLETE);
        assertOrderStatus(OrderStatus.PAID);
        assertDbStocks(8, 2);
        assertRedisStocks("8", "2");
        assertReservation(payId, "CONFIRMING");
        return payId;
    }

    private void assertRefunded(Long payId) {
        assertPaymentStatus(payId, PaymentStatus.CANCELLED);
        assertOrderStatus(OrderStatus.CANCELLED);
        assertDbStocks(10, 5);
        assertRedisStocks("10", "5");
        assertReservation(payId, "REFUNDED");
    }

    @Test
    void inventoryDiagnosticDistinguishesReservationsFromUnexplainedDifferences() throws Exception {
        Long payId = reserveThreeMoreUnits();

        inventoryDiagnostic()
                .andExpect(jsonPath("$.dbStock").value(10))
                .andExpect(jsonPath("$.redisAvailableStock").value(7))
                .andExpect(jsonPath("$.activeReservedQuantity").value(3))
                .andExpect(jsonPath("$.pendingReturnQuantity").value(0))
                .andExpect(jsonPath("$.expectedRedisAvailableStock").value(7))
                .andExpect(jsonPath("$.difference").value(0))
                .andExpect(jsonPath("$.diagnosis").value("MATCH"))
                .andExpect(jsonPath("$.paymentFindings[0].payId").value(payId.intValue()))
                .andExpect(jsonPath("$.paymentFindings[0].finding").value("ACTIVE_RESERVATION"));

        putStock(fixture.productAId(), "6");
        inventoryDiagnostic()
                .andExpect(jsonPath("$.difference").value(-1))
                .andExpect(jsonPath("$.diagnosis").value("MISMATCH"));
        assertDbStocks(10, 5);
        assertRedisStocks("6", "5");
    }

    @Test
    void inventoryDiagnosticExplainsPendingReturnsAndLegacyCancellations() throws Exception {
        Long payId = createReservedPayment().getPayId();
        paymentFacade.confirmPayment(fixture.buyerId(), payId);
        reserveThreeMoreUnits();
        failFirstRefund(payId);

        inventoryDiagnostic()
                .andExpect(jsonPath("$.dbStock").value(10))
                .andExpect(jsonPath("$.redisAvailableStock").value(5))
                .andExpect(jsonPath("$.activeReservedQuantity").value(3))
                .andExpect(jsonPath("$.pendingReturnQuantity").value(2))
                .andExpect(jsonPath("$.expectedRedisAvailableStock").value(5))
                .andExpect(jsonPath("$.diagnosis").value("RECOVERY_PENDING"))
                .andExpect(jsonPath("$.paymentFindings[0].payId").value(payId.intValue()))
                .andExpect(jsonPath("$.paymentFindings[0].finding").value("RETURN_PENDING"));

        redisTemplate.opsForHash().delete(reservationKey(payId), "refund_pending");
        inventoryDiagnostic()
                .andExpect(jsonPath("$.diagnosis").value("REVIEW_REQUIRED"))
                .andExpect(jsonPath("$.expectedRedisAvailableStock").doesNotExist())
                .andExpect(jsonPath("$.paymentFindings[0].finding").value("LEGACY_CANCELLATION"));
        assertRedisStocks("5", "2");
    }

    @Test
    void inventoryDiagnosticDoesNotDeductCompletedPaymentsAwaitingRedisConfirmation() throws Exception {
        Long payId = confirmWithRedisFailure();
        inventoryDiagnostic()
                .andExpect(jsonPath("$.dbStock").value(8))
                .andExpect(jsonPath("$.redisAvailableStock").value(8))
                .andExpect(jsonPath("$.expectedRedisAvailableStock").value(8))
                .andExpect(jsonPath("$.diagnosis").value("RECOVERY_PENDING"))
                .andExpect(jsonPath("$.paymentFindings[0].payId").value(payId.intValue()))
                .andExpect(jsonPath("$.paymentFindings[0].finding").value("CONFIRMATION_PENDING"));
        assertReservation(payId, "CONFIRMING");
    }

    @Test
    void inventoryDiagnosticDistinguishesMissingRedisStockFromZeroAndRequiresAdmin() throws Exception {
        redisTemplate.delete(stockKey(fixture.productAId()));
        inventoryDiagnostic()
                .andExpect(jsonPath("$.redisAvailableStock").doesNotExist())
                .andExpect(jsonPath("$.redisStockState").value("MISSING"))
                .andExpect(jsonPath("$.diagnosis").value("REDIS_KEY_MISSING"));
        putStock(fixture.productAId(), "0");
        inventoryDiagnostic()
                .andExpect(jsonPath("$.redisAvailableStock").value(0))
                .andExpect(jsonPath("$.redisStockState").value("PRESENT"));
        putStock(fixture.productAId(), "invalid");
        inventoryDiagnostic()
                .andExpect(jsonPath("$.redisStockState").value("INVALID"))
                .andExpect(jsonPath("$.diagnosis").value("REVIEW_REQUIRED"));

        mvc.perform(get("/api/admin/products/{id}/inventory-diagnostic", fixture.productAId())
                        .with(user("seller").roles("SELLER")))
                .andExpect(status().isForbidden());
    }

    private org.springframework.test.web.servlet.ResultActions inventoryDiagnostic() throws Exception {
        return mvc.perform(get("/api/admin/products/{id}/inventory-diagnostic", fixture.productAId())
                        .with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk());
    }

    private void refundViaApi(Long payId) throws Exception {
        var buyer = memberRepository.findById(fixture.buyerId()).orElseThrow();
        mvc.perform(patch("/api/payments/{payId}/cancel", payId).with(user(new CustomUserDetails(buyer))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.orderStatus").value("CANCELLED"));
    }

    private PaymentResponse createReservedPayment() {
        PaymentResponse created = paymentFacade.createPayment(
                fixture.buyerId(), fixture.orderId(), request);
        assertThat(created.getPayPrice()).isEqualTo(8000);
        assertPaymentStatus(created.getPayId(), PaymentStatus.READY);
        assertOrderStatus(OrderStatus.ORDERED);
        assertDbStocks(10, 5);
        assertRedisStocks("8", "2");
        assertReservation(created.getPayId(), "ACTIVE");
        return created;
    }

    private void assertCompleted(Long paymentId) {
        assertPaymentStatus(paymentId, PaymentStatus.COMPLETE);
        assertOrderStatus(OrderStatus.PAID);
        assertDbStocks(8, 2);
        assertRedisStocks("8", "2");
        assertReservation(paymentId, "CONFIRMED");
    }

    private void assertNoPayment() {
        assertThat(jdbc.queryForObject(
                "select count(*) from payments where order_id = ?",
                Long.class, fixture.orderId())).isZero();
    }

    // 저장했던 객체의 메모리 값이 아니라 DB를 새로 조회하여 검증한다.
    private void assertDbStocks(int expectedA, int expectedB) {
        assertThat(jdbc.queryForObject(
                "select stock from products where product_id = ?",
                Integer.class, fixture.productAId())).isEqualTo(expectedA);
        assertThat(jdbc.queryForObject(
                "select stock from products where product_id = ?",
                Integer.class, fixture.productBId())).isEqualTo(expectedB);
    }

    private void assertPaymentStatus(Long paymentId, PaymentStatus expected) {
        assertThat(jdbc.queryForObject(
                "select pay_status from payments where pay_id = ?",
                String.class, paymentId)).isEqualTo(expected.name());
    }

    private void assertOrderStatus(OrderStatus expected) {
        assertThat(jdbc.queryForObject(
                "select order_status from orders where order_id = ?",
                String.class, fixture.orderId())).isEqualTo(expected.name());
    }

    private void assertRedisStocks(String expectedA, String expectedB) {
        assertThat(redisTemplate.opsForValue().get(stockKey(fixture.productAId())))
                .isEqualTo(expectedA);
        assertThat(redisTemplate.opsForValue().get(stockKey(fixture.productBId())))
                .isEqualTo(expectedB);
    }

    private void assertReservation(Long paymentId, String expectedStatus) {
        assertThat(redisTemplate.opsForHash().get(reservationKey(paymentId), "status"))
                .isEqualTo(expectedStatus);
        assertThat(redisTemplate.opsForHash().get(reservationKey(paymentId), "items"))
                .isEqualTo(fixture.productAId() + ":2," + fixture.productBId() + ":3");
    }

    private void putStock(Long productId, String stock) {
        String key = stockKey(productId);
        redisKeys.add(key);
        redisTemplate.opsForValue().set(key, stock);
    }

    private String stockKey(Long productId) {
        return "inventory:available:" + productId;
    }

    private String reservationKey(Long paymentId) {
        return "reservation:" + paymentId;
    }

    private record Fixture(
            Long buyerId, Long sellerId, Long categoryId,
            Long productAId, Long productBId, Long orderId
    ) {}
}