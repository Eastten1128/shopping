package com.jdr1128.shopping.domain.member.controller;

import com.jdr1128.shopping.domain.member.dto.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.AssertTrue;
import java.nio.charset.StandardCharsets;
import com.jdr1128.shopping.domain.member.service.MemberService;
import com.jdr1128.shopping.global.security.CustomUserDetails;
import com.jdr1128.shopping.global.security.RefreshTokenCookieProvider;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;

@RestController
@RequestMapping("/api/members")
public class MemberController {

    private final MemberService memberService;
    private final RefreshTokenCookieProvider refreshTokenCookieProvider;

    public MemberController(MemberService memberService, RefreshTokenCookieProvider refreshTokenCookieProvider) {
        this.memberService = memberService;
        this.refreshTokenCookieProvider = refreshTokenCookieProvider;
    }

    /*회원가입*/
    @PostMapping("/signup")
    public ResponseEntity<MemberResponse> signup(
            @Valid @RequestBody MemberSignupRequest request
    ){
        MemberResponse response = memberService.signup(request);

        return ResponseEntity
                .created(URI.create("/api/members/" + response.getMemberId()))
                .body(response);
    }

    /*로그인 - 토큰을 생성해야 하므로 POST*/
    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest request
    ){
        LoginResult loginResult = memberService.login(request);

        ResponseCookie refreshTokenCookie =
                refreshTokenCookieProvider.createRefreshTokenCookie(
                        loginResult.getRefreshToken()
                );

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.toString())
                .body(loginResult.getLoginResponse());

    }

    /*refresh token 발급*/
    @PostMapping("/refresh")
    public ResponseEntity<LoginResponse> refresh(
            @CookieValue(name = "refreshToken", required = false) String refreshToken
    ) {
        //Refresh 시행
        LoginResult loginResult = memberService.refresh(refreshToken);

        ResponseCookie refreshTokenCookie =
                refreshTokenCookieProvider.createRefreshTokenCookie(
                        loginResult.getRefreshToken()
                );

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.toString())
                .body(loginResult.getLoginResponse());
    }

    /*비밀번호 변경*/
    public record PasswordChange(String currentPassword,
                                 String newPassword) {
        @AssertTrue(message = "새 비밀번호는 UTF-8 기준 72바이트 이하여야 합니다.")
        /**/
        public boolean isPasswordLengthSupported() {
            return newPassword == null || newPassword.getBytes(StandardCharsets.UTF_8).length <= 72;
        }
    }

    /*비밀번호 검증*/
    @PostMapping("/me/password/verify")
    public boolean verifyPassword(@AuthenticationPrincipal CustomUserDetails user,
                                  @Valid @RequestBody PasswordVerificationRequest request) {
        return memberService.matchesPassword(user.getMember(), request.getCurrentPassword());
    }

    @PatchMapping("/me/password")
    public ResponseEntity<Void> changePassword(@AuthenticationPrincipal CustomUserDetails user,
                                               @Valid @RequestBody PasswordChange request) {
        String token = memberService.changePassword(user.getMember(), request.currentPassword(), request.newPassword());
        if (token == null) {
            return ResponseEntity.status(409).build();
        }
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE,
                refreshTokenCookieProvider.createRefreshTokenCookie(token).toString()).build();
    }

    /*본인 검증*/
    @GetMapping("/me")
    public ResponseEntity<MemberResponse> getMyInfo(
            @AuthenticationPrincipal CustomUserDetails userDetails
    ){
        MemberResponse response = MemberResponse.from(userDetails.getMember());

        return ResponseEntity.ok(response);
    }

    /*로그아웃*/
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @CookieValue(name = "refreshToken", required = false) String refreshToken
    ) {
        memberService.logout(refreshToken);

        ResponseCookie expiredRefreshTokenCookie =
                refreshTokenCookieProvider.createExpiredRefreshTokenCookie(refreshToken);

        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, expiredRefreshTokenCookie.toString())
                .build();
    }


}
