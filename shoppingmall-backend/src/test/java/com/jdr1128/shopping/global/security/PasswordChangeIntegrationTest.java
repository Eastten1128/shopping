package com.jdr1128.shopping.global.security;

import com.jayway.jsonpath.JsonPath;
import com.jdr1128.shopping.domain.member.entity.Member;
import com.jdr1128.shopping.domain.member.entity.Role;
import com.jdr1128.shopping.domain.member.repository.MemberRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:password-change;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop", "jwt.secret=test-only-api-contract-secret-key-long-enough-123456789",
        "jwt.expiration-milliseconds=1800000"
})
@AutoConfigureMockMvc
class PasswordChangeIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired MemberRepository members;
    @Autowired PasswordEncoder encoder;

    @Test
    @DisplayName("본인 비밀번호를 확인하고 변경하면 이전 갱신 토큰은 폐기된다")
    void changesPasswordAndReplacesCookie() throws Exception {
        members.save(new Member("account", encoder.encode("previous"), "account@example.com", Role.USER));
        MvcResult login = mvc.perform(post("/api/members/login").contentType(APPLICATION_JSON)
                .content("{\"loginId\":\"account\",\"password\":\"previous\"}"))
                .andExpect(status().isOk()).andReturn();
        String auth = "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        String path = "/api/members/me/password";
        mvc.perform(post(path + "/verify").header("Authorization", auth).contentType(APPLICATION_JSON)
                .content("{\"currentPassword\":\"wrong\"}")).andExpect(content().string("false"));
        mvc.perform(post(path + "/verify").header("Authorization", auth).contentType(APPLICATION_JSON)
                .content("{\"currentPassword\":\"previous\"}")).andExpect(content().string("true"));
        mvc.perform(patch(path).header("Authorization", auth).contentType(APPLICATION_JSON)
                .content("{\"currentPassword\":\"previous\",\"newPassword\":\"missingDigits!\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(patch(path).header("Authorization", auth).contentType(APPLICATION_JSON)
                .content("{\"currentPassword\":\"wrong\",\"newPassword\":\"Changed1!\"}"))
                .andExpect(status().isConflict());
        MvcResult changed = mvc.perform(patch(path).header("Authorization", auth).contentType(APPLICATION_JSON)
                .content("{\"currentPassword\":\"previous\",\"newPassword\":\"Changed1!\"}"))
                .andExpect(status().isNoContent()).andReturn();
        String hash = members.findByLoginId("account").orElseThrow().getPassword();
        assertThat(encoder.matches("Changed1!", hash)).isTrue();
        assertThat(encoder.matches("previous", hash)).isFalse();
        mvc.perform(post("/api/members/refresh").cookie(cookie(login))).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/members/refresh").cookie(cookie(changed))).andExpect(status().isOk());
    }

    private Cookie cookie(MvcResult result) {
        return result.getResponse().getCookie("refreshToken");
    }
}
