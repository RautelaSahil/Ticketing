package com.ticketing.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * Phase 5 Claim Round: Created when a BOOKED reservation is cancelled with queued SCHEDULED users.
 * Guarantees at most one active OPEN round per room and slot via a partial unique compound index.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "claim_rounds")
@CompoundIndexes({
        @CompoundIndex(
                name = "uniq_open_round_room_slot",
                def = "{ 'roomId': 1, 'slotStart': 1 }",
                unique = true,
                partialFilter = "{ 'status': 'OPEN' }"
        ),
        @CompoundIndex(
                name = "idx_round_room_slot_status",
                def = "{ 'roomId': 1, 'slotStart': 1, 'status': 1 }"
        )
})
public class ClaimRound {

    @Id
    private String id;

    private String roomId;

    // Aligned to 5-minute UTC boundary
    private Instant slotStart;

    private ClaimRoundStatus status;

    // Populated when a user successfully wins the claim round
    private String winnerUserId;

    private Instant createdAt;

    // Round expiry deadline: min(now + duration, slotStart - 10m)
    private Instant expiresAt;

    @Version
    private Long version;
}
