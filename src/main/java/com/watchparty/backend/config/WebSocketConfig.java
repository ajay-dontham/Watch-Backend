package com.watchparty.backend.config;

import com.watchparty.backend.websocket.StompAuthChannelInterceptor;
import com.watchparty.backend.websocket.WebSocketSessionRegistry;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.messaging.StompSubProtocolErrorHandler;

/**
 * STOMP over WebSocket at {@code /ws}.
 * <ul>
 *   <li>{@code /topic/...}: broadcasts to a room (events, playback state, chat).</li>
 *   <li>{@code /app/...}: messages handled by the server (see RoomMessagingController).</li>
 *   <li>{@code /user/queue/...}: private replies to one client (errors, clock sync).</li>
 *   <li>Heartbeats every 10s: a client that silently disappears (sleep, network loss) is
 *       treated as disconnected after about 30s without one.</li>
 * </ul>
 * The in-memory broker serves clients connected to this instance; running several instances
 * would need a shared broker (STOMP broker relay) instead.
 */
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private static final long HEARTBEAT_MILLIS = 10_000;

    private final StompAuthChannelInterceptor authInterceptor;
    private final WebSocketSessionRegistry sessionRegistry;
    private final CorsProperties corsProperties;
    private TaskScheduler heartbeatScheduler;

    public WebSocketConfig(StompAuthChannelInterceptor authInterceptor,
                           WebSocketSessionRegistry sessionRegistry,
                           CorsProperties corsProperties) {
        this.authInterceptor = authInterceptor;
        this.sessionRegistry = sessionRegistry;
        this.corsProperties = corsProperties;
    }

    // Spring's own broker scheduler (the scheduled jobs have theirs, see SchedulingConfig); @Lazy
    // avoids a circular reference
    @Autowired
    public void setHeartbeatScheduler(@Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler messageBrokerTaskScheduler) {
        this.heartbeatScheduler = messageBrokerTaskScheduler;
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(corsProperties.allowedOriginPatterns().toArray(String[]::new));
        registry.setErrorHandler(new AccessDeniedReasonErrorHandler());
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.setApplicationDestinationPrefixes("/app");
        // Deliver broadcasts to each client in the order they were published: a room's playback
        // states and chat messages must not overtake each other on the way out
        registry.setPreservePublishOrder(true);
        registry.enableSimpleBroker("/topic", "/queue")
                .setHeartbeatValue(new long[] {HEARTBEAT_MILLIS, HEARTBEAT_MILLIS})
                .setTaskScheduler(heartbeatScheduler);
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(authInterceptor);
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration.addDecoratorFactory(sessionRegistry::decorate);
    }

    /** Puts the actual reason (e.g. "Join the room before connecting") into STOMP ERROR frames for rejected clients. */
    private static final class AccessDeniedReasonErrorHandler extends StompSubProtocolErrorHandler {
        @Override
        public Message<byte[]> handleClientMessageProcessingError(Message<byte[]> clientMessage, Throwable ex) {
            if (ex instanceof MessageDeliveryException && ex.getCause() instanceof AccessDeniedException denied) {
                return super.handleClientMessageProcessingError(clientMessage, denied);
            }
            return super.handleClientMessageProcessingError(clientMessage, ex);
        }
    }
}
