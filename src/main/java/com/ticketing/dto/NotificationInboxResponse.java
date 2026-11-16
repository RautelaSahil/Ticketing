package com.ticketing.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NotificationInboxResponse {

    private Instant serverTime;
    private long unreadCount;
    private long unreadFailureCount;
    private long activeClaimCount;
    private List<NotificationDto> notifications;
}
