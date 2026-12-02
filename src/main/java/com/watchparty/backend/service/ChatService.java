package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.ChatRequest;
import com.watchparty.backend.model.ChatMessage;
import com.watchparty.backend.repository.ChatRepository;
import com.watchparty.backend.websocket.RoomConnection;
import com.watchparty.backend.websocket.RoomEventPublisher;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
public class ChatService {

    private final ChatRepository chatRepository;
    private final RoomEventPublisher events;
    private final RoomProperties properties;

    public ChatService(ChatRepository chatRepository, RoomEventPublisher events, RoomProperties properties) {
        this.chatRepository = chatRepository;
        this.events = events;
        this.properties = properties;
    }

    /** Stores a message in the room's history and broadcasts it. The sender is taken from the connection, never from the client. */
    public void send(RoomConnection connection, ChatRequest request) {
        ChatMessage message = new ChatMessage(
                UUID.randomUUID(),
                connection.userId(),
                connection.displayName(),
                request.text().trim(),
                System.currentTimeMillis());

        if (chatRepository.append(connection.roomCode(), message, properties.chatHistorySize(), properties.ttl())) {
            events.publishChat(connection.roomCode(), message);
        }
    }

    /** Recent messages, oldest first, for a client that just connected. */
    public List<ChatMessage> history(String roomCode) {
        return chatRepository.findRecent(roomCode);
    }
}
