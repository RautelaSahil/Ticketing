package com.ticketing.controller;

import com.ticketing.dto.ActiveClaimsResponse;
import com.ticketing.dto.NotificationDto;
import com.ticketing.dto.NotificationInboxResponse;
import com.ticketing.model.NotificationStatus;
import com.ticketing.model.NotificationType;
import com.ticketing.security.UserPrincipal;
import com.ticketing.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class NotificationControllerTest {

    @Mock
    private NotificationService notificationService;

    @InjectMocks
    private NotificationController notificationController;

    private MockMvc mockMvc;
    private UserPrincipal testUser;

    @BeforeEach
    void setUp() {
        testUser = new UserPrincipal("u-123", "alice", "Alice", "pass",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));

        mockMvc = MockMvcBuilders.standaloneSetup(notificationController)
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter,
                                                  ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest,
                                                  WebDataBinderFactory binderFactory) {
                        return testUser;
                    }
                })
                .build();
    }

    @Test
    @DisplayName("GET /api/notifications/inbox returns 200 with inbox payload")
    void getInbox_success() throws Exception {
        NotificationInboxResponse response = NotificationInboxResponse.builder()
                .serverTime(Instant.now())
                .unreadCount(2)
                .unreadFailureCount(1)
                .activeClaimCount(1)
                .notifications(List.of(
                        NotificationDto.builder()
                                .id("notif-1")
                                .roomNumber("101")
                                .type(NotificationType.CLAIM_OPPORTUNITY)
                                .status(NotificationStatus.PENDING)
                                .build()
                ))
                .build();

        when(notificationService.getInbox(any(UserPrincipal.class))).thenReturn(response);

        mockMvc.perform(get("/api/notifications/inbox"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unreadCount").value(2))
                .andExpect(jsonPath("$.notifications[0].roomNumber").value("101"));
    }

    @Test
    @DisplayName("GET /api/notifications/active-claims returns 200 with active claims")
    void getActiveClaims_success() throws Exception {
        ActiveClaimsResponse response = ActiveClaimsResponse.builder()
                .serverTime(Instant.now())
                .totalCount(1)
                .claims(List.of(
                        NotificationDto.builder()
                                .id("notif-claim")
                                .roomNumber("201")
                                .type(NotificationType.CLAIM_OPPORTUNITY)
                                .status(NotificationStatus.PENDING)
                                .build()
                ))
                .build();

        when(notificationService.getActiveClaims(any(UserPrincipal.class))).thenReturn(response);

        mockMvc.perform(get("/api/notifications/active-claims"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(1))
                .andExpect(jsonPath("$.claims[0].roomNumber").value("201"));
    }

    @Test
    @DisplayName("POST /api/notifications/{id}/read marks notification as read")
    void markAsRead_success() throws Exception {
        NotificationDto dto = NotificationDto.builder()
                .id("notif-fail")
                .type(NotificationType.SCHEDULE_FAILURE)
                .status(NotificationStatus.READ)
                .isRead(true)
                .build();

        when(notificationService.markAsRead(eq("notif-fail"), any(UserPrincipal.class))).thenReturn(dto);

        mockMvc.perform(post("/api/notifications/notif-fail/read"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("notif-fail"))
                .andExpect(jsonPath("$.status").value("READ"))
                .andExpect(jsonPath("$.read").value(true));
    }

    @Test
    @DisplayName("POST /api/notifications/read-all marks all failure notifications as read")
    void markAllRead_success() throws Exception {
        when(notificationService.markAllFailuresAsRead(any(UserPrincipal.class))).thenReturn(3L);

        mockMvc.perform(post("/api/notifications/read-all"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.markedCount").value(3));
    }
}
