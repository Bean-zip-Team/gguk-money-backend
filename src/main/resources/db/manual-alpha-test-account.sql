-- 알파 테스트 계정 (알파 DB 전용, 운영에는 적용하지 않는다)
--
-- 알파 어드민이 테스트 유저를 만들 때 로그인 ID 와 비밀번호 해시를 여기에 넣고, 같은 트랜잭션에서
-- auth_identity(TOSS, 'alpha-test:<login_id>') 연결 행을 만든다. 서버의 POST /api/auth/alpha-test/login 은
-- 이 표에 있는 ID 만 받는다.
--
-- 이 표는 유저와 직접 연결하지 않는다. 어드민의 가입 초기화가 연결 행의 키 뒤에 표기를 붙이면, 계정은
-- 그대로 남고 같은 ID 의 다음 로그인이 신규 가입이 된다.
--
-- password_hash 형식: pbkdf2_sha256$<반복 횟수>$<솔트 base64>$<해시 base64> (HMAC-SHA256, 32바이트)

CREATE TABLE IF NOT EXISTS alpha_test_account (
    id            bigserial    PRIMARY KEY,
    login_id      varchar(30)  NOT NULL,
    password_hash varchar(200) NOT NULL,
    created_at    timestamptz  NOT NULL,
    updated_at    timestamptz  NOT NULL,
    CONSTRAINT ux_alpha_test_account_login_id UNIQUE (login_id),
    CONSTRAINT ck_alpha_test_account_login_id CHECK (login_id ~ '^[a-z0-9][a-z0-9_-]{2,29}$')
);
