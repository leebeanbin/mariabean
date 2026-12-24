package com.mariabean.reservation.integration;

import com.mariabean.reservation.IntegrationTestBase;
import com.mariabean.reservation.event.outbox.application.OutboxService;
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
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * 락은 커밋이 끝난 뒤에 풀려야 한다.
 * 커밋 직전에 300 ms를 일부러 끼워 넣는다. 락이 커밋보다 먼저 풀리면, 기다리던 요청이 그 사이에
 * 락을 잡고 아직 커밋되지 않은 예약을 못 본 채 같은 시간대를 또 예약한다(이중 예약). 결과가 매번 같다.
 */
@SpringBootTest
@Tag("integration")
class ReservationLockCommitOrderIntegrationTest extends IntegrationTestBase {

    private static final long COMMIT_DELAY_MS = 300;

    @Autowired
    private ReservationService reservationService;

    @Autowired
    private ReservationRepository reservationRepository;

    @SpyBean
    private OutboxService outboxService;

    @Test
    @DisplayName("[통합테스트] 커밋이 느려도 같은 시간대 동시 예약은 1건만 남는다")
    void slowCommit_doesNotLetASecondBookingIn() throws Exception {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    try {
                        Thread.sleep(COMMIT_DELAY_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            return null;
        }).when(outboxService).saveEvent(anyString(), anyString(), anyString(), any());

        String resourceId = "commit-order-res";
        LocalDateTime start = LocalDateTime.of(2027, 6, 1, 10, 0);
        LocalDateTime end = start.plusHours(1);
        ReservationCreateRequest request = ReservationCreateRequest.builder()
                .resourceItemId(resourceId).facilityId("commit-order-fac")
                .startTime(start).endTime(end).build();

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger ok = new AtomicInteger();
        try {
            for (int t = 0; t < threads; t++) {
                long memberId = 2000L + t;
                pool.submit(() -> {
                    try {
                        go.await();
                        reservationService.createReservation(request, memberId);
                        ok.incrementAndGet();
                    } catch (BusinessException ignored) {
                        // lock timeout or capacity exceeded: both are a correct refusal
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            go.countDown();
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        long stored = reservationRepository.countConflictingReservations(
                resourceId, List.of(ReservationStatus.PENDING, ReservationStatus.CONFIRMED), start, end);
        assertThat(stored).as("bookings stored for one slot").isEqualTo(1);
        assertThat(ok.get()).as("requests that reported success").isEqualTo(1);
    }
}
