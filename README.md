# LiveKlass 수강 신청 시스템

강의 상품, 수강 신청, 결제 대기 만료와 상품 상세 가상 대기실을 구현한 Spring Boot 과제다. MySQL을 좌석 원장으로 사용해 마지막 좌석 경합을 직렬화하고, Redis 대기실은 갑작스러운 상품 상세 트래픽이 애플리케이션과 DB로 한꺼번에 유입되는 것을 제한한다.

## 프로젝트 개요

핵심 불변식은 다음과 같다.

```text
occupiedCount = PENDING + CONFIRMED
0 <= occupiedCount <= capacity
```

```mermaid
flowchart LR
    U[Browser / API client] --> S[인증·API 접근 제어]
    A[Creator admin / external monitor] --> S
    S --> G[상품 상세 admission interceptor]
    S --> C[Course / Enrollment application]
    G --> W[WaitingRoom application]
    G -->|OFF 또는 ADMITTED| C
    W --> R[(Redis)]
    C --> M[(MySQL / InnoDB)]
    X[Expiration scheduler] --> C
```

- 상품 상세 대기실은 품절 대기명단이 아니다. 상세 `GET/HEAD`의 유입만 조절하며, 실제 좌석은 수강 신청 트랜잭션이 MySQL에서 다시 확인한다.
- 대기실 기능이 켜진 환경에서는 상품 상세 요청마다 Redis의 `state`와 `fence`를 권위 있게 읽는다. OFF면 상세 조회로 진행하고, ON이면 대기표를 확인한다. Redis 상태를 안전하게 확인할 수 없으면 503으로 차단한다.
- Redis는 상세 interceptor뿐 아니라 관리자 정책 변경, 자동 ON/OFF 신호, 1초 tick, 입장 grant, Pub/Sub 동기화, 관리자 현황에도 사용한다.
- 코드는 단일 Spring Boot 애플리케이션 안에서 `course`, `enrollment`, `waitingroom` 기능별 패키지로 나누고, ArchUnit으로 기능 간 및 domain/application/adapter 의존 방향을 검사한다.

처음 보는 리뷰어는 다음 순서로 확인하면 된다.

1. [요구사항과 상태 머신](docs/01_요구사항확인.md)
2. [구현 계획과 선택 근거](docs/02_구현계획_리서치.md)
3. [코드·트랜잭션·Redis 구성](docs/03_코드구성.md)
4. [TC와 자동 검증 결과](docs/04_TC_검증.md)
5. [운영·배포 기준](docs/05_운영_배포.md)
6. [설계 결정](docs/decisions.md), [대기실 상세](docs/waiting-room.md)

## 기술 스택

- Java 21 LTS, Gradle Wrapper 8.14.5
- Spring Boot 4.0.7, Spring Data JPA, Spring Security, Actuator
- MySQL 8.4.10 LTS, InnoDB, Flyway
- Redis 7.4.10, Spring Data Redis/Lettuce, Lua
- JUnit 6, Testcontainers 2, ArchUnit
- Docker Compose, GitHub Actions, Kubernetes Kustomize base

Spring Boot BOM이 관리하는 라이브러리는 개별 버전을 중복 지정하지 않았다. 로컬 Compose와 Testcontainers는 같은 MySQL·Redis 버전을 사용한다.

## 실행 방법

필수 도구는 Java 21, Docker, Bash, `curl`이다.

```bash
docker compose up -d --wait --wait-timeout 120 mysql redis
./gradlew bootRun --args='--spring.profiles.active=local'
```

애플리케이션까지 컨테이너로 실행할 수도 있다.

```bash
docker compose --profile app up --build
```

빈 DB에 공개 LiveKlass 상품을 참고한 로컬 시연 데이터를 API로 생성하려면 다음 명령을 사용한다.

```bash
seed_vars="$(./scripts/seed-local.sh)" && eval "${seed_vars}"
```

스크립트는 무료·유료·USD 소수 가격 상품과 대기실이 활성화된 상품을 만든다. 출처와 재실행 조건은 [로컬 데모 데이터](docs/06_로컬_데모데이터.md)에 기록했다.

- API: `http://127.0.0.1:8080/api/v1/classes`
- 관리자 UI: `http://127.0.0.1:8080/admin/waiting-room.html`
- 상품 UI: `http://127.0.0.1:8080/store/course.html?id={classId}`
- Health: `http://127.0.0.1:8080/actuator/health`
- Readiness: `http://127.0.0.1:8080/actuator/health/readiness`

local/test 프로필에서만 `X-User-Id: {positive-long}`을 데모 인증으로 사용한다. 기본 프로필에는 운영 인증 provider가 없으므로 보호 API는 fail-closed한다.

## API 목록 및 예시

| 기능 | Method | Path | 인증 |
| --- | --- | --- | --- |
| 강의 등록 | `POST` | `/api/v1/classes` | 필수 |
| 모집 시작·마감 | `POST` | `/api/v1/classes/{id}/open`, `/close` | creator |
| 강의 목록 | `GET` | `/api/v1/classes?status=` | 공개¹ |
| 강의 상세 | `GET`, `HEAD` | `/api/v1/classes/{id}` | 공개¹ |
| 수강 신청 | `POST` | `/api/v1/classes/{id}/enrollments` | 필수 |
| 결제 확정·취소 | `POST` | `/api/v1/classes/{id}/enrollments/{enrollmentId}/confirm`, `/cancel` | 본인 |
| 내 신청 목록 | `GET` | `/api/v1/me/enrollments?status=` | 필수 |
| 강의별 수강생 목록 | `GET` | `/api/v1/classes/{id}/enrollments?status=` | creator |
| 대기실 목록·수동 제어 | `GET`, `PUT` | `/api/v1/admin/waiting-rooms`, `/{classId}` | creator |
| 대기실 자동 신호 | `PUT` | `/api/v1/admin/waiting-rooms/{classId}/automatic-mode` | creator² |

¹ OPEN/CLOSED는 비회원에게 공개한다. DRAFT는 생성자에게만 보이고, 다른 사용자에게는 404로 숨긴다.  
² 과제에서는 같은 creator 인증을 사용한다. 운영에서는 모니터링 시스템의 service identity로 분리해야 한다.

강의 생성과 모집 시작:

```bash
curl -i -X POST http://127.0.0.1:8080/api/v1/classes \
  -H 'X-User-Id: 1001' \
  -H 'Idempotency-Key: demo-course-1' \
  -H 'Content-Type: application/json' \
  -d '{
    "title":"동시성 실전",
    "description":"마지막 좌석 경합을 검증하는 강의",
    "price":{"amount":"49.99","currency":"USD"},
    "capacity":100,
    "startsAt":"2027-01-01T00:00:00Z",
    "endsAt":"2027-12-31T23:59:59Z"
  }'

curl -i -X POST http://127.0.0.1:8080/api/v1/classes/{classId}/open \
  -H 'X-User-Id: 1001'

curl -i 'http://127.0.0.1:8080/api/v1/classes/{classId}/enrollments?status=CONFIRMED&size=20' \
  -H 'X-User-Id: 1001'
```

수동 대기실 정책과 외부 모니터링 신호 예시:

```bash
# 수동 설정이 있으면 자동 신호보다 우선한다.
curl -i -X PUT http://127.0.0.1:8080/api/v1/admin/waiting-rooms/{classId} \
  -H 'X-User-Id: 1001' \
  -H 'Content-Type: application/json' \
  -d '{
    "overrideMode":"FORCE_ON",
    "admissionRatePerSecond":20,
    "burstCapacity":20,
    "reentryWindowSeconds":30
  }'

# CloudWatch alarm/EventBridge/Lambda 같은 외부 감시자가 호출할 수 있는 입력 경계다.
curl -i -X PUT http://127.0.0.1:8080/api/v1/admin/waiting-rooms/{classId}/automatic-mode \
  -H 'X-User-Id: 1001' \
  -H 'Content-Type: application/json' \
  -d '{"mode":"ON"}'
```

`manualOverride=AUTO`로 바꾸면 가장 최근의 `automaticMode`를 다시 따른다. 응답에는 `mode`(최종 적용 상태), `automaticMode`, `manualOverride`가 함께 들어간다.

상세 응답의 재고 표현 예시:

```json
{
  "id": 42,
  "status": "OPEN",
  "capacity": 100,
  "occupiedCount": 100,
  "remainingCount": 0,
  "enrollmentAvailability": "SOLD_OUT"
}
```

`SOLD_OUT`은 저장된 Course 상태가 아니라 `OPEN && remainingCount == 0`에서 계산한 신청 가능 상태다. creator가 모집을 마감하면 재고와 무관하게 `CLOSED`가 반환되고 UI에는 “신청 마감”으로 표시한다.

새 리소스는 201과 `Location`, 상태 변경과 멱등 재요청은 200을 반환한다. 오류는 RFC 9457 `application/problem+json`과 안정적인 `code`, `requestId`를 사용한다.

## 데이터 모델 설명

```mermaid
erDiagram
    COURSE ||--o{ ENROLLMENT : has
    COURSE ||--o| COURSE_CREATION_REQUEST : created_by
    COURSE ||--o{ EXPIRATION_WORK_CLAIM : groups
    ENROLLMENT ||--o| EXPIRATION_WORK_CLAIM : claimed_by

    COURSE {
      bigint id PK
      bigint creator_id
      varchar status
      int capacity
      int occupied_count
      decimal price_amount
      char currency_code
    }
    ENROLLMENT {
      bigint id PK
      bigint course_id FK
      bigint user_id
      varchar status
      datetime hold_expires_at
      varchar cancellation_reason
    }
    COURSE_CREATION_REQUEST {
      bigint id PK
      bigint creator_id
      varchar idempotency_key
      char request_hash
      bigint course_id FK
    }
    EXPIRATION_WORK_CLAIM {
      bigint enrollment_id PK_FK
      bigint course_id FK
      char claim_token
      datetime lease_until
      datetime next_attempt_at
      int attempt_count
    }
```

- `course.occupied_count`는 PENDING과 CONFIRMED 수강 신청의 합이다.
- `UNIQUE(course_id, user_id)`가 같은 사용자의 중복 신청을 DB에서도 막는다.
- 금액은 글로벌 통화를 고려해 `DECIMAL(19,2)`와 ISO 4217 통화 코드를 사용한다.
- Course와 Enrollment의 상태·카운터 조합은 FK, UNIQUE, CHECK constraint로 애플리케이션 검증을 보완한다.
- 대기실은 수강 원장이 아니므로 MySQL ERD에 넣지 않았다. Redis v2 hash에는 최종 mode, 자동 mode, 수동 override, generation/revision, issued/serving, rate/burst/reentry와 admission credit을 저장한다.

상태 흐름:

```text
Course:      DRAFT -> OPEN -> CLOSED
Enrollment:  PENDING -> CONFIRMED
                      -> CANCELLED(USER_REQUEST | PAYMENT_TIMEOUT)
무료 신청:   생성 즉시 CONFIRMED
```

## 요구사항 해석 및 가정

- `startsAt/endsAt`은 강의 제공 기간이다. 별도 모집 기간이 없으므로 OPEN이면 `startsAt` 이후에도 신청할 수 있고, creator의 CLOSE가 모집 종료를 결정한다.
- 유료 신청은 10분 동안 좌석을 점유하는 PENDING이며, 무료 신청은 즉시 CONFIRMED다.
- CONFIRMED 신청은 DB 기준 확정 시각부터 7일 미만일 때만 취소할 수 있다. 정확히 7일이 되는 시각부터는 409로 거부한다.
- creator는 자신이 만든 강의의 수강생 목록을 상태별로 조회할 수 있고, 목록은 `createdAt DESC, id DESC` cursor로 이동한다.
- 조회 API는 비회원에게 공개하되 DRAFT와 소유자 범위는 숨긴다.
- 품절과 대기실은 독립이다. 대기실을 통과했더라도 신청 시점에 품절일 수 있으며, 대기실은 품절 대기명단을 제공하지 않는다.
- 대기실은 특정 상품 상세의 순간 유입을 제한한다. 기본값은 초당 20건, 순간 burst 20건, 입장 후 재진입 30초다.
- 자동 ON/OFF를 판단하는 CPU·RPS 임계값과 CloudWatch alarm 자체는 외부 운영 영역이다. 이 프로젝트는 그 결과를 받는 endpoint와 우선순위 규칙을 구현한다.
- 수동 `FORCE_ON/FORCE_OFF`가 자동 신호보다 우선한다. `AUTO`일 때만 최신 자동 상태가 실제 mode가 된다.
- OFF→ON에서는 generation을 증가시키고 issued/serving을 0부터 시작한다. ON 상태에서 rate/burst/reentry만 바꾸면 기존 순번은 유지하고 입장 credit만 새 정책으로 초기화한다.

## 설계 결정과 이유

### 좌석 정합성과 InnoDB

좌석을 변경하는 트랜잭션은 Course를 `SELECT ... FOR UPDATE`로 먼저 잠그고, 관련 Enrollment를 다음에 잠근다. Course의 `occupiedCount`가 강의별 좌석 판정의 직렬화 지점이기 때문이다. `FOR UPDATE`는 뒤에 UPDATE 문이 붙어야 의미가 생기는 문법이 아니라, 트랜잭션이 끝날 때까지 선택한 행에 배타 잠금을 유지하는 locking read다. 잠금 아래에서 최신 상태를 확인한 뒤 같은 트랜잭션에서 카운터와 Enrollment를 변경한다.

일반 목록·상세·내 신청과 만료 후보 탐색은 InnoDB `READ COMMITTED` MVCC로 커밋된 버전을 읽는다. 좌석 변경은 MVCC snapshot만으로 정원 초과를 막을 수 없어 비관적 행 잠금을 사용한다. 서로 다른 Course 행은 독립적으로 처리할 수 있다.

### 중복 요청과 응답 유실

강의 생성 멱등키는 Course 컬럼에 넣지 않는다. `course_creation_request`의 `UNIQUE(creator_id, idempotency_key)`에 request hash와 생성된 Course ID를 저장한다. 같은 key와 같은 payload는 기존 Course를 반환하고, 같은 key에 다른 payload는 409다. 수강 신청은 `UNIQUE(course_id, user_id)` 자연키와 상태 재조회로 중복 요청을 처리한다.

### 취소 기한과 creator 조회

CONFIRMED 취소는 Course와 Enrollment를 잠근 뒤 조회한 DB UTC 시각으로 판정한다. `DB_NOW < confirmedAt + 7 days`만 허용하고 경계부터는 409 `CANCELLATION_WINDOW_CLOSED`를 반환한다. 강의별 수강생 목록은 creator 소유권을 애플리케이션에서 다시 확인하고 상태 필터와 keyset cursor를 적용한다. V5는 전체 목록과 상태별 목록의 정렬을 위한 인덱스를 추가한다.

### 만료 worker fencing

`expiration_work_claim`의 `claim_token`, `lease_until`, `attempt_count`는 중단된 worker의 작업을 회수하기 위한 값이다. processor는 유효한 token과 만료되지 않은 lease를 `FOR UPDATE`로 잠근 뒤 Course→Enrollment 순서로 처리하고, 도메인 변경과 claim 삭제를 같은 `REQUIRES_NEW` 트랜잭션에서 커밋한다. lease가 만료됐거나 다른 worker의 token으로 교체된 이전 worker는 갱신·완료·재시도 예약뿐 아니라 도메인 변경 자체도 실행하지 못한다.

### 상품 상세 대기실

```text
상세 GET/HEAD -> Redis read-only gate
  OFF -> Course 상세 조회
  ON + ticket 없음 -> issued + 1, QUEUED cookie, 202
  ON + queueNumber > serving -> 202
  ON + queueNumber <= serving -> admission token bucket 확인
  credit 부족 -> 202
  grant 획득/재사용 -> ADMITTED cookie, Course 상세 조회 200
```

1초 tick은 사용자 20명을 자료구조 사이에서 옮기지 않는다. 기본 설정에서는 `serving` 경계를 최대 20만큼 O(1) 전진시킨다. 순번이 도달한 브라우저 요청이 Redis `TIME` 기반 token bucket에서 credit 1개를 얻어야 실제로 통과한다. bucket의 refill rate는 `admissionRatePerSecond`, 최대치는 `burstCapacity`다.

여기서 credit 1개는 “지금 새 상세 요청 1건을 통과시켜도 된다”는 허용량이다. 순번이 도달했어도 credit이 0이면 앞사람 때문에 기다리는 것이 아니라, 같은 순간에 너무 많은 요청이 원본 서버로 들어가지 않도록 다음 보충 시점까지 잠깐 202를 받는다.

30초 reentry window는 실제 화면 체류 시간을 측정하는 값이 아니다. 입장 허가를 받은 브라우저가 새로고침하거나 상세 하위 요청을 다시 보낼 때 같은 권한을 사용할 수 있는 시간이다. QUEUED cookie는 polling할 때 같은 generation과 queueNumber로 갱신되어 기존 순번을 유지한다.

대기표는 JWT나 암호문이 아니라 `Base64URL(payload).Base64URL(HMAC-SHA-256)` 형식이다. payload는 읽을 수 있지만 위변조할 수 없다. 운영의 `WAITING_ROOM_TICKET_SECRET`은 모든 replica가 공유하고 외부 secret store가 Kubernetes Secret과 환경변수로 주입한다.

자세한 경쟁 조건과 Lua 불변식은 [대기실 상세 설계](docs/waiting-room.md)에 기록했다.

## 테스트 실행 방법

```bash
./gradlew check --rerun-tasks --no-daemon
```

Testcontainers의 실제 MySQL·Redis에서 migration, API, persistence, scheduler, Lua와 동시성 경합을 검증한다. 대표 시나리오는 다음과 같다.

최신 전체 실행 결과는 test class 19개, test 133건, skipped/failure/error 0건이다.

- capacity 1에 100명 동시 신청 시 성공 1건
- capacity 10에 40명 요청 시 활성 신청 10건
- 같은 사용자의 100개 동시 요청 시 Enrollment 1건
- 만료 worker의 token 교체·lease 만료 뒤 stale worker 도메인 변경 차단
- 수동 FORCE_OFF 중 자동 ON 신호가 와도 최종 mode OFF 유지
- Redis admission rate·burst와 동일 ticket 동시 재요청의 credit 1회 차감
- Course CLOSED와 SOLD_OUT 파생 상태 구분
- CONFIRMED 취소의 7일 직전·정확한 경계와 creator 수강생 목록의 인증·필터·cursor

최종 테스트 수와 요구사항별 근거는 [TC와 검증 결과](docs/04_TC_검증.md)에 기록한다. CI는 Gradle check, JavaScript 문법 검사, Compose/Kustomize 렌더링과 OCI 이미지 빌드를 수행한다.

## 미구현 / 제약사항

- 운영 인증 provider는 미구현이다. local/test에서만 `X-User-Id` 데모 adapter를 사용한다.
- 자동 대기실 endpoint는 구현했지만 RPS·CPU를 감시하는 CloudWatch alarm/EventBridge/Lambda 자체는 배포 환경별 영역이라 포함하지 않았다.
- 현재 단일 HMAC key만 지원한다. 무중단 rotation에는 `kid`와 current/previous key 검증 기간이 필요하다.
- 실제 PG 결제, 환불 saga, 품절 대기명단, 강의 수정·삭제, 멀티리전은 범위 밖이다.
- Redis state·fence·두 active index와 모든 JVM의 관측 이력이 동시에 사라진 cold restart는 최초 미설정과 구분할 수 없다. Redis durability와 별도 desired-mode 원장이 필요한 운영 한계다.
- 실제 Redis Cluster/failover, MySQL failover·commit-unknown, 대규모 open-loop 부하와 p99는 운영과 유사한 환경에서 추가 검증해야 한다.
- [Dockerfile](Dockerfile)과 [Kubernetes base](deploy/k8s/base/kustomization.yaml)는 배포 가능한 기본 구성이지 특정 클라우드 운영 완료를 뜻하지 않는다.

## AI 활용 범위

AI는 과제 요구사항을 읽고 초기 구현 계획과 검토 항목을 만드는 데 사용했다. 이후 작성자가 상태·가격·인증·대기실 운영 방식에 대해 피드백하고 선택을 확정하면, AI가 코드와 테스트 초안을 반영했다. 작성자가 결과를 다시 확인해 추가 질문이나 보완점을 제시하고, 이를 코드·테스트에 반영하는 과정을 반복했다.

구체적으로 다음 범위에 사용했다.

- 요구사항 누락과 동시성·장애 시나리오 탐색
- 구현 계획, 코드와 테스트 작성·리뷰
- MySQL/InnoDB 잠금, Redis Lua, scheduler lease 설계의 반례 검토
- [설계 결정](docs/decisions.md)과 [대기실 상세 설계](docs/waiting-room.md) 문서화
- 로컬 실행, 자동 테스트, 컨테이너·Kubernetes 배포 계획 정리

AI가 런타임 기능이나 자동 의사결정에 포함되지는 않는다. 최종 정책 선택은 작성자가 했으며, 구현 결과는 실제 MySQL·Redis 자동 테스트와 문서에 적은 검증 범위 안에서만 설명한다.
