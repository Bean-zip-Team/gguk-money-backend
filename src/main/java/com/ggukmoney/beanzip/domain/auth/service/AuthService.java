package com.ggukmoney.beanzip.domain.auth.service;

import com.ggukmoney.beanzip.domain.friend.dto.response.InviteSignupResponse;
import com.ggukmoney.beanzip.domain.friend.service.InviteService;
import com.ggukmoney.beanzip.domain.auth.client.TossAuthClient;
import com.ggukmoney.beanzip.domain.auth.dto.request.RefreshTokenRequest;
import com.ggukmoney.beanzip.domain.auth.dto.request.TossLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.request.TossUnlinkWebhookRequest;
import com.ggukmoney.beanzip.domain.auth.dto.response.AuthTokenResponse;
import com.ggukmoney.beanzip.domain.auth.dto.response.LogoutAllResponse;
import com.ggukmoney.beanzip.domain.auth.dto.response.LogoutResponse;
import com.ggukmoney.beanzip.domain.auth.dto.response.TossUnlinkWebhookResponse;
import com.ggukmoney.beanzip.global.logging.RequestLogContext;
import com.ggukmoney.beanzip.global.service.RedisService;
import com.ggukmoney.beanzip.global.util.TokenHash;
import com.ggukmoney.beanzip.domain.user.dto.request.UserWithdrawalRequest;
import com.ggukmoney.beanzip.domain.user.dto.response.UserWithdrawalResponse;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuthService {

    /** 로그인 뒤 초대 연결을 시도하는 횟수. 순간적인 실패(잠금 대기 초과, 연결 끊김)를 한 번 넘기는 정도다. */
    private static final int INVITE_LINK_ATTEMPTS = 2;

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private static final String TOKEN_TYPE = "Bearer";
    private static final String ACCESS_TYPE = "ACCESS";
    private static final String REFRESH_TYPE = "REFRESH";
    private static final String PREFIX = "ggukmoney:auth:";

    // 전체 로그아웃 표시는 그 전에 발급된 access 토큰이 모두 만료될 때까지 남아야 한다.
    // 유효 시간을 줄여 배포한 직후에도 이전 토큰(최대 기본값 15분)을 덮도록 기본값보다 짧게 잡지 않는다.
    private static final Duration ACCESS_REVOKE_MARGIN = Duration.ofMinutes(5);
    private static final Duration MIN_ACCESS_REVOKE_WINDOW = Duration.ofMinutes(15);
    private static final long REFRESH_CONFLICT_GRACE_MILLIS = 2_000L;

    private static final RedisScript<Long> ROTATE_REFRESH_SCRIPT =
            RedisScript.of(new ClassPathResource("scripts/auth-rotate-refresh.lua"), Long.class);
    private static final RedisScript<Long> REVOKE_ALL_USER_SESSIONS_SCRIPT =
            RedisScript.of(new ClassPathResource("scripts/auth-revoke-all-sessions.lua"), Long.class);

    private final JwtTokenProvider jwtTokenProvider;
    private final RedisService redisService;
    private final TossAuthClient tossAuthClient;
    private final AuthLoginTransactionService authLoginTransactionService;
    private final AuthWithdrawalTransactionService authWithdrawalTransactionService;
    private final InviteService inviteService;

    @Value("${app.auth.toss.webhook-secret:}")
    private String tossWebhookSecret;

    public record AuthSession(
            UUID sessionId,
            UUID userId,
            String devicePublicId,
            String currentRefreshJtiHash,
            String refreshTokenHash,
            String tokenFamilyIdHash,
            String previousRefreshJtiHash,
            Instant rotatedAt,
            Instant issuedAt,
            Instant expiresAt,
            String status
    ) {
    }

    public enum RefreshRotationResult {
        ROTATED,
        NOT_FOUND,
        CONFLICT,
        REUSED
    }

    public AuthTokenResponse loginWithToss(TossLoginRequest request) {
        TossAuthClient.TossToken tossToken = tossAuthClient.generateToken(
                requireText(request.authorizationCode(), "TOSS_AUTHORIZATION_CODE_REQUIRED"),
                request.referrer()
        );
        TossAuthClient.TossLoginMe loginMe = tossAuthClient.loginMe(requireText(tossToken.accessToken(), "TOSS_ACCESS_TOKEN_MISSING"));
        String userKey = requireText(loginMe.userKey(), "TOSS_USER_KEY_MISSING");
        return completeLogin(userKey, loginMe.nickname(), loginMe.profileImageUrl(), loginMe.agreedTerms(), request);
    }

    /**
     * Toss 가 확인해 준 사용자 키로 가입 또는 로그인하고, 초대를 연결한 뒤 토큰을 발급한다.
     *
     * <p>알파 테스트 로그인({@link AlphaTestLoginService})도 Toss 호출만 건너뛰고 이 경로를 그대로 탄다.
     * 그래야 신규 가입·온보딩 보상·초대 처리가 실제 로그인과 똑같이 검증된다.
     */
    AuthTokenResponse completeLogin(
            String userKey, String nickname, String profileImageUrl, List<String> agreedTerms, TossLoginRequest request
    ) {
        AuthLoginTransactionService.LoginTransactionResult result = authLoginTransactionService.loginWithTossUser(
                userKey,
                nickname,
                profileImageUrl,
                request.onboardingAttemptId(),
                agreedTerms,
                request.signupReferrer()
        );

        return issueSessionTokens(
                result.userId(), result.newUser(), result.onboardingRewardApplied(), linkInvite(result, request));
    }

    /**
     * 로그인에 딸려 온 초대 코드를 처리한다 (BEA-390).
     *
     * <p>가입과 로그인은 위 트랜잭션에서 이미 끝났다. 초대 처리는 그 뒤에 따로 돌리고, 실패해도 로그인을
     * 실패시키지 않는다. 초대 링크로 들어온 사람의 가입이 초대 처리의 오류 때문에 막히면 안 된다.
     *
     * <p>대신 실패하면 그 초대는 되살릴 길이 없다. 앱은 로그인이 성공하면 보관한 코드를 지우고, 다음
     * 로그인은 신규 가입이 아니기 때문이다. 그래서 한 번 더 시도하고(같은 요청을 다시 처리해도 한 번만
     * 지급한다), 그래도 실패하면 손으로 복구할 수 있게 코드와 visitKey 를 로그에 남긴다.
     */
    private InviteSignupResponse linkInvite(
            AuthLoginTransactionService.LoginTransactionResult result, TossLoginRequest request
    ) {
        if (!StringUtils.hasText(request.inviteCode())) {
            // 대부분의 로그인에는 초대 코드가 없다. 트랜잭션을 열지 않고 넘어간다.
            return null;
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return inviteService
                        .linkOnLogin(result.userId(), result.newUser(), request.inviteCode(), request.visitKey())
                        .orElse(null);
            } catch (RuntimeException exception) {
                if (attempt < INVITE_LINK_ATTEMPTS) {
                    log.warn("INVITE_LINK_RETRY userId={} cause={}", result.userId(), exception.toString());
                    continue;
                }
                log.error("INVITE_LINK_FAILED userId={} newUser={} inviteCode={} visitKey={}",
                        result.userId(), result.newUser(),
                        loggable(request.inviteCode()), loggable(request.visitKey()), exception);
                return null;
            }
        }
    }

    /** 두 값은 검증 없이 받는 요청 문자열이다. 코드나 UUID 의 모양일 때만 로그에 그대로 쓴다. */
    private static String loggable(String value) {
        if (value == null) {
            return null;
        }
        // 초대 코드는 앞뒤 공백이 있어도 받아들이므로 여기서도 잘라 낸 뒤에 본다.
        String trimmed = value.trim();
        return trimmed.matches("[A-Za-z0-9_-]{1,64}") ? trimmed : "(malformed)";
    }

    public AuthTokenResponse refresh(RefreshTokenRequest request) {
        String refreshToken = requireText(request.refreshToken(), "리프레시 토큰이 필요합니다.");
        JwtTokenProvider.JwtTokenClaims claims = parseRefreshToken(refreshToken);
        AuthSession session = findBySessionId(claims.sessionId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_SESSION_NOT_FOUND"));

        String oldJtiHash = TokenHash.sha256Base64Url(claims.jti());
        String oldTokenHash = TokenHash.sha256Base64Url(refreshToken);
        String newRefreshJti = UUID.randomUUID().toString();
        String newAccessJti = UUID.randomUUID().toString();
        String newRefreshToken = jwtTokenProvider.createRefreshToken(session.userId(), session.sessionId(), newRefreshJti);
        String newAccessToken = jwtTokenProvider.createAccessToken(session.userId(), session.sessionId(), newAccessJti);
        JwtTokenProvider.JwtTokenClaims newRefreshClaims = jwtTokenProvider.parseToken(newRefreshToken);
        JwtTokenProvider.JwtTokenClaims newAccessClaims = jwtTokenProvider.parseToken(newAccessToken);

        RefreshRotationResult result = rotateRefreshToken(
                session,
                oldJtiHash,
                oldTokenHash,
                TokenHash.sha256Base64Url(newRefreshJti),
                TokenHash.sha256Base64Url(newRefreshToken),
                Instant.now(),
                newRefreshClaims.expiresAt()
        );

        logRefreshOutcome(result, session, oldJtiHash, claims);

        if (result == RefreshRotationResult.ROTATED) {
            return new AuthTokenResponse(
                    session.userId(),
                    newAccessToken,
                    newRefreshToken,
                    TOKEN_TYPE,
                    newAccessClaims.expiresAt(),
                    newRefreshClaims.expiresAt(),
                    false
            );
        }

        if (result == RefreshRotationResult.REUSED) {
            deleteSession(session.sessionId());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_REFRESH_REUSED");
        }

        if (result == RefreshRotationResult.CONFLICT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "AUTH_REFRESH_CONFLICT");
        }

        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_SESSION_NOT_FOUND");
    }

    public LogoutResponse logoutCurrentSession(
            UUID currentUserId,
            UUID currentSessionId,
            String currentAccessJti,
            Instant currentAccessExpiresAt,
            String optionalRefreshToken
    ) {
        AuthSession currentSession = findBySessionId(currentSessionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_SESSION_NOT_FOUND"));

        if (!currentUserId.equals(currentSession.userId())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_SESSION_USER_MISMATCH");
        }

        validateOptionalLogoutRefreshToken(optionalRefreshToken, currentSession);

        if (StringUtils.hasText(currentAccessJti) && currentAccessExpiresAt != null) {
            addAccessDeny(currentAccessJti, currentAccessExpiresAt);
        }
        deleteSession(currentSessionId);
        return new LogoutResponse(true);
    }

    public LogoutAllResponse logoutAll(UUID userId, String accessJti, Instant accessExpiresAt) {
        long revokedSessionCount = revokeAllUserSessions(
                userId,
                accessJti,
                accessExpiresAt,
                Instant.now(),
                "LOGOUT_ALL"
        );
        return new LogoutAllResponse(true, revokedSessionCount);
    }

    public UserWithdrawalResponse withdrawCurrentUser(
            UUID userId,
            String accessJti,
            Instant accessExpiresAt,
            UserWithdrawalRequest request
    ) {
        AuthWithdrawalTransactionService.WithdrawalPreparation preparation =
                authWithdrawalTransactionService.prepare(userId);
        if (preparation.alreadyWithdrawn()) {
            revokeWithdrawalSessions(userId, accessJti, accessExpiresAt, "WITHDRAWAL", "IDEMPOTENT_RETRY");
            return new UserWithdrawalResponse(true);
        }

        TossAuthClient.TossToken tossToken = tossAuthClient.generateToken(
                requireText(request.authorizationCode(), "TOSS_AUTHORIZATION_CODE_REQUIRED"),
                request.referrer()
        );
        TossAuthClient.TossLoginMe loginMe = tossAuthClient.loginMe(requireText(tossToken.accessToken(), "TOSS_ACCESS_TOKEN_MISSING"));
        String userKey = requireText(loginMe.userKey(), "TOSS_USER_KEY_MISSING");
        if (!preparation.providerUserId().equals(userKey)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "TOSS_USER_MISMATCH");
        }

        tossAuthClient.removeByUserKey(tossToken.accessToken(), userKey);
        try {
            authWithdrawalTransactionService.complete(userId, "DIRECT_WITHDRAWAL");
        } catch (RuntimeException exception) {
            log.error("TOSS_WITHDRAWAL_LOCAL_COMMIT_FAILED userId={} tossUnlinkCompleted=true recovery=WEBHOOK_OR_RETRY",
                    userId, exception);
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "WITHDRAWAL_LOCAL_COMMIT_FAILED",
                    exception
            );
        }
        revokeWithdrawalSessions(userId, accessJti, accessExpiresAt, "WITHDRAWAL", "POST_COMMIT");
        return new UserWithdrawalResponse(true);
    }

    public TossUnlinkWebhookResponse handleTossUnlinkWebhook(String authorization, TossUnlinkWebhookRequest request) {
        validateWebhookSecret(authorization);
        String eventType = requireText(request.referrer(), "TOSS_WEBHOOK_EVENT_REQUIRED");
        if (!eventType.equals("UNLINK") && !eventType.equals("WITHDRAWAL_TERMS") && !eventType.equals("WITHDRAWAL_TOSS")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "TOSS_WEBHOOK_UNSUPPORTED_EVENT");
        }

        Optional<UUID> userId = authWithdrawalTransactionService.completeFromWebhook(
                requireText(request.userKey(), "TOSS_USER_KEY_MISSING"),
                eventType
        );
        if (userId.isPresent()) {
            revokeWithdrawalSessions(userId.get(), null, null, "TOSS_UNLINK_WEBHOOK", "WEBHOOK_POST_COMMIT");
            log.info("TOSS_UNLINK_WEBHOOK_PROCESSED eventType={} identityFound=true action=USER_WITHDRAWN userId={}",
                    eventType, userId.get());
        } else {
            log.info("TOSS_UNLINK_WEBHOOK_PROCESSED eventType={} identityFound=false action=IDENTITY_NOT_FOUND userId=-", eventType);
        }

        return new TossUnlinkWebhookResponse(true, eventType);
    }

    private void revokeWithdrawalSessions(
            UUID userId,
            String accessJti,
            Instant accessExpiresAt,
            String reason,
            String recoveryPhase
    ) {
        try {
            revokeAllUserSessions(userId, accessJti, accessExpiresAt, Instant.now(), reason);
        } catch (RuntimeException exception) {
            log.error("TOSS_WITHDRAWAL_SESSION_REVOKE_FAILED userId={} localState=WITHDRAWN recoveryPhase={} recovery=IDEMPOTENT_RETRY",
                    userId, recoveryPhase, exception);
            throw exception;
        }
    }

    private AuthTokenResponse issueSessionTokens(
            UUID userId, boolean newUser, boolean onboardingRewardApplied, InviteSignupResponse invite
    ) {
        UUID sessionId = UUID.randomUUID();
        String refreshJti = UUID.randomUUID().toString();
        String accessJti = UUID.randomUUID().toString();
        String accessToken = jwtTokenProvider.createAccessToken(userId, sessionId, accessJti);
        String refreshToken = jwtTokenProvider.createRefreshToken(userId, sessionId, refreshJti);
        JwtTokenProvider.JwtTokenClaims accessClaims = jwtTokenProvider.parseToken(accessToken);
        JwtTokenProvider.JwtTokenClaims refreshClaims = jwtTokenProvider.parseToken(refreshToken);
        AuthSession session = new AuthSession(
                sessionId,
                userId,
                "-",
                TokenHash.sha256Base64Url(refreshJti),
                TokenHash.sha256Base64Url(refreshToken),
                TokenHash.sha256Base64Url("family-" + sessionId),
                null,
                null,
                Instant.now(),
                refreshClaims.expiresAt(),
                "ACTIVE"
        );
        save(session);
        RequestLogContext.putAuthenticatedPrincipal(userId, sessionId);
        log.info(
                "AUTH_LOGIN newUser={} userId={} sessionId={} refreshExpiresAt={} requestId={}",
                newUser,
                userId,
                sessionId,
                refreshClaims.expiresAt(),
                RequestLogContext.currentRequestIdOrDefault()
        );
        return new AuthTokenResponse(
                userId,
                accessToken,
                refreshToken,
                TOKEN_TYPE,
                accessClaims.expiresAt(),
                refreshClaims.expiresAt(),
                newUser,
                onboardingRewardApplied,
                invite
        );
    }

    private void validateWebhookSecret(String authorizationHeader) {
        String configuredSecret = requireText(tossWebhookSecret, "TOSS_WEBHOOK_SECRET_REQUIRED");
        String incomingSecret = decodeBasicSecret(authorizationHeader);
        if (!MessageDigest.isEqual(
                configuredSecret.getBytes(StandardCharsets.UTF_8),
                incomingSecret.getBytes(StandardCharsets.UTF_8)
        )) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "TOSS_WEBHOOK_UNAUTHORIZED");
        }
    }

    private String decodeBasicSecret(String authorizationHeader) {
        String normalized = requireText(authorizationHeader, "TOSS_WEBHOOK_UNAUTHORIZED");
        if (!normalized.regionMatches(true, 0, "Basic ", 0, 6)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "TOSS_WEBHOOK_UNAUTHORIZED");
        }
        try {
            return new String(Base64.getDecoder().decode(normalized.substring(6).trim()), StandardCharsets.UTF_8).trim();
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "TOSS_WEBHOOK_UNAUTHORIZED", exception);
        }
    }

    /**
     * 갱신 결과를 한 줄로 남긴다. 로그아웃이 왜 일어났는지는 결과 코드만으로는 알 수 없고,
     * 제시된 토큰이 몇 세대 전 것인지와 교체 후 경과 시간을 함께 봐야 구분된다.
     */
    private void logRefreshOutcome(
            RefreshRotationResult result,
            AuthSession session,
            String presentedJtiHash,
            JwtTokenProvider.JwtTokenClaims claims
    ) {
        Instant rotatedAt = session.rotatedAt();

        log.info(
                "AUTH_REFRESH result={} presented={} userId={} sessionId={} elapsedSinceRotationMs={} refreshExpiresAt={} requestId={}",
                result,
                classifyPresentedRefreshToken(session, presentedJtiHash),
                session.userId(),
                session.sessionId(),
                rotatedAt == null ? "-" : Duration.between(rotatedAt, Instant.now()).toMillis(),
                claims.expiresAt(),
                RequestLogContext.currentRequestIdOrDefault()
        );
    }

    /**
     * 제시된 리프레시 토큰이 현재 토큰인지, 직전 토큰인지, 그보다 오래된 토큰인지 구분한다.
     * PREVIOUS 와 OLDER 는 앱이 새로 발급한 토큰을 받지 못했거나 저장하지 못했다는 신호다.
     */
    private String classifyPresentedRefreshToken(AuthSession session, String presentedJtiHash) {
        if (presentedJtiHash.equals(session.currentRefreshJtiHash())) {
            return "CURRENT";
        }
        if (presentedJtiHash.equals(session.previousRefreshJtiHash())) {
            return "PREVIOUS";
        }
        return "OLDER";
    }

    private JwtTokenProvider.JwtTokenClaims parseRefreshToken(String refreshToken) {
        JwtTokenProvider.JwtTokenClaims claims = jwtTokenProvider.parseToken(refreshToken);
        // 만료·재사용으로 실패하는 요청도 접근 로그에 주체가 남아야 어떤 사용자의 로그인이 풀렸는지 추적할 수 있다.
        RequestLogContext.putAuthenticatedPrincipal(claims.userId(), claims.sessionId());
        if (!REFRESH_TYPE.equals(claims.type())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_REFRESH_REQUIRED");
        }
        if (!StringUtils.hasText(claims.jti())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_INVALID_TOKEN");
        }
        if (claims.isExpiredAt(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_REFRESH_EXPIRED");
        }
        return claims;
    }

    private void validateOptionalLogoutRefreshToken(String optionalRefreshToken, AuthSession currentSession) {
        if (!StringUtils.hasText(optionalRefreshToken)) {
            return;
        }

        JwtTokenProvider.JwtTokenClaims refreshClaims = parseRefreshToken(optionalRefreshToken);
        boolean sameUser = currentSession.userId().equals(refreshClaims.userId());
        boolean sameSession = currentSession.sessionId().equals(refreshClaims.sessionId());
        boolean sameCurrentJti = currentSession.currentRefreshJtiHash()
                .equals(TokenHash.sha256Base64Url(refreshClaims.jti()));
        boolean sameRefreshToken = currentSession.refreshTokenHash()
                .equals(TokenHash.sha256Base64Url(optionalRefreshToken));

        if (!sameUser || !sameSession || !sameCurrentJti || !sameRefreshToken) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_LOGOUT_SESSION_MISMATCH");
        }
    }

    public JwtTokenProvider.JwtTokenClaims parseAccessToken(String accessToken) {
        JwtTokenProvider.JwtTokenClaims claims = jwtTokenProvider.parseToken(accessToken);
        if (!ACCESS_TYPE.equals(claims.type())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_ACCESS_REQUIRED");
        }
        if (claims.isExpiredAt(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_ACCESS_EXPIRED");
        }
        return claims;
    }

    private String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
        return value.trim();
    }

    public void save(AuthSession session) {
        String refreshKey = refreshKey(session.sessionId());
        redisService.putAllHash(refreshKey, Map.of(
                "userId", session.userId().toString(),
                "devicePublicId", session.devicePublicId(),
                "currentRefreshJtiHash", session.currentRefreshJtiHash(),
                "refreshTokenHash", session.refreshTokenHash(),
                "tokenFamilyIdHash", session.tokenFamilyIdHash(),
                "previousRefreshJtiHash", valueOrEmpty(session.previousRefreshJtiHash()),
                "rotatedAt", valueOrEmpty(session.rotatedAt()),
                "issuedAt", session.issuedAt().toString(),
                "expiresAt", session.expiresAt().toString(),
                "status", session.status()
        ));
        redisService.expire(refreshKey, Duration.between(Instant.now(), session.expiresAt()));
        redisService.addToSortedSet(userSessionsKey(session.userId()), session.sessionId().toString(), session.expiresAt().toEpochMilli());
    }

    public Optional<AuthSession> findBySessionId(UUID sessionId) {
        Map<String, String> entries = redisService.getAllHash(refreshKey(sessionId));
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new AuthSession(
                sessionId,
                UUID.fromString(required(entries, "userId")),
                required(entries, "devicePublicId"),
                required(entries, "currentRefreshJtiHash"),
                required(entries, "refreshTokenHash"),
                required(entries, "tokenFamilyIdHash"),
                blankToNull(required(entries, "previousRefreshJtiHash")),
                parseNullableInstant(required(entries, "rotatedAt")),
                Instant.parse(required(entries, "issuedAt")),
                Instant.parse(required(entries, "expiresAt")),
                required(entries, "status")
        ));
    }

    public RefreshRotationResult rotateRefreshToken(
            AuthSession session,
            String expectedCurrentRefreshJtiHash,
            String expectedRefreshTokenHash,
            String newCurrentRefreshJtiHash,
            String newRefreshTokenHash,
            Instant rotatedAt,
            Instant expiresAt
    ) {
        Long result = redisService.executeScript(
                ROTATE_REFRESH_SCRIPT,
                List.of(refreshKey(session.sessionId()), userSessionsKey(session.userId())),
                expectedCurrentRefreshJtiHash,
                expectedRefreshTokenHash,
                newCurrentRefreshJtiHash,
                newRefreshTokenHash,
                rotatedAt.toString(),
                expiresAt.toString(),
                String.valueOf(expiresAt.toEpochMilli()),
                session.sessionId().toString(),
                String.valueOf(rotatedAt.toEpochMilli()),
                String.valueOf(REFRESH_CONFLICT_GRACE_MILLIS)
        );

        if (result == null || result == 0L) {
            return RefreshRotationResult.NOT_FOUND;
        }
        if (result == 1L) {
            return RefreshRotationResult.ROTATED;
        }
        if (result == 3L) {
            return RefreshRotationResult.REUSED;
        }
        return RefreshRotationResult.CONFLICT;
    }

    public void deleteSession(UUID sessionId) {
        findBySessionId(sessionId).ifPresent(session -> {
            redisService.delete(refreshKey(sessionId));
            redisService.removeFromSortedSet(userSessionsKey(session.userId()), sessionId.toString());
        });
    }

    private Duration accessRevokeTtl() {
        Duration accessTtl = jwtTokenProvider.accessTokenTtl();
        Duration window = accessTtl.compareTo(MIN_ACCESS_REVOKE_WINDOW) > 0 ? accessTtl : MIN_ACCESS_REVOKE_WINDOW;
        return window.plus(ACCESS_REVOKE_MARGIN);
    }

    public void addAccessDeny(String jti, Instant expiresAt) {
        String key = PREFIX + "deny:access:" + jti;
        redisService.set(key, "1", Duration.between(Instant.now(), expiresAt));
    }

    public boolean isAccessDenied(String jti) {
        return redisService.exists(PREFIX + "deny:access:" + jti);
    }

    public long revokeAllUserSessions(
            UUID userId,
            String accessJti,
            Instant accessExpiresAt,
            Instant revokedAt,
            String reason
    ) {
        try {
            String userSessionsKey = userSessionsKey(userId);
            long revokedAtMillis = revokedAt.toEpochMilli();
            Long revokedCount = redisService.executeScript(
                    REVOKE_ALL_USER_SESSIONS_SCRIPT,
                    List.of(userSessionsKey, revokeUserKey(userId)),
                    String.valueOf(revokedAtMillis),
                    revokeMarker(revokedAtMillis, reason),
                    String.valueOf(accessRevokeTtl().toMillis()),
                    StringUtils.hasText(accessJti) ? accessJti : "",
                    accessExpiresAt == null ? "" : String.valueOf(accessExpiresAt.toEpochMilli())
            );
            if (revokedCount == null) {
                throw new IllegalStateException("Redis logout-all script returned null");
            }
            return revokedCount;
        } catch (RuntimeException exception) {
            log.error("Failed to revoke all Redis auth sessions for userId={}", userId, exception);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_REDIS_UNAVAILABLE", exception);
        }
    }

    public Optional<Long> findUserRevokedAtMillis(UUID userId) {
        return redisService.get(revokeUserKey(userId)).map(this::parseRevokedAtMillis);
    }

    public static String refreshKey(UUID sessionId) {
        return PREFIX + "refresh:" + sessionId;
    }

    public static String userSessionsKey(UUID userId) {
        return PREFIX + "user-sessions:" + userId;
    }

    private static String revokeUserKey(UUID userId) {
        return PREFIX + "revoke:user:" + userId;
    }

    private static String revokeMarker(long revokedAtMillis, String reason) {
        return "{\"revokedAtMillis\":" + revokedAtMillis + ",\"reason\":\"" + reason + "\"}";
    }

    private long parseRevokedAtMillis(String value) {
        if (!value.startsWith("{")) {
            return Long.parseLong(value);
        }

        String fieldName = "\"revokedAtMillis\":";
        int fieldStart = value.indexOf(fieldName);
        if (fieldStart < 0) {
            throw new IllegalArgumentException("revokedAtMillis is missing");
        }
        int numberStart = fieldStart + fieldName.length();
        int numberEnd = value.indexOf(',', numberStart);
        if (numberEnd < 0) {
            numberEnd = value.indexOf('}', numberStart);
        }
        if (numberEnd < 0) {
            throw new IllegalArgumentException("revokedAtMillis is malformed");
        }
        return Long.parseLong(value.substring(numberStart, numberEnd));
    }

    private static String required(Map<String, String> entries, String key) {
        String value = entries.get(key);
        return value == null ? "" : value;
    }

    private static String valueOrEmpty(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Instant parseNullableInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
