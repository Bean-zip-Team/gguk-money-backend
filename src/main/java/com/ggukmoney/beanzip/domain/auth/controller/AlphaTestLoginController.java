package com.ggukmoney.beanzip.domain.auth.controller;

import com.ggukmoney.beanzip.domain.auth.dto.request.AlphaTestLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.response.AuthTokenResponse;
import com.ggukmoney.beanzip.domain.auth.service.AlphaTestLoginService;
import com.ggukmoney.beanzip.global.common.ApiErrorResponse;
import com.ggukmoney.beanzip.global.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("alpha")
@ConditionalOnProperty(name = AlphaTestLoginService.ENABLED_PROPERTY, havingValue = "true")
@RequiredArgsConstructor
@RequestMapping("/api/auth/alpha-test")
@Tag(
        name = "알파 테스트 로그인",
        description = "Toss 계정 없이 테스트 계정으로 로그인하는 알파 전용 API예요. "
                + "`alpha` 프로필에서 `app.auth.alpha-test-login.enabled` 설정이 true일 때만 켜지고, 운영에는 없어요."
)
public class AlphaTestLoginController {

    private final AlphaTestLoginService alphaTestLoginService;

    @Operation(
            summary = "테스트 계정 로그인",
            description = "알파 어드민에서 테스트 유저를 만들 때 정한 로그인 ID와 비밀번호로 로그인해요. "
                    + "어드민에서 만들지 않은 ID는 거절해요. "
                    + "Toss 호출만 건너뛰고 가입·온보딩 보상·초대 처리·토큰 발급은 Toss 로그인과 같은 경로를 타고, 응답 형식도 같아요. "
                    + "어드민에서 가입 초기화를 한 계정은 다음 로그인 때 새로 가입해요. "
                    + "테스트 계정은 Toss에 없는 사용자라서 출금·푸시·탈퇴는 실패해요."
    )
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "로그인에 성공했어요."),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "요청 값이 올바르지 않아요. `loginId`나 `password` 필드가 비어 있으면 이 응답을 받아요.", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "어드민에서 만들지 않은 ID이거나 비밀번호가 틀렸어요. `AUTH_ALPHA_TEST_LOGIN_FAILED` 코드를 돌려줘요.", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthTokenResponse>> login(@Valid @RequestBody AlphaTestLoginRequest request) {
        return ResponseEntity.ok(ApiResponse.success(alphaTestLoginService.login(request)));
    }
}
