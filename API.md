# Watch Party backend API

Everything a frontend needs: REST for accounts and rooms, one WebSocket per room for everything live.

- Base URL (dev): `http://localhost:8080`
- Opening the base URL itself (`GET /`) needs no sign-in and answers
  `{"service": "Watch Party backend", "status": "running", "health": "/actuator/health"}`.
- `GET /actuator/health` (no sign-in) answers `UP` or `DOWN`, checking the database and Redis.
  `GET /actuator/health/liveness` (no sign-in) only says the server is running, asking neither: point an uptime
  monitor at it to keep a host that sleeps when idle (Render's free plan, after 15 minutes) awake, without waking a
  database that suspends when idle (Neon) at every ping.
- All request and response bodies are JSON.
- Errors are JSON problem details: `{"status": 409, "title": "Conflict", "detail": "Room is full"}`.
- Doing something too often is answered with `429` and a `Retry-After` header (see section 5).
- CORS: any `http://localhost:*` origin is allowed in dev. In production set `CORS_ALLOWED_ORIGINS` to the
  exact frontend origins and `SESSION_COOKIE_SECURE=true`.

## 1. Authentication

Every call except the five below, and those marked **no token needed** in section 2, needs
`Authorization: Bearer <accessToken>`.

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
| `POST /api/rooms` | `{name, playbackControl?, type?, queueControl?}` | `201` Room |
| `POST /api/rooms/{code}/join?type=VIDEO\|MUSIC` (`type` optional) | none | Room. `404` unknown code, `409` room full, `409` with `code: "ROOM_TYPE_MISMATCH"` when `type` is given and the room is the other type (nothing changes). Joining a room you are already in changes nothing |
| `GET /api/rooms/{code}` | none | Room (members only, otherwise `403`). `404` unknown code |
| `GET /api/rooms/{code}/preview` | none, **no token needed** | RoomPreview: which room the code opens, before joining (below). `400` not a room code, `404` unknown code or closed room, `429` too many (section 5) |
| `POST /api/rooms/{code}/leave` | none | `204`. If the host leaves, the room closes for everyone |
| `PUT /api/rooms/{code}/video` | `{url, title?}` | PlaybackState. Without a `title`, the server finds one: a YouTube video's own (YouTube's oEmbed, cached; "YouTube video" when YouTube does not answer within 4 seconds), or a file link's name (`Holiday%20trip.mp4` → "Holiday trip"); a stream's generic playlist name (`master.m3u8`, `index.m3u8`…) gives none. `400` unusable link, `403` not allowed, `409` a music room |
| `POST /api/rooms/{code}/video/upload` | multipart form: `file`, optional `title` | PlaybackState. `400` not a supported video, `403` not allowed, `413` too large |
| `POST /api/rooms/{code}/video/upload/init` | `{filename, title?, size}` | `{uploadId, chunkSize, chunkCount}`: starts a chunked upload (below). `400` not a video name, `403` not allowed, `413` too large, `429` too many uploads in progress, `507` no disk space |
| `PUT /api/rooms/{code}/video/upload/{uploadId}/chunks/{index}` | the chunk's bytes, `Content-Type: application/octet-stream` | `{index, uploadedChunks, uploadedBytes, playback}`; `playback` (the room's new PlaybackState) only from the chunk that completed the file. `400` wrong length or index, or not a video, `404` unknown upload, `411` no length |
| `GET /api/rooms/{code}/video/upload/{uploadId}` | none | `{uploadId, size, chunkSize, chunkCount, receivedChunks, receivedBytes, receivedIndexes, complete, playback?}` |
| `DELETE /api/rooms/{code}/video/upload/{uploadId}` | none | `204`: the upload is given up and what arrived is deleted |
| `GET /api/rooms/{code}/video/file/{id}` | none, **no token needed** | the uploaded file, with byte-range support (`206`; `416` with no body for a range past the end). `HEAD` works too |

- `type`: `VIDEO` (default: a watch party) or `MUSIC` (a music party). Chosen at creation and never changed.
  Rooms created before room types existed are `VIDEO` rooms. The `video` endpoints and the video
  `playback` WebSocket messages refuse music rooms (`409` over REST, a refusal on `/user/queue/errors` over
  the WebSocket).
- `playbackControl`: `EVERYONE` (default, any member can choose the video and play/pause/seek) or `HOST_ONLY`.
- `queueControl` (music rooms only): who may add songs to the queue, `EVERYONE` or `HOST_ONLY` (the host always
  may). Not given: the same as `playbackControl`, which is how adding songs worked before this setting existed, so
  older clients and rooms keep their rules. A room's details carry it for music rooms only. So a host can let
  everyone suggest songs while only they control the music (`playbackControl: HOST_ONLY, queueControl: EVERYONE`).
- Room codes are 6 characters, not case-sensitive. A room holds at most 4 people.
- `PUT .../video` accepts a direct video URL (mp4, webm, HLS...) or any YouTube link; the type is detected.
- Whichever way a video is chosen, playback restarts paused at 0 and the new state is broadcast to the room.

**Room type when joining.** A client that opens a room from a type-specific address (`/rooms/{code}` for
videos, `/music/{code}` for music in the web app) sends `?type=`. If the room is the other type the answer is

```json
{ "status": 409, "detail": "This code belongs to a music room", "code": "ROOM_TYPE_MISMATCH", "roomType": "MUSIC" }
```

and the caller is **not** added to the room, so they can be sent to the right address, which joins it.

**Before joining.** The sign-in and join pages show which room a code opens ("You're joining Sunday chill · Neon
Tide is playing · 3 listening") with `GET /api/rooms/{code}/preview`, which needs no token. RoomPreview:

```json
{ "code": "7A4GLQ", "name": "Sunday chill", "type": "MUSIC", "hostName": "Asha", "participantCount": 3, "maxParticipants": 4,
  "nowPlaying": { "title": "Neon Tide", "artist": "Synthwave Kid", "artworkUrl": "https://i.ytimg.com/vi/…/hqdefault.jpg", "provider": "YOUTUBE" } }
{ "code": "K3MZ8P", "name": "Friday Movie Night", "type": "VIDEO", "hostName": "Ravi", "participantCount": 1, "maxParticipants": 4,
  "nowPlaying": { "title": "Big Buck Bunny" } }
{ "code": "QW2ERT", "name": "Late night", "type": "VIDEO", "hostName": "Mei", "participantCount": 2, "maxParticipants": 4,
  "nowPlaying": null }
```

- `nowPlaying`: in a music room its current song, playing or paused (`artist` and `artworkUrl` when known; `provider`
  as in section 2b); in a video room its video's `title` (given by whoever chose it, or found by the server: see
  `PUT …/video`; an uploaded video has its file's name). `null` when there is nothing to show.
- `participantCount`: everyone in the room, the host included, connected or not (until they leave or are removed for
  staying away).
- It says what anyone about to join may see, nothing more: no one but the host is named, and there are no ids, no
  links and no addresses of uploaded files. The room's details still need joining (`GET /api/rooms/{code}`).
- `400` for what cannot be a room code (6 letters and digits, not case-sensitive). `404` "Room not found", as when
  joining, for a code that does not exist, a closed room, or a room whose host's time to come back is over (it closes
  within a second). A room waiting for its host to connect or reconnect is shown: it can still be joined.
- Limited per client address (30 a minute), and a code that does not exist counts against the limit on trying codes,
  shared with `GET`, `join` and `leave` (section 5): previews find rooms no faster than joining does.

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
  "code": "7A4GLQ", "name": "Friday Movie Night", "type": "VIDEO",
  "hostId": "3a28...", "hostName": "Asha", "createdAt": "2026-11-26T06:30:00Z",
  "playbackControl": "EVERYONE", "maxParticipants": 4,
  "participants": [
    {"id": "3a28...", "displayName": "Asha", "guest": true, "joinedAt": "2026-11-26T06:30:00Z", "online": true}
  ],
  "hostOnline": false,
  "hostGraceDeadline": "2026-11-26T06:31:10.250Z",
  "playback": { "...PlaybackState, see section 4 (VIDEO rooms only)..." },
  "serverTime": 1764138670250
}
```

- `participants[].online`: whether that person has an open WebSocket connection to the room right now.
- `hostOnline` and `hostGraceDeadline`: whether the host is connected and, while they are not, when the room
  closes unless they (re)connect. `hostGraceDeadline` is absent while the host is connected. It is the server's
  time: compare it with `serverTime` (the server's clock at this response, epoch milliseconds) or with the
  clock offset from section 4, not with the device's own clock.
- `playback` is present in video rooms only.

**Host-controlled lifetime.** A room only lives while its host is connected to the WebSocket. After creating
a room, the host must connect within 30 seconds. If the host's last connection drops, the room closes
30 seconds later unless the host reconnects.

**Keeping your place.** Everyone else keeps their place the same way, with more time: someone whose last
connection dropped, or who joined and never connected, is removed from the room after 2 minutes
(`app.room.participant-grace-period`). The room gets `PARTICIPANT_LEFT` and the place is free. They can join
again like anyone else; until they do, their WebSocket connection is refused with "Join the room before
connecting". The host is never removed this way: their room closes instead.

## 2b. Music rooms: the queue (REST)

| Call | Body | Returns |
|---|---|---|
| `POST /api/rooms/{code}/music/resolve` | `{url}` | TrackPreview: what the link is, without adding it (for a Spotify song, also the same song on YouTube). `400` a link this app does not recognise |
| `POST /api/rooms/{code}/music/queue` | `{url}` | MusicState after adding the song at the end. `400` not playable (with the reason), `403` not in the room or not allowed, `409` a video room, the queue is full, or the same song from the same person a moment ago |
| `DELETE /api/rooms/{code}/music/queue/{trackId}` | – | MusicState without the song. `403` not allowed (see below), `404` not in the queue (any more) |
| `PUT /api/rooms/{code}/music/queue/{trackId}/position` | `{after}` | MusicState with the song right after song `after`, or at the top (`after` null or left out). `400` after itself, `403` not the host, `404` the song is not in the queue, `409` the song `after` is not in it (any more) |

**Who may do what with the queue** (the backend checks every request; the web app only shows what is allowed):

| | Host | Others |
|---|---|---|
| Look up and add songs (links and uploads) | yes | when `queueControl` is `EVERYONE` |
| Remove a song | any | the songs they added themselves |
| Remove the song that is playing | yes | only if they may also control playback (`playbackControl: EVERYONE`): removing it skips it |
| Change the order | yes | no |
| Play, pause, seek, change songs (section 4b) | yes | when `playbackControl` is `EVERYONE` |

- Every change is stored with a compare-and-set on the room's music (retried when someone else changed it at the
  same moment, so simultaneous changes are all kept) and broadcast to the room with the complete state:
  `MUSIC_QUEUE_UPDATED`, or `MUSIC_TRACK_CHANGED` when the song that was playing was removed. That moves the room
  on, from the start: to the song that followed it, playing if the room was; after the last song, back to the one
  before, paused; with nothing left, to no song.
- Repeats and conflicts: removing a song twice answers `404` the second time and changes nothing. A move names the
  song to go after, not a position, so songs added or removed by others at the same moment cannot send it to the
  wrong place; asking for where the song already is answers the state as it is and tells nobody.
- Removing an uploaded song also deletes its file and marks its record deleted (its address then answers `404`).

**Links.** `url` may be:

| Provider | Accepted forms | Played by |
|---|---|---|
| YouTube | `youtube.com/watch?v=`, `youtu.be/`, `/shorts/`, `/embed/`, `m.youtube.com` | YouTube's IFrame Player (visible) |
| YouTube Music | `music.youtube.com/watch?v=` | the same YouTube player |
| Spotify | `open.spotify.com/track/<id>` (also `/intl-xx/`, `/embed/`), `spotify:track:<id>`; single songs only | Spotify's embedded player: full songs for listeners signed in to Spotify in that browser, 30-second previews for everyone else (measured) |
| Audio file | `https://…/<name>.mp3` (also m4a, aac, wav, flac, ogg, oga, opus), https only | the browser's `<audio>` element, from the original file |
| JioSaavn, Apple Music | recognised | **not playable**: the preview says why, adding is refused |

The server never fetches, proxies or converts music. Its only outbound calls are to the providers' official,
keyless metadata endpoints (`https://www.youtube.com/oembed`, `https://open.spotify.com/oembed`), built by the
server on those fixed hosts, with a 4 s timeout, no redirects and a 64 kB answer limit (and, with a YouTube key, to
YouTube's Data API for Spotify songs: below). Answers are cached for
24 hours (a song that does not exist: 1 hour). YouTube gives the title, the channel (used as the artist, without a
"- Topic" suffix) and a thumbnail, and says whether a video exists or may be embedded; Spotify gives the title
and cover only. Artwork is kept only from the providers' image hosts over https. A provider that cannot be reached
does not stop a song: it is added with a plain title ("YouTube video", "Spotify song").

Known and accepted (reviewed in Phase 10): an audio file link is played by every listener's browser straight from where
it is, so whoever runs that address sees the listeners' IP addresses and browsers, as with any link shared in a chat
(the server never fetches or relays music, by design). And the music endpoints answer `404` for a room code that does
not exist and `403`/`409` for one that does, limited per person but not by the unknown-room limit of section 5; with
about a billion possible codes this does not make guessing rooms practical.

TrackPreview:

```json
{ "provider": "SPOTIFY", "url": "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT", "playable": true,
  "title": "Never Gonna Give You Up", "artworkUrl": "https://image-cdn-ak.spotifycdn.com/image/ab67…" }
{ "provider": "JIOSAAVN", "url": "https://www.jiosaavn.com/song/…", "playable": false,
  "reason": "JioSaavn songs can't be played here: JioSaavn does not let other sites play its music." }
```

**The same song on YouTube.** A Spotify song plays in full only for listeners signed in to Spotify Premium in that browser (a free account is not verified);
on YouTube everyone hears all of it. So when the server has a YouTube Data API key (`YOUTUBE_API_KEY`, free from
Google Cloud, never written in a file), the preview of a Spotify link also offers up to 3 YouTube videos of the same
song, in `youtubeMatches`. The person picks one and the client adds its `url` with `POST .../music/queue`, like any
YouTube link (or adds the Spotify link as it is). There is no other endpoint for it.

```json
{ "provider": "SPOTIFY", "url": "https://open.spotify.com/track/4u7EnebtmKWzUH433cf5Qv", "playable": true,
  "title": "Bohemian Rhapsody - Remastered 2011", "artworkUrl": "https://image-cdn-ak.spotifycdn.com/image/ab67…",
  "youtubeMatches": [
    { "videoId": "fJ9rUzIMcZQ", "url": "https://www.youtube.com/watch?v=fJ9rUzIMcZQ",
      "title": "Queen – Bohemian Rhapsody (Official Video Remastered)", "channel": "Queen Official",
      "durationMs": 359000, "thumbnailUrl": "https://i.ytimg.com/vi/fJ9rUzIMcZQ/mqdefault.jpg" }
  ] }
```

- `youtubeMatches` is absent when none were found, when the server has no key or has used up the day's searches, when
  YouTube could not be asked, and for every other kind of link. Also for a Spotify song Spotify could not be asked
  about: its stand-in title "Spotify song" is no song to search for. `channel` is absent when YouTube gives none; an
  automatic "Artist - Topic" channel is shown as "Artist".
- How they are found: one search (`search.list`: music videos that may be embedded, 5 results) for the song's title
  without the version Spotify puts after " - " ("Bohemian Rhapsody - Remastered 2011" is searched as "Bohemian
  Rhapsody"), then one request (`videos.list`) for their length and whether they may be played on other sites. Kept:
  videos that may, from 1 to 20 minutes long (not a clip, not an hour-long loop), not live, in YouTube's order, at most 3.
  Titles and channels are unescaped (YouTube sends `&amp;`, `&#39;`) and cleaned like the details above; `url` and
  `thumbnailUrl` are built from the video id, never taken from YouTube's answer. Only the song's title is sent.
- **Daily budget.** YouTube gives a project 10,000 quota units a day, counted from midnight Pacific Time; a search
  costs 100 and a request for details 1, so about 100 searches a day for the whole server. Each Spotify song is searched
  once: its matches are kept in Redis for 7 days (`app.music.youtube-match-ttl`, key `music:youtube:{spotifyTrackId}`),
  "nothing found" for 6 hours, and a search that failed is not kept (the next preview tries again). The server makes at
  most 90 searches a day (`app.music.youtube-searches-per-day`, counted in Redis per Pacific day). Once they are made,
  or after YouTube answers `403` (quota used up, or the key refused; logged once, without the key), Spotify links are
  previewed without new matches until midnight Pacific Time; songs found before are still offered.
- The key goes only to YouTube, in the address of each request, which is never logged nor shown to anyone. No key
  (the default): Spotify links are previewed as they always were.

MusicState (in a music room's details as `music`, in every music message, and in the answer to adding):

```json
{
  "queue": [{
    "id": "35a86cc0-…", "title": "Never Gonna Give You Up", "artist": "Rick Astley",
    "artworkUrl": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
    "source": { "provider": "YOUTUBE_MUSIC", "url": "https://music.youtube.com/watch?v=dQw4w9WgXcQ", "providerId": "dQw4w9WgXcQ" },
    "addedBy": "7f51…", "addedByName": "Asha", "addedAt": "2026-12-09T02:16:36.138Z"
  }],
  "currentTrackId": "35a86cc0-…", "playing": false, "positionMs": 0, "playbackRate": 1.0,
  "updatedAt": 1796782596138, "updatedBy": "7f51…",
  "playbackVersion": 1, "queueVersion": 1, "serverTime": 1796782596145
}
```

- The first song added to an empty room becomes its current song, paused at the start (`playbackVersion` goes up).
  Every change to the queue raises `queueVersion`. A client keeps the state with the higher versions.
- A queue holds at most 100 songs (`app.music.max-queue-size`). Missing fields (`artist`, `album`, `artworkUrl`,
  `durationMs`) are simply not known.

## 2c. Music rooms: uploading songs (REST)

The same chunked protocol as videos (section 2), under `/music/upload`:

| Call | Body | Returns |
|---|---|---|
| `POST /api/rooms/{code}/music/upload/init` | `{filename, size, title?, artist?, album?, durationMs?}` | `{uploadId, chunkSize, chunkCount}`. `400` not an audio file name (or a bad duration), `403` not allowed, `409` a video room or the queue is full, `413` over 500 MB or more than the room's songs may take up, `429` too many uploads in progress, `507` no disk space |
| `PUT /api/rooms/{code}/music/upload/{uploadId}/chunks/{index}` | the chunk's bytes, `Content-Type: application/octet-stream`, optionally `Content-Digest: sha-256=:<base64>:` | `{index, uploadedChunks, uploadedBytes, playback: null}`; the chunk that completes the file adds `music` (the room's MusicState, the song now in its queue). `400` with `code: "CHUNK_DIGEST_MISMATCH"` when the bytes do not match the digest: send the chunk again |
| `GET /api/rooms/{code}/music/upload/{uploadId}` | none | which chunks arrived, and `complete` + `music` once finished |
| `DELETE /api/rooms/{code}/music/upload/{uploadId}` | none | `204`: given up, what arrived is deleted |
| `GET /api/rooms/{code}/music/file/{id}` | none, **no token needed** | the song exactly as uploaded, with byte ranges (`206`), served as `audio/mpeg`, `audio/mp4`, `audio/aac`, `audio/wav`, `audio/flac` or `audio/ogg` |

- Accepted: MP3, M4A, AAC (ADTS), WAV, FLAC, OGG, OGA and Opus, checked by extension **and** by the file's first
  bytes (a renamed page is refused at its first chunk). Up to 500 MB (`app.music.max-upload-bytes`). Who may add
  songs may upload them.
- **Room limits**, checked when the upload starts (before a byte is sent) and again before the file is kept: the
  queue has room for another song, and the room's uploaded songs together stay within 2 GB
  (`app.music.max-room-bytes`), so one room cannot fill the disk every room shares (`413`, saying how much is left).
- The file address is answered from the disk alone, never asking the database: a song's file is there exactly
  while the song is (it is deleted when the song is removed or the room closes).
- **Original quality.** Nothing is converted: the stored file is the uploaded one, byte for byte, and is served
  as it is (the browser decodes it). Chunks are streamed to disk and the file is never read into memory.
- **Integrity.** Every chunk that carries a `Content-Digest` is checked against the bytes that arrived (worked out
  while writing); one that does not match is not counted. Once the last chunk arrived the server checks the file
  again (its exact size, its type from its first bytes), works out the whole file's SHA-256 by reading it from
  disk, and keeps it with the file's description.
- **Description in PostgreSQL** (table `audio_files`): id, room, original file name (a name, never a path), object
  key (`<ROOM>/<id>.<extension>`), size, MIME type, SHA-256, duration, title, artist, album, who uploaded it and
  when, and when it was deleted. Title, artist, album and duration are what the uploader's browser read from the
  file's own tags and decoder; without them the title is the file name.
- Starting the same file again (same name and size, by the same person, while the first upload is under way) answers
  with the upload already in progress instead of a second one.
- An uploaded song lives as long as its room: when the room closes the file is deleted and its record is marked
  deleted (`deletedAt`).

## 2d. Music rooms: lyrics (REST)

| Call | Returns |
|---|---|
| `GET /api/rooms/{code}/music/lyrics/{trackId}` | LyricsResponse for a song in the room's queue. `403` not in the room, `404` not in the queue, `409` a video room |

Anyone in the room may ask. Optional query parameters:

- `durationMs`: the length the listener's player measured. It is used when the song does not say how long it is
  (uploads do), and ignored for Spotify songs, whose player may only know a 30-second preview.
- `title`, `artist`: search for the song by another name, when its own found nothing (a file called `track01`, a
  Spotify song, whose link does not say who the artist is).

```json
{ "status": "SYNCED", "lines": [{ "timeMs": 18830, "text": "We're no strangers to love" }], "source": "LRCLIB" }
{ "status": "PLAIN", "plain": "We're no strangers to love\nYou know the rules…", "source": "LRCLIB" }
{ "status": "INSTRUMENTAL", "source": "LRCLIB" }
{ "status": "SYNCED", "lines": [ … ], "source": "LRCLIB", "matchedArtist": "Rick Astley" }
{ "status": "NOT_FOUND" }
{ "status": "UNAVAILABLE" }
```

- `SYNCED` lines are in time order; a line with empty `text` is a moment without words. `PLAIN` lyrics are not
  timed, and must not be shown as if they were. `UNAVAILABLE`: the provider could not be asked just now; try again.
  Show `source` with the lyrics.
- Lyrics come from **LRCLIB** (`https://lrclib.net`), a free, crowd-sourced database with an open API, chosen in
  Phase 1 knowing that its lyrics are not licensed. It sits behind `LyricsProvider`, so a licensed provider can replace
  it with one class. Only the song's title, artist, album and length are sent, never anything about the room or its
  people.
- How a song is found: first by its exact signature (`/api/get`: title, artist, album, length within 2 s), then by a
  search (`/api/search`), from which only a song with the same title (compared without case, accents, punctuation or
  featured artists) and the same artist is taken, the closest in length. Titles as video sites name songs are cut
  down first ("Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)" by "Rick Astley" is looked up as
  "Never Gonna Give You Up"; a channel's "VEVO" is dropped; a file named "Artist - Song" gives both).
- Timed lyrics are only given as `SYNCED` when they belong to this recording: when the song's length is unknown, or
  within 2 seconds of the one LRCLIB knows. Otherwise (a music video with an intro, another version) only the words
  are given, as `PLAIN`. A song without a known artist is only taken from a match of title and length.
- **A song known by its title alone** (a Spotify link: Spotify gives no artist and no length) is matched by its title:
  one search, and of LRCLIB's songs of exactly that title, an artist is taken only when it clearly has the most of them
  (at least 2, at least half, and at least twice the next artist's), since popular songs have covers there too. The
  answer then carries `matchedArtist`, for the listener to see whose song it is (and search by another name if it is
  not that one). Otherwise `NOT_FOUND` ("Perfect": Ed Sheeran's and Fairground Attraction's are different songs).
  Spotify names versions after a dash ("Bohemian Rhapsody - Remastered 2011"), so for its songs the part after
  " - " is left out of the title. Measured on 13 December 2026 with real Spotify links: 5 of 6 popular songs matched
  to the right artist, the sixth ("Perfect") left without lyrics.
- A song's answer is kept with its room (`room:{CODE}:lyrics`, one field per song, expiring like the room's keys):
  LRCLIB is asked once per song in a room, whatever length or how often its listeners ask, and what Redis holds
  stays bounded by the rooms that exist. `UNAVAILABLE` is not kept. A search by another name is the listener's own
  and is never kept. When several listeners ask for the same thing at the same moment, LRCLIB is asked once, and the
  others wait for that answer (never longer than a lookup may take).
- The whole server sends LRCLIB at most `app.lyrics.max-requests-per-minute` requests (40 by default, under the about
  45 a minute LRCLIB allows clients that do not name themselves); beyond it lookups answer `UNAVAILABLE` until the
  minute has passed. After a `429` LRCLIB is not asked again for as long as its `Retry-After` says (at most 10
  minutes). Each request, all of it, has 10 s (`app.lyrics.timeout`; measured on 12 December 2026: 0.4 s to 15 s,
  slowest for a song it has not been asked about lately) and an answer of at most 1 MB.
- Limits on what is kept: timed lyrics up to 2,000 lines and 20,000 characters, a line sung at most 50 times,
  plain lyrics up to 20,000 characters; control characters and invisible text-direction characters are removed.
- LRCLIB asks every client to name itself. Set `LYRICS_USER_AGENT` to your app's name, version and a homepage or
  email address (default `WatchParty/1.0`); clients that do not name themselves get a lower limit (about 45 requests
  a minute per address). `LYRICS_ENABLED=false` switches lyrics off: every song then answers `NOT_FOUND`.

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
    // Music rooms: MusicEvent { type, roomCode, actorId, timestamp, music | playback } (section 4b)
    client.subscribe(`/topic/rooms/${code}/music`, m => onMusic(JSON.parse(m.body)));
    client.subscribe(`/topic/rooms/${code}/chat`, m => onChat(JSON.parse(m.body)));
    client.subscribe('/user/queue/errors', m => onError(JSON.parse(m.body)));
    client.subscribe('/user/queue/time', m => onTime(JSON.parse(m.body)));
    client.subscribe(`/app/rooms/${code}/playback`, m => onPlayback(JSON.parse(m.body))); // current state, once
    client.subscribe(`/app/rooms/${code}/chat`, m => onHistory(JSON.parse(m.body)));      // chat history, once
    client.subscribe(`/app/rooms/${code}/music`, m => onMusic(JSON.parse(m.body)));       // music rooms: MUSIC_STATE_SYNC, once
  },
});
client.activate();
```

| Direction | Destination | Payload |
|---|---|---|
| receive | `/topic/rooms/{code}` | RoomEvent |
| receive | `/topic/rooms/{code}/playback` | PlaybackState, after every change |
| receive | `/topic/rooms/{code}/music` | MusicEvent (music rooms), after every change |
| receive | `/topic/rooms/{code}/chat` | ChatMessage |
| receive | `/user/queue/errors` | `{message, destination}` when one of your messages was rejected; `destination` is where you sent it, e.g. `/app/rooms/7A4GLQ/playback` |
| receive | `/user/queue/time` | `{clientTime, serverTime}` reply to a time request |
| subscribe once | `/app/rooms/{code}/playback` | the current PlaybackState |
| subscribe once | `/app/rooms/{code}/chat` | array of recent ChatMessages, oldest first (up to 100) |
| subscribe once | `/app/rooms/{code}/music` | MusicEvent `MUSIC_STATE_SYNC` with the current MusicState (music rooms) |
| send | `/app/rooms/{code}/playback` | PlaybackCommand (video rooms) |
| send | `/app/rooms/{code}/music/playback` | MusicPlaybackCommand (music rooms) |
| send | `/app/rooms/{code}/music/track` | MusicTrackCommand (music rooms) |
| send | `/app/rooms/{code}/music/ended` | MusicEndedCommand (music rooms) |
| send | `/app/rooms/{code}/music/buffering` | `{buffering}` (music rooms) |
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

## 4b. Synchronized playback in music rooms

The same model as section 4, on the room's MusicState (section 2b): the server holds the room's music,
stamps every change with its clock (`updatedAt`) and a new `playbackVersion`, and broadcasts the complete
state. Where the current song is right now:
`positionMs + (playing ? (serverNow - updatedAt) * playbackRate : 0)`. Video rooms refuse these messages, and
music rooms refuse section 4's ("This is a music room: it plays songs, not videos").

MusicEvent, on `/topic/rooms/{code}/music`. A change to the queue carries the complete state (`music`); a change to
the playback alone (play, pause, seek, a change of song) carries the playback without the queue (`playback`: every
field of MusicState but `queue`), so a long queue is not sent to everyone several times a second while someone drags
the seek bar:

```json
{"type": "MUSIC_QUEUE_UPDATED", "roomCode": "7A4GLQ", "actorId": "3a28...", "timestamp": "...", "music": { MusicState }}
{"type": "MUSIC_PLAY", "roomCode": "7A4GLQ", "actorId": "3a28...", "timestamp": "...",
 "playback": {"currentTrackId": "35a8...", "playing": true, "positionMs": 12000, "playbackRate": 1.0,
              "updatedAt": 1796782596138, "updatedBy": "3a28...", "playbackVersion": 7, "queueVersion": 3,
              "serverTime": 1796782596145}}
{"type": "MUSIC_BUFFERING", "roomCode": "7A4GLQ", "actorId": "3a28...", "timestamp": "...", "buffering": true}
```

A client merges a `playback` into the music it has (keeping its queue). If the playback's `queueVersion` is newer
than the client's queue, a change to the queue was missed: ask for the room again (`GET /api/rooms/{code}`).

| `type` | When |
|---|---|
| `MUSIC_PLAY`, `MUSIC_PAUSE` | someone played or paused (`MUSIC_PAUSE` also after the last song ended) |
| `MUSIC_SEEK` | someone moved within the song, or started the current song over |
| `MUSIC_TRACK_CHANGED` | the room is on another song (also when the first song is added, or the song playing is removed) |
| `MUSIC_QUEUE_UPDATED` | a song was added, removed or moved (section 2b) |
| `MUSIC_STATE_SYNC` | only as the answer to subscribing to `/app/rooms/{code}/music`: the state as it is |
| `MUSIC_BUFFERING` | someone's player is waiting for data (`buffering: true`) or no longer; no `music`, nothing stored |

Joining, leaving, going and coming back are the room's own events (`PARTICIPANT_JOINED`, `PARTICIPANT_LEFT`,
`PARTICIPANT_OFFLINE`, `PARTICIPANT_ONLINE`, section 3), the same in both kinds of room.

Commands (only from people who may control playback; in a `HOST_ONLY` room, the host. Buffering: anyone):

```json
// /app/rooms/{code}/music/playback: play, pause, seek in the current song. Always what the player is doing now
{"trackId": "35a86cc0-…", "playing": true, "positionMs": 12000, "version": 7}
// /app/rooms/{code}/music/track: another song of the queue, from its start. "playing" left out: as the room was
{"trackId": "9b1d…", "playing": true, "version": 7}
// /app/rooms/{code}/music/ended: your player reached the end of the song, at its length as your player knows it
{"trackId": "35a86cc0-…", "positionMs": 243000}
// /app/rooms/{code}/music/buffering
{"buffering": true}
```

- `version` (optional) is the `playbackVersion` the command was made from. If someone else changed the
  playback since, the command is refused ("Someone else changed the music at the same moment."); the sender's
  own changes since do not count. Changes to the queue alone do not raise `playbackVersion`.
- `trackId` is the song the command is about. A play, pause or seek for a song the room has left is refused
  ("The room moved on to another song."), even from the person who moved it on.
- Asking for the song the room went to after the request was made changes nothing and is not answered: a
  double click on "next", or two people pressing it at the same moment, move the room on once.
- `ended`: send it when your player reaches the end. The first report moves the room on, to the next song
  (playing, from its start) or, after the last song, to paused at the end. The others change nothing and are not
  answered. A report from a player more than 3 seconds ahead of the room, by the server's clock, is ignored.
  A song that cannot report its length (a live stream) never ends by itself.
- Refusals arrive on `/user/queue/errors` with the destination they are about. Play, pause, seek, song changes
  and end reports share the playback rate limit (section 5).

**What the web app does.** It drives each song's player with the video rooms' engine (section 4, "What the client
does"): an `<audio>` element is kept in step by playing up to 10% faster or slower, YouTube's and Spotify's
players by seeking. It subscribes to `/app/rooms/{code}/music` on every (re)connection, reports buffering after a
second of waiting, and reports the end of a song from listeners who may control the room.

Known limits: Spotify's embedded player plays 30-second previews to listeners not signed in to Spotify in that
browser, so in one room some hear a preview and others the whole song; a listener with a preview who may control
the room moves it on after 30 seconds. Spotify seeks to whole seconds only. In a `HOST_ONLY` room only the host's
player reports the end of a song: if the host's browser is not playing, the room stays at the end. The server may
handle two messages of one connection in either order (as in video rooms); the web app sends one play, pause or seek
at a time, but a pause and a change of song sent within milliseconds of each other can be applied the other way round.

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
| Preview a room by its code, before joining (no token needed) | 30 / minute | client address |
| Choose a video by link | 20 / minute | user or guest |
| Send an upload chunk | 600 / minute | user or guest |
| Look up a room code that does not exist (`GET`, `join`, `leave`, `preview`) | 20 / 10 minutes | client address; once used up, **every** room lookup from that address is refused until the period ends |
| Upload a video (a chunked upload counts when it starts) | 5 / 10 minutes | user or guest |
| Chat messages | 10 / 10 seconds | user or guest |
| Play, pause, seek (video and music), change of song, end of a song | 120 / 10 seconds | user or guest |
| Buffering reports (music rooms) | 120 / 10 seconds | user or guest |
| Add a song to a music room's queue | 30 / minute | user or guest |
| Look up a song link | 60 / minute | user or guest |
| Look up a song's lyrics | 30 / minute | user or guest |
| Remove or move a song in the queue | 120 / minute | user or guest |

They are settings (`app.rate-limit.*`, written like `10/1m`), and `RATE_LIMIT_ENABLED=false` switches them
all off. Behind a reverse proxy, set `server.forward-headers-strategy=native` so the address counted is the
visitor's and not the proxy's.
