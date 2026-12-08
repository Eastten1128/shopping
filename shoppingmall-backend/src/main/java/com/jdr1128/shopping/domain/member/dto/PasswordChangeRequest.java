package com.jdr1128.shopping.domain.member.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;

@Getter
public class PasswordChangeRequest {

    @NotBlank
    private String currentPassword;
    @NotBlank
    /*영문자 8자리 이상, 특수문자 필수*/
    @Pattern(regexp = "(?=.*[A-Za-z])(?=.*[0-9])(?=.*[\\p{P}\\p{S}]).{8,}")
    private String newPassword;
}
