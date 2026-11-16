package com.ticketing.scheduler;

import com.mongodb.client.result.UpdateResult;
import com.ticketing.config.BookingProperties;
import com.ticketing.model.ClaimRound;
import com.ticketing.model.ClaimRoundStatus;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.model.Reservation;
import com.ticketing.model.ReservationStatus;
import com.ticketing.repository.NotificationRepository;
import com.ticketing.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Phase 6 Background Worker:
 * 1. Evaluates waitlisted SCHEDULED reservations reaching or past the cancellation cutoff (slotStart <= now + 10m).
 *    Inserts permanent SCHEDULE_FAILURE notifications (idempotently guarded by partial unique index)
 *    and transitions the reservation status to FAILED.
 * 2. Tidies up expired ClaimRounds (OPEN -> CLOSED) and leftover CLAIM_OPPORTUNITY notifications (PENDING -> EXPIRED).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScheduleFailureWorker implements ApplicationRunner {

    private final Clock clock;
    private final MongoOperations mongoOperations;
    private final ReservationRepository reservationRepository;
    private final NotificationRepository notificationRepository;
    private final BookingProperties bookingProperties;

    @Override
    public void run(ApplicationArguments args) {
        log.info("Running startup catch-up for scheduled waitlist failures and expired rounds...");
        int failedCount = processScheduleFailuresAndCloseRounds();
        log.info("Startup failure catch-up complete. Processed {} failed reservation(s).", failedCount);
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "UTC")
    public int processScheduleFailuresAndCloseRounds() {
        Instant now = clock.instant();
        Duration cutoff = bookingProperties.getCancellationCutoffDuration();
        Instant cutoffThreshold = now.plus(cutoff);

        int processedCount = 0;

        // 1. Find all SCHEDULED rows where slotStart <= now + 10m
        List<Reservation> overdueScheduled = reservationRepository
                .findByStatusAndSlotStartLessThanEqual(ReservationStatus.SCHEDULED, cutoffThreshold);

        for (Reservation res : overdueScheduled) {
            // Step A: Insert SCHEDULE_FAILURE notice (insert-first pattern for crash resilience)
            Notification failureNotice = Notification.builder()
                    .userId(res.getUserId())
                    .roomId(res.getRoomId())
                    .slotStart(res.getSlotStart())
                    .type(NotificationType.SCHEDULE_FAILURE)
                    .status(NotificationStatus.PENDING)
                    .roundId(null)
                    .createdAt(now)
                    .expiresAt(null)
                    .build();

            try {
                notificationRepository.insert(failureNotice);
                log.info("Dispatched SCHEDULE_FAILURE notification for user '{}' on room '{}' slot {}",
                        res.getUserId(), res.getRoomId(), res.getSlotStart());
            } catch (DuplicateKeyException e) {
                // Already recorded by a previous worker run or concurrency race
                log.debug("DuplicateKey: failure notice already recorded for user '{}' on room '{}' slot {}",
                        res.getUserId(), res.getRoomId(), res.getSlotStart());
            }

            // Step B: Conditionally update reservation from SCHEDULED to FAILED
            Query updateQuery = new Query(
                    Criteria.where("_id").is(res.getId())
                            .and("status").is(ReservationStatus.SCHEDULED)
            );
            Update update = new Update()
                    .set("status", ReservationStatus.FAILED)
                    .set("updatedAt", now);

            UpdateResult result = mongoOperations.updateFirst(updateQuery, update, Reservation.class);
            if (result.getModifiedCount() > 0) {
                processedCount++;
            }
        }

        // 2. Round closing: mark any OPEN round past expiresAt as CLOSED
        Query expiredRoundsQuery = new Query(
                Criteria.where("status").is(ClaimRoundStatus.OPEN)
                        .and("expiresAt").lte(now)
        );
        Update closeRoundsUpdate = new Update()
                .set("status", ClaimRoundStatus.CLOSED);
        UpdateResult roundResult = mongoOperations.updateMulti(expiredRoundsQuery, closeRoundsUpdate, ClaimRound.class);
        if (roundResult.getModifiedCount() > 0) {
            log.info("Closed {} expired OPEN claim round(s) at {}", roundResult.getModifiedCount(), now);
        }

        // 3. Leftover claim notification expiry: mark any PENDING CLAIM_OPPORTUNITY past expiresAt as EXPIRED
        Query expiredNotifsQuery = new Query(
                Criteria.where("type").is(NotificationType.CLAIM_OPPORTUNITY)
                        .and("status").is(NotificationStatus.PENDING)
                        .and("expiresAt").lte(now)
        );
        Update expireNotifsUpdate = new Update()
                .set("status", NotificationStatus.EXPIRED);
        UpdateResult notifResult = mongoOperations.updateMulti(expiredNotifsQuery, expireNotifsUpdate, Notification.class);
        if (notifResult.getModifiedCount() > 0) {
            log.info("Expired {} leftover CLAIM_OPPORTUNITY notification(s) at {}", notifResult.getModifiedCount(), now);
        }

        return processedCount;
    }
}
