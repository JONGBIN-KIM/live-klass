CREATE TABLE course (
    id BIGINT NOT NULL AUTO_INCREMENT,
    creator_id BIGINT NOT NULL,
    title VARCHAR(100) NOT NULL,
    description VARCHAR(2000) NOT NULL,
    price_amount DECIMAL(19, 2) NOT NULL,
    currency_code CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capacity INT NOT NULL,
    occupied_count INT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    starts_at DATETIME(6) NOT NULL,
    ends_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT chk_course_creator CHECK (creator_id > 0),
    CONSTRAINT chk_course_price CHECK (price_amount >= 0.00 AND price_amount <= 1000000000.00),
    CONSTRAINT chk_course_currency CHECK (currency_code REGEXP '^[A-Z]{3}$'),
    CONSTRAINT chk_course_capacity CHECK (capacity BETWEEN 1 AND 100000),
    CONSTRAINT chk_course_occupied CHECK (occupied_count BETWEEN 0 AND capacity),
    CONSTRAINT chk_course_status CHECK (status IN ('DRAFT', 'OPEN', 'CLOSED')),
    CONSTRAINT chk_course_period CHECK (starts_at < ends_at),
    INDEX idx_course_public_list (status, created_at DESC, id DESC),
    INDEX idx_course_creator_list (creator_id, status, created_at DESC, id DESC)
) ENGINE=InnoDB;

CREATE TABLE enrollment (
    id BIGINT NOT NULL AUTO_INCREMENT,
    course_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cancellation_reason VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    hold_expires_at DATETIME(6) NULL,
    confirmed_at DATETIME(6) NULL,
    cancelled_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT fk_enrollment_course FOREIGN KEY (course_id) REFERENCES course (id),
    CONSTRAINT uq_enrollment_course_user UNIQUE (course_id, user_id),
    CONSTRAINT chk_enrollment_user CHECK (user_id > 0),
    CONSTRAINT chk_enrollment_status CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELLED')),
    CONSTRAINT chk_enrollment_reason CHECK (
        cancellation_reason IS NULL OR cancellation_reason IN ('USER_REQUEST', 'PAYMENT_TIMEOUT')
    ),
    CONSTRAINT chk_enrollment_state_shape CHECK (
        (
            status = 'PENDING'
            AND hold_expires_at IS NOT NULL
            AND confirmed_at IS NULL
            AND cancelled_at IS NULL
            AND cancellation_reason IS NULL
        )
        OR (
            status = 'CONFIRMED'
            AND confirmed_at IS NOT NULL
            AND cancelled_at IS NULL
            AND cancellation_reason IS NULL
        )
        OR (
            status = 'CANCELLED'
            AND cancelled_at IS NOT NULL
            AND cancellation_reason IS NOT NULL
            AND (
                cancellation_reason = 'USER_REQUEST'
                OR (
                    cancellation_reason = 'PAYMENT_TIMEOUT'
                    AND confirmed_at IS NULL
                    AND hold_expires_at IS NOT NULL
                )
            )
        )
    ),
    INDEX idx_enrollment_user_list (user_id, created_at DESC, id DESC),
    INDEX idx_enrollment_expiration (status, hold_expires_at, id),
    INDEX idx_enrollment_course_expiration (course_id, status, hold_expires_at, id)
) ENGINE=InnoDB;

CREATE TABLE course_creation_request (
    id BIGINT NOT NULL AUTO_INCREMENT,
    creator_id BIGINT NOT NULL,
    idempotency_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    course_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_course_creation_key UNIQUE (creator_id, idempotency_key),
    CONSTRAINT uq_course_creation_course UNIQUE (course_id),
    CONSTRAINT fk_course_creation_course FOREIGN KEY (course_id) REFERENCES course (id),
    CONSTRAINT chk_course_creation_creator CHECK (creator_id > 0),
    CONSTRAINT chk_course_creation_key CHECK (CHAR_LENGTH(idempotency_key) BETWEEN 8 AND 64),
    CONSTRAINT chk_course_creation_hash CHECK (request_hash REGEXP '^[0-9a-f]{64}$')
) ENGINE=InnoDB;

CREATE TABLE expiration_job_checkpoint (
    job_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cursor_hold_expires_at DATETIME(6) NULL,
    cursor_enrollment_id BIGINT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (job_name),
    CONSTRAINT chk_expiration_cursor_shape CHECK (
        (cursor_hold_expires_at IS NULL AND cursor_enrollment_id IS NULL)
        OR (cursor_hold_expires_at IS NOT NULL AND cursor_enrollment_id IS NOT NULL)
    )
) ENGINE=InnoDB;

INSERT INTO expiration_job_checkpoint (
    job_name,
    cursor_hold_expires_at,
    cursor_enrollment_id,
    updated_at
) VALUES (
    'pending-expiration',
    NULL,
    NULL,
    UTC_TIMESTAMP(6)
);
