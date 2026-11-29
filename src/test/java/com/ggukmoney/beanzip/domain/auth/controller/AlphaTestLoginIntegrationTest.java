package com.ggukmoney.beanzip.domain.auth.controller;

import com.ggukmoney.beanzip.support.FullStackIntegrationTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 알파 어드민이 만든 계정으로 로그인하는 흐름을 실제 DB 로 확인한다. 어드민이 하는 일(계정 행 + 연결 행, 가입 초기화의
 * 키 표기)은 SQL 로 흉내 낸다.
 */
@ActiveProfiles("alpha")
@TestPropertySource(properties = "app.auth.alpha-test-login.enabled=true")
class AlphaTestLoginIntegrationTest extends FullStackIntegrationTestSupport {

    /** Node crypto.pbkdf2Sync('비번-pw1', 'alpha-test-salt!', 1000, 32, 'sha256') */
    private static final String HASH =
            "pbkdf2_sha256$1000$YWxwaGEtdGVzdC1zYWx0IQ==$S+W3UoX79nhm/xWIdYMde02A4cy6Euus8ykUb0meV7A=";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void createAccountTable() throws Exception {
        try (Connection connection = jdbcTemplate.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/manual-alpha-test-account.sql"));
        }
        jdbcTemplate.update("DELETE FROM alpha_test_account");
    }

    @Test
    void loginIdNotIssuedByTheAdminIsRejected() throws Exception {
        login("test01", "비번-pw1")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_ALPHA_TEST_LOGIN_FAILED"));
    }

    @Test
    void wrongPasswordIsRejected() throws Exception {
        issueAccount("test02");
        login("test02", "비번-pw2")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_ALPHA_TEST_LOGIN_FAILED"));
    }

    @Test
    void adminCreatedUserLogsInKeepingItsNicknameAndResetMakesTheNextLoginASignup() throws Exception {
        issueAccount("hanna-a");
        UUID adminUser = signUpThroughTossPath("hanna-a");
        jdbcTemplate.update("UPDATE app_user SET nickname = '한나테스트', nickname_normalized = '한나테스트' WHERE id = ?", adminUser);

        // 대문자로 입력해도 같은 계정이다.
        UUID loggedIn = userIdOf(login("HANNA-A", "비번-pw1").andExpect(status().isOk()));
        assertThat(loggedIn).isEqualTo(adminUser);
        assertThat(jdbcTemplate.queryForObject("SELECT nickname FROM app_user WHERE id = ?", String.class, adminUser))
                .isEqualTo("한나테스트");

        // 어드민 가입 초기화와 같은 표기
        jdbcTemplate.update(
                "UPDATE auth_identity SET provider_user_id = provider_user_id || ':qa-archived:1' WHERE user_id = ?", adminUser);

        UUID afterReset = userIdOf(login("hanna-a", "비번-pw1").andExpect(status().isOk()));
        assertThat(afterReset).isNotEqualTo(adminUser);
        assertThat(jdbcTemplate.queryForObject("SELECT nickname FROM app_user WHERE id = ?", String.class, afterReset))
                .isEqualTo("hanna-a");
    }

    private void issueAccount(String loginId) {
        jdbcTemplate.update(
                "INSERT INTO alpha_test_account (login_id, password_hash, created_at, updated_at) VALUES (?, ?, now(), now())",
                loginId, HASH);
    }

    /** 어드민이 만든 유저 대신, 연결 행이 없는 계정의 첫 로그인(신규 가입)으로 유저와 연결 행을 만든다. */
    private UUID signUpThroughTossPath(String loginId) throws Exception {
        return userIdOf(login(loginId, "비번-pw1").andExpect(status().isOk()));
    }

    private ResultActions login(String loginId, String password) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("loginId", loginId, "password", password));
        return mockMvc.perform(post("/api/auth/alpha-test/login").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private UUID userIdOf(ResultActions result) throws Exception {
        JsonNode json = objectMapper.readTree(result.andReturn().getResponse().getContentAsString());
        return UUID.fromString(json.path("data").path("userId").asText());
    }
}
