package com.watchparty.backend.websocket;

import com.watchparty.backend.dto.MusicEvent;
import com.watchparty.backend.dto.RoomEvent;
import com.watchparty.backend.model.ChatMessage;
import com.watchparty.backend.model.PlaybackState;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

/**
 * Broadcasts to everyone connected to a room:
 * <pre>
 * /topic/rooms/{code}            room events (joins, leaves, host online/offline, room closed)
 * /topic/rooms/{code}/playback   the complete playback state after every change
 * /topic/rooms/{code}/chat       chat messages
 * /topic/rooms/{code}/music      a music room's queue and playback after every change
 * </pre>
 */
@Component
public class RoomEventPublisher {

    public static final String ROOM_TOPIC_PREFIX = "/topic/rooms/";

    private final SimpMessagingTemplate messagingTemplate;

    public RoomEventPublisher(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    public void publish(RoomEvent event) {
        messagingTemplate.convertAndSend(ROOM_TOPIC_PREFIX + event.roomCode(), event);
    }

    public void publishPlayback(String roomCode, PlaybackState state) {
        messagingTemplate.convertAndSend(ROOM_TOPIC_PREFIX + roomCode + "/playback", state);
    }

    public void publishChat(String roomCode, ChatMessage message) {
        messagingTemplate.convertAndSend(ROOM_TOPIC_PREFIX + roomCode + "/chat", message);
    }

    public void publishMusic(MusicEvent event) {
        messagingTemplate.convertAndSend(ROOM_TOPIC_PREFIX + event.roomCode() + "/music", event);
    }
}
