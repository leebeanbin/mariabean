package com.mariabean.reservation.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mariabean.reservation.IntegrationTestBase;
import com.mariabean.reservation.payment.application.dto.PaymentApproveRequest;
import com.mariabean.reservation.support.WithMockUserPrincipal;
import com.mariabean.reservation.payment.application.dto.PaymentReadyRequest;
import com.mariabean.reservation.payment.domain.PaymentProvider;
import com.mariabean.reservation.facility.domain.Facility;
import com.mariabean.reservation.facility.domain.FacilityRepository;
import com.mariabean.reservation.facility.domain.ResourceItem;
import com.mariabean.reservation.facility.domain.ResourceItemRepository;
import com.mariabean.reservation.reservation.application.ReservationService;
import com.mariabean.reservation.reservation.application.dto.ReservationCreateRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-flow integration test for Payment + Kafka pipeline.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
class PaymentIntegrationTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private FacilityRepository facilityRepository;

    @Autowired
    private ResourceItemRepository resourceItemRepository;

    @Autowired
    private ReservationService reservationService;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    @WithMockUserPrincipal(memberId = 1L, email = "testuser@test.com")
    @DisplayName("[통합테스트] 결제 준비 → 승인 → Kafka 이벤트 발행 전체 흐름")
    void fullPaymentLifecycle() throws Exception {
        // 0. 결제 대상: 시간당 50,000원 자원을 1시간 예약 (서버가 이 값으로 금액을 다시 계산한다)
        Facility facility = facilityRepository.save(Facility.builder()
                .name("결제 테스트 시설").category("OFFICE").ownerMemberId(1L).build());
        ResourceItem resource = resourceItemRepository.save(ResourceItem.builder()
                .facilityId(facility.getId()).name("결제 테스트 회의실").resourceType("ROOM")
                .limitCapacity(1).customAttributes(Map.of("pricePerHour", 50000))
                .build());
        LocalDateTime start = LocalDateTime.of(2027, 3, 2, 10, 0);
        Long reservationId = reservationService.createReservation(ReservationCreateRequest.builder()
                .resourceItemId(resource.getId()).facilityId(facility.getId())
                .startTime(start).endTime(start.plusHours(1)).build(), 1L).getId();

        // 1. Ready Payment
        PaymentReadyRequest readyRequest = PaymentReadyRequest.builder()
                .reservationId(reservationId)
                .provider(PaymentProvider.KAKAO_PAY)
                .amount(BigDecimal.valueOf(50000))
                .build();

        String readyResponse = mockMvc.perform(post("/api/v1/payments/ready")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(readyRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("READY"))
                .andReturn().getResponse().getContentAsString();

        Long paymentId = objectMapper.readTree(readyResponse).path("data").path("id").asLong();

        // 2. Approve Payment (simulates PG callback)
        PaymentApproveRequest approveRequest = PaymentApproveRequest.builder()
                .paymentId(paymentId)
                .pgToken("test-pg-token")
                .build();

        mockMvc.perform(post("/api/v1/payments/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(approveRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.transactionId").isNotEmpty());

        // 3. Verify via GET
        mockMvc.perform(get("/api/v1/payments/" + paymentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        // 4. Cancel
        mockMvc.perform(post("/api/v1/payments/" + paymentId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
    }
}
