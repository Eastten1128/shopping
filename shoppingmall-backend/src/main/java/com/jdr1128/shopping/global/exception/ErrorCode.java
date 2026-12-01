package com.jdr1128.shopping.global.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

@Getter
public enum ErrorCode {

    //Common
    INVALID_INPUT_VALUE(HttpStatus.BAD_REQUEST, "입력 값이 올바르지 않습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 HTTP 메서드입니다."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 내부 오류가 발생했습니다."),

    // Auth / Security
    LOGIN_FAILED(HttpStatus.UNAUTHORIZED, "로그인 ID 또는 비밀번호가 올바르지 않습니다."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "인증이 필요합니다."),
    ACCESS_DENIED(HttpStatus.FORBIDDEN, "접근 권한이 없습니다."),

    // AUth / Refresh Token
    REFRESH_TOKEN_NOT_FOUND(HttpStatus.UNAUTHORIZED, "Refresh Token을 찾을 수 없습니다."),
    INVALID_REFRESH_TOKEN(HttpStatus.UNAUTHORIZED, "유효하지 않은 토큰입니다."),
    REVOKED_REFRESH_TOKEN(HttpStatus.UNAUTHORIZED, "이미 폐기된 Refresh token입니다."),

    //Member
    MEMBER_NOT_FOUND(HttpStatus.NOT_FOUND, "회원을 찾을 수 없습니다."),
    DUPLICATE_LOGIN_ID(HttpStatus.CONFLICT, "이미 사용 중인 로그인 ID입니다."),
    DUPLICATE_EMAIL(HttpStatus.CONFLICT, "이미 사용 중인 로그인 ID입니다."),

    //Category
    CATEGORY_NOT_FOUND(HttpStatus.NOT_FOUND, "카테고리를 찾을 수 없습니다."),
    DUPLICATE_CATEGORY_NAME(HttpStatus.CONFLICT, "이미 존재하는 카테고리명입니다."),

    //Product
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "상품을 찾을 수 없습니다."),
    PRODUCT_ACCESS_DENIED(HttpStatus.FORBIDDEN, "해당 상품을 수정하거나 삭제한 권한이 없습니다."),
    PRODUCT_NOT_AVAILABLE(HttpStatus.CONFLICT, "장바구니에 담을 수 없는 상품입니다."),

    // Cart
    CART_ITEM_NOT_FOUND(HttpStatus.NOT_FOUND, "장바구니 상품을 찾을 수 없습니다."),

    // Order
    EMPTY_CART(HttpStatus.CONFLICT, "장바구니가 비어 있어 주문을 생성할 수 없습니다."),
    ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "주문을 찾을 수 없습니다."),
    ORDER_ACCESS_DENIED(HttpStatus.FORBIDDEN, "해당 주문에 접근할 권한이 없습니다."),
    PRICE_CHANGED(HttpStatus.CONFLICT, "상품 가격이 변경되어 주문을 생성할 수 없습니다."),
    STOCK_RECONCILIATION_REQUIRED(HttpStatus.SERVICE_UNAVAILABLE, "진행 중인 재고 예약을 확인하고 있습니다. 잠시 후 다시 시도해주세요."),
    PAYMENT_EXPIRED(HttpStatus.CONFLICT, "결제 예약 시간이 지났습니다. 새 주문으로 다시 시도해주세요."),
    PRODUCT_CHANGE_CONFLICT(HttpStatus.CONFLICT, "상품 재고가 변경되었거나 결제가 진행 중입니다. 상품을 다시 조회한 후 시도해주세요."),
    OUT_OF_STOCK(HttpStatus.CONFLICT, "상품 재고가 부족하여 주문을 생성할 수 없습니다."),

    // Payment
    ALREADY_PAID(HttpStatus.CONFLICT, "이미 결제가 처리된 주문입니다."),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "결제 정보를 찾을 수 없습니다."),
    PAYMENT_CANCEL_NOT_ALLOWED(HttpStatus.CONFLICT, "취소할 수 없는 결제입니다."),
    PAYMENT_FAILED(HttpStatus.BAD_REQUEST, "결제에 실패했습니다.");


    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message){
        this.status = status;
        this.message = message;
    }


}
