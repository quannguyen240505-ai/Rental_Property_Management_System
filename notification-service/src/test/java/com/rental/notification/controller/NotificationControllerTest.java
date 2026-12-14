package com.rental.notification.controller;

import com.rental.notification.dto.NotificationResponse;
import com.rental.notification.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class NotificationControllerTest {

    private NotificationService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(NotificationService.class);
        mvc = MockMvcBuilders.standaloneSetup(
                new NotificationController(service)).build();
    }

    @Test
    void preservesNotFoundForUnauthorizedRecipient() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID notificationId = UUID.randomUUID();

        when(service.markRead(userId, notificationId))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Notification not found"));

        mvc.perform(patch("/api/notifications/{id}/read", notificationId)
                .principal(new UsernamePasswordAuthenticationToken(
                        userId.toString(), null, List.of())))
                .andExpect(status().isNotFound());
    }

    @Test
    void readAllUsesOnlyAuthenticatedRecipient() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID notificationId = UUID.randomUUID();
        Instant now = Instant.now();
        when(service.markAllRead(userId)).thenReturn(List.of(new NotificationResponse(
                notificationId, "QA", "Test", "PROPERTY", true, now, now)));
        mvc.perform(patch("/api/notifications/me/read-all")
                .principal(new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].read").value(true));
        verify(service).markAllRead(userId);
        verifyNoMoreInteractions(service);
    }

    @Test
    void returnsSuccessForAuthorizedRecipient() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID notificationId = UUID.randomUUID();
        Instant now = Instant.now();

        when(service.markRead(userId, notificationId))
                .thenReturn(new NotificationResponse(
                        notificationId, "QA", "Test", "PROPERTY",
                        true, now, now));

        mvc.perform(patch("/api/notifications/{id}/read", notificationId)
                .principal(new UsernamePasswordAuthenticationToken(
                        userId.toString(), null, List.of())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.read").value(true));
    }
}