# 케이스 스터디: 실패할 수 없던 테스트와 이중 예약

> 요약: 동시성 테스트는 늘 초록색이었지만, 그 테스트는 실패할 수 없는 구조였습니다.
> 실제 Redis·PostgreSQL로 다시 시험하자 이중 예약이 재현됐고, 원인은 "락 해제가 커밋보다 먼저"라는
> 순서 문제였습니다. 같은 과정에서 예약 변경 버그 하나와, 앱이 아예 뜨지 않던 설정 버그 하나를 더 찾았습니다.

| | 고치기 전 | 고친 뒤 |
|---|---|---|
| 12건 동시 요청 × 900회 | **1회 이중 예약** | 900회 모두 1건 |
| 커밋 300 ms 지연, 4건 동시 | **4건 모두 예약** | 1건만 예약 |
| 다른 사람 시간대로 예약 변경 | **허용됨** | 거절 |
| 애플리케이션 기동 | **실패** | 정상 |
| CI에서 도는 통합 테스트 | 0개 | 5개 (Testcontainers) |

---

## 1. 출발점: 초록색이지만 아무것도 증명하지 않는 테스트

예약 생성은 Redisson 분산 락으로 보호되고 있었고, 이를 검증하는 `ReservationConcurrencyTest`가 있었습니다.
테스트는 이렇게 생겼습니다.

```java
// 삭제한 ReservationConcurrencyTest에서 요지만 옮김
given(rLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
        .willReturn(true)    // first call succeeds
        .willReturn(false);  // all subsequent calls fail
given(reservationRepository.countConflictingReservations(anyString(), anyList(), any(), any()))
        .willReturn(0L);     // DB도 Mock: 충돌은 언제나 0건
// ... 여러 스레드로 createReservation 호출 ...
assertThat(successCount.get()).isLessThanOrEqualTo(1);
```

"첫 번째만 락을 얻는다"고 Mock에 정해 놓고 "1건 이하만 성공했다"를 확인합니다. DB 조회도 Mock이라 충돌은 늘 0건입니다. 결과를 입력으로 넣었으니
서비스 코드가 무엇을 하든 통과합니다. 이 테스트로는 실제 락이나 트랜잭션, DB가 어떻게 움직이는지 알 수 없습니다.

**판단:** Mock을 고치는 대신 진짜 인프라로 시험하기로 했습니다. 프로젝트에 이미 Testcontainers 기반
`IntegrationTestBase`(PostgreSQL, Redis, Kafka, Elasticsearch)가 있었는데, 이 통합 테스트들은 한 번도
통과한 적이 없었습니다. 그것부터 살렸습니다(3장).

## 2. 이중 예약 재현

### 스트레스 테스트

`ReservationConcurrencyIntegrationTest`에서 같은 자원, 같은 시간대에 12개 스레드가 동시에 예약하고,
매 라운드 DB에 남은 활성 예약 수를 셉니다. 300라운드짜리 테스트를 세 번, 총 900회 돌렸습니다.

결과: **900회 중 1회 이중 예약**(같은 시간대에 2건 저장). 드물지만 실제로 일어났습니다.

### 왜 일어났나

수정 전 코드의 흐름입니다.

```java
@Transactional
public Reservation createReservation(...) {
    RLock lock = redissonClient.getLock(LOCK_PREFIX + resourceItemId);
    lock.tryLock(3, 5, SECONDS);
    try {
        long conflicts = repository.countConflictingReservations(...);
        if (conflicts >= 1) throw ...;
        return repository.save(reservation);
    } finally {
        lock.unlock();          // ← 여기서 락이 풀림
    }
}                               // ← 커밋은 메서드가 끝난 "뒤" 프록시가 수행
```

`@Transactional`은 메서드를 감싼 프록시가 메서드가 끝난 뒤 커밋합니다. 그런데 락은 메서드 안의
`finally`에서 이미 풀립니다. 그 사이 짧은 틈에 일어나는 일:

```mermaid
sequenceDiagram
    participant A as 요청 A
    participant R as Redis 락
    participant DB as PostgreSQL
    participant B as 요청 B
    A->>R: tryLock (획득)
    B->>R: tryLock (대기)
    A->>DB: 충돌 조회 → 0건
    A->>DB: INSERT (아직 커밋 전)
    A->>R: unlock (finally)
    R-->>B: 락 획득
    B->>DB: 충돌 조회 → 0건 (A의 INSERT가 안 보임)
    A->>DB: COMMIT
    B->>DB: INSERT + COMMIT
    Note over DB: 같은 시간대 2건
```

B가 조회할 때 A의 예약은 커밋되지 않아 보이지 않습니다(READ COMMITTED). 락이 보호해야 할 구간,
즉 "조회 → 저장 → 커밋"이 실제로는 커밋 직전에서 끊겨 있었습니다.

### 우연을 결정적인 재현으로

900회 중 1회는 원인을 확신하기에도, 회귀 테스트로 쓰기에도 약합니다. 그래서 틈을 일부러 넓혔습니다.
`ReservationLockCommitOrderIntegrationTest`는 `@SpyBean OutboxService`에 `TransactionSynchronization.beforeCommit`
훅을 등록해 **커밋 직전에 300 ms를 끼워 넣습니다.** 락이 커밋보다 먼저 풀린다면 기다리던 요청이 전부 그 틈에
들어옵니다.

결과: **4건 동시 요청 중 4건 모두 예약.** 가설대로였고, 이제 매번 같은 결과가 나옵니다.
이 테스트는 고치기 전 코드에서 반드시 실패하고, 고친 뒤에는 반드시 통과합니다.

### 수정

락을 트랜잭션 **바깥**에서 잡고, 트랜잭션이 커밋된 **뒤에** 풉니다.

```java
public Reservation createReservation(ReservationCreateRequest request, Long memberId) {
    return withSlotLock(request.getResourceItemId(), () -> { /* 조회 → 검증 → 저장 → outbox */ });
}

private <T> T withSlotLock(String resourceItemId, Supplier<T> work) {
    RLock lock = redissonClient.getLock(LOCK_PREFIX + resourceItemId);
    boolean acquired = lock.tryLock(LOCK_WAIT_TIME, LOCK_LEASE_TIME, TimeUnit.SECONDS);
    if (!acquired) throw new BusinessException(ErrorCode.RESERVATION_LOCK_FAILED);
    try {
        return new TransactionTemplate(transactionManager).execute(status -> work.get()); // 여기서 커밋까지 끝남
    } finally {
        if (lock.isHeldByCurrentThread()) lock.unlock();
    }
}
```

메서드에서 `@Transactional`을 떼고 `TransactionTemplate`으로 경계를 코드에 드러냈습니다. 같은 클래스 안에서
`@Transactional` 메서드를 부르는 방식은 프록시를 거치지 않아 트랜잭션이 걸리지 않기 때문에, 명시적인 템플릿이 더
안전합니다. 예약 변경(`rescheduleReservation`)도 같은 `withSlotLock`을 씁니다.

**결과:** 스트레스 테스트 900회 모두 1건, 커밋 지연 테스트 4건 중 1건만 성공.

## 3. 덤으로 찾은 두 가지

### 앱이 뜨지 않았다

통합 테스트를 살리는 과정에서 컨텍스트가 계속 실패했습니다. 테스트 설정 문제(테스트용 `application.yml`이
H2 방언을 덮어써 PostgreSQL enum DDL이 깨짐, `jwt.secret` 자리표시자 미해결)를 고치고 나서도 남은 원인이
있었습니다. 메모 기능의 `UserPlaceMemoRepository`가 `@EnableJpaRepositories`의 `basePackages` 밖에 있어서
빈이 만들어지지 않았던 것입니다. **테스트만이 아니라 애플리케이션 자체가 기동하지 않는 상태**였습니다.

CI는 단위 테스트만 돌렸고, 단위 테스트는 스프링 컨텍스트를 띄우지 않으니 아무도 몰랐습니다.
스캔 범위에 패키지를 추가하고, 통합 테스트를 별도 CI 잡(`./gradlew integrationTest`)으로 올렸습니다.

### 예약 변경이 남의 예약을 '자기 자신'으로 셌다

예약 변경은 새 시간대의 충돌 수를 센 뒤, 활성 예약이면 충돌 1건은 무조건 자기 자신이라고 보고 빼 주었습니다.
하지만 10–11시 예약을 14–15시로 옮기면 원래 시간은 새 시간과 겹치지 않으므로, 세어진 1건은 **다른 사람의
예약**입니다. 그래도 통과해 버렸습니다.

```java
boolean countsItself = reservation.isActive()
        && reservation.getStartTime().isBefore(newEnd)
        && reservation.getEndTime().isAfter(newStart);
if (conflictCount > (countsItself ? 1 : 0)) throw ...;
```

원래 시간이 새 시간과 겹칠 때만 자기 자신을 뺍니다. "남의 시간대로 옮기면 거절", "자기 시간과 일부 겹치게
옮기면 허용" 두 단위 테스트를 추가했고, 앞의 것은 수정 전 코드에서 실패하는 것을 확인했습니다.

## 4. 남은 한계 (알고 있는 것)

- **락 임대 시간(5초).** Redisson의 lease time이 지나면 락은 자동으로 풀립니다. 트랜잭션이 5초를 넘기면
  같은 틈이 다시 생깁니다. 예약 트랜잭션은 조회 한 번과 INSERT 두 번(예약, outbox)이라 보통은 5초에 한참 못 미치지만, DB가 느려지는 순간까지 보장하지는 못합니다.
- **DB 수준 보장 없음.** 최종 방어선은 PostgreSQL 배제 제약(`EXCLUDE USING gist (resource_item_id WITH =,
  tsrange(start_time, end_time) WITH &&)`)입니다. 락이 어떤 이유로 실패해도 두 번째 INSERT가 DB에서 거절됩니다.
  스키마를 `ddl-auto: update`로 관리하고 있어, 마이그레이션 도구(Flyway) 도입과 함께 넣는 것이 다음 단계입니다.

## 5. 배운 것

1. **테스트가 실패할 수 있는지부터 본다.** 고치기 전 코드에서 실패하지 않는 테스트는 아무것도 지키지 않습니다.
   이번에 추가한 테스트는 모두 수정 전 코드에서 실패하는 것을 확인했습니다.
2. **드문 경쟁 조건은 틈을 넓혀 결정적으로 만든다.** 900회 중 1회를 기다리는 대신 `beforeCommit`에 지연을
   넣어 4건 중 4건으로 만들자, 원인 확인과 회귀 방지가 한 번에 됐습니다.
3. **락의 범위는 커밋까지다.** 분산 락과 `@Transactional`을 함께 쓸 때는 "락 해제가 커밋 뒤인가"를 따로 확인해야
   합니다. 어노테이션은 그 순서를 코드에서 감춥니다.
4. **CI가 돌리지 않는 테스트는 없는 테스트다.** 통합 테스트가 있었지만 CI에 없어서, 앱이 뜨지 않는 상태가
   그대로 main에 있었습니다.

---

관련 커밋: `30e0276`(리포지토리 스캔) · `05a25b4`(통합 테스트 복구) · `17546b4`(락/커밋 순서) ·
`7599b3d`(예약 변경 충돌) · `7a39132`(CI 통합 테스트 잡)

## 부록: HTTP 부하 테스트로 다시 확인

통합 테스트는 서비스 메서드를 직접 부릅니다. 실제 HTTP 경로(필터, JWT 인증, 커넥션 풀)에서도 같은 결론인지
k6로 확인했습니다([loadtest/](../loadtest/README.md)). 동시 100명 × 시간대 100개:

| | 실행 | 이중 예약된 시간대 |
|---|---|---|
| 수정 전 (`17546b4^`) | 4회, 400개 | **8** |
| 수정 후 | 3회, 300개 | **0** |

동시 30명에서는 수정 전 코드도 150개 시간대에서 문제가 드러나지 않았습니다. 부하 테스트만으로는 이 버그를
놓치기 쉽다는 뜻이고, 결정적으로 재현하는 통합 테스트가 필요한 이유이기도 합니다.
