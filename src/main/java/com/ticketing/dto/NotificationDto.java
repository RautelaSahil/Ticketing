package com.ticketing.dto;

import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NotificationDto {

    private String id;
    private String userId;
    private String roomId;
    private String roomNumber;
    private Instant slotStart;
    private Instant slotEnd;
    private NotificationType type;
    private NotificationStatus status;
    private String roundId;
    private Instant createdAt;
    private Instant expiresAt;
    private boolean isRead;
}
