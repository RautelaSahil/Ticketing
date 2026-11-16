package com.ticketing.service;

import com.ticketing.dto.ClaimSlotRequest;
import com.ticketing.dto.ClaimSlotResponse;
import com.ticketing.exception.ResourceConflictException;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import com.ticketing.model.Notification;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
import com.ticketing.model.Room;
import com.ticketing.repository.ClaimRoundRepository;
import com.ticketing.repository.ReservationRepository;
import com.ticketing.repository.RoomRepository;
import com.ticketing.security.UserPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ClaimTransactionalServiceTest {

    @Mock
    private MongoTemplate mongoTemplate;

    @Mock
    private ClaimRoundRepository claimRoundRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private RoomRepository roomRepository;

    private Clock fixedClock;
    private ClaimTransactionalService claimTransactionalService;

    // Fixed now: 12:00:00 UTC
    private final Instant now = Instant.parse("2026-11-10T12:00:00Z");
    private final Instant slotStart = Instant.parse("2026-11-10T12:30:00Z");
    private final Instant expiresAt = Instant.parse("2026-11-10T12:02:00Z");

    private UserPrincipal alice;

    @BeforeEach
    void setUp() {
        fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        claimTransactionalService = new ClaimTransactionalService(
                mongoTemplate,
                claimRoundRepository,
                reservationRepository,
                roomRepository,
                fixedClock
        );

        alice = new UserPrincipal("u-alice", "alice", "Alice", "pass",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test
    @DisplayName("Throws 409 when user does not hold a SCHEDULED reservation for this slot")
    void claimSlot_notScheduled_throwsConflict() {
        ClaimSlotRequest request = new ClaimSlotRequest("room-1", slotStart);

        when(reservationRepository.findByUserIdAndRoomIdAndSlotStartAndStatus(
                alice.getId(), "room-1", slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> claimTransactionalService.claimSlotInTransaction(request, alice))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("do not hold an active waiting list entry");
    }

    @Test
    @DisplayName("Throws 409 when no OPEN round exists for this slot")
    void claimSlot_noOpenRound_throwsConflict() {
        ClaimSlotRequest request = new ClaimSlotRequest("room-1", slotStart);

        Reservation scheduledRes = Reservation.builder()
                .id("res-sched-1")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByUserIdAndRoomIdAndSlotStartAndStatus(
                alice.getId(), "room-1", slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(Optional.of(scheduledRes));

        when(claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                "room-1", slotStart, ClaimRoundStatus.OPEN))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> claimTransactionalService.claimSlotInTransaction(request, alice))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("No open claim round exists");
    }

    @Test
    @DisplayName("Throws 409 when the claim round has expired")
    void claimSlot_expiredRound_throwsConflict() {
        ClaimSlotRequest request = new ClaimSlotRequest("room-1", slotStart);

        Reservation scheduledRes = Reservation.builder()
                .id("res-sched-1")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByUserIdAndRoomIdAndSlotStartAndStatus(
                alice.getId(), "room-1", slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(Optional.of(scheduledRes));

        // Round expired 1 minute ago (11:59:00 UTC)
        ClaimRound expiredRound = ClaimRound.builder()
                .id("round-1")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .expiresAt(now.minusSeconds(60))
                .build();

        when(claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                "room-1", slotStart, ClaimRoundStatus.OPEN))
                .thenReturn(Optional.of(expiredRound));

        assertThatThrownBy(() -> claimTransactionalService.claimSlotInTransaction(request, alice))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("claim window for this slot has expired");
    }

    @Test
    @DisplayName("Throws 409 when another queued user won the race on the ClaimRound update")
    void claimSlot_lostRaceOnRound_throwsConflict() {
        ClaimSlotRequest request = new ClaimSlotRequest("room-1", slotStart);

        Reservation scheduledRes = Reservation.builder()
                .id("res-sched-1")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByUserIdAndRoomIdAndSlotStartAndStatus(
                alice.getId(), "room-1", slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(Optional.of(scheduledRes));

        ClaimRound activeRound = ClaimRound.builder()
                .id("round-1")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .expiresAt(expiresAt)
                .build();

        when(claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                "room-1", slotStart, ClaimRoundStatus.OPEN))
                .thenReturn(Optional.of(activeRound));

        Room room = Room.builder().id("room-1").roomNumber("101").build();
        when(roomRepository.findById("room-1")).thenReturn(Optional.of(room));

        // findAndModify returns null because another concurrent transaction claimed it first
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), eq(ClaimRound.class)))
                .thenReturn(null);

        assertThatThrownBy(() -> claimTransactionalService.claimSlotInTransaction(request, alice))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("just claimed by another queued user");
    }

    @Test
    @DisplayName("Successfully claims slot and promotes SCHEDULED reservation to BOOKED")
    void claimSlot_success() {
        ClaimSlotRequest request = new ClaimSlotRequest("room-1", slotStart);

        Reservation scheduledRes = Reservation.builder()
                .id("res-sched-1")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .slotEnd(slotStart.plus(Duration.ofMinutes(5)))
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByUserIdAndRoomIdAndSlotStartAndStatus(
                alice.getId(), "room-1", slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(Optional.of(scheduledRes));

        ClaimRound activeRound = ClaimRound.builder()
                .id("round-1")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .expiresAt(expiresAt)
                .build();

        when(claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                "room-1", slotStart, ClaimRoundStatus.OPEN))
                .thenReturn(Optional.of(activeRound));

        Room room = Room.builder().id("room-1").roomNumber("101").build();
        when(roomRepository.findById("room-1")).thenReturn(Optional.of(room));

        ClaimRound claimedRound = ClaimRound.builder()
                .id("round-1")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.CLAIMED)
                .winnerUserId(alice.getId())
                .build();

        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), eq(ClaimRound.class)))
                .thenReturn(claimedRound);

        ClaimSlotResponse response = claimTransactionalService.claimSlotInTransaction(request, alice);

        assertThat(response.getReservationId()).isEqualTo("res-sched-1");
        assertThat(response.getRoundId()).isEqualTo("round-1");
        assertThat(response.getRoomNumber()).isEqualTo("101");
        assertThat(response.getStatus()).isEqualTo(ReservationStatus.BOOKED);
        assertThat(response.getMessage()).contains("Slot successfully claimed");

        assertThat(scheduledRes.getStatus()).isEqualTo(ReservationStatus.BOOKED);
        verify(mongoTemplate).save(scheduledRes);
        verify(mongoTemplate).updateFirst(any(Query.class), any(Update.class), eq(Notification.class));
        verify(mongoTemplate).updateMulti(any(Query.class), any(Update.class), eq(Notification.class));
    }
}
