# 상품 상세 진입 대기실

> 상세 참고 문서다. 현재 계약의 정본은 [01 요구사항](01_요구사항확인.md), [02 구현 계획](02_구현계획_리서치.md), [03 코드 구성](03_코드구성.md), 검증 사실은 [04 TC](04_TC_검증.md)다. 충돌 시 01~04를 따른다.

## 1. 목적과 범위

이 기능은 특정 상품 상세 `GET/HEAD /api/v1/classes/{classId}`에 갑작스러운 트래픽이 몰릴 때 오리진 서버로 들어가는 요청 수를 제한한다. 품절된 상품의 좌석이 생길 때까지 사용자를 보관하는 대기 명단이 아니며, 수강 신청 좌석도 예약하지 않는다.

보호 대상과 비대상:

| 경로 | 대기실 | 이유 |
| --- | --- | --- |
| 상품 목록 GET | 적용하지 않음 | 목록 트래픽은 캐시·CDN 등 별도 방식으로 대응하며, 특정 상품의 순간 요청 급증과 성격이 다름 |
| 상품 상세 GET/HEAD | 적용 | 소개·일정·콘텐츠 메타데이터 조회가 몰릴 때 오리진 서버 부하 완화 |
| 수강 신청 POST | 적용하지 않음 | 인증과 MySQL Course 잠금이 최종 좌석을 판정하며, 상세 진입 허가는 좌석 권리가 아님 |
| confirm/cancel/내 신청 | 적용하지 않음 | 기존 사용자의 상태 변경 요청을 대기실 장애와 결합하지 않음 |
| creator 대기실 API | 소유권 검사 | Course creator만 자신이 만든 OPEN 상품을 ON으로 변경할 수 있음 |

LiveKlass의 공개 운영 가이드에 따르면 상품 상세에는 소개, 콘텐츠, 리뷰, 강사, Q&A 등이 표시되며, 콘텐츠는 동영상·YouTube/Vimeo·라이브·파일 등으로 구성된다. 이 구현은 상품 상세 진입 제어를 Course/Enrollment 상태 머신과 분리한다. 전체 LMS 콘텐츠 모델은 현재 범위에 포함하지 않는다.

## 2. 사용자 흐름

```text
외부 감시 신호 또는 운영자 수동 설정
        |
        v
Redis가 수동 우선순위로 최종 mode 계산
        |
anonymous GET/HEAD /api/v1/classes/{id}
        |
        v
조회 전용 Lua: Redis state + fence
        +-- OFF -------------------------------> detail 200
        +-- 장애/손상 --------------------------> 503
        `-- ON
             |
             +-- cookie 없음 --> atomic issued + 1 -----> 202 WAITING
        |
             +-- QUEUED cookie -> queueNumber > serving -> 202 WAITING
        |                    \
        |                     -> queueNumber <= serving
        |                              |
        |                              v
        |                     원자적으로 입장 허용량 확인
        |                       +-- 없음 -> 202 WAITING
        |                       `-- 획득 -> ADMITTED(설정된 재진입 시간) + 200
        |
        +-- ADMITTED cookie ----------------------------> detail 200
```

브라우저의 상품 화면은 202 응답의 `Retry-After`를 따르고 짧은 무작위 지연(jitter)을 더해 다시 조회한다. 백그라운드 탭, 429·503 응답, 네트워크 단절 상황에서는 상한을 둔 지수 백오프를 사용한다. 서버가 반환한 순번과 시각만 사용하므로 사용자가 브라우저 시계를 바꿔도 입장 허가 판정은 달라지지 않는다.

## 3. 입장 정책의 세 값

```text
admissionRatePerSecond = 20  # 지속 입장률
burstCapacity = 20           # 동시에 소비할 수 있는 최대 credit
reentryWindowSeconds = 30    # 이미 받은 grant를 다시 쓸 수 있는 시간
```

입장률과 burst는 원본 서버로 새로 들어가는 상세 요청의 속도를 제한한다. 재진입 창은 이미 허가받은 브라우저가 새로고침하거나 같은 상세 경로를 다시 요청할 때 기존 grant를 재사용하는 시간이다. 실제 탭 체류 시간, 콘텐츠 시청 시간, 좌석 점유 시간과는 관계가 없다. 30초가 지나도 이미 내려받은 화면을 닫지 않으며, 다음 상세 요청부터 현재 대기실 정책을 다시 적용한다.

세 값을 독립시킨 이유는 운영 목적이 서로 다르기 때문이다. 예를 들어 원본이 초당 50건을 안정적으로 처리하지만 재시도 집중을 10건으로 제한하고 싶다면 rate 50, burst 10처럼 설정할 수 있다. 기본 20/20/30은 부하 시험 전 시작값이며 업계 공통 상수가 아니다. Cloudflare 문서의 20초 기본 waiting page refresh는 대기 중인 클라이언트의 재확인 주기이므로 이 재진입 창과도 다른 값이다.

## 4. Redis 상태와 연산 복잡도

상품별 Hash:

```text
bucket = floorMod(courseId, 128)

liveklass:waiting-room:v2:{bNNN}:course:<courseId>:state
  mode
  automatic_mode
  manual_override
  generation
  policy_revision
  issued
  serving
  admission_rate_per_second
  burst_capacity
  reentry_window_seconds
  admission_credit_units
  admission_refill_us
  last_tick_second
  activated_at
  updated_at

liveklass:waiting-room:v2:{bNNN}:active-courses
liveklass:waiting-room:v2:{bNNN}:active-courses-shadow

liveklass:waiting-room:v2:{bNNN}:course:<courseId>:fence
  generation
  policy_revision

liveklass:waiting-room:v2:{bNNN}:course:<courseId>:grant:<generation>:<queueNumber>
  value = 존재 여부를 나타내는 값
  TTL = reentryWindowSeconds
```

핵심 불변식:

```text
generation >= 1 while ON
policyRevision >= 1 while ON
0 <= serving <= issued
queueNumber is unique and monotonic within generation
tokenCost = 1_000_000
0 <= admissionCreditUnits
  <= burstCapacity * tokenCost
generation + queueNumber당 live grant는 최대 1개
```

| 작업 | Redis 연산 | 복잡도 | 사용자별 레코드 |
| --- | --- | ---: | --- |
| mode ON/OFF | Lua hash/set update | O(1) | 없음 |
| 상세 mode 판정 | 조회 전용 state+fence Lua | O(1), Redis 1회 | 없음 |
| 상태 재조정 | state+fence Lua 조회, index 읽기 시 복구 | O(1) / 상품 | 없음 |
| 최초 순번 발급 | Lua `HINCRBY issued 1` | O(1) | 없음 |
| 1초 tick | Lua arithmetic + hash update | O(1) / active 상품 | 없음 |
| 입장 가능 순번 도달 전 재조회 | gate 상태와 서명된 쿠키 비교 | O(1), gate Lua 1회 | 없음 |
| QUEUED→ADMITTED 시도 | gate Lua + credit·grant Lua | O(1), Redis 2회 | 최근 grant 1개, 짧은 TTL |
| OFF 상세 | 정상 OFF gate 상태 | O(1), gate Lua 1회 | 없음 |

tick Lua의 개념식:

```text
if nowSecond > lastTickSecond:
    serving = min(issued, serving + admissionRatePerSecond)
    lastTickSecond = nowSecond
```

신규 입장 허가를 처리하는 Lua의 개념식:

```text
tokenCost = 1_000_000
capacity = burstCapacity * tokenCost
credit = min(capacity,
             credit + min(elapsedMicros, timeToFull) * admissionRatePerSecond)

if existing grant(generation, queueNumber):
    return Redis now + remaining PTTL     # credit 재차감·TTL 갱신 없음
if queueNumber > issued or queueNumber > serving:
    return WAIT
if credit < tokenCost:
    return WAIT

SET grant NX PX reentryWindowSeconds
credit = credit - tokenCost
return GRANTED with Redis now + remaining PTTL
```

경과 시간은 `timeToFull`까지만 계산해 epoch 마이크로초와 장시간 유휴 시간이 곱해져 Lua의 정수 정밀도 범위를 넘지 않게 한다. 버킷이 가득 차면 `admission_refill_us`를 현재 Redis 시각으로 옮기고 사용하지 않은 초과 credit을 버린다. Redis 시각이 뒤로 간 경우에는 기존 기준 시각을 유지해 추가 입장 허가를 만들지 않는다.

예를 들어 초당 20명의 진입을 허용하더라도 ZSET에서 사용자 20명을 찾거나 별도의 활성 집합으로 옮기지 않는다. 서버는 `serving += 20`에 해당하는 순번 경계만 바꾸고, 각 요청에서 쿠키의 순번이 그 경계 이하인지 비교한다.

`serving`은 FIFO 순서로 입장을 시도할 수 있는 마지막 순번이며, 실제 입장 허가 수는 아니다. 이전에 이 순번에 도달한 QUEUED 쿠키가 한꺼번에 다시 요청하더라도, `tryAdmit` Lua가 Redis `TIME`을 기준으로 credit을 하나 소비해야 ADMITTED로 바뀐다. 기본 정책은 초당 20명을 지속적으로 허용하고 한 번에 최대 20명까지 허용할 수 있다. 따라서 여러 요청이 동시에 돌아와도 모두 원본 서버로 통과하지 않으며, credit은 실제 경과 시간에 비례해 다시 채워진다. 대기 사용자별 레코드나 ZSET 이동은 두지 않고, 동시 재시도와 응답 유실 때 credit이 중복 차감되는 것을 막는 최근 grant key만 기본 30초 동안 유지한다. 정상 grant가 HTTP 왕복 중 만료되면 해당 요청만 다시 202로 대기시키며 Course 전체를 손상 상태로 격리하지 않는다.

FIFO는 입장을 시도할 수 있는 순번에 도달할 때까지만 보장한다. 해당 순번에 도달한 사용자들은 요청이 Redis에 도착한 순서로 credit을 얻는다. 앞 사용자의 이탈이 뒤 사용자를 영구적으로 막지 않도록 한 선택이며, 실제 입장 완료 순서까지 엄격한 FIFO라고 보장하지 않는다. `notYetEligibleCount = issued - serving`에는 이탈한 사용자의 대기표가 포함되고, 이미 순번에 도달했지만 credit을 얻지 못한 대기표는 제외된다.

입장률은 양의 정수 단위다. 초당 1명보다 낮은 속도가 필요하면 현재 API 범위 안에서 임의의 체류 시간으로 우회 계산하지 않고, 더 세밀한 fixed-point rate 모델을 별도 요구사항으로 도입해야 한다.

## 5. 분산 실행과 순간 요청 급증 시 안전성

모든 애플리케이션 인스턴스가 1초 fixed-delay 스케줄러를 실행하더라도 Lua의 `lastTickSecond` compare-and-set 덕분에 상품별 갱신은 초당 한 번만 적용된다. 따라서 leader election은 정확성을 보장하기 위한 전제 조건이 아니다. 설정은 `PT1S`만 허용한다. 100ms처럼 불필요하게 잦은 호출이나 10초처럼 실제 입장 허용률을 낮추는 설정은 애플리케이션 시작 시 거부한다.

프로세스 중단이나 네트워크 지연으로 여러 초의 갱신을 놓쳐도 누락분을 한꺼번에 보상하지 않는다. `elapsed=10`이라고 200명을 동시에 허용하면 오리진 서버에 다시 부하가 집중되기 때문이다. 다음 tick에서는 1초분만 전진해 처리량을 보수적으로 낮춘다.

1초 tick은 local registry에 등록된 ON 상품만 순회한다. Redis 전체 연결에 문제가 생기면 첫 상품에서 해당 실행을 중단한다. 특정 Course의 상태만 손상된 경우에는 그 Course만 격리하고 나머지 상품은 계속 처리한다. 정책 변경 Lua는 state·fence·primary/shadow active index 변경과 Pub/Sub 발행을 하나의 원자적 연산으로 처리한다. 별도의 5초 스케줄러는 128개 bucket의 두 active index를 pipeline으로 읽는다. 이후 `remote primary ∪ remote shadow ∪ local active`에 포함된 Course를 512건씩 FIND Lua pipeline으로 복구한다. FIND는 state와 fence를 한 번의 Redis 실행으로 읽고 정상 mode에 맞춰 두 index를 함께 복구한다. 활성 상품이 수천 개로 늘면 tick 담당 인스턴스를 나누거나 실행 예정 시각을 기준으로 샤딩해야 한다. 대기자 수가 늘어나는 것만으로는 스케줄러 비용이 증가하지 않는다.

mode와 정책 변경 순서는 Redis `policyRevision`과 같은 hash slot의 fence로 비교한다. OFF hash는 삭제하지 않고 이전 상태를 알 수 있는 표식으로 남기며, active index에 없다는 이유만으로 로컬 상태를 제거하지 않는다. primary index 하나가 유실돼도 shadow index가 재조정 대상을 보존하고, 읽기 시 복구 과정이 양쪽 index를 되살린다. 따라서 늦게 도착한 ON 상태가 최신 OFF를 되돌릴 수 없다. 재조정을 시작할 때 registry의 failure version도 함께 기록한다. 재조정 완료 전에 다른 요청이 더 최신 Redis 실패를 기록했다면 이전 작업의 성공 결과가 상태를 정상으로 되돌리지 못한다. state/fence 손상은 Course별 epoch로 격리한다. 조회를 시작한 뒤 epoch가 바뀌었다면 늦게 도착한 성공·실패 결과가 격리 상태를 바꾸지 못한다.

### 5.1 보호 경계와 mode 동기화

이 구현은 Spring MVC 인터셉터에서 상품 상세 요청이 컨트롤러와 MySQL로 넘어가는 비율을 제한한다. Spring까지 도달한 뒤 실행되므로 로드 밸런서, TLS 종료 지점, WAF가 있다면 이미 그 경계를 지난 요청이다. 따라서 대규모 DDoS, 연결 고갈, 봇 방어를 대신하지 않는다. 운영 환경에서는 CDN·WAF 계층에서 1차로 요청을 제어하고 오리진 우회도 차단해야 한다. 이 gate는 상세 조회에 필요한 DB와 외부 시스템을 보호하는 마지막 방어선으로 사용한다.

정책 변경 Lua는 Redis 상태 변경과 Pub/Sub 발행을 원자적으로 처리하지만, 구독자에게 이벤트가 반드시 전달되는 것까지 보장하지는 않는다. 상세 요청은 로컬 복제 상태를 거치지 않고 Redis의 state/fence를 직접 읽는다. 따라서 원격 이벤트를 놓쳐도 다음 요청이 로컬의 오래된 OFF 상태로 우회하지 않는다. Pub/Sub과 기본 5초 주기의 재조정은 tick 대상, 관리자 화면, 메트릭용 로컬 상태를 동기화한다. 다만 Redis 조회 직전에 이미 OFF로 판정되어 처리 중인 요청을 이후의 ON 명령으로 되돌리지는 못한다. 엣지에서 즉시 차단해야 한다면 CDN·WAF 제어 계층에서 먼저 적용해야 한다.

## 6. 대기표와 보안 경계

쿠키 payload:

```text
version | phase | courseId | generation | queueNumber | issuedAt | expiresAt
```

- HMAC-SHA-256 서명은 상수 시간 비교로 검증한다.
- `HttpOnly`, `SameSite=Lax`, `/api/v1/classes/{courseId}` Path를 사용한다.
- 운영 기본 설정은 내부 요청 scheme과 무관하게 `Secure`를 강제한다. HTTP로 검증해야 하는 local 프로필에서만 이를 끈다.
- QUEUED의 기본 TTL은 마지막 조회부터 다시 계산되는 2시간이다. 각 202 응답은 같은 generation·queueNumber와 새로운 `iat/exp`를 서명한다. 재조회를 중단하면 마지막 응답으로부터 2시간 뒤 만료된다.
- ADMITTED TTL은 `reentryWindowSeconds`이며 기본값은 30초다. Lua는 Redis 발급 시각과 grant의 남은 PTTL을 반환한다. 애플리케이션 처리와 네트워크 왕복에 걸린 시간을 보수적으로 뺀 밀리초 단위 만료 시각을 서명한다. 같은 QUEUED 대기표를 재시도해도 credit을 다시 차감하거나 재진입 시간을 새로 시작하지 않는다.
- v2 payload는 밀리초 단위 epoch를 사용한다. 기존 v1의 초 단위 payload는 기존 대기표가 소진될 때까지 디코딩 호환성만 유지한다. HTTP `Max-Age`는 1초 미만을 올림하지만, 서명된 만료 시각보다 서버의 허용 시간이 길어지지는 않는다.
- 애플리케이션 시계가 Redis 발급 시각과 크게 어긋나면, 빠른 시계는 만료를 앞당긴다. 느린 시계에서 발급 시각이 현재보다 1초 이상 미래로 보이면 요청을 차단한다.
- OFF→ON에서 generation을 증가시켜 과거 ticket을 무효화한다.
- 쿠키 payload는 권한이나 좌석을 부여하지 않고 공개 상세의 일시적인 진입 허가만 증명한다.
- 운영 `WAITING_ROOM_TICKET_SECRET`은 모든 복제본에 동일한 값을 외부 비밀 관리 시스템에서 주입한다. 저장소와 ConfigMap에는 운영 값을 두지 않는다. 현재는 `kid`와 이전 검증 키가 없는 단일 키 방식이므로 무중단 교체를 지원하지 않는다.

AWS 참조 아키텍처는 대기실과 대상 시스템을 분리하고 JWT를 발급한다. 이 프로젝트에서는 같은 Spring HTTP 경계 안에서 입장 허가와 상세 컨트롤러 연결을 모두 처리한다. 따라서 서명된 쿠키와 TTL이 짧은 멱등 Redis grant만 사용하며, 별도의 JWT 서비스나 사용자별 영속 세션 레코드는 두지 않는다. 두 기능을 별도 서비스로 분리하려면 audience, key ID와 교체 절차, 입장 완료·이탈·재사용 방지를 포함한 별도 grant 계약이 필요하다.

현재 범위에서는 쿠키 자체의 복제를 완전히 막지 않는다. 공개 상세 보호를 위해 쿠키를 IP에 강하게 묶으면 NAT·모바일망 변경과 개인정보 문제가 커진다. 구매·좌석 권리는 이 쿠키를 신뢰하지 않으며, 인증된 MySQL 트랜잭션이 다시 판정한다.

## 7. HTTP 계약

대기 응답:

```http
HTTP/1.1 202 Accepted
Retry-After: 2
Cache-Control: no-store, private
Vary: Cookie, Accept
X-Waiting-Room: waiting
Set-Cookie: LK_WAITING_ROOM=...; Path=/api/v1/classes/42; HttpOnly; SameSite=Lax

{
  "status": "WAITING",
  "courseId": 42,
  "generation": 3,
  "queueNumber": 127,
  "servingNumber": 100,
  "eligibilityReached": false,
  "peopleAhead": 26,
  "estimatedWaitSeconds": 2,
  "retryAfterSeconds": 2,
  "admissionWindowSeconds": 30,
  "serverTime": "..."
}
```

`eligibilityReached=true`이지만 credit이 부족한 202 응답은 `peopleAhead=0`과 현재 정책을 기준으로 보수적으로 추정한 대기 시간을 반환한다. 실제 credit 잔량을 외부에 공개하는 것은 아니다. 이때 `peopleAhead=0`은 실제 접속자 가운데 앞선 사람이 없다는 뜻이 아니라 입장을 시도할 수 있는 순번에 도달했다는 뜻이다.

통과하면 원래 Course 응답과 200을 반환하며 관측을 위해 `X-Waiting-Room: admitted` 헤더를 붙인다. 대기실은 예고 없이 ON으로 바뀔 수 있으므로 인터셉터는 mode를 확인하기 전에 OFF 상태의 200 응답을 포함한 모든 상품 상세에 `no-store, private`와 `Vary: Cookie, Accept`를 적용한다. 이렇게 해야 OFF일 때 캐시에 저장된 응답이 이후 ON gate를 우회하지 않고, 한 사용자에게 허용한 200 응답이 다른 사용자에게 재사용되지 않는다. 목록 API에는 이 캐시 정책을 적용하지 않는다.

`GET`과 `HEAD`에는 같은 진입 제어를 적용하며 HEAD의 202 응답에는 본문을 쓰지 않는다. JSON 응답을 허용하지 않는 `Accept`가 들어오면 순번이나 쿠키를 만들기 전에 406을 반환한다. 공유 캐시가 응답 형식을 섞지 않도록 모든 상세 응답에 `Vary: Cookie, Accept`를 적용한다.

## 8. 대기실 활성화와 CloudWatch 연결

로컬에서는 creator 대시보드나 다음 API에서 수동 정책을 바꾼다.

```text
PUT /api/v1/admin/waiting-rooms/{classId}
X-User-Id: <creator>

{"overrideMode":"FORCE_ON","admissionRatePerSecond":20,"burstCapacity":20,"reentryWindowSeconds":30}
```

자동 감시 신호는 별도 endpoint로 전달한다.

```text
PUT /api/v1/admin/waiting-rooms/{classId}/automatic-mode
X-User-Id: <creator>  # 로컬 데모; 운영에서는 service identity로 교체

{"mode":"ON"}
```

최종 mode는 `manualOverride`가 결정권을 가진다. `FORCE_ON`·`FORCE_OFF`가 설정돼 있으면 자동 신호는 `automaticMode`에 최신 값으로 기록되지만 실제 mode를 바꾸지 않는다. 운영자가 `AUTO`로 되돌리면 그 시점의 `automaticMode`를 즉시 따른다. OFF가 되면 issued/serving hash를 삭제하지 않고 OFF tombstone을 남기며 active index에서는 제거한다. 다음 ON에서는 generation을 증가시키고 issued/serving을 0부터 시작해 이전 대기표를 무효화한다.

운영 자동화의 권장 경계:

```text
고해상도 RPS / 응답 시간 / 포화도 메트릭
-> 일정 횟수 연속 충족 조건이 있는 CloudWatch Alarm
-> EventBridge 경보 상태 변경 규칙
-> 인증된 제어용 Lambda 또는 API Destination
-> waiting-room policy API
```

한 번의 측정값만으로 ON/OFF를 바꾸면 임계치 부근에서 상태가 반복해서 전환될 수 있다. 초기 운영안은 ON 임계치를 OFF 임계치보다 높게 두고, ON은 10초 단위 측정값이 2~3회 연속 초과할 때 적용한다. OFF는 더 낮은 임계치에서 최소 5분간 안정된 뒤 적용하며, 최소 ON 유지 시간과 재전환 대기 시간도 둔다. 정확한 수치는 ALB·애플리케이션 RPS, 상세 p99, DB 연결 풀 대기 수, CPU 부하 시험 결과로 정한다.

CloudWatch/EventBridge 리소스와 서비스 인증 정보는 이 로컬 저장소에 만들지 않았다. 운영 연동에서는 creator 헤더 대신 IAM/OIDC 기반 서비스 인증을 사용하고, 요청 감사 기록, 낙관적 정책 버전 검사, 호출 빈도 제한을 추가해야 한다.

## 9. 장애 계약

| 상황 | 동작 | 이유 |
| --- | --- | --- |
| 정상 OFF 또는 state·fence·두 index·JVM 관측 이력이 모두 없는 MISSING | 상세 정상 진행 | MISSING은 최초 미설정으로 간주하지만 Redis 관련 상태의 전면 유실과는 구분할 수 없음 |
| state/fence 한쪽 유실·불일치·손상 | 503 + `Retry-After` | OFF로 합성하지 않음 |
| 둘 다 없지만 active index 또는 해당 JVM의 관측 이력이 존재 | 503 + `Retry-After` | 이전에 확인한 state의 유실을 미설정 OFF로 오판하지 않음 |
| Redis 연결 실패 | ADMITTED·QUEUED를 포함한 모든 상세 503, 해당 tick 실행 조기 중단 | 로컬 상태로 우회해 긴급 ON/OFF 통제를 무력화하지 않음 |
| 정상 grant가 Redis 왕복 중 만료 | 해당 요청만 202 | 정상 만료를 Course 전체의 손상으로 확대하지 않음 |
| 스케줄러 또는 재조정 중 한 Course의 손상 발견 | 상태 변경 거부, 해당 Course를 epoch 기준으로 격리 | 다른 상품은 계속 처리하며 늦은 조회 결과가 CAS로 격리 상태를 바꾸지 못함 |
| primary active index 단독 유실 | shadow index가 전체 동기화 후보를 보존하고 FIND가 두 index 복구 | state/fence가 ON인 상품을 OFF로 오판하지 않음 |
| 재조정 도중 더 최신 Redis 실패 발생 | 이전 동기화 완료가 상태를 정상으로 되돌리지 않음 | failure version 비교로 발생 순서를 보존 |
| ON, 유효 ADMITTED cookie | Redis mode 확인 뒤 남은 TTL 동안 상세 진행 | OFF·장애 시 cookie만으로 우회하지 않음 |
| 스케줄러 중복 실행 | 같은 초 두 번째 Lua는 변경하지 않음 | 여러 인스턴스로 인한 초과 입장 방지 |
| 프로세스 중단 | 다른 인스턴스가 Redis 상태를 기준으로 tick 계속 실행 | 카운터의 최종 기준은 애플리케이션 메모리가 아니라 Redis |
| OFF→ON 재활성화 | generation 증가, counter 초기화 | 이전 대기실 운영에서 발급한 대기표 재사용 방지 |

Compose의 Redis는 AOF `appendfsync everysec`를 사용하지만, 입장 제어 상태가 절대 유실되지 않는다고 보장하지는 않는다. state·fence·두 index와 모든 인스턴스의 high-watermark가 함께 사라진 뒤 전체 애플리케이션이 다시 시작되면 최초 미설정 상태와 구분할 수 없어 상세 요청이 통과할 수 있다. 이후 명시적인 ON/OFF는 Redis microtime epoch를 사용해 과거 generation이 다시 쓰이는 것을 막는다. 그러나 같은 generation의 counter·credit·grant가 이전 값으로 돌아간 경우에는 정상적으로 처리 중이던 응답의 순서 변경과 완전히 구분할 수 없어 순번이나 입장 한도가 재사용될 수 있다. 이 상황까지 복구하려면 Redis 밖에 운영자가 지정한 mode/epoch를 영속적으로 저장하고 대기표 키를 복구하는 절차가 필요하다. 운영 환경에서는 Redis 복제·장애 조치·영속성 정책을 대상으로 별도의 부하 시험과 장애 시험을 수행해야 한다.

## 10. 운영 UI와 관측성

`/admin/waiting-room.html`은 다음 상태를 제공한다.

- creator ID 연결과 소유권 오류
- 활성 대기실 수, 아직 입장 가능 순번에 도달하지 않은 수, serving 경계, 전체 입장률
- 상품별 최종 mode, 자동 mode, 수동 override, generation, issued, serving, `notYetEligibleCount`, rate/burst/reentry
- 상태를 확인할 수 없는 항목의 `UNKNOWN` mode, 값이 없는 counter, 저장소 장애 지속 경고
- OPEN 상품의 수동·자동 ON, 모든 소유 상품의 수동 OFF, `AUTO` 복귀와 정책 변경 결과 미리보기
- 로딩·빈 결과·오래된 데이터·오류·성공 상태와 2초 자동 새로고침
- 응답당 최대 100건과 cursor 기반 다음 페이지 계약

`/store/course.html?id={id}`는 실제 202 응답, HttpOnly 쿠키, `Retry-After + jitter`, 네트워크 백오프를 거쳐 상세와 수강 신청 흐름을 보여준다. 서버가 반환한 문자열은 `textContent`로만 렌더링해 상품 제목이나 설명에 포함된 HTML을 실행하지 않는다.

카디널리티가 낮은 메트릭:

```text
liveklass_waiting_room_tickets_issued_total
liveklass_waiting_room_admissions_total
liveklass_waiting_room_admissions_throttled_total
liveklass_waiting_room_responses_waiting_total
liveklass_waiting_room_store_failures_total
liveklass_waiting_room_policy_changes_total
liveklass_waiting_room_mode_events_dropped_total
liveklass_waiting_room_rooms_active
liveklass_waiting_room_users_not_yet_eligible
liveklass_waiting_room_registry_sync_age_seconds
liveklass_waiting_room_registry_reconciliation_duration_seconds
```

`courseId`를 메트릭 label로 사용하지 않는다. 상품별 상세 분석은 조회 건수를 제한한 관리자 조회 모델과 구조화 로그로 제공한다.

## 11. 검증

자동 TC, 연결된 메서드, 실행 결과와 미검증 범위는 [04 TC와 검증 결과](04_TC_검증.md)를 기준으로 한다. 로컬 정확성 테스트만으로 수십만 클라이언트의 open-loop 부하나 Redis 장애 조치를 검증할 수는 없다. 운영 전에는 예상 RPS와 클라이언트 재시도를 포함한 k6/Gatling 시험으로 입장 허용률별 오리진 p95/p99, Redis 초당 연산 수, 대역폭, 재연결 집중 현상을 측정한다.

## 12. 공개 참고자료

- [AWS Virtual Waiting Room 중단 안내와 이전 참조 아키텍처](https://aws.amazon.com/solutions/implementations/virtual-waiting-room-on-aws/)
- [AWS/SeatGeek 공개 virtual waiting room architecture](https://aws.amazon.com/blogs/architecture/build-a-virtual-waiting-room-with-amazon-dynamodb-and-aws-lambda-at-seatgeek/)
- [Cloudflare Waiting Room 개요와 threshold](https://developers.cloudflare.com/waiting-room/about/)
- [Cloudflare 대기실 쿠키](https://developers.cloudflare.com/waiting-room/reference/waiting-room-cookie/)
- [Cloudflare 활성 세션 제어](https://developers.cloudflare.com/waiting-room/how-to/control-user-session/)
- [LiveKlass 상품 상세 구성](https://guide-kr.liveklass.com/729c7a52-db4f-829d-8e86-017dbd3cf1bb)
- [LiveKlass 콘텐츠 유형과 순서](https://guide-kr.liveklass.com/b2ac7a52-db4f-828f-ba40-018fb7c0e402)
- [LiveKlass 판매 조건과 품절 대기 분리](https://guide-kr.liveklass.com/c78c7a52-db4f-83f2-993e-01a47dfe2339)

공개 자료만으로 각 기업의 내부 구현 전체를 확인할 수는 없다. 이 문서는 공개된 순번 카운터, 쿠키, 엣지 진입 제어 원칙을 현재 요구사항과 기술 스택에 맞게 적용했다.
