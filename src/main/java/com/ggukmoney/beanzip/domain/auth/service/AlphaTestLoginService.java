package com.ggukmoney.beanzip.domain.auth.service;

import com.ggukmoney.beanzip.domain.auth.dto.request.AlphaTestLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.request.TossLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.response.AuthTokenResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * 알파 전용 테스트 계정 로그인이다.
 *
 * <p>Toss 계정은 1인 1개라서, 초대처럼 두 사람이 필요한 흐름을 혼자 검증할 수 없다. 알파 어드민이 테스트 유저를 만들 때
 * {@code alpha_test_account} 에 로그인 ID 와 비밀번호 해시를 넣고 {@code auth_identity(TOSS, 'alpha-test:<ID>')} 연결
 * 행을 만든다. 여기서는 그 계정을 확인한 뒤 Toss 호출만 건너뛰고 실제 로그인과 같은 경로({@link AuthService#completeLogin})를
 * 태운다. 어드민에 없는 ID 는 거절한다.
 *
 * <p>어드민의 가입 초기화가 연결 행의 키 뒤에 표기를 붙이면 연결만 끊기고 계정은 남는다. 그래서 같은 ID 의 다음 로그인은
 * 신규 가입이 된다(초대 성공·온보딩 보상 재검증용).
 *
 * <p>alpha 프로필에서 설정이 켜져 있을 때만 빈이 생기므로 운영에는 이 경로가 없다. {@code alpha_test_account} 는 알파 DB
 * 에만 있어서 JPA 엔티티로 두지 않는다(운영의 스키마 검증에 걸리지 않게). 테스트 계정은 Toss 에 없는 사용자라서 출금·푸시·
 * 탈퇴처럼 Toss API 를 부르는 기능은 실패한다.
 */
@Service
@Profile("alpha")
@ConditionalOnProperty(name = AlphaTestLoginService.ENABLED_PROPERTY, havingValue = "true")
@RequiredArgsConstructor
public class AlphaTestLoginService {

    public static final String ENABLED_PROPERTY = "app.auth.alpha-test-login.enabled";
    static final String USER_KEY_PREFIX = "alpha-test:";

    /**
     * 계정의 비밀번호 해시와 로그인에 쓸 닉네임을 읽는다. 연결된 유저가 있으면 그 닉네임을 그대로 넘겨서 로그인이
     * 어드민에서 정한 닉네임을 덮지 않게 한다. 연결이 없거나(초기화 뒤 신규 가입) 탈퇴 상태면 로그인 ID 를 닉네임으로 쓴다.
     */
    private static final String ACCOUNT_SQL = """
            SELECT a.password_hash,
                   COALESCE(CASE WHEN u.status <> 'WITHDRAWN' THEN u.nickname END, a.login_id) AS nickname
            FROM alpha_test_account a
            LEFT JOIN auth_identity ai ON ai.provider = 'TOSS' AND ai.provider_user_id = 'alpha-test:' || a.login_id
            LEFT JOIN app_user u ON u.id = ai.user_id
            WHERE a.login_id = ?
            """;

    private final AuthService authService;
    private final JdbcTemplate jdbcTemplate;

    public AuthTokenResponse login(AlphaTestLoginRequest request) {
        String loginId = request.loginId().trim().toLowerCase(Locale.ROOT);
        List<Account> accounts = jdbcTemplate.query(
                ACCOUNT_SQL, (rs, rowNum) -> new Account(rs.getString(1), rs.getString(2)), loginId);
        if (accounts.isEmpty() || !matches(request.password(), accounts.getFirst().passwordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_ALPHA_TEST_LOGIN_FAILED");
        }
        TossLoginRequest login = new TossLoginRequest(
                null, null, request.onboardingAttemptId(), request.signupReferrer(), request.inviteCode(), request.visitKey());
        return authService.completeLogin(USER_KEY_PREFIX + loginId, accounts.getFirst().nickname(), null, List.of(), login);
    }

    /** 어드민(Node {@code crypto.pbkdf2})이 만든 {@code pbkdf2_sha256$반복$솔트$해시} 와 비교한다. 형식이 틀리면 불일치다. */
    static boolean matches(String password, String encoded) {
        String[] parts = encoded.split("\\$");
        if (parts.length != 4 || !"pbkdf2_sha256".equals(parts[0])) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, expected.length * 8);
            byte[] actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException | GeneralSecurityException exception) {
            return false;
        }
    }

    private record Account(String passwordHash, String nickname) {
    }
}
