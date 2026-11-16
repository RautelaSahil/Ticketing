package com.ticketing.service;

import com.mongodb.client.result.UpdateResult;
import com.ticketing.dto.ActiveClaimsResponse;
import com.ticketing.dto.NotificationDto;
import com.ticketing.dto.NotificationInboxResponse;
import com.ticketing.exception.ResourceNotFoundException;
import com.ticketing.model.Notification;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.model.Room;
import com.ticketing.repository.NotificationRepository;
import com.ticketing.repository.RoomRepository;
import com.ticketing.security.UserPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private RoomRepository roomRepository;

    @Mock
    private MongoOperations mongoOperations;

    private Clock fixedClock;
    private NotificationService notificationService;

    // Fixed now: 12:00:00 UTC
    private final Instant now = Instant.parse("2026-11-10T12:00:00Z");
    private UserPrincipal alice;
    private UserPrincipal bob;

    @BeforeEach
    void setUp() {
        fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        notificationService = new NotificationService(
                notificationRepository,
                roomRepository,
                mongoOperations,
                fixedClock
        );

        alice = new UserPrincipal("u-alice", "alice", "Alice", "pass",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        bob = new UserPrincipal("u-bob", "bob", "Bob", "pass",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test
    @DisplayName("getInbox returns empty response when user has no notifications")
    void getInbox_empty() {
        when(notificationRepository.findByUserIdOrderByCreatedAtDesc(alice.getId()))
                .thenReturn(List.of());

        NotificationInboxResponse response = notificationService.getInbox(alice);

        assertThat(response.getUnreadCount()).isZero();
        assertThat(response.getNotifications()).isEmpty();
    }

    @Test
    @DisplayName("getInbox accurately computes unread failures and active claims, enriching room numbers")
    void getInbox_withNotifications() {
        Instant slotStart = now.plus(Duration.ofMinutes(20));

        Notification activeClaim = Notification.builder()
                .id("notif-1")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .type(NotificationType.CLAIM_OPPORTUNITY)
                .status(NotificationStatus.PENDING)
                .roundId("round-1")
                .createdAt(now.minusSeconds(10))
                .expiresAt(now.plusSeconds(110)) // Active!
                .build();

        Notification unreadFailure = Notification.builder()
                .id("notif-2")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.PENDING) // Unread!
                .createdAt(now.minusSeconds(60))
                .build();

        Notification readFailure = Notification.builder()
                .id("notif-3")
                .userId(alice.getId())
                .roomId("room-1")
                .slotStart(slotStart)
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.READ)
                .createdAt(now.minusSeconds(120))
                .build();

        when(notificationRepository.findByUserIdOrderByCreatedAtDesc(alice.getId()))
                .thenReturn(List.of(activeClaim, unreadFailure, readFailure));

        Room room = Room.builder().id("room-1").roomNumber("101").build();
        when(roomRepository.findAllById(List.of("room-1"))).thenReturn(List.of(room));

        NotificationInboxResponse response = notificationService.getInbox(alice);

        assertThat(response.getUnreadCount()).isEqualTo(2); // 1 active claim + 1 unread failure
        assertThat(response.getActiveClaimCount()).isEqualTo(1);
        assertThat(response.getUnreadFailureCount()).isEqualTo(1);
        assertThat(response.getNotifications()).hasSize(3);

        NotificationDto firstDto = response.getNotifications().get(0);
        assertThat(firstDto.getRoomNumber()).isEqualTo("101");
        assertThat(firstDto.getType()).isEqualTo(NotificationType.CLAIM_OPPORTUNITY);
        assertThat(firstDto.getSlotEnd()).isEqualTo(slotStart.plus(Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("getActiveClaims queries unexpired pending claim opportunities")
    void getActiveClaims_success() {
        Instant slotStart = now.plus(Duration.ofMinutes(25));
        Notification activeClaim = Notification.builder()
                .id("notif-claim")
                .userId(alice.getId())
                .roomId("room-2")
                .slotStart(slotStart)
                .type(NotificationType.CLAIM_OPPORTUNITY)
                .status(NotificationStatus.PENDING)
                .roundId("round-99")
                .createdAt(now)
                .expiresAt(now.plusSeconds(120))
                .build();

        when(notificationRepository.findActiveClaims(alice.getId(), now))
                .thenReturn(List.of(activeClaim));

        Room room = Room.builder().id("room-2").roomNumber("201").build();
        when(roomRepository.findAllById(List.of("room-2"))).thenReturn(List.of(room));

        ActiveClaimsResponse response = notificationService.getActiveClaims(alice);

        assertThat(response.getTotalCount()).isEqualTo(1);
        assertThat(response.getClaims().get(0).getRoomNumber()).isEqualTo("201");
    }

    @Test
    @DisplayName("markAsRead transitions SCHEDULE_FAILURE from PENDING to READ")
    void markAsRead_success() {
        Notification failureNotice = Notification.builder()
                .id("notif-fail")
                .userId(alice.getId())
                .roomId("room-1")
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.PENDING)
                .build();

        when(notificationRepository.findById("notif-fail")).thenReturn(Optional.of(failureNotice));
        when(notificationRepository.save(any(Notification.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Room room = Room.builder().id("room-1").roomNumber("101").build();
        when(roomRepository.findAllById(List.of("room-1"))).thenReturn(List.of(room));

        NotificationDto dto = notificationService.markAsRead("notif-fail", alice);

        assertThat(dto.getStatus()).isEqualTo(NotificationStatus.READ);
        assertThat(dto.isRead()).isTrue();
        verify(notificationRepository).save(failureNotice);
    }

    @Test
    @DisplayName("markAsRead throws ResourceNotFoundException if notification belongs to another user")
    void markAsRead_unauthorizedUser_throwsNotFound() {
        Notification failureNotice = Notification.builder()
                .id("notif-fail")
                .userId(bob.getId()) // Belongs to Bob!
                .roomId("room-1")
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.PENDING)
                .build();

        when(notificationRepository.findById("notif-fail")).thenReturn(Optional.of(failureNotice));

        assertThatThrownBy(() -> notificationService.markAsRead("notif-fail", alice))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("not found");
    }

    @Test
    @DisplayName("markAllFailuresAsRead updates all pending failure notices via updateMulti")
    void markAllFailuresAsRead_success() {
        UpdateResult result = UpdateResult.acknowledged(4, 4L, null);
        when(mongoOperations.updateMulti(any(Query.class), any(Update.class), eq(Notification.class)))
                .thenReturn(result);

        long count = notificationService.markAllFailuresAsRead(alice);

        assertThat(count).isEqualTo(4);
        verify(mongoOperations).updateMulti(any(Query.class), any(Update.class), eq(Notification.class));
    }
}
