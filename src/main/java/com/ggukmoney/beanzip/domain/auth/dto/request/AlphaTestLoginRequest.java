package com.ggukmoney.beanzip.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.UUID;

@Schema(description = "알파 테스트 계정 로그인 요청이에요. `loginId`와 `password` 외에는 Toss 로그인 요청과 같아요.")
public record AlphaTestLoginRequest(
        @Schema(description = "알파 어드민에서 테스트 유저를 만들 때 정한 로그인 ID예요. 대소문자를 구분하지 않아요.", example = "test01")
        @NotBlank(message = "loginId가 필요합니다.")
        @Size(max = 30, message = "loginId는 30자 이하여야 합니다.")
        String loginId,

        @Schema(description = "알파 어드민에서 테스트 유저를 만들 때 정한 비밀번호예요.", example = "password")
        @NotBlank(message = "password가 필요합니다.")
        @Size(max = 72, message = "password는 72자 이하여야 합니다.")
        String password,

        @Schema(description = "온보딩 보상 시도 ID예요. 온보딩 보상을 받을 때만 보내요.", example = "11111111-1111-1111-1111-111111111111")
        UUID onboardingAttemptId,

        @Schema(description = "미니앱이 열릴 때 토스가 넘겨 준 유입 경로(referrer 파라미터)예요. 가입할 때 한 번만 저장해요. 없으면 보내지 않아도 돼요.", example = "search")
        @Size(max = 100, message = "signupReferrer는 100자 이하여야 합니다.")
        String signupReferrer,

        @Schema(description = "앱이 보관하고 있는 초대 코드예요. Toss 로그인과 똑같이 처리해요.", example = "K7P2QX9A")
        String inviteCode,

        @Schema(description = "초대 링크 방문 기록에 보낸 것과 같은 `visitKey`예요.", example = "3f6c2a9e-8d1b-4c7e-9a52-1b0d6e4f7a21")
        String visitKey
) {
}
