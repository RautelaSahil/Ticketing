package com.ticketing.repository;

import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ClaimRoundRepository extends MongoRepository<ClaimRound, String> {

    // Find the currently open round for a room and slot
    Optional<ClaimRound> findByRoomIdAndSlotStartAndStatus(
            String roomId, Instant slotStart, ClaimRoundStatus status);

    // Check if an active open round exists that has not yet expired
    @Query(value = "{ 'roomId': ?0, 'slotStart': ?1, 'status': 'OPEN', 'expiresAt': { '$gt': ?2 } }", exists = true)
    boolean existsActiveOpenRound(String roomId, Instant slotStart, Instant now);

    // Find active open rounds for multiple room/slot combinations (for My Reservations & Timeline)
    @Query("{ 'roomId': ?0, 'status': 'OPEN', 'expiresAt': { '$gt': ?1 } }")
    List<ClaimRound> findActiveOpenRoundsForRoom(String roomId, Instant now);

    // Find active open rounds matching a collection of slot starts
    @Query("{ 'roomId': ?0, 'slotStart': { '$in': ?1 }, 'status': 'OPEN', 'expiresAt': { '$gt': ?2 } }")
    List<ClaimRound> findActiveOpenRoundsForRoomAndSlots(
            String roomId, Collection<Instant> slotStarts, Instant now);

    // Find all active open rounds across rooms where expiresAt > now
    @Query("{ 'status': 'OPEN', 'expiresAt': { '$gt': ?0 } }")
    List<ClaimRound> findAllActiveOpenRounds(Instant now);
}
