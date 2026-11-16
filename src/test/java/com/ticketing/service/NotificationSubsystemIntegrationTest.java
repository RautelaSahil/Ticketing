package com.ticketing.service;

import com.ticketing.dto.ClaimSlotRequest;
import com.ticketing.dto.ClaimSlotResponse;
import com.ticketing.dto.FutureBookRequest;
import com.ticketing.dto.NotificationDto;
import com.ticketing.dto.NotificationInboxResponse;
import com.ticketing.exception.ResourceConflictException;
import com.ticketing.exception.ResourceNotFoundException;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
import com.ticketing.model.Room;
import com.ticketing.repository.ClaimRoundRepository;
import com.ticketing.repository.NotificationRepository;
import com.ticketing.repository.ReservationRepository;
import com.ticketing.repository.RoomRepository;
import com.ticketing.scheduler.ScheduleFailureWorker;
import com.ticketing.security.UserPrincipal;
import com.ticketing.util.TimeSlotUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class NotificationSubsystemIntegrationTest {

    @Autowired
    private CancelService cancelService;

    @Autowired
    private ClaimRoundService claimRoundService;

    @Autowired
    private FutureBookingService futureBookingService;

    @Autowired
    private NotificationService notificationService;

    @Autowired
    private ScheduleFailureWorker scheduleFailureWorker;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private ClaimRoundRepository claimRoundRepository;

    @Autowired
    private NotificationRepository notificationRepository;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private MongoTemplate mongoTemplate;

    private static final String TEST_ROOM_ID = "room-notif-integration-test";
    private Room testRoom;

    private UserPrincipal alice;
    private UserPrincipal bob;
    private UserPrincipal charlie;
    private UserPrincipal david;
    private UserPrincipal eve;

    @BeforeEach
    void setUp() {
        cleanUp();

        testRoom = Room.builder()
                .id(TEST_ROOM_ID)
                .roomNumber("ROOM-NOTIF-888")
                .capacity(8)
                .active(true)
                .build();
        roomRepository.save(testRoom);

        alice = new UserPrincipal("u-notif-alice", "alice", "Alice", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        bob = new UserPrincipal("u-notif-bob", "bob", "Bob", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        charlie = new UserPrincipal("u-notif-charlie", "charlie", "Charlie", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        david = new UserPrincipal("u-notif-david", "david", "David", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        eve = new UserPrincipal("u-notif-eve", "eve", "Eve", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    private void cleanUp() {
        mongoTemplate.remove(new Query(Criteria.where("roomId").is(TEST_ROOM_ID)), Reservation.class);
        mongoTemplate.remove(new Query(Criteria.where("roomId").is(TEST_ROOM_ID)), ClaimRound.class);
        mongoTemplate.remove(new Query(Criteria.where("roomId").is(TEST_ROOM_ID)), Notification.class);
        roomRepository.deleteById(TEST_ROOM_ID);
    }

    @Test
    @DisplayName("Releasing a slot with 3 queued users creates 3 notifications sharing 1 roundId, and winner invalidates others")
    void releasingContestedSlot_createsNotifications_andClaimInvalidatesOthers() {
        // Target slot: 35 minutes in the future (safely > 10m cutoff)
        Instant now = Instant.now();
        Instant nextBoundary = TimeSlotUtils.getNextIntervalStart(now);
        Instant targetSlot = nextBoundary.plus(Duration.ofMinutes(35));

        // 1. Alice directly books the slot
        var aliceResp = futureBookingService.reserveFutureSlot(
                new FutureBookRequest(TEST_ROOM_ID, targetSlot), alice);
        assertThat(aliceResp.getStatus()).isEqualTo(ReservationStatus.BOOKED);

        // 2. Bob, Charlie, and David queue as SCHEDULED
        var bobResp = futureBookingService.reserveFutureSlot(
                new FutureBookRequest(TEST_ROOM_ID, targetSlot), bob);
        assertThat(bobResp.getStatus()).isEqualTo(ReservationStatus.SCHEDULED);

        var charlieResp = futureBookingService.reserveFutureSlot(
                new FutureBookRequest(TEST_ROOM_ID, targetSlot), charlie);
        assertThat(charlieResp.getStatus()).isEqualTo(ReservationStatus.SCHEDULED);

        var davidResp = futureBookingService.reserveFutureSlot(
                new FutureBookRequest(TEST_ROOM_ID, targetSlot), david);
        assertThat(davidResp.getStatus()).isEqualTo(ReservationStatus.SCHEDULED);

        // 3. Alice cancels her BOOKED reservation (> 10m prior)
        var cancelResp = cancelService.cancelReservation(aliceResp.getReservationId(), alice);
        assertThat(cancelResp.getPreviousStatus()).isEqualTo(ReservationStatus.BOOKED);

        // Verify ClaimRound was created
        Optional<ClaimRound> roundOpt = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, targetSlot, ClaimRoundStatus.OPEN);
        assertThat(roundOpt).isPresent();
        ClaimRound round = roundOpt.get();

        // 4. Verify exactly 3 CLAIM_OPPORTUNITY notifications exist, sharing the roundId
        List<Notification> notifs = mongoTemplate.find(
                new Query(Criteria.where("roundId").is(round.getId())),
                Notification.class
        );
        assertThat(notifs).hasSize(3);

        List<String> notifiedUserIds = notifs.stream().map(n -> n.getUserId()).toList();
        assertThat(notifiedUserIds).containsExactlyInAnyOrder(bob.getId(), charlie.getId(), david.getId());

        for (Notification n : notifs) {
            assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
            assertThat(n.getType()).isEqualTo(NotificationType.CLAIM_OPPORTUNITY);
            assertThat(n.getExpiresAt()).isEqualTo(round.getExpiresAt());
        }

        // 5. Bob claims the slot
        ClaimSlotResponse claimResponse = claimRoundService.claimSlot(
                new ClaimSlotRequest(TEST_ROOM_ID, targetSlot), bob);
        assertThat(claimResponse.getStatus()).isEqualTo(ReservationStatus.BOOKED);

        // 6. Verify notification status transitions: Bob is CLAIMED, others are EXPIRED
        Notification bobNotif = mongoTemplate.find(
                new Query(Criteria.where("roundId").is(round.getId()).and("userId").is(bob.getId())),
                Notification.class
        ).get(0);
        assertThat(bobNotif.getStatus()).isEqualTo(NotificationStatus.CLAIMED);

        List<Notification> loserNotifs = mongoTemplate.find(
                new Query(Criteria.where("roundId").is(round.getId()).and("userId").in(List.of(charlie.getId(), david.getId()))),
                Notification.class
        );
        assertThat(loserNotifs).hasSize(2);
        for (Notification loserN : loserNotifs) {
            assertThat(loserN.getStatus()).isEqualTo(NotificationStatus.EXPIRED);
        }

        // 7. Charlie attempts to claim afterward -> 409 Conflict, notifications unchanged
        assertThatThrownBy(() -> claimRoundService.claimSlot(new ClaimSlotRequest(TEST_ROOM_ID, targetSlot), charlie))
                .isInstanceOf(ResourceConflictException.class);
    }

    @Test
    @DisplayName("ScheduleFailureWorker transitions overdue SCHEDULED to FAILED and creates SCHEDULE_FAILURE notice")
    void worker_transitionsOverdueScheduledToFailed_andDispatchesNotice() {
        Instant now = Instant.now();
        Instant nextBoundary = TimeSlotUtils.getNextIntervalStart(now);
        // Slot is within the 10m cutoff (e.g. 5 minutes from now)
        Instant nearSlot = nextBoundary;

        // Directly insert an overdue SCHEDULED reservation
        Reservation overdueScheduled = Reservation.builder()
                .userId(eve.getId())
                .roomId(TEST_ROOM_ID)
                .slotStart(nearSlot)
                .slotEnd(nearSlot.plus(Duration.ofMinutes(5)))
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now.minusSeconds(300))
                .updatedAt(now.minusSeconds(300))
                .build();
        reservationRepository.save(overdueScheduled);

        // Run worker
        int processedCount = scheduleFailureWorker.processScheduleFailuresAndCloseRounds();
        assertThat(processedCount).isGreaterThanOrEqualTo(1);

        // Verify reservation transitioned to FAILED
        Reservation updatedRes = reservationRepository.findById(overdueScheduled.getId()).orElseThrow();
        assertThat(updatedRes.getStatus()).isEqualTo(ReservationStatus.FAILED);

        // Verify permanent SCHEDULE_FAILURE notice created
        List<Notification> failureNotifs = mongoTemplate.find(
                new Query(Criteria.where("userId").is(eve.getId())
                        .and("type").is(NotificationType.SCHEDULE_FAILURE)
                        .and("roomId").is(TEST_ROOM_ID)),
                Notification.class
        );
        assertThat(failureNotifs).hasSize(1);
        Notification notif = failureNotifs.get(0);
        assertThat(notif.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(notif.getExpiresAt()).isNull();

        // Worker run 2: Idempotency check -> 0 additional modifications
        int secondRunCount = scheduleFailureWorker.processScheduleFailuresAndCloseRounds();
        assertThat(secondRunCount).isZero();
    }

    @Test
    @DisplayName("Partial unique index prevents duplicate SCHEDULE_FAILURE but allows multiple CLAIM_OPPORTUNITY")
    void partialUniqueIndex_enforcesFailureIdempotency() {
        Instant now = Instant.now();
        Instant slot = TimeSlotUtils.getNextIntervalStart(now).plus(Duration.ofMinutes(40));

        Notification failure1 = Notification.builder()
                .userId(alice.getId())
                .roomId(TEST_ROOM_ID)
                .slotStart(slot)
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.PENDING)
                .createdAt(now)
                .build();
        notificationRepository.insert(failure1);

        // Second failure notice for same user, room, slot -> MUST THROW DuplicateKeyException
        Notification failure2 = Notification.builder()
                .userId(alice.getId())
                .roomId(TEST_ROOM_ID)
                .slotStart(slot)
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.PENDING)
                .createdAt(now)
                .build();
        assertThatThrownBy(() -> notificationRepository.insert(failure2))
                .isInstanceOf(DuplicateKeyException.class);

        // But multiple CLAIM_OPPORTUNITY notices for same user, room, slot (e.g. cascading rounds) ARE ALLOWED!
        Notification claim1 = Notification.builder()
                .userId(alice.getId())
                .roomId(TEST_ROOM_ID)
                .slotStart(slot)
                .type(NotificationType.CLAIM_OPPORTUNITY)
                .status(NotificationStatus.EXPIRED)
                .roundId("round-alpha")
                .createdAt(now)
                .expiresAt(now.plusSeconds(120))
                .build();
        notificationRepository.insert(claim1);

        Notification claim2 = Notification.builder()
                .userId(alice.getId())
                .roomId(TEST_ROOM_ID)
                .slotStart(slot)
                .type(NotificationType.CLAIM_OPPORTUNITY)
                .status(NotificationStatus.PENDING)
                .roundId("round-beta")
                .createdAt(now.plusSeconds(30))
                .expiresAt(now.plusSeconds(150))
                .build();
        // Should succeed without index collision!
        Notification savedClaim2 = notificationRepository.insert(claim2);
        assertThat(savedClaim2.getId()).isNotNull();
    }

    @Test
    @DisplayName("Inbox correctly reports notifications and enforces cross-user read privacy")
    void inbox_and_readPrivacyChecks() {
        Instant now = Instant.now();
        Instant slot = TimeSlotUtils.getNextIntervalStart(now).plus(Duration.ofMinutes(50));

        // Insert failure notification for Alice
        Notification aliceFailure = Notification.builder()
                .userId(alice.getId())
                .roomId(TEST_ROOM_ID)
                .slotStart(slot)
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.PENDING)
                .createdAt(now)
                .build();
        notificationRepository.insert(aliceFailure);

        // Alice checks inbox
        NotificationInboxResponse inbox = notificationService.getInbox(alice);
        assertThat(inbox.getUnreadCount()).isGreaterThanOrEqualTo(1);
        assertThat(inbox.getNotifications().stream().anyMatch(n -> n.getRoomNumber().equals("ROOM-NOTIF-888"))).isTrue();

        // Bob attempts to mark Alice's notification as read -> 404 Not Found (privacy guard)
        assertThatThrownBy(() -> notificationService.markAsRead(aliceFailure.getId(), bob))
                .isInstanceOf(ResourceNotFoundException.class);

        // Alice marks her own notification as read
        NotificationDto updatedDto = notificationService.markAsRead(aliceFailure.getId(), alice);
        assertThat(updatedDto.getStatus()).isEqualTo(NotificationStatus.READ);
        assertThat(updatedDto.isRead()).isTrue();
    }
}
