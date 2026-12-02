package com.watchparty.backend.websocket;

import com.watchparty.backend.service.RoomLifecycleService;

import org.springframework.context.event.EventListener;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionConnectEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

/** Feeds STOMP connect/disconnect events (published after authentication succeeded) into the room lifecycle. */
@Component
public class RoomPresenceListener {

    private final RoomLifecycleService lifecycleService;

    public RoomPresenceListener(RoomLifecycleService lifecycleService) {
        this.lifecycleService = lifecycleService;
    }

    @EventListener
    public void onConnect(SessionConnectEvent event) {
        MessageHeaders headers = event.getMessage().getHeaders();
        String sessionId = SimpMessageHeaderAccessor.getSessionId(headers);

        RoomConnection.from(SimpMessageHeaderAccessor.getSessionAttributes(headers))
                .ifPresent(connection -> lifecycleService.connected(sessionId, connection));
    }

    // Fires for clean DISCONNECTs, closed tabs, network drops and missed heartbeats
    @EventListener
    public void onDisconnect(SessionDisconnectEvent event) {
        lifecycleService.disconnected(event.getSessionId());
    }
}
