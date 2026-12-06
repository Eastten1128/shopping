package com.jdr1128.shopping.domain.product.service;

import com.jdr1128.shopping.domain.category.entity.Category;
import com.jdr1128.shopping.domain.category.exception.CategoryNotFoundException;
import com.jdr1128.shopping.domain.category.repository.CategoryRepository;
import com.jdr1128.shopping.domain.member.entity.Member;
import com.jdr1128.shopping.domain.member.entity.Role;
import com.jdr1128.shopping.domain.member.exception.MemberNotFoundException;
import com.jdr1128.shopping.domain.member.repository.MemberRepository;
import com.jdr1128.shopping.domain.product.dto.ProductCreateRequest;
import com.jdr1128.shopping.domain.product.dto.ProductResponse;
import com.jdr1128.shopping.domain.product.dto.ProductUpdateRequest;
import com.jdr1128.shopping.domain.product.entity.Product;
import com.jdr1128.shopping.domain.product.entity.ProductStatus;
import com.jdr1128.shopping.domain.product.expection.ProductAccessDeniedException;
import com.jdr1128.shopping.domain.product.expection.ProductNotFoundException;
import com.jdr1128.shopping.domain.product.repository.ProductRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jdr1128.shopping.domain.payment.service.StockReservationService;
import com.jdr1128.shopping.domain.payment.repository.PaymentRepository;
import com.jdr1128.shopping.domain.payment.entity.PaymentStatus;
import com.jdr1128.shopping.global.exception.BusinessException;
import com.jdr1128.shopping.global.exception.ErrorCode;
import java.util.List;

@Service
@Transactional
public class ProductService {

    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final MemberRepository memberRepository;
    private final StockReservationService reservations;
    private final PaymentRepository payments;

    public ProductService(
            ProductRepository productRepository,
            CategoryRepository categoryRepository,
            MemberRepository memberRepository,
            StockReservationService reservations,
            PaymentRepository payments
    ) {
        this.productRepository = productRepository;
        this.categoryRepository = categoryRepository;
        this.reservations = reservations;
        this.payments = payments;
        this.memberRepository = memberRepository;
    }


    /* 상품 생성 */
    @Transactional
    public ProductResponse createProduct(
            ProductCreateRequest request,
            Long sellerId
    ){
        //request 받은 categoryId가 존재하는지 체크하고 category 객체 생성
        Category category = categoryRepository.findByCategoryIdAndIsDeletedFalse(request.getCategoryId())
                .orElseThrow(CategoryNotFoundException::new);

        //판매자가 존재하는지 체크하고 Member 객체 생성
        Member seller = memberRepository.findById(sellerId)
                //.orElseThrow(() -> new IllegalArgumentException("판매자를 찾을 수 없습니다."));
                .orElseThrow(MemberNotFoundException::new);

        //Product 객체 생성
        Product product = new Product(
                category,
                seller,
                request.getProductName(),
                request.getPrice(),
                request.getStock(),
                request.getProductStatus()
        );

        //상품 저장
        Product savedProduct = productRepository.save(product);
        //컨트롤러에 response 리턴
        return ProductResponse.from(savedProduct);
    }


    /* 판매자가 판매하는 상품 찾기 */
    @Transactional(readOnly = true)
    public List<ProductResponse> getSellerProducts(Long sellerId, Role role, boolean includeStopped) {
        validateSeller(role);
        List<Product> products = includeStopped
                ? productRepository.findBySeller_MemberId(sellerId)
                : productRepository.findBySeller_MemberIdAndIsDeletedFalse(sellerId);
        return products
                .stream()
                .map(ProductResponse::from)
                .toList();
    }

    /*특정 판매자가 판매하는 상품 찾기*/
    @Transactional(readOnly = true)
    public ProductResponse getSellerProduct(Long productId, Long sellerId, Role role) {
        return ProductResponse.from(findSellerProduct(productId, sellerId, role));
    }

    /*판매자 상품 수정*/
    @Transactional
    public ProductResponse updateSellerProduct(Long productId, ProductUpdateRequest request, Long sellerId, Role role) {
        validateSeller(role);   //Seller 검증
        //상품 검색(DB행 락)
        Product product = productRepository.findSellerProductForUpdate(productId, sellerId)
                .orElseThrow(ProductNotFoundException::new);
        Category category = categoryRepository.findByCategoryIdAndIsDeletedFalse(request.getCategoryId())
                .orElseThrow(CategoryNotFoundException::new);
        // 판매중지는 DELETE로만 처리하고, 중지된 상품을 수정해도 판매를 재개하지 않는다
        if (!product.isDeleted() && request.getProductStatus() == ProductStatus.STOPPED) {
            throw new ProductAccessDeniedException();
        }
        prepareUpdate(product, request);
        product.updateProduct(category, request.getProductName(), request.getPrice(), request.getStock(),
                product.isDeleted() ? ProductStatus.STOPPED : request.getProductStatus());
        return ProductResponse.from(product);
    }

    /*Seller 판매상품 찾기*/
    private Product findSellerProduct(Long productId, Long sellerId, Role role) {
        validateSeller(role);
        return productRepository.findByProductIdAndSeller_MemberId(productId, sellerId)
                .orElseThrow(ProductNotFoundException::new);
    }

    /*Seller 검증*/
    private void validateSeller(Role role) {
        if (role != Role.SELLER) {
            throw new ProductAccessDeniedException();
        }
    }

    /*GET 판매상품들(categoryId)*/
    public List<ProductResponse> getProducts(Long categoryId){

        List<Product> products;
        if (categoryId == null){
            products = productRepository.findByIsDeletedFalse();
        } else {
            products = productRepository.findByCategory_CategoryIdAndIsDeletedFalse(categoryId);
        }
        return products.stream()
                .map(ProductResponse::from)
                .toList();
    }

    /*GET 판매상품(productId)*/
    public ProductResponse getProduct(Long productId){
        Product product = findActiveProduct(productId);
        return ProductResponse.from(product);
    }

    /*UPDATE 상품 수정*/
    @Transactional
    public ProductResponse updateProduct(
            Long productId, //컨트롤러에서 받은 상품id
            ProductUpdateRequest request,   //수정request
            Long loginMemberId,     //회원Id체크
            Role loginMemberRole //권한 체크용
    ){
        Product product = productRepository.findActiveProductForUpdate(productId).orElseThrow(ProductNotFoundException::new);

        //Role 검증
        validateProductOwnerOrAdmin(product, loginMemberId, loginMemberRole);

        Category category = categoryRepository.findByCategoryIdAndIsDeletedFalse(request.getCategoryId())
                .orElseThrow(CategoryNotFoundException::new);

        prepareUpdate(product, request);
        product.updateProduct(
                category,
                request.getProductName(),
                request.getPrice(),
                request.getStock(),
                request.getProductStatus()
        );

        return ProductResponse.from(product);
    }

    /*판매상품 정지*/
    public void stopSellerProduct(Long productId, Long sellerId, Role role) {
        validateSeller(role);
        deleteProduct(productId, sellerId, role);
    }

    /*상품 삭제*/
    @Transactional
    public void deleteProduct(
            Long productId,
            Long loginMemberId,
            Role loginMemberRole
    ){
        Product product = productRepository.findActiveProductForUpdate(productId).orElseThrow(ProductNotFoundException::new);
        //SELLER ADMIN 검증
        validateProductOwnerOrAdmin(product, loginMemberId, loginMemberRole);
        //처리 중인 예약이 있는지 검증
        guardInventoryChange(product);

        product.delete();
    }


    /*재고 충돌 검사 메소드*/
    private void prepareUpdate(Product product, ProductUpdateRequest request) {
        //View에 주어지는 재고량과 실재고량이 다르면 Excetpion
        if (request.getExpectedStock() != null && request.getExpectedStock() != product.getStock()) {
            throw new BusinessException(ErrorCode.PRODUCT_CHANGE_CONFLICT);
        }
        // 진행 중이거나 반환되지 않고 있는 상품이 있다면 변경을 막는다
        if (request.getStock() != product.getStock() || request.getProductStatus() != product.getProductStatus()) {
            guardInventoryChange(product);
        }
    }

    /*처리 중인 예약이 있는지 확인하는 메소드*/
    //1. READY 결제가 존재한 경우
    //2. FAILED 결제의 예약 수량이 Redis에 반환되지 않은 경우
    //3. CANCELLED 결제의 완료 후 취소 수량이 Redis에 반영되지 않은 경우
    private void guardInventoryChange(Product product) {
        Long id = product.getProductId();
        if (!payments.findOtherPaymentsForStock(id, null, PaymentStatus.READY).isEmpty()
                || payments.findOtherPaymentsForStock(id, null, PaymentStatus.FAILED)
                        .stream().anyMatch(reservations::hasUnreleasedReservation)
                || payments.findOtherPaymentsForStock(id, null, PaymentStatus.CANCELLED)
                        .stream().anyMatch(reservations::hasPendingCancellation)) {
            throw new BusinessException(ErrorCode.PRODUCT_CHANGE_CONFLICT);
        }
        reservations.invalidateAvailableStock(id);
    }

    /*존재하는 상품 찾기*/
    public Product findActiveProduct(Long productId){
        return productRepository.findByProductIdAndIsDeletedFalse(productId)
                .orElseThrow(ProductNotFoundException::new);

    }

    /*SELLER, ADMIN 검증*/
    private void validateProductOwnerOrAdmin(
            Product product,
            Long loginMemberId,
            Role loginMemberRole
    ) { //ADMIN 일 시 return
        if(loginMemberRole == Role.ADMIN){
            return;
        }

        Long sellerId = product.getSeller().getMemberId();

        //상품sellerId와 인가받은 loginMemberId 비교
        if(!sellerId.equals(loginMemberId)){
            throw new ProductAccessDeniedException();
        }
    }
}
