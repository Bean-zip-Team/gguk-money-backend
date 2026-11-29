package com.ggukmoney.beanzip.domain.auth.service;

import com.ggukmoney.beanzip.domain.auth.dto.request.AlphaTestLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.request.TossLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.response.AuthTokenResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 알파 전용 테스트 계정 로그인이다.
 *
 * <p>Toss 계정은 1인 1개라서, 초대처럼 두 사람이 필요한 흐름을 혼자 검증할 수 없다. 그래서 {@code test01} 같은 ID 를
 * Toss 사용자 키 자리에 넣고 실제 로그인과 같은 경로({@link AuthService#completeLogin})를 태운다. 처음 쓰는 ID 는 신규
 * 가입이고, 한 번 쓴 ID 는 기존 회원 로그인이다. 키 앞에 {@value #USER_KEY_PREFIX} 를 붙여서 숫자로 된 실제 Toss
 * 사용자 키와 겹치지 않게 한다.
 *
 * <p>alpha 프로필에서 설정이 켜져 있을 때만 빈이 생기므로 운영에는 이 경로가 없다. 테스트 계정은 Toss 에 없는
 * 사용자라서 출금·푸시·탈퇴처럼 Toss API 를 부르는 기능은 실패한다.
 */
@Service
@Profile("alpha")
@ConditionalOnProperty(name = AlphaTestLoginService.ENABLED_PROPERTY, havingValue = "true")
public class AlphaTestLoginService {

    public static final String ENABLED_PROPERTY = "app.auth.alpha-test-login.enabled";
    static final String USER_KEY_PREFIX = "alpha-test:";

    private final AuthService authService;
    private final byte[] password;

    public AlphaTestLoginService(
            AuthService authService,
            @Value("${app.auth.alpha-test-login.password:}") String password
    ) {
        if (!StringUtils.hasText(password)) {
            throw new IllegalStateException("app.auth.alpha-test-login.password 가 비어 있으면 테스트 로그인을 켤 수 없다.");
        }
        this.authService = authService;
        this.password = password.getBytes(StandardCharsets.UTF_8);
    }

    public AuthTokenResponse login(AlphaTestLoginRequest request) {
        if (!MessageDigest.isEqual(password, request.password().getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_ALPHA_TEST_LOGIN_FAILED");
        }
        TossLoginRequest login = new TossLoginRequest(
                null, null, request.onboardingAttemptId(), request.signupReferrer(), request.inviteCode(), request.visitKey());
        return authService.completeLogin(USER_KEY_PREFIX + request.loginId(), request.loginId(), null, List.of(), login);
    }
}
