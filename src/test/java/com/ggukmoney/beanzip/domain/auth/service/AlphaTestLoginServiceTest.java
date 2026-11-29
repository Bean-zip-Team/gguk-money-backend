package com.ggukmoney.beanzip.domain.auth.service;

import com.ggukmoney.beanzip.domain.auth.controller.AlphaTestLoginController;
import com.ggukmoney.beanzip.domain.auth.dto.request.AlphaTestLoginRequest;
import com.ggukmoney.beanzip.domain.auth.dto.request.TossLoginRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class AlphaTestLoginServiceTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean(AuthService.class, () -> mock(AuthService.class))
            .withUserConfiguration(AlphaTestLoginService.class, AlphaTestLoginController.class);

    @Test
    void productionProfileDoesNotRegisterTestLoginEvenWhenEnabled() {
        contextRunner
                .withPropertyValues("app.auth.alpha-test-login.enabled=true", "app.auth.alpha-test-login.password=pw")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(AlphaTestLoginService.class);
                    assertThat(context).doesNotHaveBean(AlphaTestLoginController.class);
                });
    }

    @Test
    void alphaProfileRegistersTestLoginOnlyWhenEnabled() {
        contextRunner
                .withPropertyValues("spring.profiles.active=alpha", "app.auth.alpha-test-login.password=pw")
                .run(context -> assertThat(context).doesNotHaveBean(AlphaTestLoginController.class));
        contextRunner
                .withPropertyValues("spring.profiles.active=alpha", "app.auth.alpha-test-login.enabled=true",
                        "app.auth.alpha-test-login.password=pw")
                .run(context -> {
                    assertThat(context).hasSingleBean(AlphaTestLoginService.class);
                    assertThat(context).hasSingleBean(AlphaTestLoginController.class);
                });
    }

    @Test
    void enabledWithoutPasswordFailsAtStartup() {
        contextRunner
                .withPropertyValues("spring.profiles.active=alpha", "app.auth.alpha-test-login.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void wrongPasswordIsRejectedBeforeAnyLogin() {
        AuthService authService = mock(AuthService.class);
        AlphaTestLoginService service = new AlphaTestLoginService(authService, "pw");

        assertThatThrownBy(() -> service.login(new AlphaTestLoginRequest("test01", "wrong", null, null, null, null)))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception -> {
                    assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(exception.getReason()).isEqualTo("AUTH_ALPHA_TEST_LOGIN_FAILED");
                });
        verifyNoInteractions(authService);
    }

    @Test
    void loginTakesTheTossLoginPathWithAPrefixedKeyAndKeepsInviteFields() {
        AuthService authService = mock(AuthService.class);
        AlphaTestLoginService service = new AlphaTestLoginService(authService, "pw");
        UUID attemptId = UUID.randomUUID();

        service.login(new AlphaTestLoginRequest("test02", "pw", attemptId, "search", "K7P2QX9A", "visit-1"));

        verify(authService).completeLogin("alpha-test:test02", "test02", null, List.of(),
                new TossLoginRequest(null, null, attemptId, "search", "K7P2QX9A", "visit-1"));
    }
}
