# Kubernetes 배포 구성

이 디렉터리는 애플리케이션 이미지를 Kubernetes에 배치하기 위한 특정 클라우드에 종속되지 않은
Kustomize 기본 구성이다. 현재 코드가 제공하는 graceful shutdown과 Actuator probe를
Pod 실행 설정에 반영하고 검증할 수 있는 출발점을 제공한다.

## 포함 범위

- replica 2개와 `maxUnavailable: 0`인 순차 업데이트 가용성 설정
- startup, liveness, readiness probe의 역할 분리
- 비루트 사용자, 읽기 전용 루트 파일 시스템, capability 제거, seccomp
- 애플리케이션의 graceful shutdown 시간보다 긴 30초 종료 유예
- 리소스 한도, 호스트 단위 topology spread, PodDisruptionBudget
- 저장소에 운영 비밀값을 보관하지 않는 외부 Secret 계약

MySQL, Redis, Ingress, 인증서, HPA, 모니터링 CRD는 포함하지 않는다. 이 항목은 클라우드,
CNI, ingress class, 부하 시험 결과와 조직의 운영 정책을 반영한 overlay에서 구성해야 한다.

## 배포 전 필수 입력

배포 시스템이나 비밀값 관리 도구는 `liveklass-runtime-secrets` Secret에 다음 키를 생성해야 한다.
Secret은 애플리케이션과 같은 namespace에 둔다.

| 키 | 계약 |
| --- | --- |
| `DB_URL` | TLS가 적용된 MySQL writer JDBC URL, UTC 세션 옵션 포함 |
| `DB_USERNAME`, `DB_PASSWORD` | 애플리케이션용 최소 권한 계정 정보 |
| `REDIS_HOST`, `REDIS_PORT` | TLS를 제공하는 관리형 Redis primary endpoint |
| `REDIS_USERNAME`, `REDIS_PASSWORD` | 관리형 Redis ACL 계정 정보 (`REDIS_USERNAME`은 일반적으로 `default`) |
| `WAITING_ROOM_TICKET_SECRET` | 모든 replica가 공유하는 충분히 긴 HMAC 비밀키 |

기본 프로필은 데모용 헤더 인증을 허용하지 않는다. 실제 운영에서 변경 API와 관리자 API를
사용하려면 운영용 인증 어댑터를 먼저 연결해야 한다. 연결 전에는 요청을 거부한다.

ConfigMap과 Secret의 환경변수는 Pod 시작 시점에 주입된다. 값을 바꿨다면 배포 시스템이
`kubectl rollout restart deployment/liveklass-enrollment` 실행과 rollout 상태 확인을 함께 수행해야 한다.
Secret을 교체할 때도 같은 재시작 절차를 적용하며 이전 계정 정보와 새 계정 정보를 함께 사용할 수 있는지 먼저 확인한다.

## 이미지와 overlay

기본 구성의 `liveklass-enrollment:0.1.0`은 렌더링 확인을 위한 자리표시자다. 환경별 overlay에서 CI가
생성한 변경 불가능한 이미지 digest로 반드시 치환한다.

```yaml
images:
  - name: liveklass-enrollment
    newName: registry.example.com/liveklass-enrollment
    digest: sha256:replace-with-ci-produced-digest
```

렌더링 결과는 cluster를 변경하지 않고 확인할 수 있다.

```bash
kubectl kustomize deploy/k8s/base
```

## Probe의 의미

- startup/liveness는 `/actuator/health/liveness`만 사용하며 외부 DB·Redis 장애로 Pod를
  재시작하지 않는다.
- readiness는 `/actuator/health/readiness`를 사용한다. 대기실을 켠 인스턴스는 최초
  전체 모드 동기화가 끝날 때까지 트래픽을 받지 않는다.
- 최초 동기화 뒤 일시적인 Redis 장애가 발생해도 기존 Pod 전체를 즉시 트래픽 대상에서 제외하지 않고
  요청별 차단 정책으로 처리한다.

## 운영 전 남은 결정

- Flyway는 현재 애플리케이션 시작 시 실행된다. 순차 배포에는 이전 버전과 호환되는
  expand/contract migration만 허용한다. migration 전용 산출물이 마련되기 전에는
  Kubernetes migration Job을 두지 않는다.
- `/actuator/prometheus`는 인증 경계 안에 있다. OIDC, mTLS 또는 별도 내부 관리
  endpoint가 정해지기 전에는 ServiceMonitor를 추가하지 않는다.
- CPU HPA만으로는 인기 Course row의 경합이나 DB connection 처리량을 판단할 수 없다. 개방형 부하 시험으로
  DB connection 한도를 정한 뒤 overlay에서 추가한다.
- Redis 3-master cluster/failover와 MySQL failover·commit 결과를 알 수 없는 상황은 아직 운영 환경과
  유사한 환경에서 검증하지 않았다.

더 자세한 운영 계약과 장애 대응은 [운영·배포 가이드](../../docs/05_운영_배포.md)에 있다.
