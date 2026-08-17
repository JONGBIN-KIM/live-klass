CREATE INDEX idx_enrollment_course_list
    ON enrollment (course_id, created_at DESC, id DESC);

CREATE INDEX idx_enrollment_course_status_list
    ON enrollment (course_id, status, created_at DESC, id DESC);
