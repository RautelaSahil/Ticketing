package com.ticketing.scheduler;

import com.mongodb.client.result.UpdateResult;
import com.ticketing.config.BookingProperties;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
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
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScheduleFailureWorkerTest {

    @Mock
    private MongoOperations mongoOperations;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private NotificationRepository notificationRepository;

    private BookingProperties bookingProperties;
    private Clock fixedClock;
    private ScheduleFailureWorker worker;

    // Fixed now: 12:00:00 UTC
    private final Instant now = Instant.parse("2026-11-10T12:00:00Z");

    @BeforeEach
    void setUp() {
        bookingProperties = new BookingProperties();
        bookingProperties.setCancellationCutoffMinutes(10);

        fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        worker = new ScheduleFailureWorker(
                fixedClock,
                mongoOperations,
                reservationRepository,
                notificationRepository,
                bookingProperties
        );

        // Default mock for round closing and notification cleanup
        UpdateResult emptyResult = UpdateResult.acknowledged(0, 0L, null);
        lenient().when(mongoOperations.updateMulti(any(Query.class), any(Update.class), eq(ClaimRound.class)))
                .thenReturn(emptyResult);
        lenient().when(mongoOperations.updateMulti(any(Query.class), any(Update.class), eq(Notification.class)))
                .thenReturn(emptyResult);
    }

    @Test
    @DisplayName("Does nothing when no SCHEDULED reservations reach the 10-minute cutoff")
    void worker_noOverdueScheduled_doesNothing() {
        // Cutoff threshold is now + 10m = 12:10:00 UTC
        Instant cutoffThreshold = now.plus(Duration.ofMinutes(10));

        when(reservationRepository.findByStatusAndSlotStartLessThanEqual(
                ReservationStatus.SCHEDULED, cutoffThreshold))
                .thenReturn(List.of());

        int processed = worker.processScheduleFailuresAndCloseRounds();

        assertThat(processed).isZero();
        verify(notificationRepository, never()).insert(any(Notification.class));
        verify(mongoOperations, never()).updateFirst(any(Query.class), any(Update.class), eq(Reservation.class));
    }

    @Test
    @DisplayName("At exactly slotStart - 10m, inserts SCHEDULE_FAILURE notice and transitions reservation to FAILED")
    void worker_atCutoff_createsNoticeAndTransitionsToFailed() {
        // Slot is at 12:10:00 UTC (exactly 10 mins away from now = 12:00:00 UTC)
        Instant slotStart = now.plus(Duration.ofMinutes(10));
        Instant cutoffThreshold = now.plus(Duration.ofMinutes(10));

        Reservation overdueScheduled = Reservation.builder()
                .id("res-sched-1")
                .userId("u-bob")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByStatusAndSlotStartLessThanEqual(
                ReservationStatus.SCHEDULED, cutoffThreshold))
                .thenReturn(List.of(overdueScheduled));

        UpdateResult successResult = UpdateResult.acknowledged(1, 1L, null);
        when(mongoOperations.updateFirst(any(Query.class), any(Update.class), eq(Reservation.class)))
                .thenReturn(successResult);

        int processed = worker.processScheduleFailuresAndCloseRounds();

        assertThat(processed).isEqualTo(1);

        // Verify notification insert
        ArgumentCaptor<Notification> notifCaptor = ArgumentCaptor.forClass(Notification.class);
        verify(notificationRepository).insert(notifCaptor.capture());
        Notification capturedNotif = notifCaptor.getValue();

        assertThat(capturedNotif.getUserId()).isEqualTo("u-bob");
        assertThat(capturedNotif.getRoomId()).isEqualTo("room-1");
        assertThat(capturedNotif.getSlotStart()).isEqualTo(slotStart);
        assertThat(capturedNotif.getType()).isEqualTo(NotificationType.SCHEDULE_FAILURE);
        assertThat(capturedNotif.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(capturedNotif.getRoundId()).isNull();
        assertThat(capturedNotif.getExpiresAt()).isNull();

        // Verify conditional update query
        verify(mongoOperations).updateFirst(any(Query.class), any(Update.class), eq(Reservation.class));
    }

    @Test
    @DisplayName("Handles DuplicateKeyException gracefully and still transitions reservation to FAILED")
    void worker_duplicateKeyOnInsert_continuesAndUpdatesReservation() {
        Instant slotStart = now.plus(Duration.ofMinutes(10));
        Instant cutoffThreshold = now.plus(Duration.ofMinutes(10));

        Reservation overdueScheduled = Reservation.builder()
                .id("res-sched-2")
                .userId("u-bob")
                .roomId("room-1")
                .slotStart(slotStart)
                .status(ReservationStatus.SCHEDULED)
                .build();

        when(reservationRepository.findByStatusAndSlotStartLessThanEqual(
                ReservationStatus.SCHEDULED, cutoffThreshold))
                .thenReturn(List.of(overdueScheduled));

        when(notificationRepository.insert(any(Notification.class)))
                .thenThrow(new DuplicateKeyException("uniq_failure_once"));

        UpdateResult successResult = UpdateResult.acknowledged(1, 1L, null);
        when(mongoOperations.updateFirst(any(Query.class), any(Update.class), eq(Reservation.class)))
                .thenReturn(successResult);

        int processed = worker.processScheduleFailuresAndCloseRounds();

        assertThat(processed).isEqualTo(1);
        verify(mongoOperations).updateFirst(any(Query.class), any(Update.class), eq(Reservation.class));
    }

    @Test
    @DisplayName("Closes expired ClaimRounds and invalidates leftover CLAIM_OPPORTUNITY notifications")
    void worker_closesExpiredRoundsAndNotifs() {
        Instant cutoffThreshold = now.plus(Duration.ofMinutes(10));
        when(reservationRepository.findByStatusAndSlotStartLessThanEqual(
                ReservationStatus.SCHEDULED, cutoffThreshold))
                .thenReturn(List.of());

        UpdateResult closedRoundsResult = UpdateResult.acknowledged(2, 2L, null);
        when(mongoOperations.updateMulti(any(Query.class), any(Update.class), eq(ClaimRound.class)))
                .thenReturn(closedRoundsResult);

        UpdateResult expiredNotifsResult = UpdateResult.acknowledged(3, 3L, null);
        when(mongoOperations.updateMulti(any(Query.class), any(Update.class), eq(Notification.class)))
                .thenReturn(expiredNotifsResult);

        worker.processScheduleFailuresAndCloseRounds();

        verify(mongoOperations).updateMulti(any(Query.class), any(Update.class), eq(ClaimRound.class));
        verify(mongoOperations).updateMulti(any(Query.class), any(Update.class), eq(Notification.class));
    }
}
