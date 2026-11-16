package com.ticketing.service;

import com.ticketing.config.BookingProperties;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
import com.ticketing.repository.ClaimRoundRepository;
import com.ticketing.repository.NotificationRepository;
import com.ticketing.repository.ReservationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ClaimRoundServiceTest {

    @Mock
    private ClaimRoundRepository claimRoundRepository;

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private ClaimTransactionalService claimTransactionalService;

    private BookingProperties bookingProperties;
    private Clock fixedClock;
    private ClaimRoundService claimRoundService;

    // Fixed now: 12:00:00 UTC
    private final Instant now = Instant.parse("2026-11-10T12:00:00Z");

    @BeforeEach
    void setUp() {
        bookingProperties = new BookingProperties();
        bookingProperties.setCancellationCutoffMinutes(10);
        bookingProperties.setClaimRoundDurationMinutes(2);

        fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        claimRoundService = new ClaimRoundService(
                claimRoundRepository,
                notificationRepository,
                reservationRepository,
                claimTransactionalService,
                bookingProperties,
                fixedClock
        );
    }

    @Test
    @DisplayName("Does not open round if no SCHEDULED reservations exist")
    void openRound_noQueuedUsers_returnsEmpty() {
        Instant slotStart = now.plus(Duration.ofMinutes(30));

        when(reservationRepository.findByRoomIdInAndSlotStartAndStatus(
                List.of("room-1"), slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(List.of());

        Optional<ClaimRound> round = claimRoundService.openRoundIfQueuePresent("room-1", slotStart);

        assertThat(round).isEmpty();
        verify(claimRoundRepository, never()).insert(any(ClaimRound.class));
    }

    @Test
    @DisplayName("Opens round with min(now + 2m, slotStart - 10m) expiry when queued users exist")
    void openRound_withQueuedUsers_succeeds() {
        // Slot is at 12:30 (30 mins away)
        Instant slotStart = now.plus(Duration.ofMinutes(30));

        Reservation queuedUser = Reservation.builder()
                .id("res-sched-1")
                .roomId("room-1")
                .userId("u-bob")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByRoomIdInAndSlotStartAndStatus(
                List.of("room-1"), slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(List.of(queuedUser));

        ClaimRound saved = ClaimRound.builder()
                .id("round-1")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .createdAt(now)
                .expiresAt(now.plus(Duration.ofMinutes(2)))
                .build();

        when(claimRoundRepository.insert(any(ClaimRound.class))).thenReturn(saved);

        Optional<ClaimRound> result = claimRoundService.openRoundIfQueuePresent("room-1", slotStart);

        assertThat(result).isPresent();
        assertThat(result.get().getId()).isEqualTo("round-1");
        assertThat(result.get().getStatus()).isEqualTo(ClaimRoundStatus.OPEN);

        ArgumentCaptor<ClaimRound> captor = ArgumentCaptor.forClass(ClaimRound.class);
        verify(claimRoundRepository).insert(captor.capture());
        ClaimRound captured = captor.getValue();

        assertThat(captured.getRoomId()).isEqualTo("room-1");
        assertThat(captured.getSlotStart()).isEqualTo(slotStart);
        // Expiry should be now + 2 minutes (12:02), since 12:02 < 12:20 (slotStart - 10m)
        assertThat(captured.getExpiresAt()).isEqualTo(now.plus(Duration.ofMinutes(2)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Notification>> notifCaptor = ArgumentCaptor.forClass(List.class);
        verify(notificationRepository).saveAll(notifCaptor.capture());
        List<Notification> capturedNotifs = notifCaptor.getValue();
        assertThat(capturedNotifs).hasSize(1);
        Notification notif = capturedNotifs.get(0);
        assertThat(notif.getUserId()).isEqualTo("u-bob");
        assertThat(notif.getRoomId()).isEqualTo("room-1");
        assertThat(notif.getSlotStart()).isEqualTo(slotStart);
        assertThat(notif.getType()).isEqualTo(NotificationType.CLAIM_OPPORTUNITY);
        assertThat(notif.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(notif.getRoundId()).isEqualTo("round-1");
        assertThat(notif.getExpiresAt()).isEqualTo(now.plus(Duration.ofMinutes(2)));
    }

    @Test
    @DisplayName("Caps round expiry at slotStart - 10m when slot is close (e.g. 11 mins away)")
    void openRound_closeSlot_capsExpiryAt10mCutoff() {
        // Slot is at 12:11 (11 mins away)
        // now + 2m would be 12:02, but slotStart - 10m is 12:01
        Instant slotStart = now.plus(Duration.ofMinutes(11));

        Reservation queuedUser = Reservation.builder()
                .id("res-sched-1")
                .roomId("room-1")
                .userId("u-bob")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByRoomIdInAndSlotStartAndStatus(
                List.of("room-1"), slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(List.of(queuedUser));

        ClaimRound saved = ClaimRound.builder()
                .id("round-2")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .createdAt(now)
                .expiresAt(slotStart.minus(Duration.ofMinutes(10)))
                .build();

        when(claimRoundRepository.insert(any(ClaimRound.class))).thenReturn(saved);

        Optional<ClaimRound> result = claimRoundService.openRoundIfQueuePresent("room-1", slotStart);

        assertThat(result).isPresent();

        ArgumentCaptor<ClaimRound> captor = ArgumentCaptor.forClass(ClaimRound.class);
        verify(claimRoundRepository).insert(captor.capture());
        ClaimRound captured = captor.getValue();

        // Must cap at 12:01:00 UTC (slotStart - 10m)
        assertThat(captured.getExpiresAt()).isEqualTo(slotStart.minus(Duration.ofMinutes(10)));
    }

    @Test
    @DisplayName("Handles race condition if round already opened by concurrent cancel")
    void openRound_duplicateKey_returnsExistingOpenRound() {
        Instant slotStart = now.plus(Duration.ofMinutes(30));

        Reservation queuedUser = Reservation.builder()
                .id("res-sched-1")
                .roomId("room-1")
                .userId("u-bob")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByRoomIdInAndSlotStartAndStatus(
                List.of("room-1"), slotStart, ReservationStatus.SCHEDULED))
                .thenReturn(List.of(queuedUser));

        ClaimRound existingRound = ClaimRound.builder()
                .id("round-existing")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .build();

        when(claimRoundRepository.insert(any(ClaimRound.class)))
                .thenThrow(new DuplicateKeyException("uniq_open_round_room_slot"));
        when(claimRoundRepository.findByRoomIdAndSlotStartAndStatus("room-1", slotStart, ClaimRoundStatus.OPEN))
                .thenReturn(Optional.of(existingRound));

        Optional<ClaimRound> result = claimRoundService.openRoundIfQueuePresent("room-1", slotStart);

        assertThat(result).isPresent();
        assertThat(result.get().getId()).isEqualTo("round-existing");
    }
}
