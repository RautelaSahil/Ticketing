package com.ticketing.controller;

import com.ticketing.dto.ActiveClaimsResponse;
import com.ticketing.dto.NotificationDto;
import com.ticketing.dto.NotificationInboxResponse;
import com.ticketing.security.UserPrincipal;
import com.ticketing.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    @GetMapping("/inbox")
    public ResponseEntity<NotificationInboxResponse> getInbox(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        NotificationInboxResponse response = notificationService.getInbox(currentUser);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/active-claims")
    public ResponseEntity<ActiveClaimsResponse> getActiveClaims(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        ActiveClaimsResponse response = notificationService.getActiveClaims(currentUser);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{id}/read")
    public ResponseEntity<NotificationDto> markAsRead(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        NotificationDto response = notificationService.markAsRead(id, currentUser);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/read-all")
    public ResponseEntity<Map<String, Object>> markAllFailuresAsRead(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        long markedCount = notificationService.markAllFailuresAsRead(currentUser);
        return ResponseEntity.ok(Map.of(
                "markedCount", markedCount,
                "message", "All pending failure notifications marked as read"
        ));
    }
}
