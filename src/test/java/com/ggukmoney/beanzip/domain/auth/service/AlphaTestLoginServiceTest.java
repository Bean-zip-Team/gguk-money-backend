package com.ggukmoney.beanzip.domain.auth.service;

import com.ggukmoney.beanzip.domain.auth.controller.AlphaTestLoginController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AlphaTestLoginServiceTest {

    /** 어드민과 같은 방식(Node crypto.pbkdf2Sync('비번-pw1', 'alpha-test-salt!', 1000, 32, 'sha256'))으로 만든 값이다. */
    private static final String NODE_HASH =
            "pbkdf2_sha256$1000$YWxwaGEtdGVzdC1zYWx0IQ==$S+W3UoX79nhm/xWIdYMde02A4cy6Euus8ykUb0meV7A=";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean(AuthService.class, () -> mock(AuthService.class))
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withUserConfiguration(AlphaTestLoginService.class, AlphaTestLoginController.class);

    @Test
    void productionProfileDoesNotRegisterTestLoginEvenWhenEnabled() {
        contextRunner
                .withPropertyValues("app.auth.alpha-test-login.enabled=true")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(AlphaTestLoginService.class);
                    assertThat(context).doesNotHaveBean(AlphaTestLoginController.class);
                });
    }

    @Test
    void alphaProfileRegistersTestLoginOnlyWhenEnabled() {
        contextRunner
                .withPropertyValues("spring.profiles.active=alpha")
                .run(context -> assertThat(context).doesNotHaveBean(AlphaTestLoginController.class));
        contextRunner
                .withPropertyValues("spring.profiles.active=alpha", "app.auth.alpha-test-login.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(AlphaTestLoginService.class);
                    assertThat(context).hasSingleBean(AlphaTestLoginController.class);
                });
    }

    @Test
    void verifiesTheHashTheAdminMakesWithNode() {
        assertThat(AlphaTestLoginService.matches("비번-pw1", NODE_HASH)).isTrue();
        assertThat(AlphaTestLoginService.matches("비번-pw2", NODE_HASH)).isFalse();
    }

    @Test
    void malformedHashNeverMatches() {
        assertThat(AlphaTestLoginService.matches("x", "plain-text")).isFalse();
        assertThat(AlphaTestLoginService.matches("x", "pbkdf2_sha256$abc$AA==$AA==")).isFalse();
        assertThat(AlphaTestLoginService.matches("x", "bcrypt$1000$AA==$AA==")).isFalse();
    }
}
