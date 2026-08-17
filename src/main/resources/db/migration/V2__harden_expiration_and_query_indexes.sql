ALTER TABLE course
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

ALTER TABLE enrollment
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

ALTER TABLE course_creation_request
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

ALTER TABLE expiration_job_checkpoint
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE expiration_work_claim (
    enrollment_id BIGINT NOT NULL,
    course_id BIGINT NOT NULL,
    hold_expires_at DATETIME(6) NOT NULL,
    claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    lease_until DATETIME(6) NOT NULL,
    next_attempt_at DATETIME(6) NOT NULL,
    attempt_count INT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (enrollment_id),
    CONSTRAINT fk_expiration_claim_enrollment
        FOREIGN KEY (enrollment_id) REFERENCES enrollment (id),
    CONSTRAINT fk_expiration_claim_course
        FOREIGN KEY (course_id) REFERENCES course (id),
    CONSTRAINT chk_expiration_claim_attempt CHECK (attempt_count BETWEEN 1 AND 1000000),
    CONSTRAINT chk_expiration_claim_lease CHECK (created_at <= lease_until),
    INDEX idx_expiration_claim_retry (next_attempt_at, lease_until, enrollment_id),
    INDEX idx_expiration_claim_token (claim_token, enrollment_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE INDEX idx_enrollment_expiration_cover
    ON enrollment (status, hold_expires_at, id, course_id);

CREATE INDEX idx_enrollment_user_status_list
    ON enrollment (user_id, status, created_at DESC, id DESC);

CREATE INDEX idx_course_creator_all
    ON course (creator_id, created_at DESC, id DESC);
