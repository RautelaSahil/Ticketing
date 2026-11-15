package com.ticketing.service;

import com.ticketing.dto.ClaimSlotRequest;
import com.ticketing.dto.ClaimSlotResponse;
import com.ticketing.dto.FutureBookRequest;
import com.ticketing.dto.FutureBookingResponse;
import com.ticketing.exception.ResourceConflictException;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
import com.ticketing.model.Room;
import com.ticketing.repository.ClaimRoundRepository;
import com.ticketing.repository.ReservationRepository;
import com.ticketing.repository.RoomRepository;
import com.ticketing.security.UserPrincipal;
import com.ticketing.util.TimeSlotUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class ClaimEngineIntegrationTest {

    @Autowired
    private CancelService cancelService;

    @Autowired
    private ClaimRoundService claimRoundService;

    @Autowired
    private FutureBookingService futureBookingService;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private ClaimRoundRepository claimRoundRepository;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private MongoTemplate mongoTemplate;

    private static final String TEST_ROOM_ID = "room-claim-integration-test";
    private Room testRoom;

    private UserPrincipal alice;
    private UserPrincipal bob;
    private UserPrincipal charlie;
    private UserPrincipal david;
    private UserPrincipal eve;

    @BeforeEach
    void setUp() {
        // Clean up any leftovers from previous runs
        cleanUp();

        testRoom = Room.builder()
                .id(TEST_ROOM_ID)
                .roomNumber("ROOM-CLAIM-999")
                .capacity(10)
                .active(true)
                .build();
        roomRepository.save(testRoom);

        alice = new UserPrincipal("u-claim-alice", "alice", "Alice", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        bob = new UserPrincipal("u-claim-bob", "bob", "Bob", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        charlie = new UserPrincipal("u-claim-charlie", "charlie", "Charlie", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        david = new UserPrincipal("u-claim-david", "david", "David", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        eve = new UserPrincipal("u-claim-eve", "eve", "Eve", "pass", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    private void cleanUp() {
        mongoTemplate.remove(Query.query(Criteria.where("roomId").is(TEST_ROOM_ID)), Reservation.class);
        mongoTemplate.remove(Query.query(Criteria.where("roomId").is(TEST_ROOM_ID)), ClaimRound.class);
        roomRepository.deleteById(TEST_ROOM_ID);
    }

    private Instant computeFutureSlot(int minutesAhead) {
        Instant base = TimeSlotUtils.getNextIntervalStart(Instant.now());
        int roundedMinutes = ((minutesAhead + 4) / 5) * 5;
        return base.plus(Duration.ofMinutes(roundedMinutes));
    }

    @Test
    @DisplayName("End-to-End: Owner cancels BOOKED -> Round created -> Queued user claims -> Winner promoted -> Loser remains SCHEDULED")
    void testEndToEnd_Cancellation_RoundCreated_Claim_WinnerPromoted_LoserRemainsScheduled() {
        Instant slotStart = computeFutureSlot(35);
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(5));
        Instant now = Instant.now();

        // 1. Setup Alice (BOOKED), Bob (SCHEDULED), Charlie (SCHEDULED)
        Reservation aliceRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(alice.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.BOOKED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation bobRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(bob.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation charlieRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(charlie.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        // 2. Alice cancels the BOOKED reservation (> 10m cutoff)
        cancelService.cancelReservation(aliceRes.getId(), alice);

        // 3. Verify ClaimRound opened
        Optional<ClaimRound> openRoundOpt = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, slotStart, ClaimRoundStatus.OPEN);
        assertThat(openRoundOpt).isPresent();
        ClaimRound round = openRoundOpt.get();
        assertThat(round.getStatus()).isEqualTo(ClaimRoundStatus.OPEN);
        assertThat(round.getExpiresAt()).isAfter(now);

        // 4. Bob claims the slot
        ClaimSlotRequest request = new ClaimSlotRequest(TEST_ROOM_ID, slotStart);
        ClaimSlotResponse bobClaimResponse = claimRoundService.claimSlot(request, bob);

        assertThat(bobClaimResponse.getStatus()).isEqualTo(ReservationStatus.BOOKED);
        assertThat(bobClaimResponse.getRoomNumber()).isEqualTo("ROOM-CLAIM-999");
        assertThat(bobClaimResponse.getRoundId()).isEqualTo(round.getId());

        // 5. Verify Bob is now BOOKED in DB
        Reservation bobInDb = reservationRepository.findById(bobRes.getId()).orElseThrow();
        assertThat(bobInDb.getStatus()).isEqualTo(ReservationStatus.BOOKED);

        // 6. Verify Round is CLAIMED with Bob as winner
        ClaimRound updatedRound = claimRoundRepository.findById(round.getId()).orElseThrow();
        assertThat(updatedRound.getStatus()).isEqualTo(ClaimRoundStatus.CLAIMED);
        assertThat(updatedRound.getWinnerUserId()).isEqualTo(bob.getId());

        // 7. Charlie attempts to claim the same slot -> 409 Conflict
        assertThatThrownBy(() -> claimRoundService.claimSlot(request, charlie))
                .isInstanceOf(ResourceConflictException.class);

        // 8. Verify Charlie is STILL SCHEDULED in DB
        Reservation charlieInDb = reservationRepository.findById(charlieRes.getId()).orElseThrow();
        assertThat(charlieInDb.getStatus()).isEqualTo(ReservationStatus.SCHEDULED);

        // 9. Verify exact count: 1 BOOKED, 1 SCHEDULED, 1 CANCELLED
        List<Reservation> allForSlot = mongoTemplate.find(
                Query.query(Criteria.where("roomId").is(TEST_ROOM_ID).and("slotStart").is(slotStart)),
                Reservation.class
        );

        long bookedCount = allForSlot.stream().filter(r -> r.getStatus() == ReservationStatus.BOOKED).count();
        long scheduledCount = allForSlot.stream().filter(r -> r.getStatus() == ReservationStatus.SCHEDULED).count();

        assertThat(bookedCount).isEqualTo(1);
        assertThat(scheduledCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Concurrency: 3 queued users claim simultaneously -> Exactly 1 winner promoted, 2 losers remain SCHEDULED")
    void testConcurrentClaims_MultiThreadedRace_ExactlyOneWinnerAndLosersRemainScheduled() throws Exception {
        Instant slotStart = computeFutureSlot(45);
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(5));
        Instant now = Instant.now();

        // 1. Alice (BOOKED), Bob, Charlie, David (all SCHEDULED)
        Reservation aliceRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(alice.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.BOOKED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation bobRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(bob.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation charlieRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(charlie.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation davidRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(david.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        // 2. Alice cancels, opening claim round
        cancelService.cancelReservation(aliceRes.getId(), alice);

        Optional<ClaimRound> roundOpt = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, slotStart, ClaimRoundStatus.OPEN);
        assertThat(roundOpt).isPresent();

        // 3. Prepare concurrent claim threads
        int threadCount = 3;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        List<UserPrincipal> claimants = List.of(bob, charlie, david);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger conflictCount = new AtomicInteger(0);
        List<String> winnerId = Collections.synchronizedList(new ArrayList<>());

        ClaimSlotRequest request = new ClaimSlotRequest(TEST_ROOM_ID, slotStart);

        List<Throwable> thrown = Collections.synchronizedList(new ArrayList<>());
        for (UserPrincipal user : claimants) {
            executor.submit(() -> {
                try {
                    startLatch.await(); // Wait for simultaneous trigger
                    ClaimSlotResponse resp = claimRoundService.claimSlot(request, user);
                    if (resp.getStatus() == ReservationStatus.BOOKED) {
                        successCount.incrementAndGet();
                        winnerId.add(user.getId());
                    }
                } catch (Throwable e) {
                    thrown.add(e);
                    if (e instanceof ResourceConflictException) {
                        conflictCount.incrementAndGet();
                    }
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // Fire all 3 threads at the exact same instant!
        startLatch.countDown();
        boolean completed = doneLatch.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        assertThat(completed).isTrue();
        // Exactly ONE winner, exactly TWO 409 conflicts
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(conflictCount.get()).isEqualTo(2);

        // 4. Verify MongoDB database state
        ClaimRound roundInDb = claimRoundRepository.findById(roundOpt.get().getId()).orElseThrow();
        assertThat(roundInDb.getStatus()).isEqualTo(ClaimRoundStatus.CLAIMED);
        assertThat(roundInDb.getWinnerUserId()).isEqualTo(winnerId.get(0));

        // Verify only 1 reservation is BOOKED, 2 remain SCHEDULED
        List<Reservation> userReservations = reservationRepository.findAllById(List.of(
                bobRes.getId(), charlieRes.getId(), davidRes.getId()));

        long bookedUsers = userReservations.stream().filter(r -> r.getStatus() == ReservationStatus.BOOKED).count();
        long scheduledUsers = userReservations.stream().filter(r -> r.getStatus() == ReservationStatus.SCHEDULED).count();

        assertThat(bookedUsers).isEqualTo(1);
        assertThat(scheduledUsers).isEqualTo(2);
    }

    @Test
    @DisplayName("Cascading Rounds: When winner cancels, a second round opens for the remaining queued users")
    void testCascadingRounds_WinnerCancels_OpensSecondRoundForRemainingQueue() {
        Instant slotStart = computeFutureSlot(40);
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(5));
        Instant now = Instant.now();

        // 1. Alice (BOOKED), Bob (SCHEDULED), Charlie (SCHEDULED)
        Reservation aliceRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(alice.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.BOOKED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation bobRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(bob.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Reservation charlieRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(charlie.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        // 2. Alice cancels -> Round 1 opens
        cancelService.cancelReservation(aliceRes.getId(), alice);
        ClaimRound round1 = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, slotStart, ClaimRoundStatus.OPEN).orElseThrow();

        // 3. Bob claims Round 1 -> Bob is promoted to BOOKED
        ClaimSlotRequest request = new ClaimSlotRequest(TEST_ROOM_ID, slotStart);
        claimRoundService.claimSlot(request, bob);

        Reservation bobBooked = reservationRepository.findById(bobRes.getId()).orElseThrow();
        assertThat(bobBooked.getStatus()).isEqualTo(ReservationStatus.BOOKED);

        // 4. Bob now cancels his BOOKED reservation (> 10m out)
        cancelService.cancelReservation(bobBooked.getId(), bob);

        // 5. Verify a SECOND round opens with a new ID!
        ClaimRound round2 = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, slotStart, ClaimRoundStatus.OPEN).orElseThrow();
        assertThat(round2.getId()).isNotEqualTo(round1.getId());

        // 6. Charlie claims Round 2 -> Charlie promoted to BOOKED
        ClaimSlotResponse charlieResp = claimRoundService.claimSlot(request, charlie);
        assertThat(charlieResp.getStatus()).isEqualTo(ReservationStatus.BOOKED);
        assertThat(charlieResp.getRoundId()).isEqualTo(round2.getId());

        Reservation charlieBooked = reservationRepository.findById(charlieRes.getId()).orElseThrow();
        assertThat(charlieBooked.getStatus()).isEqualTo(ReservationStatus.BOOKED);

        ClaimRound round2Updated = claimRoundRepository.findById(round2.getId()).orElseThrow();
        assertThat(round2Updated.getStatus()).isEqualTo(ClaimRoundStatus.CLAIMED);
        assertThat(round2Updated.getWinnerUserId()).isEqualTo(charlie.getId());
    }

    @Test
    @DisplayName("Expired round cannot be claimed and rejects with 409 Conflict")
    void testExpiredRound_cannotBeClaimed() {
        Instant slotStart = computeFutureSlot(35);
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(5));
        Instant now = Instant.now();

        Reservation aliceRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(alice.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.BOOKED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(bob.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        cancelService.cancelReservation(aliceRes.getId(), alice);

        ClaimRound round = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, slotStart, ClaimRoundStatus.OPEN).orElseThrow();

        // Expire the round by setting expiresAt in the past
        round.setExpiresAt(Instant.now().minusSeconds(10));
        claimRoundRepository.save(round);

        // Bob attempts to claim expired round
        ClaimSlotRequest request = new ClaimSlotRequest(TEST_ROOM_ID, slotStart);
        assertThatThrownBy(() -> claimRoundService.claimSlot(request, bob))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("expired");
    }

    @Test
    @DisplayName("Stranger is blocked from direct booking during an active claim round")
    void testStranger_blockedDuringActiveRound() {
        Instant slotStart = computeFutureSlot(40);
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(5));
        Instant now = Instant.now();

        Reservation aliceRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(alice.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.BOOKED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(bob.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.SCHEDULED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        cancelService.cancelReservation(aliceRes.getId(), alice);

        // Verify active open round exists
        assertThat(claimRoundRepository.existsActiveOpenRound(TEST_ROOM_ID, slotStart, Instant.now())).isTrue();

        // Stranger Eve attempts to direct book the slot
        FutureBookRequest request = new FutureBookRequest(TEST_ROOM_ID, slotStart);
        assertThatThrownBy(() -> futureBookingService.reserveFutureSlot(request, eve))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("currently open for claim by queued waiting users");
    }

    @Test
    @DisplayName("Cancellation with empty queue does not create a round, freeing the slot for direct booking")
    void testCancellation_emptyQueue_noRoundCreated_slotFreeForDirectBooking() {
        Instant slotStart = computeFutureSlot(40);
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(5));
        Instant now = Instant.now();

        // Alice is BOOKED, but nobody is queued
        Reservation aliceRes = reservationRepository.save(Reservation.builder()
                .roomId(TEST_ROOM_ID)
                .userId(alice.getId())
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .status(ReservationStatus.BOOKED)
                .createdAt(now)
                .updatedAt(now)
                .build());

        cancelService.cancelReservation(aliceRes.getId(), alice);

        // No claim round was created
        Optional<ClaimRound> roundOpt = claimRoundRepository.findByRoomIdAndSlotStartAndStatus(
                TEST_ROOM_ID, slotStart, ClaimRoundStatus.OPEN);
        assertThat(roundOpt).isEmpty();

        // Stranger Eve books the now-free slot directly
        FutureBookRequest request = new FutureBookRequest(TEST_ROOM_ID, slotStart);
        FutureBookingResponse eveResp = futureBookingService.reserveFutureSlot(request, eve);

        assertThat(eveResp.getStatus()).isEqualTo(ReservationStatus.BOOKED);
        assertThat(eveResp.getMessage()).contains("Reservation confirmed");
    }
}
