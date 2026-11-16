package com.ticketing.service;

import com.ticketing.dto.ClaimSlotRequest;
import com.ticketing.dto.ClaimSlotResponse;
import com.ticketing.exception.ResourceConflictException;
import com.ticketing.exception.ResourceNotFoundException;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
import com.ticketing.model.Room;
import com.ticketing.repository.ClaimRoundRepository;
import com.ticketing.repository.ReservationRepository;
import com.ticketing.repository.RoomRepository;
import com.ticketing.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * Phase 5 Transactional Claim Service:
 * Executes the atomic promotion of a SCHEDULED reservation to BOOKED and marks
 * the ClaimRound as CLAIMED within a MongoDB ACID transaction.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ClaimTransactionalService {

    private final MongoTemplate mongoTemplate;
    private final ClaimRoundRepository claimRoundRepository;
    private final ReservationRepository reservationRepository;
    private final RoomRepository roomRepository;
    private final Clock clock;

    @Transactional
    public ClaimSlotResponse claimSlotInTransaction(ClaimSlotRequest request, UserPrincipal currentUser) {
        if (currentUser == null) {
            throw new IllegalArgumentException("User must be authenticated to claim a slot");
        }
        if (request == null || request.getRoomId() == null || request.getSlotStart() == null) {
            throw new IllegalArgumentException("Room ID and slot start time must not be null");
        }

        String roomId = request.getRoomId();
        Instant slotStart = request.getSlotStart();
        Instant now = Instant.now(clock);

        // 1. Verify caller holds a live SCHEDULED reservation for this room & slot
        Reservation scheduledRes = reservationRepository
                .findByUserIdAndRoomIdAndSlotStartAndStatus(currentUser.getId(), roomId, slotStart, ReservationStatus.SCHEDULED)
                .orElseThrow(() -> new ResourceConflictException(
                        "You do not hold an active waiting list entry for this room and slot"
                ));

        // 2. Fetch the active OPEN ClaimRound
        ClaimRound round = claimRoundRepository
                .findByRoomIdAndSlotStartAndStatus(roomId, slotStart, ClaimRoundStatus.OPEN)
                .orElseThrow(() -> new ResourceConflictException(
                        "No open claim round exists for this room and slot"
                ));

        // 3. Verify round is not expired
        if (!now.isBefore(round.getExpiresAt())) {
            log.info("User '{}' attempted to claim expired round '{}' (expired at {}) at {}",
                    currentUser.getUsername(), round.getId(), round.getExpiresAt(), now);
            throw new ResourceConflictException("The claim window for this slot has expired");
        }

        Room room = roomRepository.findById(roomId)
                .orElseThrow(() -> new ResourceNotFoundException("Room not found: " + roomId));

        // 4. Atomic conditional update of the ClaimRound: OPEN -> CLAIMED
        Query roundQuery = new Query(Criteria.where("_id").is(round.getId())
                .and("status").is(ClaimRoundStatus.OPEN)
                .and("expiresAt").gt(now));

        Update roundUpdate = new Update()
                .set("status", ClaimRoundStatus.CLAIMED)
                .set("winnerUserId", currentUser.getId());

        ClaimRound updatedRound = mongoTemplate.findAndModify(roundQuery, roundUpdate, ClaimRound.class);
        if (updatedRound == null) {
            // Another queued user updated the round first!
            log.info("User '{}' lost claim round race on room '{}' slot {}: round already claimed",
                    currentUser.getUsername(), room.getRoomNumber(), slotStart);
            throw new ResourceConflictException("This slot was just claimed by another queued user");
        }

        // 5. Atomic promotion of caller's SCHEDULED row to BOOKED
        // MongoDB's partial unique index 'uniq_booked_room_slot' guarantees only 1 BOOKED row
        scheduledRes.setStatus(ReservationStatus.BOOKED);
        scheduledRes.setUpdatedAt(now);

        try {
            mongoTemplate.save(scheduledRes);
            log.info("User '{}' successfully claimed room '{}' for slot {}",
                    currentUser.getUsername(), room.getRoomNumber(), slotStart);

            // 6. Invalidate claim notifications for this round inside the same transaction
            // 6a. Mark winner's notification as CLAIMED
            Query winnerNotifQuery = new Query(Criteria.where("roundId").is(round.getId())
                    .and("userId").is(currentUser.getId())
                    .and("status").is(NotificationStatus.PENDING));
            Update winnerNotifUpdate = new Update().set("status", NotificationStatus.CLAIMED);
            mongoTemplate.updateFirst(winnerNotifQuery, winnerNotifUpdate, Notification.class);

            // 6b. Bulk mark remaining queued users' notifications for this round as EXPIRED
            Query losersNotifQuery = new Query(Criteria.where("roundId").is(round.getId())
                    .and("status").is(NotificationStatus.PENDING));
            Update losersNotifUpdate = new Update().set("status", NotificationStatus.EXPIRED);
            mongoTemplate.updateMulti(losersNotifQuery, losersNotifUpdate, Notification.class);

            return ClaimSlotResponse.builder()
                    .reservationId(scheduledRes.getId())
                    .roundId(round.getId())
                    .roomId(room.getId())
                    .roomNumber(room.getRoomNumber())
                    .slotStart(slotStart)
                    .slotEnd(scheduledRes.getSlotEnd())
                    .status(ReservationStatus.BOOKED)
                    .message("Slot successfully claimed! Your reservation is confirmed.")
                    .build();
        } catch (DuplicateKeyException e) {
            // Storage engine safety net
            log.warn("DuplicateKey collision promoting reservation '{}' to BOOKED for user '{}'",
                    scheduledRes.getId(), currentUser.getUsername());
            throw new ResourceConflictException("This slot was just claimed by another queued user");
        }
    }
}
