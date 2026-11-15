package com.ticketing.controller;

import com.ticketing.dto.ClaimSlotRequest;
import com.ticketing.dto.ClaimSlotResponse;
import com.ticketing.security.UserPrincipal;
import com.ticketing.service.ClaimRoundService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reservations")
@RequiredArgsConstructor
public class ClaimController {

    private final ClaimRoundService claimRoundService;

    @PostMapping("/claim")
    public ResponseEntity<ClaimSlotResponse> claimSlot(
            @RequestBody ClaimSlotRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        ClaimSlotResponse response = claimRoundService.claimSlot(request, currentUser);
        return ResponseEntity.ok(response);
    }
}
