package com.watchparty.backend.websocket;

import com.watchparty.backend.dto.ChatRequest;
import com.watchparty.backend.dto.MusicBufferingCommand;
import com.watchparty.backend.dto.MusicEndedCommand;
import com.watchparty.backend.dto.MusicEvent;
import com.watchparty.backend.dto.MusicPlaybackCommand;
import com.watchparty.backend.dto.MusicTrackCommand;
import com.watchparty.backend.dto.PlaybackCommand;
import com.watchparty.backend.dto.SocketError;
import com.watchparty.backend.dto.TimeSync;
import com.watchparty.backend.exception.RateLimitExceededException;
import com.watchparty.backend.exception.RoomActionRefusedException;
import com.watchparty.backend.model.ChatMessage;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.service.ChatService;
import com.watchparty.backend.service.MusicService;
import com.watchparty.backend.service.PlaybackService;
import com.watchparty.backend.service.RateLimiter;

import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.handler.annotation.support.MethodArgumentNotValidException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.messaging.simp.annotation.SubscribeMapping;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Controller;

import java.util.List;

/**
 * Messages clients exchange with the server over a room's WebSocket connection.
 * <pre>
 * SEND      /app/rooms/{code}/playback   play / pause / seek  -> new state on /topic/rooms/{code}/playback
 * SUBSCRIBE /app/rooms/{code}/playback   replies once with the current playback state
 * SEND      /app/rooms/{code}/chat       chat message         -> broadcast on /topic/rooms/{code}/chat
 * SUBSCRIBE /app/rooms/{code}/chat       replies once with the recent chat history
 * SEND      /app/rooms/{code}/time       clock sync           -> reply on /user/queue/time
 *
 * Music rooms (state broadcast on /topic/rooms/{code}/music, see MusicEvent):
 * SEND      /app/rooms/{code}/music/playback   play / pause / seek in the current song
 * SEND      /app/rooms/{code}/music/track      go to another song of the queue
 * SEND      /app/rooms/{code}/music/ended      this listener's player reached the end of the song
 * SEND      /app/rooms/{code}/music/buffering  this listener's player is (not) waiting for data
 * SUBSCRIBE /app/rooms/{code}/music            replies once with MUSIC_STATE_SYNC
 * </pre>
 * Rejected messages (not allowed, not valid, too many too quickly) get a private reply on
 * {@code /user/queue/errors}.
 * {@link StompAuthChannelInterceptor} has already checked that {code} is the connection's own room,
 * so handlers take the room from the connection.
 */
@Controller
public class RoomMessagingController {

    private static final Logger log = LoggerFactory.getLogger(RoomMessagingController.class);

    private final PlaybackService playbackService;
    private final MusicService musicService;
    private final ChatService chatService;
    private final RateLimiter rateLimiter;

    public RoomMessagingController(PlaybackService playbackService, MusicService musicService,
                                   ChatService chatService, RateLimiter rateLimiter) {
        this.playbackService = playbackService;
        this.musicService = musicService;
        this.chatService = chatService;
        this.rateLimiter = rateLimiter;
    }

    @MessageMapping("/rooms/{code}/playback")
    public void playback(@Valid @Payload PlaybackCommand command, SimpMessageHeaderAccessor headers) {
        RoomConnection connection = connection(headers);
        rateLimiter.check(rateLimiter.limits().playback(), "playback", connection.userId(),
                "You are controlling the video too quickly.");
        playbackService.apply(connection, command);
    }

    @SubscribeMapping("/rooms/{code}/playback")
    public PlaybackState currentPlayback(SimpMessageHeaderAccessor headers) {
        return playbackService.currentState(connection(headers).roomCode());
    }

    @MessageMapping("/rooms/{code}/music/playback")
    public void musicPlayback(@Valid @Payload MusicPlaybackCommand command, SimpMessageHeaderAccessor headers) {
        RoomConnection connection = connection(headers);
        checkMusicRate(connection);
        musicService.applyPlayback(connection, command);
    }

    @MessageMapping("/rooms/{code}/music/track")
    public void musicTrack(@Valid @Payload MusicTrackCommand command, SimpMessageHeaderAccessor headers) {
        RoomConnection connection = connection(headers);
        checkMusicRate(connection);
        musicService.changeTrack(connection, command);
    }

    @MessageMapping("/rooms/{code}/music/ended")
    public void musicEnded(@Valid @Payload MusicEndedCommand command, SimpMessageHeaderAccessor headers) {
        RoomConnection connection = connection(headers);
        checkMusicRate(connection);
        musicService.trackEnded(connection, command);
    }

    @MessageMapping("/rooms/{code}/music/buffering")
    public void musicBuffering(@Valid @Payload MusicBufferingCommand command, SimpMessageHeaderAccessor headers) {
        RoomConnection connection = connection(headers);
        rateLimiter.check(rateLimiter.limits().playback(), "music-buffering", connection.userId(),
                "Your player is reporting its buffering too often.");
        musicService.reportBuffering(connection, command.buffering());
    }

    @SubscribeMapping("/rooms/{code}/music")
    public MusicEvent currentMusic(SimpMessageHeaderAccessor headers) {
        return musicService.stateSync(connection(headers).roomCode());
    }

    // Play, pause, seek and changes of song share one budget, like a video room's controls
    private void checkMusicRate(RoomConnection connection) {
        rateLimiter.check(rateLimiter.limits().playback(), "playback", connection.userId(),
                "You are controlling the music too quickly.");
    }

    @MessageMapping("/rooms/{code}/chat")
    public void chat(@Valid @Payload ChatRequest request, SimpMessageHeaderAccessor headers) {
        RoomConnection connection = connection(headers);
        rateLimiter.check(rateLimiter.limits().chat(), "chat", connection.userId(),
                "You are sending messages too quickly.");
        chatService.send(connection, request);
    }

    @SubscribeMapping("/rooms/{code}/chat")
    public List<ChatMessage> chatHistory(SimpMessageHeaderAccessor headers) {
        return chatService.history(connection(headers).roomCode());
    }

    @MessageMapping("/rooms/{code}/time")
    @SendToUser(value = "/queue/time", broadcast = false)
    public TimeSync.Response time(@Payload TimeSync.Request request) {
        return new TimeSync.Response(request.clientTime(), System.currentTimeMillis());
    }

    /**
     * Tells the sender why their message was rejected, and which destination it was sent to. Only
     * messages written for people are passed on; anything unexpected gets a generic message, so
     * internal details never reach a client.
     */
    @MessageExceptionHandler
    @SendToUser(value = "/queue/errors", broadcast = false)
    public SocketError handleError(Exception exception, SimpMessageHeaderAccessor headers) {
        return new SocketError(messageFor(exception), headers.getDestination());
    }

    private static String messageFor(Exception exception) {
        if (exception instanceof AccessDeniedException || exception instanceof RoomActionRefusedException) {
            return exception.getMessage();
        }
        if (exception instanceof RateLimitExceededException tooMany) {
            return tooMany.getReason();
        }
        if (exception instanceof MethodArgumentNotValidException invalid) {
            return validationMessage(invalid);
        }
        if (exception instanceof org.springframework.messaging.converter.MessageConversionException) {
            log.debug("Unreadable WebSocket message", exception); // a client's mistake, not ours
            return "The message could not be read";
        }
        log.warn("Could not handle a WebSocket message", exception);
        return "The message could not be processed";
    }

    private static RoomConnection connection(SimpMessageHeaderAccessor headers) {
        return RoomConnection.from(headers.getSessionAttributes())
                .orElseThrow(() -> new AccessDeniedException("Not connected to a room"));
    }

    private static String validationMessage(MethodArgumentNotValidException invalid) {
        if (invalid.getBindingResult() != null && invalid.getBindingResult().getFieldError() != null) {
            var error = invalid.getBindingResult().getFieldError();
            return error.getField() + ": " + error.getDefaultMessage();
        }
        return "Invalid message";
    }
}
