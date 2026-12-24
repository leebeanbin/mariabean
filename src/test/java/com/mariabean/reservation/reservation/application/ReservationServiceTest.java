package com.mariabean.reservation.reservation.application;

import com.mariabean.reservation.reservation.application.dto.ReservationCreateRequest;
import com.mariabean.reservation.reservation.application.dto.ReservationRescheduleRequest;
import com.mariabean.reservation.global.exception.BusinessException;
import com.mariabean.reservation.global.exception.ErrorCode;
import com.mariabean.reservation.reservation.domain.Reservation;
import com.mariabean.reservation.reservation.domain.ReservationStatus;
import com.mariabean.reservation.reservation.domain.ReservationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.mariabean.reservation.event.outbox.application.OutboxService;
import com.mariabean.reservation.auth.domain.UserPrincipal;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

        @InjectMocks
        private ReservationService reservationService;

        @Mock
        private ReservationRepository reservationRepository;

        @Mock
        private RedissonClient redissonClient;

        @Mock
        private RLock rLock;

        @Mock
        private OutboxService outboxService;

        @Mock
        private PlatformTransactionManager transactionManager;

        @Test
        @DisplayName("다른 시간으로 옮길 때, 그 시간에 다른 예약이 있으면 거부한다")
        void rescheduleReservation_toSlotTakenByAnotherBooking_isRejected() throws InterruptedException {
                // 10:00–11:00 활성 예약을 14:00–15:00으로 옮기려는데, 14:00–15:00에는 이미 다른 예약이 1건 있다.
                // 새 시간대와 겹치지 않으므로 충돌 수 1은 '자기 자신'이 아니라 다른 사람의 예약이다.
                Reservation mine = Reservation.builder()
                                .id(7L).memberId(100L).resourceItemId("res-1").facilityId("fac-1")
                                .startTime(LocalDateTime.of(2026, 3, 7, 10, 0))
                                .endTime(LocalDateTime.of(2026, 3, 7, 11, 0))
                                .status(ReservationStatus.CONFIRMED)
                                .build();
                ReservationRescheduleRequest request = ReservationRescheduleRequest.builder()
                                .newStartTime(LocalDateTime.of(2026, 3, 7, 14, 0))
                                .newEndTime(LocalDateTime.of(2026, 3, 7, 15, 0))
                                .build();
                given(reservationRepository.findById(7L)).willReturn(Optional.of(mine));
                given(redissonClient.getLock(anyString())).willReturn(rLock);
                given(rLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).willReturn(true);
                given(rLock.isHeldByCurrentThread()).willReturn(true);
                given(reservationRepository.countConflictingReservations(anyString(), anyList(), any(), any()))
                                .willReturn(1L);

                assertThatThrownBy(() -> reservationService.rescheduleReservation(7L, request))
                                .isInstanceOf(BusinessException.class)
                                .extracting("errorCode").isEqualTo(ErrorCode.RESERVATION_CAPACITY_EXCEEDED);
                verify(rLock).unlock();
        }

        @Test
        @DisplayName("겹치는 시간으로 조금 옮길 때는 자기 자신만 겹치면 허용한다")
        void rescheduleReservation_overlappingOwnSlot_isAllowed() throws InterruptedException {
                Reservation mine = Reservation.builder()
                                .id(8L).memberId(100L).resourceItemId("res-1").facilityId("fac-1")
                                .startTime(LocalDateTime.of(2026, 3, 7, 10, 0))
                                .endTime(LocalDateTime.of(2026, 3, 7, 11, 0))
                                .status(ReservationStatus.CONFIRMED)
                                .build();
                ReservationRescheduleRequest request = ReservationRescheduleRequest.builder()
                                .newStartTime(LocalDateTime.of(2026, 3, 7, 10, 30))
                                .newEndTime(LocalDateTime.of(2026, 3, 7, 11, 30))
                                .build();
                given(reservationRepository.findById(8L)).willReturn(Optional.of(mine));
                given(redissonClient.getLock(anyString())).willReturn(rLock);
                given(rLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).willReturn(true);
                given(rLock.isHeldByCurrentThread()).willReturn(true);
                given(reservationRepository.countConflictingReservations(anyString(), anyList(), any(), any()))
                                .willReturn(1L);
                given(reservationRepository.update(any(Reservation.class))).willAnswer(inv -> inv.getArgument(0));

                Reservation result = reservationService.rescheduleReservation(8L, request);

                assertThat(result.getStartTime()).isEqualTo(LocalDateTime.of(2026, 3, 7, 10, 30));
        }

        @Test
        @DisplayName("예약 생성 시 분산 락 획득 후 정상 저장된다")
        void createReservation_success() throws InterruptedException {
                // given
                ReservationCreateRequest request = ReservationCreateRequest.builder()
                                .resourceItemId("res-1")
                                .facilityId("fac-1")
                                .startTime(LocalDateTime.of(2026, 3, 7, 10, 0))
                                .endTime(LocalDateTime.of(2026, 3, 7, 11, 0))
                                .build();

                given(redissonClient.getLock(anyString())).willReturn(rLock);
                given(rLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).willReturn(true);
                given(rLock.isHeldByCurrentThread()).willReturn(true);

                Reservation savedReservation = Reservation.builder()
                                .id(1L).memberId(100L)
                                .resourceItemId("res-1").facilityId("fac-1")
                                .startTime(request.getStartTime()).endTime(request.getEndTime())
                                .status(ReservationStatus.PENDING)
                                .build();
                given(reservationRepository.countConflictingReservations(anyString(), anyList(), any(), any()))
                                .willReturn(0L);
                given(reservationRepository.save(any(Reservation.class))).willReturn(savedReservation);

                // when
                Reservation result = reservationService.createReservation(request, 100L);

                // then
                assertThat(result.getId()).isEqualTo(1L);
                assertThat(result.getStatus()).isEqualTo(ReservationStatus.PENDING);
                verify(rLock).unlock();
        }

        @Test
        @DisplayName("분산 락 획득 실패 시 RESERVATION_LOCK_FAILED 예외 발생")
        void createReservation_lockFailed() throws InterruptedException {
                // given
                ReservationCreateRequest request = ReservationCreateRequest.builder()
                                .resourceItemId("res-1")
                                .facilityId("fac-1")
                                .startTime(LocalDateTime.of(2026, 3, 7, 10, 0))
                                .endTime(LocalDateTime.of(2026, 3, 7, 11, 0))
                                .build();

                given(redissonClient.getLock(anyString())).willReturn(rLock);
                given(rLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).willReturn(false);

                // when & then
                assertThatThrownBy(() -> reservationService.createReservation(request, 100L))
                                .isInstanceOf(BusinessException.class)
                                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.RESERVATION_LOCK_FAILED);
        }

        @Test
        @DisplayName("존재하는 예약을 정상적으로 확정할 수 있다")
        void confirmReservation_success() {
                // given
                Reservation pendingReservation = Reservation.builder()
                                .id(1L).memberId(100L).resourceItemId("res-1").facilityId("fac-1")
                                .startTime(LocalDateTime.now()).endTime(LocalDateTime.now().plusHours(1))
                                .status(ReservationStatus.PENDING)
                                .build();

                given(reservationRepository.getById(1L)).willReturn(pendingReservation);
                given(reservationRepository.update(any(Reservation.class))).willAnswer(inv -> inv.getArgument(0));

                // when
                Reservation result = reservationService.confirmReservation(1L);

                // then
                assertThat(result.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        }

        @Test
        @DisplayName("존재하지 않는 예약 확정 시 RESERVATION_NOT_FOUND 예외")
        void confirmReservation_notFound() {
                given(reservationRepository.getById(999L))
                                .willThrow(new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));

                assertThatThrownBy(() -> reservationService.confirmReservation(999L))
                                .isInstanceOf(BusinessException.class)
                                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.RESERVATION_NOT_FOUND);
        }

        @Test
        @DisplayName("예약 취소가 정상적으로 처리된다")
        void cancelReservation_success() {
                Reservation reservation = Reservation.builder()
                                .id(1L).memberId(100L).resourceItemId("res-1").facilityId("fac-1")
                                .startTime(LocalDateTime.now()).endTime(LocalDateTime.now().plusHours(1))
                                .status(ReservationStatus.PENDING)
                                .build();

                given(reservationRepository.getById(1L)).willReturn(reservation);
                given(reservationRepository.update(any(Reservation.class))).willAnswer(inv -> inv.getArgument(0));

                setSecurityContext(100L);

                Reservation result = reservationService.cancelReservation(1L);
                assertThat(result.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
        }

        private void setSecurityContext(Long memberId) {
                UserPrincipal principal = new UserPrincipal(memberId, "test@test.com",
                                java.util.Collections.singleton(new SimpleGrantedAuthority("ROLE_USER")));
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        }
}
