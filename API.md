# Watch Party backend API

Everything a frontend needs: REST for accounts and rooms, one WebSocket per room for everything live.

- Base URL (dev): `http://localhost:8080`
- Opening the base URL itself (`GET /`) needs no sign-in and answers
  `{"service": "Watch Party backend", "status": "running", "health": "/actuator/health"}`.
- All request and response bodies are JSON.
- Errors are JSON problem details: `{"status": 409, "title": "Conflict", "detail": "Room is full"}`.
- Doing something too often is answered with `429` and a `Retry-After` header (see section 5).
- CORS: any `http://localhost:*` origin is allowed in dev. In production set `CORS_ALLOWED_ORIGINS` to the
  exact frontend origins and `SESSION_COOKIE_SECURE=true`.

## 1. Authentication

Every call except the five below needs `Authorization: Bearer <accessToken>`.

| Call | Body | Returns |
|---|---|---|
| `POST /api/auth/register` | `{displayName, email, password}` (password 8-72 chars) | `201 {message, userId}`. Does not sign in. |
| `POST /api/auth/login` | `{email, password}` | `{accessToken, tokenType, expiresIn, userId, email, displayName}` (token lasts 15 min) + session cookie |
| `POST /api/auth/guest` | `{displayName}` | `{accessToken, tokenType, expiresIn, guestId, displayName}` (token lasts 12 h) + session cookie |
| `POST /api/auth/refresh` | none (session cookie) | `{accessToken, tokenType, expiresIn, userId, displayName, email?, guest}`. `401` if there is no valid session |
| `POST /api/auth/logout` | none (session cookie) | `204`. Ends the session |

Guests and registered users can do exactly the same things in rooms. `expiresIn` is in milliseconds.

**Staying signed in.** Signing in (login or guest) also sets an `HttpOnly` cookie, `watchparty_session`, that
page scripts cannot read. It is sent only to `/api/auth/*`, so those calls must be made with credentials
(`fetch(..., { credentials: 'include' })` or axios `withCredentials: true`); no other call needs or accepts
cookies. A client should:

- keep the access token in memory only (not in `localStorage`),
- call `/refresh` when the page loads to restore the signed-in state, and again shortly before the access
  token expires (or after a `401`),
- call `/logout` to sign out.

A registered user's session lasts 30 days and a guest's 12 hours; every refresh restarts that clock.

## 2. Rooms (REST)

| Call | Body | Returns |
|---|---|---|
| `POST /api/rooms` | `{name, playbackControl?}` | `201` Room |
| `POST /api/rooms/{code}/join` | none | Room. `404` unknown code, `409` room full. Joining a room you are already in changes nothing |
| `GET /api/rooms/{code}` | none | Room (members only, otherwise `403`). `404` unknown code |
| `POST /api/rooms/{code}/leave` | none | `204`. If the host leaves, the room closes for everyone |
| `PUT /api/rooms/{code}/video` | `{url, title?}` | PlaybackState. `400` unusable link, `403` not allowed |
| `POST /api/rooms/{code}/video/upload` | multipart form: `file`, optional `title` | PlaybackState. `400` not a supported video, `403` not allowed, `413` too large |
| `POST /api/rooms/{code}/video/upload/init` | `{filename, title?, size}` | `{uploadId, chunkSize, chunkCount}`: starts a chunked upload (below). `400` not a video name, `403` not allowed, `413` too large, `429` too many uploads in progress, `507` no disk space |
| `PUT /api/rooms/{code}/video/upload/{uploadId}/chunks/{index}` | the chunk's bytes, `Content-Type: application/octet-stream` | `{index, uploadedChunks, uploadedBytes, playback}`; `playback` (the room's new PlaybackState) only from the chunk that completed the file. `400` wrong length or index, or not a video, `404` unknown upload, `411` no length |
| `GET /api/rooms/{code}/video/upload/{uploadId}` | none | `{uploadId, size, chunkSize, chunkCount, receivedChunks, receivedBytes, receivedIndexes, complete, playback?}` |
| `DELETE /api/rooms/{code}/video/upload/{uploadId}` | none | `204`: the upload is given up and what arrived is deleted |
| `GET /api/rooms/{code}/video/file/{id}` | none, **no token needed** | the uploaded file, with byte-range support (`206`; `416` with no body for a range past the end). `HEAD` works too |

- `playbackControl`: `EVERYONE` (default, any member can choose the video and play/pause/seek) or `HOST_ONLY`.
- Room codes are 6 characters, not case-sensitive. A room holds at most 4 people.
- `PUT .../video` accepts a direct video URL (mp4, webm, HLS...) or any YouTube link; the type is detected.
- Whichever way a video is chosen, playback restarts paused at 0 and the new state is broadcast to the room.

**Uploads.** Anyone who may control playback (guests included) can upload an MP4, M4V, MOV, WebM, MKV or OGV
file of up to 2 GB. It is stored and served exactly as uploaded, so quality is untouched. A room keeps one
upload at a time: it is deleted when another video is chosen or the room closes.

**Chunked uploads**, for files over a few megabytes (the frontend uses them above 8 MB):

1. `POST .../video/upload/init` with the file's name and size. The server checks permission, the size
   and the name, sets the disk space aside and answers with the chunk size and count.
2. `PUT` each chunk (`index` from 0; every chunk is `chunkSize` bytes except the last) as the raw
   request body, a few at a time, in any order. Each one is checked (owner, room, exact length) before
   it is read, then written straight to disk. Chunk 0 must start like a video file, or the upload is
   refused at once.
3. The chunk that completes the file stores it, makes it the room's video (broadcast as usual) and
   answers with `playback`.

Sending a chunk again is harmless, also after the upload finished: a client that lost the answer to its
last chunk gets the same answer again (for 10 minutes), and `GET .../upload/{uploadId}` says
`complete: true` with the `playback` it ended with. Only the person who started an upload can send to
it, see it or cancel it; anyone else gets `404`. Each person can have 3 uploads in progress. An upload
is deleted when it is cancelled, when its room closes, after an hour without a chunk, and on a server
restart.

```js
const form = new FormData();
form.append('file', fileInput.files[0]);
await fetch(`${API}/api/rooms/${code}/video/upload`, {
  method: 'POST',
  headers: { Authorization: `Bearer ${token}` }, // do not set Content-Type: the browser adds the boundary
  body: form,
});
```

Use `XMLHttpRequest` (or axios) instead of `fetch` if you want an upload progress bar.

Room:

```json
{
  "code": "7A4GLQ", "name": "Friday Movie Night",
  "hostId": "3a28...", "hostName": "Asha", "createdAt": "2026-11-26T06:30:00Z",
  "playbackControl": "EVERYONE", "maxParticipants": 4,
  "participants": [
    {"id": "3a28...", "displayName": "Asha", "guest": true, "joinedAt": "2026-11-26T06:30:00Z", "online": true}
  ],
  "hostOnline": false,
  "hostGraceDeadline": "2026-11-26T06:31:10.250Z",
  "playback": { "...PlaybackState, see section 4..." }
}
```

- `participants[].online`: whether that person has an open WebSocket connection to the room right now.
- `hostOnline` and `hostGraceDeadline`: whether the host is connected and, while they are not, when the room
  closes unless they (re)connect. `hostGraceDeadline` is absent while the host is connected. It is the server's
  time: compare it with `playback.serverTime` (the server's clock at this response) or with the clock offset
  from section 4, not with the device's own clock.

**Host-controlled lifetime.** A room only lives while its host is connected to the WebSocket. After creating
a room, the host must connect within 30 seconds. If the host's last connection drops, the room closes
30 seconds later unless the host reconnects.

**Keeping your place.** Everyone else keeps their place the same way, with more time: someone whose last
connection dropped, or who joined and never connected, is removed from the room after 2 minutes
(`app.room.participant-grace-period`). The room gets `PARTICIPANT_LEFT` and the place is free. They can join
again like anyone else; until they do, their WebSocket connection is refused with "Join the room before
connecting". The host is never removed this way: their room closes instead.

## 3. WebSocket (STOMP)

One connection per room, after joining it through REST.

- URL: `ws://localhost:8080/ws`
- CONNECT headers: `Authorization: Bearer <accessToken>` and `room: <code>`
- Heartbeats: 10 s in both directions.

```js
import { Client } from '@stomp/stompjs';

const client = new Client({
  brokerURL: 'ws://localhost:8080/ws',
  connectHeaders: { Authorization: `Bearer ${token}`, room: code },
  heartbeatIncoming: 10000, heartbeatOutgoing: 10000,
  reconnectDelay: 2000, // reconnect well inside the host's 30 s grace period
  onConnect: () => {
    client.subscribe(`/topic/rooms/${code}`, m => onRoomEvent(JSON.parse(m.body)));
    client.subscribe(`/topic/rooms/${code}/playback`, m => onPlayback(JSON.parse(m.body)));
    client.subscribe(`/topic/rooms/${code}/chat`, m => onChat(JSON.parse(m.body)));
    client.subscribe('/user/queue/errors', m => onError(JSON.parse(m.body)));
    client.subscribe('/user/queue/time', m => onTime(JSON.parse(m.body)));
    client.subscribe(`/app/rooms/${code}/playback`, m => onPlayback(JSON.parse(m.body))); // current state, once
    client.subscribe(`/app/rooms/${code}/chat`, m => onHistory(JSON.parse(m.body)));      // chat history, once
  },
});
client.activate();
```

| Direction | Destination | Payload |
|---|---|---|
| receive | `/topic/rooms/{code}` | RoomEvent |
| receive | `/topic/rooms/{code}/playback` | PlaybackState, after every change |
| receive | `/topic/rooms/{code}/chat` | ChatMessage |
| receive | `/user/queue/errors` | `{message, destination}` when one of your messages was rejected; `destination` is where you sent it, e.g. `/app/rooms/7A4GLQ/playback` |
| receive | `/user/queue/time` | `{clientTime, serverTime}` reply to a time request |
| subscribe once | `/app/rooms/{code}/playback` | the current PlaybackState |
| subscribe once | `/app/rooms/{code}/chat` | array of recent ChatMessages, oldest first (up to 100) |
| send | `/app/rooms/{code}/playback` | PlaybackCommand |
| send | `/app/rooms/{code}/chat` | `{text}` (1-500 chars) |
| send | `/app/rooms/{code}/time` | `{clientTime}` |

Sending anywhere else, or touching another room's destinations, closes the connection with a STOMP ERROR frame.
The server closes the socket with code `4000` when the room is closed and `4001` when you left it.

RoomEvent (`type` decides which extra field is present):

```json
{"type": "PARTICIPANT_JOINED",  "roomCode": "7A4GLQ", "timestamp": "...", "participant": {"id": "...", "displayName": "Ravi", "guest": true, "joinedAt": "..."}}
{"type": "PARTICIPANT_LEFT",    "roomCode": "7A4GLQ", "timestamp": "...", "participantId": "..."}
{"type": "PARTICIPANT_ONLINE",  "roomCode": "7A4GLQ", "timestamp": "...", "participantId": "..."}
{"type": "PARTICIPANT_OFFLINE", "roomCode": "7A4GLQ", "timestamp": "...", "participantId": "..."}
{"type": "HOST_OFFLINE",       "roomCode": "7A4GLQ", "timestamp": "...", "hostGraceDeadline": "..."}
{"type": "HOST_ONLINE",        "roomCode": "7A4GLQ", "timestamp": "..."}
{"type": "ROOM_CLOSED",        "roomCode": "7A4GLQ", "timestamp": "...", "reason": "HOST_LEFT | HOST_TIMEOUT"}
```

- `PARTICIPANT_ONLINE` / `PARTICIPANT_OFFLINE`: someone's first connection opened, or their last one closed.
  Sent for the host too, next to `HOST_ONLINE` / `HOST_OFFLINE`. Someone who has just joined is offline until
  their `PARTICIPANT_ONLINE` arrives, usually a moment later.
- `PARTICIPANT_LEFT`: someone left, or was removed after staying offline too long.
- Events only tell what changed while you were connected. After connecting or reconnecting, read the Room
  again (`GET /api/rooms/{code}`): it has everyone's `online` state and the host's.

ChatMessage: `{"id": "...", "senderId": "...", "senderName": "Ravi", "text": "hello", "sentAt": 1795847400000}`

## 4. Synchronized playback

The server is the single source of truth. It never touches the video itself: every viewer's browser plays
the original stream straight from its source, and the server only keeps everyone at the same position.

PlaybackState (all times are server epoch milliseconds):

```json
{
  "source": {"type": "YOUTUBE", "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "videoId": "dQw4w9WgXcQ", "title": "..."},
  "playing": true,
  "positionMs": 12000,
  "playbackRate": 1.0,
  "updatedAt": 1795847400000,
  "updatedBy": "3a28...",
  "version": 7,
  "serverTime": 1795847400050
}
```

- `source` is absent until someone chooses a video. `type` says how to play it:
  - `DIRECT_URL`: play `url` in a `<video>` element.
  - `YOUTUBE`: load `videoId` with the YouTube IFrame Player API.
  - `UPLOAD`: `url` is a path on this backend such as `/api/rooms/7A4GLQ/video/file/6f1c...`. Play
    `API_BASE_URL + url` in a `<video>` element. No token is needed: the long random id in the URL is the
    key, and only room members are told it.
- `positionMs` is where the video was at `updatedAt`. `version` goes up by one on every change.

PlaybackCommand: always send what your player is doing now.

```json
{"playing": true,  "positionMs": 12000}                        // play
{"playing": false, "positionMs": 15400}                        // pause
{"playing": true,  "positionMs": 90000}                        // seek (playing = whatever it was)
{"playing": true,  "positionMs": 90000, "playbackRate": 1.5}   // change speed (0.25 to 4, optional)
{"playing": true,  "positionMs": 12000, "version": 7}          // made from the state at version 7 (optional)
```

`version` (optional) is the version of the state the command was made from. If someone else changed the
room since, the command is refused ("Someone else changed the playback at the same moment.", on
`/user/queue/errors`) and the sender follows the newer state, which it received as usual. Changes made
since by the sender themselves do not count, so a quick play-then-pause or a dragged seek bar all apply.
A command without `version` is always applied.

### What the client does

1. **Clock offset.** Send `{clientTime: Date.now()}` to `/app/rooms/{code}/time` a few times. For each reply:
   `roundTrip = Date.now() - clientTime` and `offset = serverTime - (clientTime + roundTrip / 2)`.
   Keep the offset from the reply with the smallest round trip. Then `serverNow = Date.now() + offset`.
2. **Apply states.** Ignore a state whose `version` is not higher than the last one applied. Otherwise:
   `target = positionMs + (playing ? (serverNow - updatedAt) * playbackRate : 0)`.
   Load the source if it changed, set the speed, then play or pause.
   If the player is more than about 500 ms away from `target`, seek to it.
3. **Stay in sync.** While playing, repeat the comparison every few seconds and correct drift the same way.
4. **User actions.** When the local user plays, pauses or seeks, send a PlaybackCommand. Everyone, including
   the sender, then follows the state the server broadcasts. Mark changes your own code makes to the player
   so they are not sent back as new commands.
5. **Joining and reconnecting.** Use `playback` from the REST room response, or subscribe to
   `/app/rooms/{code}/playback` for a fresh snapshot.

In `HOST_ONLY` rooms, hide the controls for non-hosts; their commands are answered on `/user/queue/errors`.

## 5. Rate limits

Each limit is "at most N times per period". Over REST, one too many is answered with `429`, a `Retry-After`
header (seconds) and a `detail` such as "Too many attempts. Try again in 42 seconds." Over the WebSocket the
message is not acted on and the reason arrives on `/user/queue/errors`; the connection stays open.

| What | Default | Counted per |
|---|---|---|
| Sign in | 10 / minute | client address, and email address tried |
| Create an account | 5 / 10 minutes | client address |
| Enter as a guest | 30 / 10 minutes | client address |
| Refresh the session | 120 / minute | client address |
| Create a room | 10 / minute | user or guest |
| Join a room | 30 / minute | user or guest |
| Choose a video by link | 20 / minute | user or guest |
| Send an upload chunk | 600 / minute | user or guest |
| Look up a room code that does not exist (`GET`, `join`, `leave`) | 20 / 10 minutes | client address; once used up, **every** room lookup from that address is refused until the period ends |
| Upload a video (a chunked upload counts when it starts) | 5 / 10 minutes | user or guest |
| Chat messages | 10 / 10 seconds | user or guest |
| Play, pause, seek | 120 / 10 seconds | user or guest |

They are settings (`app.rate-limit.*`, written like `10/1m`), and `RATE_LIMIT_ENABLED=false` switches them
all off. Behind a reverse proxy, set `server.forward-headers-strategy=native` so the address counted is the
visitor's and not the proxy's.
