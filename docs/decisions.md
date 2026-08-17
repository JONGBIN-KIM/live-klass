# 설계 결정

> 상세 내용과 변경 이력을 위한 참고 문서다. 현재 결정과 검증의 기준 문서는 [01 요구사항](01_요구사항확인.md)~[04 TC](04_TC_검증.md)이며 내용이 다르면 01~04를 따른다.

구현 중 핵심 정책이 바뀌면 코드만 수정하지 않고 이 문서와 관련 테스트를 함께 갱신한다.

## D-01. PENDING부터 좌석을 점유한다

**상태:** 채택

신청 성공은 좌석 확보를 의미한다. 확정 시점까지 좌석을 점유하지 않으면 여러 사용자가 결제 단계에 진입한 후 일부가 탈락할 수 있다.

`PENDING`과 `CONFIRMED`를 유효한 신청으로 계산한다.

## D-02. MySQL을 좌석 정합성의 최종 판단 기준으로 사용한다

**상태:** 채택

좌석 counter와 Enrollment를 하나의 MySQL transaction에서 변경한다. Redis counter나 분산 락을 추가하면 RDB와의 이중 쓰기 실패를 별도로 해결해야 하므로 P0에서는 사용하지 않는다.

DB connection을 확보하지 못하거나 transaction 시작에 실패하면 신규 신청을 성공으로 간주하지 않고 503 `INVENTORY_UNAVAILABLE`를 반환한다. lock 획득 실패는 별도 503 `CONCURRENCY_RETRY_REQUIRED`로 처리한다. commit 결과를 알 수 없는 상황과 실제 DB failover 전체는 로컬 예외 처리 테스트의 검증 범위에 포함하지 않는다.

로컬에서는 Docker Compose의 MySQL을 사용한다. 배포 환경의 우선 확장 대상은 같은 JDBC·transaction 계약을 유지하는 AWS RDS MySQL 계열이다. 접속 URL, 계정, pool 크기와 TLS 설정은 코드가 아니라 외부 설정으로 주입한다.

## D-03. Course row를 직렬화 지점으로 사용한다

**상태:** 채택

한 강의의 상태와 정원을 바꾸는 명령은 해당 Course row를 `SELECT ... FOR UPDATE`로 잠근다.

공통 잠금 순서:

```text
Course -> Enrollment
```

P1 waitlist를 구현하면 마지막에 WaitlistEntry를 추가한다.

```text
Course -> Enrollment -> WaitlistEntry
```

한 transaction에서는 하나의 Course만 변경하며 외부 네트워크 호출을 실행하지 않는다.

## D-04. 정확한 counter를 transaction 안에서 유지한다

**상태:** 채택

Course에 `occupiedCount`를 저장한다.

- PENDING 생성: 1 증가
- PENDING → CONFIRMED: 변화 없음
- PENDING/CONFIRMED → CANCELLED: 정확히 한 번 감소

Enrollment 변경과 counter 변경 중 하나라도 실패하면 transaction 전체를 rollback한다. 별도의 불변식 검증 SQL로 저장된 counter와 실제 유효한 row 수가 일치하는지 확인한다.

매 상세 조회마다 전체 Enrollment를 COUNT하지 않는 대신, 쓰기 경로에서 counter 정합성을 유지하고 검증해야 하는 부담을 감수한다.

## D-05. DB UTC 시각을 상태 판정에 사용한다

**상태:** 채택

각 상태는 해당 판정을 보호하는 row lock을 얻은 뒤 MySQL `UTC_TIMESTAMP(6)`을 조회해 판단한다. enroll은 Course lock 아래에서 함께 정리할 만료 후보를 고르는 시각과 기존 신청 확인 뒤 최종 신규 신청을 판단하는 시각을 분리할 수 있다. confirm/cancel/expiration은 Course→Enrollment lock을 얻은 뒤 최신 DB 시각으로 판단한다.

애플리케이션 인스턴스 간 clock 차이와 lock 대기 전후의 시간 판정 불일치를 줄이기 위한 결정이다. connection session timezone도 UTC로 고정하고 애플리케이션 시작 시점과 통합 테스트에서 확인한다.

## D-06. PENDING 좌석 점유 시간은 10분이다

**상태:** 채택한 과제용 가정

무기한 PENDING의 좌석 영구 점유를 막는다.

- `holdExpiresAt = 잠금 획득 후 DB 현재 시각 + 10분`
- `now < holdExpiresAt`이면 유효
- `now >= holdExpiresAt`이면 만료
- 만료 상태는 새 enum 대신 `CANCELLED(PAYMENT_TIMEOUT)`

enroll 재요청, confirm, cancel과 스케줄러의 만료 처리도 deadline을 검사한다. 스케줄러만으로 정합성을 보장하지 않는다.

만료된 PENDING의 confirm은 만료와 좌석 반환을 commit한 뒤 422를 반환한다. cancel은 클라이언트가 요청한 CANCELLED 상태가 달성됐으므로 200을 반환하지만, 취소 사유를 사용자 요청으로 왜곡하지 않고 `PAYMENT_TIMEOUT`으로 기록한다.

## D-07. CLOSED는 신규 신청만 막는다

**상태:** 채택

CLOSED는 모집 마감이지 기존 신청의 소급 취소가 아니다.

- CLOSED 뒤 신규 Enrollment 생성은 거부한다.
- CLOSED 전에 생성된 PENDING은 원래 좌석 점유 만료 시각 전까지 confirm할 수 있다.
- CLOSE와 enroll은 같은 Course lock에서 commit 순서대로 결과가 정해진다.

## D-08. 수강 기간과 모집 상태를 분리한다

**상태:** 채택

`startsAt`과 `endsAt`은 수강 제공 기간이다. 별도 모집 기간이 없으므로 신규 신청 가능 여부는 Course의 OPEN 상태만으로 결정한다.

OPEN이면 수강 시작 후에도 신청할 수 있다는 결과를 의도적인 과제 해석으로 README에 명시한다. 별도 판매 기간은 요구가 생기기 전까지 추가하지 않는다.

## D-09. 한 사용자는 한 강의에 한 번만 신청한다

**상태:** 채택한 과제용 가정

`UNIQUE(course_id, user_id)`를 사용한다. CANCELLED는 terminal이며 취소 또는 만료 뒤 재신청을 지원하지 않는다.

이는 원문에 없는 재신청 정책을 임의로 확장하지 않고 중복 신청을 단순하게 막기 위한 결정이다. 재신청이 필요해지면 기존 row를 되살리지 않고 EnrollmentAttempt와 active uniqueness를 별도로 설계한다.

## D-10. 리소스별 식별자로 재요청을 멱등 처리한다

**상태:** 채택

신청은 `(courseId, userId)`, confirm/cancel은 리소스의 현재 상태를 기준으로 중복 요청을 처리한다. 기존 리소스 식별자가 없는 Class 생성은 필수 `Idempotency-Key`와 정규화한 요청 hash를 별도 `course_creation_request` row에 저장한다.

Class 생성 guard와 Course 저장은 하나의 transaction으로 처리한다. 같은 사용자·key·hash로 재요청하면 기존 Course와 200을, 같은 key에 다른 hash를 사용하면 409를 반환한다. 이 record를 Course field에 섞지 않아 domain model이 전송 복구용 메타데이터를 소유하지 않게 한다.

DB commit 후 HTTP 응답이 유실되어도 같은 신청을 다시 호출하면 기존 리소스를 찾을 수 있다.

- 유효한 PENDING 또는 CONFIRMED 신청 재호출은 기존 리소스와 200
- deadline에 도달한 PENDING 신청 재호출은 transaction에서 만료를 정규화하고 422
- CANCELLED/PAYMENT_TIMEOUT 뒤 신청 또는 confirm은 422 `HOLD_EXPIRED`
- CANCELLED/USER_REQUEST 뒤 신청은 409 `RE_ENROLLMENT_NOT_SUPPORTED`, confirm은 409 `INVALID_STATE`
- 이미 CANCELLED인 cancel과 이미 CONFIRMED인 confirm은 현재 리소스와 200

## D-11. CONFIRMED 취소는 확정 뒤 7일 미만으로 제한한다

**상태:** 채택

Course→Enrollment 잠금 뒤 조회한 DB UTC 시각이 `confirmedAt + 7 days`보다 이를 때만 취소한다. 정확히 경계시각이면 409 `CANCELLATION_WINDOW_CLOSED`로 거부하고 좌석과 Enrollment를 변경하지 않는다. PENDING은 기존 hold 만료 규칙으로 판단하며 이미 취소된 요청은 멱등하게 현재 상태를 반환한다.

실제 PG와 환불은 구현하지 않으므로 취소는 로컬 상태 변경으로만 처리한다.

## D-12. 상세 요구에 없는 수정·삭제 API를 추가하지 않는다

**상태:** 채택

과제 유형에 CRUD라는 표현이 있어도 상세 필수 기능에는 생성, 목록, 상세, 상태 전이만 명시되어 있다. 가격·정원·기간 변경이 기존 신청에 미치는 정책 없이 일반 수정 API를 추가하지 않는다.

## D-13. Spring Security 경계 안에서 X-User-Id 인증을 단순화한다

**상태:** 채택

과제가 허용한 데모 방식으로 양의 64-bit `X-User-Id`를 사용한다. 이 어댑터는 `local`과 `test` 프로필에서만 활성화하며 기본 프로필에서는 보호 API 요청을 거부한다.

- Spring Security filter가 헤더를 검증하고 인증 principal을 만든다.
- OPEN/CLOSED Class 목록과 상세 GET은 헤더 없이 호출할 수 있다. DRAFT 목록·상세는 생성자에게만 보이며 타인에게는 404다.
- Class 생성·open·close와 모든 Enrollment endpoint는 인증이 필요하다.
- 보호 API의 헤더 누락은 401 `AUTHENTICATION_REQUIRED`, 형식·범위 오류는 401 `INVALID_AUTHENTICATION`이다.
- 인증된 사용자의 권한 부족만 403으로 처리한다.
- controller와 application service는 원본 헤더를 직접 사용하지 않고 현재 사용자 추상화를 사용한다.
- Spring Security는 공개 경로와 인증이 필요한 경로를 구분한다. Course 소유권·Enrollment 본인 범위·DRAFT 가시성 같은 리소스 권한은 애플리케이션 use case에서 다시 판단한다.
- Course 생성자는 헤더로 인증한 사용자다.
- open/close는 Course 생성자만 가능하다.
- 신청 조회·confirm·cancel은 헤더로 인증한 사용자 자신의 리소스만 가능하다.
- 다른 사용자의 Enrollment는 404로 숨긴다.

이는 운영용 인증 수단이 아니다. 운영 환경에서는 인증 어댑터를 JWT/OIDC 검증으로 교체하고 애플리케이션의 사용자·소유권 정책은 유지한다. 리소스 소유권은 URL이나 클라이언트 입력을 신뢰하지 않고 transaction 안에서 다시 검사한다.

## D-14. 선택 기능은 P0 검증 뒤에만 구현한다

**상태:** 채택

필수 API와 MySQL 동시성 검증 뒤 7일 취소 제한과 creator 수강생 목록을 추가했다. creator 목록은 상태 필터와 cursor pagination을 제공한다. 품절 뒤 자동 승급하는 waitlist는 비즈니스 요구와 다른 기능이므로 구현하지 않는다.

실제 PG, 메시지 브로커와 멀티테넌시는 이번 구현 계약에 포함하지 않는다. 이후 사용자 요구로 추가된 가상 대기실은 품절 waitlist가 아니라 상품 상세 진입 제어로 범위를 좁혀 D-26~D-28의 별도 계약으로 구현한다.

## D-15. 로컬과 클라우드는 같은 실행 산출물에 환경별 설정을 사용한다

**상태:** 채택

로컬 전용 코드와 클라우드 전용 비즈니스 코드를 나누지 않는다. 같은 실행 가능한 JAR 또는 컨테이너 이미지를 사용하고 다음 값만 환경별로 외부화한다.

- datasource URL, username, password와 TLS
- connection pool과 lock/query timeout
- PENDING hold와 scheduler batch 설정
- 로그 수준과 관리 endpoint 노출 범위
- 향후 cache 또는 message provider 설정

로컬 기본값은 로컬 개발 편의를 위한 테스트 설정으로만 사용하고 운영 계정 정보와 비밀값을 저장소에 저장하지 않는다. 배포 환경에서는 AWS Secrets Manager나 Parameter Store 같은 외부 비밀값 저장소를 사용할 수 있지만 이번 과제에서 실제 AWS 리소스를 만들지는 않는다.

Spring 프로필은 객체 연결과 운영 설정의 차이에만 사용하고 도메인 규칙을 프로필별로 다르게 만들지 않는다.

## D-16. 애플리케이션 인스턴스가 정합성 상태를 갖지 않도록 한다

**상태:** 채택

좌석, 신청 상태와 만료 시각은 DB에 저장한다. 정합성을 다음 항목에 의존하지 않는다.

- 프로세스 메모리의 counter
- 단일 인스턴스의 timer
- sticky session
- 로컬 캐시의 값

따라서 여러 인스턴스가 실행되어도 같은 DB transaction과 lock 규칙으로 동작한다. 수평 확장은 서로 다른 Course와 읽기 처리량에는 도움이 된다. 다만 한 인기 Course의 쓰기 요청은 해당 Course row에서 직렬화되므로 인스턴스 수만 늘린다고 처리량이 계속 증가하지는 않는다.

## D-17. 캐시는 조회 최적화에만 사용하고 좌석 판정에는 사용하지 않는다

**상태:** 채택

측정된 병목과 안전한 적용 대상이 없으므로 Course 목록 응답에는 캐시를 넣지 않는다. 대기실의 Redis는 조회 캐시가 아니라 입장 순서를 원자적으로 관리하는 저장소이며 별도의 기능 어댑터 뒤에 둔다. 좌석 변경과 Course 조회 서비스는 Redis client API에 의존하지 않는다.

예상 교체 경로:

| 환경 | 구현 후보 |
| --- | --- |
| 단일 인스턴스 로컬 | Caffeine 또는 단순 no-op cache |
| 다중 인스턴스 배포 | Redis 기반 `CacheManager` |

구현체를 바꿔도 호출부를 유지할 수는 있지만, 로컬 캐시와 공유 Redis의 일관성·직렬화·장애 특성이 같지는 않다. 전환할 때는 TTL, 키 이름 규칙, eviction, 동시 재조회 폭증, 장애 시 대체 경로와 다중 인스턴스의 캐시 무효화를 별도로 검증한다.

다음 데이터와 판단은 cache를 사용하지 않는다.

- 남은 좌석과 신청 가능 여부
- `occupiedCount` 변경
- Enrollment 최신 상태
- confirm, cancel, timeout의 상태 전이
- 리소스 소유권 판정

캐시 대상 조회의 원본은 DB다. 변경 요청은 캐시 값과 무관하게 DB에서 실행한다. 캐시 장애 시 Course 목록 조회는 DB로 전환할 수 있지만 오래된 캐시 값으로 좌석 변경을 성공시키지 않는다.

## D-18. 같은 MySQL 계열 배포와 DB 제품 교체를 구분한다

**상태:** 채택

과제 허용 범위와 동시성 검증 재현성을 위해 개발·테스트 DB는 MySQL 8.4로 통일한다. 채용 환경의 MariaDB 경험과 가까운 선택지이지만 MySQL과 MariaDB를 동일 제품이라고 가정하지 않는다.

- 로컬 MySQL → RDS MySQL: 환경 설정과 운영 검증 중심의 전환
- MySQL → RDS MariaDB: Flyway SQL, dialect, driver, index와 lock test 재검증 필요
- MySQL → PostgreSQL: migration SQL, native query, 격리 수준과 lock 의미까지 이식 필요

JPA가 entity mapping의 차이를 줄여주더라도 DB 변경은 접속 URL 하나를 바꾸는 것으로 끝나지 않는다. 저장소 통합 테스트와 동시성 테스트 모음으로 이식 가능성을 검증한다.

## D-19. 스케줄 실행과 만료 처리 로직을 분리한다

**상태:** 채택

로컬 스케줄러는 만료 후보를 찾아 항목별 애플리케이션 transaction을 호출한다. 만료 규칙 자체는 스케줄러 callback에 넣지 않는다.

초기 운영 기본값은 10분의 좌석 점유 시간, 5초 fixed delay, batch 200건이다. 인덱스를 이용한 조회 비용과 만료 좌석 회수 지연을 함께 관찰하기 위한 시작값이며 외부 설정으로 조정한다.

claim transaction은 `pending-expiration` checkpoint row를 먼저 잠근다. PK 내림차순으로 제한된 수의 정리 작업을 수행한 뒤, 저장된 `RETRY/FRESH` 순서가 가리키는 후보부터 처리한다.

재시도 후보는 `ready_at=GREATEST(nextAttemptAt,leaseUntil)` generated index의 처리 가능 범위에서 claim row만 `FOR UPDATE SKIP LOCKED`로 회수한다. attempt는 schema 상한에서 더 증가하지 않도록 한다. 신규 후보는 별도 checkpoint의 `(holdExpiresAt,id)` keyset cursor로 제한된 크기의 page를 읽는다. Course와 Enrollment를 차례로 `FOR SHARE SKIP LOCKED`로 재검사한 뒤 `expiration_work_claim`에 일반 `INSERT`를 실행한다.

첫 번째 후보 유형이 batch를 채우지 못하면 다른 유형으로 남은 수를 채운다. 다음 주기에는 우선순위를 바꾸므로 batch 크기가 1이어도 한 유형이 계속 처리되지 않는 상황을 막는다. `DuplicateKeyException`만 경쟁에서 진 것으로 처리하며 Connector/J의 affected-row 설정에 따라 결과가 달라질 수 있는 no-op upsert 방식은 사용하지 않는다. 처리에 성공하면 token이 일치할 때만 완료 처리한다. 실패하면 1초부터 최대 1분까지 제한된 지수 backoff를 적용하고, 처리 전에 중단된 작업은 lease가 만료된 뒤 attempt를 증가시켜 회수한다.

후보별 처리기는 Course를 먼저 잠그고 그다음 Enrollment를 잠근 뒤 DB UTC 시각과 최신 상태를 다시 확인한다. 후보 조회 단계에서 Enrollment를 먼저 잠그거나 긴 batch transaction을 유지하지 않는다.

한 인스턴스에서는 fixed delay와 단일 스케줄러 thread로 실행 중첩을 막고 batch를 순차 처리한다. 여러 인스턴스의 짧은 claim transaction은 checkpoint에서 직렬화된다. commit 뒤에는 각 인스턴스가 서로 다른 batch를 나눠 병렬로 처리한다.

claim table의 `FOR UPDATE SKIP LOCKED`는 갱신이나 완료 처리로 잠긴 대기 row를 건너뛴다. 처리기가 Course를 먼저 잠그고 최신 상태를 다시 확인하므로 claim과 실제 처리 사이에 상태가 바뀌거나 작업이 중복 실행되어도 상태 변경 효과는 한 번만 발생한다. 만료 지연, 처리 건수, 실패 건수와 batch 포화가 연속으로 발생하는 횟수를 관측해 확장 여부를 결정한다.

향후 전용 worker, SQS/Lambda 또는 다른 실행 방식으로 바꾸더라도 동일한 멱등 만료 처리 로직을 호출할 수 있다. 다만 P0에는 queue를 추가하지 않는다. 메시징으로 전환할 때는 최소 한 번 전달, visibility timeout, 반복 실패 메시지와 재처리를 별도로 설계한다.

## D-20. 저장소에는 검증 가능한 최소 배포 구성만 포함한다

**상태:** 채택

제출 산출물이 로컬 JVM 밖에서도 같은 방식으로 실행되는지는 검증하되, 실제 운영 검증을 거치지 않은 클라우드 리소스는 포함하지 않는다.

- multi-stage [Dockerfile](../Dockerfile)은 Gradle Wrapper로 실행 가능한 산출물을 만들고 비루트 Java 21 runtime에서 실행한다.
- Compose의 선택형 애플리케이션 프로필은 MySQL·Redis와 이미지를 함께 재현하는 개발 경로다.
- GitHub Actions는 Wrapper 검증·Gradle check·JavaScript 구문 검사·Compose/Kustomize 렌더링·이미지 빌드를 실행하고 실패 보고서를 보존한다.
- 특정 클라우드에 종속되지 않은 Kustomize 기본 구성은 Deployment·Service·ConfigMap·PDB와 probe·리소스·보안 기본값만 표현한다.
- DB·Redis 계정 정보와 티켓 서명 키는 manifest에 넣지 않고 외부 Secret 계약으로 남긴다.

Helm과 Kustomize를 동시에 제공하지 않으며 실제 운영 조건이 정해지지 않은 Terraform, Argo CD, service mesh, HPA·ServiceMonitor·migration Job도 포함하지 않는다. 이러한 구성은 실제 cluster, 조직의 배포 방식, SLO와 클라우드 제공자가 정해질 때 검증과 함께 도입한다.

기술 선택은 요구사항 충족, 정합성, 재현 가능성과 설명 가능한 단순성을 기준으로 한다. Spring Boot BOM이 관리하는 dependency는 개별적으로 override하지 않는다. Native SQL과 Lua는 InnoDB lease나 Redis 원자성이 필요한 경계에서 저장소 통합 테스트와 함께 사용한다. 배포 구성의 보장 범위와 운영 전 필수 검증은 [05_운영_배포.md](05_운영_배포.md)에 기록한다.

## D-21. 금액은 amount와 currency를 함께 보존한다

**상태:** 채택

금액만 저장하면 통화가 암묵적이므로 Course 가격은 `BigDecimal amount`와 3자리 `currencyCode`를 하나의 Money 값으로 취급한다. API는 `price: { amount: "19.90", currency: "USD" }`를 받고 DB는 `DECIMAL(19,2)`와 `CHAR(3)`로 저장한다.

- 0 이상 1,000,000,000.00 이하
- 소수점 최대 2자리이며 초과 정밀도는 반올림하지 않고 거부
- `java.util.Currency`가 인정하고 표준 최소 화폐 단위가 0~2자리인 대문자 3자리 code만 허용
- 애플리케이션과 DB constraint가 같은 범위를 검증

API의 amount는 decimal string으로 받고 항상 소수점 둘째 자리까지 직렬화한다. 허용 범위를 넘는 소수 자릿수를 자동으로 반올림하지 않는다. 금액이 0이면 결제가 필요하지 않으므로 신청과 동시에 CONFIRMED로 생성한다.

이는 다중 통화의 기본 식별을 보존하기 위한 결정이다. 통화별 최소 화폐단위, 환율, 세금과 정산까지 지원한다는 의미는 아니다.

## D-22. 생성은 201, 상태 변경과 재요청은 현재 리소스와 200을 반환한다

**상태:** 채택

신규 Class와 Enrollment 생성은 201, `Location`과 생성된 리소스를 반환한다. open, close, confirm, cancel과 같은 변경 요청은 처리 후 상태·시각·취소 사유를 확인할 수 있도록 200과 현재 리소스를 반환한다. 같은 요청을 다시 호출해도 200과 현재 상태를 반환한다.

만료된 PENDING의 confirm처럼 요청한 전이는 수행할 수 없지만 만료 상태 반영을 commit해야 하는 경우에는 명시적인 결과 타입으로 422를 반환한다. 기술 예외를 정상 결과로 바꾸지 않는다.

## D-23. 동시 명령의 결과는 선형화 가능성으로 정의한다

**상태:** 채택

모든 명령은 `Course → Enrollment` lock을 획득한 시점을 기준으로 최신 상태에서 판단한다. 직렬로 실행했을 때 가능한 결과와 같고 `occupiedCount` 변경이 정확하면 동시성 계약을 만족한다.

confirm이 먼저 완료되고 7일 취소 기간 안에 cancel이 뒤따르면 두 요청 모두 성공할 수 있다. 반대로 cancel이 먼저면 뒤의 confirm은 실패한다. “둘 중 하나만 HTTP 성공”하도록 제한하려면 expected version이나 precondition을 별도 API 계약으로 추가해야 한다. 현재 계약은 성공 개수뿐 아니라 최종 상태, 취소 사유와 좌석 변경을 함께 검증한다.

Course와 Enrollment 목록은 각각 `createdAt DESC, id DESC`, 만료 후보는 `holdExpiresAt ASC, id ASC`로 정렬한다. 모든 정렬에 고유한 동률 해소 기준을 포함하고 opaque cursor로 다음 page를 조회한다.

## D-24. 만료 시각과 저장 상태를 구분한다

**상태:** 채택

`DB_NOW >= holdExpiresAt`이면 해당 PENDING은 confirm 자격을 즉시 잃지만 저장된 enum은 시간 경과만으로 자동 변경되지 않는다. 명령 또는 스케줄러가 Course와 Enrollment를 잠근 transaction에서 `CANCELLED(PAYMENT_TIMEOUT)` 상태와 counter 감소를 함께 DB에 반영한다.

신규 enroll은 Course lock을 얻은 뒤 같은 Course의 만료 PENDING을 제한된 수만큼 먼저 정리하고 정원을 검사한다. 따라서 스케줄러가 지연되면 만료 신청이 조회에 잠시 보일 수는 있어도 신규 판매를 잘못 막지는 않는다. `occupiedCount`는 항상 저장 상태를 기준으로 유효한 row 수와 정확히 일치한다.

## D-25. API 오류 표현과 transaction 결과를 분리한다

**상태:** 채택

API 오류는 RFC 9457 `application/problem+json`을 사용하고 안정적인 `code`와 `requestId`를 확장 필드로 둔다. 존재하지 않는 공개 리소스, 지원하지 않는 method와 요청·응답 media type은 일괄적인 500으로 바꾸지 않고 404·405·406·415의 의미를 유지한다. 만료된 신청의 confirm은 애플리케이션 transaction에서 예외를 던지지 않고 명시적인 결과 타입을 반환한다. Spring transaction interceptor가 commit을 완료한 뒤 controller가 이를 422 problem으로 변환하므로 rollback 규칙과 HTTP 표현이 충돌하지 않는다.

deadlock과 lock timeout은 도메인 충돌로 변환하지 않고 503 `CONCURRENCY_RETRY_REQUIRED`와 `Retry-After`를 반환한다. commit 결과를 알 수 없는 생성 요청은 같은 `Idempotency-Key`로 다시 호출해 복구한다.

## D-26. 개별 대기자 항목 대신 issued/serving 기준값을 저장한다

**상태:** 채택

상품마다 대기 사용자 항목을 ZSET에서 일정 수만큼 조회하고 이동하지 않는다. Redis hash에 최종 `mode`, `automaticMode`, `manualOverride`, `generation`, `policyRevision`, `issued`, `serving`, `lastTickSecond`, `admissionRatePerSecond`, `burstCapacity`, `reentryWindowSeconds`, `admissionCreditUnits`, `admissionRefillUs`를 저장한다.

- 최초 진입은 `HINCRBY issued 1`에 해당하는 Lua로 O(1) 순번을 받는다.
- 1초 주기의 스케줄러는 `admissionRatePerSecond`만큼 FIFO 입장 가능 경계인 `serving`을 전진시키는 Lua를 한 번 실행한다.
- `lastTickSecond`를 비교해 여러 애플리케이션 인스턴스가 같은 초에 실행한 tick을 멱등하게 처리한다.
- 지연된 스케줄러는 놓친 여러 초를 한 번에 따라잡지 않는다. 처리량 감소는 허용하되 상품 상세 서버에 순간 부하를 만들지 않는다.
- 모든 상세 요청은 먼저 읽기 전용 gate Lua로 Redis state/fence를 확인한다. 입장 가능 순번에 도달하기 전의 poll은 응답의 serving과 서명된 ticket만 비교하며 상태를 변경하는 Lua를 추가로 호출하지 않는다.
- 입장 가능 순번에 도달한 뒤 실제 신규 입장은 Redis `TIME`을 기준으로 초당 `admissionRatePerSecond`만큼 연속 보충되는 credit을 사용한다. 최대치는 독립 설정인 `burstCapacity`이며 입장 한 건마다 token 하나를 원자적으로 소비한다.
- generation·queueNumber별로 생성하는 짧은 `SET NX PX` grant는 같은 ticket의 동시 재시도나 응답 유실 후 재시도에서 credit이 다시 차감되는 것을 막고 남은 Redis PTTL만 반환한다. 저장 공간은 전체 대기자 수가 아니라 최근 입장이 허용된 ticket 수에 비례한다.

기본값은 20명/초, burst 20명, 재진입 30초다. 세 값은 실제 부하 시험 전의 시작점이며, 운영에서는 상세 endpoint의 DB·캐시 의존성, 인스턴스 CPU, 하위 시스템의 p99와 오류율을 기준으로 각각 조정한다.

## D-27. 하나의 서명 쿠키로 대기 상태와 짧은 재진입 허가를 표현한다

**상태:** 채택

같은 Spring gateway가 대기 판정과 상세 routing을 모두 담당하므로 별도 JWT 서비스나 장기간 유지되는 사용자별 입장 row를 만들지 않는다. HMAC-SHA-256 쿠키에 `courseId`, `generation`, `queueNumber`, `QUEUED|ADMITTED`, `iat`, `exp`를 넣는다.

`QUEUED` ticket은 유효한 202 poll마다 같은 generation·queueNumber로 2시간 TTL을 다시 받아 실제로 대기 중인 클라이언트의 순번을 유지한다. poll을 중단하면 마지막 응답으로부터 2시간 뒤 만료된다. 번호가 serving 이하가 되고 admission credit과 멱등 grant를 얻으면 `ADMITTED` ticket으로 교체된다.

Lua가 반환한 Redis 발급 시각과 남은 PTTL로 millisecond 단위의 `iat/exp`를 만든다. HTTP `Max-Age`의 반올림이 서명된 만료 시각을 연장하지 않도록 한다. `ADMITTED` 상태에서 재시도하면 최초 grant의 남은 TTL만 사용하며 설정된 30초 재진입 창을 다시 시작하지 않는다. 이 ticket은 새로고침이나 재요청 때 입장 권한을 증명할 뿐, 실제 브라우저 탭 체류 시간이나 정확한 동시 접속자 수를 측정하지 않는다. OFF 이후 다시 ON으로 전환할 때는 generation을 증가시켜 과거 ticket을 무효화한다.

대기는 정상적인 비동기 입장 처리 상태이므로 202를 사용한다. 클라이언트는 `Retry-After`와 jitter를 따른다. `GET`과 `HEAD`는 같은 gate를 사용하며 JSON을 허용하지 않는 `Accept` 요청은 순번을 발급하기 전에 406을 반환한다. 예고 없이 대기실이 ON으로 바뀌기 전에 캐시된 OFF 상태의 200 응답도 gate를 우회할 수 있다. 따라서 모든 상품 상세 응답에는 모드를 판단하기 전부터 `no-store/private`, `Vary: Cookie, Accept`를 적용하고 목록 응답은 제외한다.

## D-28. 상품 상세의 대기실 모드는 Redis를 기준으로 판단하고 장애 시 요청을 차단한다

**상태:** 채택

상품별 정책 변경 Lua는 state, generation/revision fence, 활성 상품 탐색용 index와 Pub/Sub 발행을 하나의 Redis 원자 연산으로 처리한다. 모든 상품 상세 GET/HEAD 요청은 별도의 읽기 전용 Lua로 Redis state/fence를 직접 검증한다. OFF이면 요청을 통과시키고 ON이면 해당 응답을 기준으로 ticket을 판단한다. 기존 FIND는 index를 읽으면서 복구할 수 있으므로 요청 처리 경로와 분리한다.

5초 주기의 상태 동기화는 탐색용 index와 로컬에서 ON으로 알고 있는 상품의 합집합을 읽는다. 별도의 정확히 1초 fixed-delay 스케줄러는 로컬 registry에서 ON인 상품만 tick한다. 로컬 registry는 스케줄러·관리자 화면·메트릭을 위한 조회용 상태이며 상품 상세의 모드를 판단하는 기준은 아니다.

Redis 요청이 실패하거나 state/fence가 손상되면 `ADMITTED`·`QUEUED` 상태를 포함한 해당 상품 상세 요청을 로컬 상태로 대체하지 않고 503 `WAITING_ROOM_UNAVAILABLE`로 차단한다. state와 fence가 모두 없고 활성 index와 해당 JVM의 관측 이력도 없으면 최초 미설정 상태로 간주한다. 다만 Redis의 관련 상태가 모두 사라진 뒤 처음 실행된 JVM에서도 같은 모습이므로 Redis 외부의 영속적인 표식이 없으면 요청이 통과할 수 있다. 이후 명시적으로 ON/OFF할 때는 Redis microtime epoch를 사용해 과거 generation이 재사용되는 것을 막는다.

상품별 로컬 최댓값은 모드를 대신 판단하지 않는다. 이미 게시된 revision·generation·mode와 정책 fingerprint보다 과거인 Redis 결과를 503으로 거부하는 데만 사용한다. fingerprint가 같으면 map 조회만 수행하므로 요청이 많은 상품의 조회를 직렬화하지 않는다. 실행 중 변하는 counter는 조회용 상태에서만 최댓값으로 병합한다. 상품 상세 snapshot을 매 요청마다 registry에 병합하지 않아 빈번한 GET 요청이 JVM 전역 monitor나 epoch 갱신과 결합되지 않도록 한다.

스케줄러나 상태 동기화 중 발견한 상품별 상태 손상은 course epoch를 기준으로 격리한다. Redis 연결 장애가 발생하면 전체 장애 version을 기록하고 해당 주기의 나머지 상품 tick을 중단한다. 운영 UI는 저장소 오류나 오래된 OFF 상태를 대기자 0명으로 표시하지 않는다. 대신 `UNKNOWN`, 값이 없을 수 있는 수치와 마지막 성공·실패 시각을 표시한다.

CloudWatch alarm의 지속 조건과 EventBridge/API Destination은 배포 환경에서 결정한다. 이 프로젝트는 자동 신호를 받는 endpoint와 creator의 수동 override endpoint를 분리한다. `FORCE_ON`·`FORCE_OFF`가 설정돼 있으면 자동 신호는 최신 값으로 저장만 하고 최종 mode를 바꾸지 않으며, `AUTO`로 돌아갈 때 그 값을 다시 적용한다. 운영 환경에서는 자동 endpoint 앞에 service identity, 감사 로그와 요청률 제한을 둔다.

## D-29. MySQL `DATETIME(6)`의 저장 정밀도와 JDBC에서 안전한 범위를 API 입력 조건으로 명시한다

**상태:** 채택

Course 기간과 keyset cursor에 들어가는 `Instant`는 microsecond 단위로 정규화한다. JDBC calendar 변환이 명확한 `1582-10-15T00:00:00Z`부터 MySQL `DATETIME(6)`의 최댓값인 `9999-12-31T23:59:59.999999Z`까지만 허용한다. MySQL 자체의 최솟값인 1000년을 공개 API의 하한으로 사용하지 않는 이유는 Gregorian cutover 이전의 `Timestamp` 변환 결과가 Connector/J와 calendar 설정에 따라 달라질 수 있기 때문이다.

DTO뿐 아니라 애플리케이션 명령과 Course 도메인에도 같은 정책을 적용하고 기간의 선후 관계는 정규화한 값으로 검사한다. cursor decoder는 길이, 패딩 없는 표준 Base64URL 형식, 표준 정수 형식, microsecond 단위와 DB 저장 범위를 검증한다. 범위를 벗어난 입력이나 서로 다른 nanosecond 값이 같은 DB microsecond로 정규화되는 기간은 JDBC bind 단계나 도메인 처리 중 500으로 이어지지 않고 400 `INVALID_REQUEST`로 종료한다.
