package com.ticketing.service;

import com.mongodb.client.result.UpdateResult;
import com.ticketing.dto.ActiveClaimsResponse;
import com.ticketing.dto.NotificationDto;
import com.ticketing.dto.NotificationInboxResponse;
import com.ticketing.exception.ResourceNotFoundException;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.repository.NotificationRepository;
import com.ticketing.repository.RoomRepository;
import com.ticketing.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Phase 6 Notification Service:
 * Handles user inbox retrieval, active claim queries, and read status management.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private final NotificationRepository notificationRepository;
    private final RoomRepository roomRepository;
    private final MongoOperations mongoOperations;
    private final Clock clock;

    public NotificationInboxResponse getInbox(UserPrincipal currentUser) {
        if (currentUser == null) {
            throw new IllegalArgumentException("User must be authenticated");
        }

        Instant now = clock.instant();
        List<Notification> rawList = notificationRepository.findByUserIdOrderByCreatedAtDesc(currentUser.getId());

        if (rawList.isEmpty()) {
            return NotificationInboxResponse.builder()
                    .serverTime(now)
                    .unreadCount(0)
                    .unreadFailureCount(0)
                    .activeClaimCount(0)
                    .notifications(List.of())
                    .build();
        }

        Map<String, String> roomNumberMap = fetchRoomNumberMap(rawList);

        List<NotificationDto> dtoList = new ArrayList<>(rawList.size());
        long unreadFailures = 0;
        long activeClaims = 0;

        for (Notification n : rawList) {
            boolean isRead = (n.getType() == NotificationType.SCHEDULE_FAILURE && n.getStatus() == NotificationStatus.READ);
            boolean isActiveClaim = (n.getType() == NotificationType.CLAIM_OPPORTUNITY
                    && n.getStatus() == NotificationStatus.PENDING
                    && n.getExpiresAt() != null
                    && n.getExpiresAt().isAfter(now));

            if (n.getType() == NotificationType.SCHEDULE_FAILURE && n.getStatus() == NotificationStatus.PENDING) {
                unreadFailures++;
            }
            if (isActiveClaim) {
                activeClaims++;
            }

            dtoList.add(mapToDto(n, roomNumberMap, isRead));
        }

        return NotificationInboxResponse.builder()
                .serverTime(now)
                .unreadCount(unreadFailures + activeClaims)
                .unreadFailureCount(unreadFailures)
                .activeClaimCount(activeClaims)
                .notifications(dtoList)
                .build();
    }

    public ActiveClaimsResponse getActiveClaims(UserPrincipal currentUser) {
        if (currentUser == null) {
            throw new IllegalArgumentException("User must be authenticated");
        }

        Instant now = clock.instant();
        List<Notification> claims = notificationRepository.findActiveClaims(currentUser.getId(), now);

        if (claims.isEmpty()) {
            return ActiveClaimsResponse.builder()
                    .serverTime(now)
                    .totalCount(0)
                    .claims(List.of())
                    .build();
        }

        Map<String, String> roomNumberMap = fetchRoomNumberMap(claims);

        List<NotificationDto> dtoList = claims.stream()
                .map(n -> mapToDto(n, roomNumberMap, false))
                .toList();

        return ActiveClaimsResponse.builder()
                .serverTime(now)
                .totalCount(dtoList.size())
                .claims(dtoList)
                .build();
    }

    public NotificationDto markAsRead(String notificationId, UserPrincipal currentUser) {
        if (currentUser == null) {
            throw new IllegalArgumentException("User must be authenticated");
        }
        if (notificationId == null || notificationId.isBlank()) {
            throw new IllegalArgumentException("Notification ID must not be blank");
        }

        Notification notification = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new ResourceNotFoundException("Notification not found with ID: " + notificationId));

        if (!currentUser.getId().equals(notification.getUserId())) {
            // Guard against unauthorized inspection/modification
            throw new ResourceNotFoundException("Notification not found with ID: " + notificationId);
        }

        if (notification.getType() == NotificationType.SCHEDULE_FAILURE
                && notification.getStatus() == NotificationStatus.PENDING) {
            notification.setStatus(NotificationStatus.READ);
            notification = notificationRepository.save(notification);
            log.info("Marked failure notification '{}' as READ for user '{}'", notificationId, currentUser.getUsername());
        }

        Map<String, String> roomNumberMap = fetchRoomNumberMap(List.of(notification));
        return mapToDto(notification, roomNumberMap, notification.getStatus() == NotificationStatus.READ);
    }

    public long markAllFailuresAsRead(UserPrincipal currentUser) {
        if (currentUser == null) {
            throw new IllegalArgumentException("User must be authenticated");
        }

        Query query = new Query(
                Criteria.where("userId").is(currentUser.getId())
                        .and("type").is(NotificationType.SCHEDULE_FAILURE)
                        .and("status").is(NotificationStatus.PENDING)
        );

        Update update = new Update().set("status", NotificationStatus.READ);
        UpdateResult result = mongoOperations.updateMulti(query, update, Notification.class);

        log.info("Marked {} pending failure notification(s) as READ for user '{}'",
                result.getModifiedCount(), currentUser.getUsername());

        return result.getModifiedCount();
    }

    private Map<String, String> fetchRoomNumberMap(List<Notification> notifications) {
        List<String> roomIds = notifications.stream()
                .map(n -> n.getRoomId())
                .distinct()
                .toList();

        return roomRepository.findAllById(roomIds).stream()
                .collect(Collectors.toMap(r -> r.getId(), r -> r.getRoomNumber()));
    }

    private NotificationDto mapToDto(Notification n, Map<String, String> roomNumberMap, boolean isRead) {
        Instant slotStart = n.getSlotStart();
        Instant slotEnd = slotStart != null ? slotStart.plus(Duration.ofMinutes(5)) : null;

        return NotificationDto.builder()
                .id(n.getId())
                .userId(n.getUserId())
                .roomId(n.getRoomId())
                .roomNumber(roomNumberMap.getOrDefault(n.getRoomId(), "Unknown"))
                .slotStart(slotStart)
                .slotEnd(slotEnd)
                .type(n.getType())
                .status(n.getStatus())
                .roundId(n.getRoundId())
                .createdAt(n.getCreatedAt())
                .expiresAt(n.getExpiresAt())
                .isRead(isRead)
                .build();
    }
}
