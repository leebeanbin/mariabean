# 예약 부하 테스트 (k6)

`reservation.js`는 `POST /api/v1/reservations`에 두 단계로 부하를 겁니다.

| 단계 | 내용 | 통과 조건 |
|---|---|---|
| contention | `VUS`명이 같은 자원·같은 시간대를 동시에 예약, 이를 `SLOTS`번 반복 | 시간대마다 정확히 1건 성공(200), 나머지는 409(정원 초과) 또는 429(락 대기 초과) |
| throughput | 초당 `RATE`건을 `DURATION` 동안, 요청마다 다른 자원에 예약 (경합 없음) | p95 < 500 ms, 실패율 < 1% |

테스트가 끝나면 `double-bookings.sql`로 DB를 직접 확인합니다. 겹치는 활성 예약이 0행이어야 합니다.

## 실행

토큰은 스크립트가 앱과 같은 HS256 비밀키(`JWT_SECRET`)로 직접 서명하므로 OAuth 로그인이 필요 없습니다.
**로컬 전용 임시 비밀키**로 앱을 띄우세요.

```bash
# 1) 인프라: 예약 경로에는 Ollama가 필요 없습니다
docker compose up -d postgres mongo redis elasticsearch
docker compose --profile kafka up -d kafka

# 2) 앱: 루트 README "IntelliJ 환경 변수"와 같은 값으로 띄우되, jwtSecret만 로컬 임시 값으로
#    (예: jwtSecret=local-load-test-secret-at-least-32-bytes)

# 3) 부하 테스트 (k6 설치 없이 Docker로)
docker run --rm -v "$PWD/loadtest:/scripts" grafana/k6:0.54.0 run \
  -e BASE_URL=http://host.docker.internal:8080 \
  -e JWT_SECRET=local-load-test-secret-at-least-32-bytes \
  /scripts/reservation.js

# 4) 이중 예약 확인 (0행이어야 함)
docker compose exec -T postgres psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" < loadtest/double-bookings.sql
```

조절할 수 있는 값: `VUS`(기본 30), `SLOTS`(20), `RATE`(50), `DURATION`(30s), `THROUGHPUT_START`(40s).

## 결과 (2026-12-23, 로컬 1대)

환경: MacBook(Apple Silicon, 16 GB), 앱 JVM 1개(`-Xmx1g`), PostgreSQL 16·Redis 7·Kafka·ES·Mongo는 Docker.
네트워크 왕복이 없는 로컬 수치이므로 절대값보다 **수정 전후 비교**에 의미가 있습니다.

### 이중 예약: 락 해제 순서 수정 전후

같은 조건(동시 100명 × 100개 시간대)으로 반복했습니다. 수정 전 코드는 `17546b4^`입니다.

| | 실행 | 시간대 | 이중 예약된 시간대 | k6 결과 |
|---|---|---|---|---|
| 수정 전 | 4회 | 400 | **8** (2회 실행에서 발생: 2, 6) | 2회 실패 |
| 수정 후 | 3회 | 300 | **0** | 모두 통과 |

동시 30명일 때는 수정 전 코드도 150개 시간대에서 이중 예약이 나오지 않았습니다. 락이 풀리고 커밋되기까지의
틈이 짧아서, HTTP를 거치면 동시성이 충분히 높을 때만 드러납니다. 그래서 회귀 방지는 커밋 직전에 지연을 넣어
매번 재현하는 통합 테스트(`ReservationLockCommitOrderIntegrationTest`)가 맡고, 부하 테스트는 실제 HTTP 경로에서도
같은 결론이 나는지 확인하는 역할입니다. 자세한 경위는 [케이스 스터디](../docs/CASE_STUDY_DOUBLE_BOOKING.md).

### 기본 설정 실행 (수정 후 코드)

| 지표 | 값 |
|---|---|
| contention: 동시 30명 × 20개 시간대 | 성공 20 / 거절 580, 이중 예약 0 |
| throughput: 초당 50건 × 30초 (1,501건) | 실패 0%, 중앙값 10.6 ms, p95 20.9 ms, 최대 44.8 ms |
| 전체 요청 | 2,101건 |
