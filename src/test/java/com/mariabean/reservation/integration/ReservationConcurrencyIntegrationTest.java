package com.mariabean.reservation.integration;

import com.mariabean.reservation.IntegrationTestBase;
import com.mariabean.reservation.global.exception.BusinessException;
import com.mariabean.reservation.reservation.application.ReservationService;
import com.mariabean.reservation.reservation.application.dto.ReservationCreateRequest;
import com.mariabean.reservation.reservation.domain.ReservationRepository;
import com.mariabean.reservation.reservation.domain.ReservationStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 같은 자원·같은 시간대에 동시에 예약이 몰려도 DB에 남는 예약은 1건이어야 한다.
 * 실제 Redis(Redisson 락)와 PostgreSQL(트랜잭션)을 띄워서, 락 해제와 커밋 사이의 틈까지 검증한다.
 */
@SpringBootTest
@Tag("integration")
class ReservationConcurrencyIntegrationTest extends IntegrationTestBase {

    private static final int THREADS = 12;
    private static final int ROUNDS = 300;  // ~4 s; the race showed up about once in 900 rounds before the fix
    private static final List<ReservationStatus> ACTIVE =
            List.of(ReservationStatus.PENDING, ReservationStatus.CONFIRMED);

    @Autowired
    private ReservationService reservationService;

    @Autowired
    private ReservationRepository reservationRepository;

    @Test
    @DisplayName("[통합테스트] 동시 예약 12건 × 300회 — 매 회 DB에 남는 예약은 정확히 1건")
    void concurrentRequestsForSameSlot_leaveExactlyOneReservation() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<String> doubleBooked = new ArrayList<>();
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String resourceId = "concurrency-res-" + round;
                LocalDateTime start = LocalDateTime.of(2027, 1, 1, 9, 0).plusDays(round);
                LocalDateTime end = start.plusHours(1);
                ReservationCreateRequest request = ReservationCreateRequest.builder()
                        .resourceItemId(resourceId)
                        .facilityId("concurrency-fac")
                        .startTime(start)
                        .endTime(end)
                        .build();

                CountDownLatch ready = new CountDownLatch(THREADS);
                CountDownLatch go = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(THREADS);
                AtomicInteger ok = new AtomicInteger();
                AtomicInteger rejected = new AtomicInteger();
                for (int t = 0; t < THREADS; t++) {
                    long memberId = 1000L + t;
                    pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                            reservationService.createReservation(request, memberId);
                            ok.incrementAndGet();
                        } catch (BusinessException e) {
                            rejected.incrementAndGet();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                ready.await();
                go.countDown();
                assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();

                long stored = reservationRepository.countConflictingReservations(resourceId, ACTIVE, start, end);
                if (stored != 1 || ok.get() != 1) {
                    doubleBooked.add("round " + round + ": stored=" + stored + " ok=" + ok.get()
                            + " rejected=" + rejected.get());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(doubleBooked).as("rounds where the slot did not end with exactly one booking").isEmpty();
    }
}
