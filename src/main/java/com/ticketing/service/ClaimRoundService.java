package com.ticketing.service;

import com.ticketing.config.BookingProperties;
import com.ticketing.dto.ClaimSlotRequest;
import com.ticketing.dto.ClaimSlotResponse;
import com.ticketing.exception.ResourceConflictException;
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
import com.ticketing.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class ClaimRoundService {

    private final ClaimRoundRepository claimRoundRepository;
    private final NotificationRepository notificationRepository;
    private final ReservationRepository reservationRepository;
    private final ClaimTransactionalService claimTransactionalService;
    private final BookingProperties bookingProperties;
    private final Clock clock;

    /**
     * Executes the atomic claim by delegating to the transactional service.
     * Concurrency races (write conflicts, unique constraint collisions) map cleanly to 409 Conflict.
     */
    public ClaimSlotResponse claimSlot(ClaimSlotRequest request, UserPrincipal currentUser) {
        try {
            return claimTransactionalService.claimSlotInTransaction(request, currentUser);
        } catch (DataAccessException | TransactionException e) {
            log.info("Concurrent claim race detected for user '{}': {}", currentUser.getUsername(), e.getMessage());
            throw new ResourceConflictException("This slot was just claimed by another queued user");
        }
    }

    /**
     * Triggered when a future BOOKED reservation is cancelled (> 10m before slot start).
     * If queued SCHEDULED reservations exist, creates an OPEN claim round.
     * Round expires at min(now + claimRoundDuration, slotStart - cutoff).
     *
     * @param roomId room ID of the released slot
     * @param slotStart 5-minute aligned UTC slot start
     * @return Optional containing the opened ClaimRound, or empty if no queued users
     */
    public Optional<ClaimRound> openRoundIfQueuePresent(String roomId, Instant slotStart) {
        Instant now = Instant.now(clock);
        Duration cutoff = bookingProperties.getCancellationCutoffDuration();
        Duration roundDuration = bookingProperties.getClaimRoundDuration();

        // Must still have more than 10 minutes before slot start
        Instant cutoffDeadline = slotStart.minus(cutoff);
        if (!now.isBefore(cutoffDeadline)) {
            log.info("Cannot open claim round for room '{}' at {}: now ({}) is not before cutoff deadline ({})",
                    roomId, slotStart, now, cutoffDeadline);
            return Optional.empty();
        }

        // Check if any SCHEDULED users are waiting for this slot
        List<Reservation> queued = reservationRepository.findByRoomIdInAndSlotStartAndStatus(
                List.of(roomId), slotStart, ReservationStatus.SCHEDULED
        );

        if (queued.isEmpty()) {
            log.info("No SCHEDULED users queued for room '{}' at {}. Slot released as free.", roomId, slotStart);
            return Optional.empty();
        }

        // Calculate expiresAt = min(now + roundDuration, slotStart - cutoff)
        Instant roundExpiry = now.plus(roundDuration);
        Instant effectiveExpiresAt = roundExpiry.isBefore(cutoffDeadline) ? roundExpiry : cutoffDeadline;

        ClaimRound round = ClaimRound.builder()
                .roomId(roomId)
                .slotStart(slotStart)
                .status(ClaimRoundStatus.OPEN)
                .createdAt(now)
                .expiresAt(effectiveExpiresAt)
                .build();

        try {
            ClaimRound saved = claimRoundRepository.insert(round);

            List<Notification> claimNotifications = queued.stream()
                    .map(res -> res.getUserId())
                    .filter(Objects::nonNull)
                    .distinct()
                    .map(userId -> Notification.builder()
                            .userId(userId)
                            .roomId(roomId)
                            .slotStart(slotStart)
                            .type(NotificationType.CLAIM_OPPORTUNITY)
                            .status(NotificationStatus.PENDING)
                            .roundId(saved.getId())
                            .createdAt(now)
                            .expiresAt(effectiveExpiresAt)
                            .build())
                    .toList();

            if (!claimNotifications.isEmpty()) {
                notificationRepository.saveAll(claimNotifications);
            }

            log.info("Opened claim round '{}' for room '{}' at {} with {} queued users and {} notifications. Expires at: {}",
                    saved.getId(), roomId, slotStart, queued.size(), claimNotifications.size(), effectiveExpiresAt);
            return Optional.of(saved);
        } catch (DuplicateKeyException e) {
            log.warn("An OPEN claim round already exists for room '{}' at {}. Skipping duplicate creation.",
                    roomId, slotStart);
            return claimRoundRepository.findByRoomIdAndSlotStartAndStatus(roomId, slotStart, ClaimRoundStatus.OPEN);
        }
    }
}
