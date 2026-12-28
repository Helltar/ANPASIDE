# Bundled libraries

MIDletPascal libraries that ship inside the IDE. A program uses one like any other library,
with nothing copied into the project's `libs/`: the compiler is given the IDE's copy as its
global library directory, and a `Lib_<name>.class` in the project's own `libs/` still wins over
it.

| Library | `uses` | What it is for |
|---|---|---|
| `Lib_touch` | `Touch` | multi-touch input, a drop-in replacement for `Lib_sensor` |
| `Lib_sound` | `Sound` | several sounds at once: music that effects do not cut off |
| `Lib_screen` | `Screen` | the safe area: how far the camera cutout and the rounded corners cover the canvas |
| `Lib_fps` | `FPS` | the frame rate of the game loop: counting it and capping it |
| `Lib_net` | `Net` | a connection to a server that stays open: a chat, a game that talks to its server |

## Touch

```pascal
program game;
uses Touch;
begin
  Touch.Init;
  repeat
    if touch_area(0, GetHeight - 60, 60, 60) > 0 then MoveLeft;
    if touch_area(GetWidth - 60, GetHeight - 60, 60, 60) > 0 then Jump;
    { ... }
  until false;
end.
```

`Touch.Init` makes the library's canvas the current screen, as `Sensor.Init` does. A finger
is a number from 0 to 9: 0 is the first finger down, the next one gets the lowest number free.

| Function | Returns |
|---|---|
| `touch_count` | the number of fingers on the screen |
| `touch_down(n)` | 1 while finger `n` is on the screen |
| `touch_x(n)`, `touch_y(n)` | the last position of finger `n`, kept after it is lifted |
| `touch_pressed(n)` | 1 if finger `n` has touched the screen since the previous call for it, so a tap shorter than a frame is not lost |
| `touch_released(n)` | 1 if finger `n` has been lifted since the previous call for it |
| `touch_area(x, y, w, h)` | the number of fingers inside that rectangle: an on-screen button is held while this is above 0, whichever finger holds it |

Every `Lib_sensor` function is there too, with the same name and meaning, following finger 0:
`has_pointer_events`, `has_pointer_motion_events`, `pointer_state`, `pointer_pressed_x/y`,
`pointer_dragged_x/y`, `pointer_released_x/y`. A program written for `Sensor` switches by
changing `uses Sensor` to `uses Touch` and `Sensor.Init` to `Touch.Init`.

Do not mix the two kinds in one check: `touch_area` and the other `touch_*` functions see every
finger, the `pointer_*` functions only finger 0. Testing a rectangle with `touch_area` and then
taking the position from `pointer_pressed_x` reads the wrong finger as soon as two are down, for
instance an inventory tapped while finger 0 holds a walk button. Take the position from the
finger that is inside:

```pascal
for i := 0 to 9 do
  if (touch_down(i) = 1) and (touch_x(i) >= x) and (touch_x(i) < x + w)
    and (touch_y(i) >= y) and (touch_y(i) < y + h) then
    slot := (touch_x(i) - x) div cell;
```

A runtime only reports more than one finger when the jar asks for it, so when a program uses
`Touch` the IDE adds `Nokia-UI-Enhancement: EnableMultiPointTouchEvents` to its manifest. The
library reads the finger number through the Nokia `com.nokia.pointer.number` property, which
J2ME Loader and the IDE's own emulator support; on a runtime without multi-touch every touch is
finger 0, and the library works as `Lib_sensor` does.

## Sound

```pascal
program game;
uses Sound;
var ok: integer;
begin
  ok := sound_open(0, '/music.mid', 'audio/midi');
  ok := sound_open(1, '/shot.wav', 'audio/x-wav');
  sound_loop(0, -1);
  sound_volume(0, 60);
  ok := sound_play(0);
  repeat
    if KeyToAction(GetKeyPressed) = GA_FIRE then ok := sound_play(1);
    { ... }
  until false;
end.
```

The built-in `OpenPlayer` keeps one player, and opening a sound closes the one before it, so
background music stops for every effect. Here a sound is opened on a channel, a number from 0
to 7, and a channel only replaces its own sound. Nothing has to be initialized. A program can
still use `OpenPlayer` next to it; the built-in player is one more sound of its own and does not
stop the channels, and `sound_player_volume` sets its volume.

| Function | Does |
|---|---|
| `sound_open(ch, name, type)` | loads the resource `name` of MIME type `type` (`audio/midi`, `audio/x-wav`, `audio/mpeg`, ...) into channel `ch`, closing what the channel held; 1 on success, 0 otherwise |
| `sound_play(ch)` | plays from the beginning, and starts over if the channel is already playing, so an effect fired again cuts off its previous run; 1 on success |
| `sound_play_free(first, last)` | plays the first channel from `first` to `last` that holds a sound and is not playing; when all of them are playing, the one started longest ago starts over, and a paused one is left alone; returns the channel, or -1 |
| `sound_pause(ch)`, `sound_resume(ch)` | stops where it is, and continues from there; `sound_resume` returns 1 on success |
| `sound_stop(ch)` | stops and rewinds |
| `sound_loop(ch, count)` | how many times the channel plays in a row, -1 for endlessly; 1 by default, applied at the next `sound_play` |
| `sound_volume(ch, level)` | 0 to 100, 100 by default, applied at once |
| `sound_playing(ch)` | 1 while the channel is playing |
| `sound_duration(ch)` | the length in milliseconds, -1 if unknown; the IDE's emulator only knows it while the sound is playing and answers 0 otherwise |
| `sound_close(ch)` | stops the channel and frees its sound |
| `sound_player_volume(level)` | 0 to 100, the volume of the sound the built-in `OpenPlayer` opened |

The type has to be one the runtime lists, written exactly; every sound is then played by
Android's `MediaPlayer`, which decides what actually works:

| Type | Format | Plays |
|---|---|---|
| `audio/midi`, `audio/x-midi` | MIDI | yes |
| `audio/wav`, `audio/x-wav` | WAV | yes |
| `audio/mpeg`, `audio/mp3` | MP3 | yes |
| `audio/aac`, `audio/mp4` | AAC, M4A | yes |
| `audio/amr`, `audio/amr-wb` | AMR | yes |
| `audio/mmf` | SMAF | no: accepted, but handed to `MediaPlayer` unconverted |
| `audio/x-tone-seq` | J2ME tone sequence | no, for the same reason |

Any other type, `audio/ogg` or a typo, gets an empty player from the runtime instead of an
error, which plays nothing; `sound_open` notices that and answers 0. The built-in `OpenPlayer`
does not, and returns true for it.

An effect that has to overlap itself, shots fired faster than the sound is long, goes on several
channels, and `sound_play_free` picks one that is free:

```pascal
for i := 1 to 3 do ok := sound_open(i, '/shot.wav', 'audio/x-wav');
{ ... }
if KeyToAction(GetKeyPressed) = GA_FIRE then ok := sound_play_free(1, 3);
```

It never opens a sound itself: loading one takes long enough to be heard as a delay, so the
channels are filled beforehand, and a channel of the range that holds something else is just
another sound it may play.

`OpenPlayer` makes a new player for every sound, at full volume, so `sound_player_volume` is
called again after each `OpenPlayer`. In a program that never calls `OpenPlayer` it does nothing:
the class behind it only goes into the jar of a program that does.

`sound_loop` and `sound_volume` belong to the channel, not to the sound, so they survive the next
`sound_open` on it: a music channel keeps its volume across tracks. Whether two sounds really
play at once is up to the runtime. The IDE's emulator, an exported apk and J2ME Loader give every
channel an Android `MediaPlayer` of its own and mix all of them, two MIDI files included; on an
old phone that mixes nothing, `sound_play` may answer 0 while another sound is playing.

## Screen

```pascal
program game;
uses Screen;
var l, t, r, b: integer;
begin
  repeat
    l := screen_inset_left;
    t := screen_inset_top;
    r := screen_inset_right;
    b := screen_inset_bottom;
    { the world fills the whole screen, the controls keep clear of the edges }
    FillRect(GetWidth - r - 64, t, 64, 32);  { a menu button in the top right corner }
    DrawText('v 1.2', l, GetHeight - b - GetStringHeight('A'));
    { ... }
  until false;
end.
```

The IDE's emulator and the apks it exports draw a canvas over the whole screen, under the
camera cutout and into the rounded corners, so whatever a game puts against an edge can be cut
off there. Each function says how far one edge of the canvas is covered, in canvas pixels; a
control that keeps at least that far from every edge stays whole.

| Function | Returns |
|---|---|
| `screen_inset_left`, `screen_inset_top`, `screen_inset_right`, `screen_inset_bottom` | how far that edge is covered, 0 if not at all |

An edge counts the cutout as a band along its whole length, the way Android reports it, and a
rounded corner as the distance that keeps a rectangle's corner inside the arc on both edges it
touches: a Pixel 9 in landscape answers 173 on the side of its camera and 39 on the other three.
Nothing needs initializing, and the values follow the screen when it turns, so a game that
rotates reads them again. They come from the runtime through the `anpaside.screen.inset.<side>`
system properties, which only the IDE's emulator and exported apks answer; anywhere else every
function returns 0.

## FPS

```pascal
program game;
uses FPS;
begin
  repeat
    fps_count;
    { ... }
    DrawText('fps ' + IntegerToString(fps_get), 0, 0);
    Repaint;
    fps_limit(30);
  until false;
end.
```

| Function | Does |
|---|---|
| `fps_count` | counts one frame; called once per pass of the loop |
| `fps_get` | the frames `fps_count` saw in the last full second, 0 until one has passed; it changes once a second |
| `fps_limit(n)` | waits until the next frame is due at `n` frames per second; 0 or less does nothing |

`fps_limit` replaces the `Delay` at the end of the loop. It waits for whatever the frame has left
rather than for a fixed time, so a loop runs at the same speed whatever it draws, and it counts
from when the previous frame was due, not from when it ended: 1000 / 60 is 16 ms, and a loop that
slept 16 ms per frame would run at 62, so the remainders are carried over and 60 frames take
exactly a second. A loop that is slower than `n` is not held up, and one that falls more than a
frame behind, after a pause for instance, starts over from the current time instead of racing to
catch up. It counts nothing itself, so a loop that shows the rate calls both.

The library is integer arithmetic only: phones with CLDC 1.0 have no floating point. It follows a
library GOAR posted on annimon.com.

## Net

```pascal
program chat;
uses Net;
var ok, y: integer;
begin
  ok := net_open('chat.example.com:7777');
  ok := net_send('hello');
  y := 20;
  SetColor(0, 0, 0);
  repeat
    while net_lines > 0 do begin
      DrawText(net_read, 0, y);
      y := y + GetStringHeight('A');
    end;
    if KeyToAction(GetKeyClicked) = GA_FIRE then ok := net_send('ping');
    if net_status = -1 then DrawText(net_error, 0, 0);
    Repaint;
    Delay(50);
  until net_status <= 0;
end.
```

The built-in HTTP functions make one request and wait for its answer, so a chat built on them can
only ask the server again and again whether something new arrived. This is one connection that
stays open, with text going both ways in UTF-8. Connecting, receiving and sending happen on
threads of their own, so no function ever waits on the network: the loop keeps drawing, polls
`net_lines` and reads what has arrived.

The address says what kind of connection it is, and the functions work the same way over each:

| Address | Connection |
|---|---|
| `host:port`, `socket://host:port` | lines over plain TCP |
| `ssl://host:port` | lines over TCP, encrypted with TLS |
| `ws://host/path` | the messages of a WebSocket, port 80 unless given as `ws://host:port/path` |
| `wss://host/path` | the messages of a WebSocket, encrypted with TLS, port 443 unless given |

An address with a space or a line break in it is refused, so a name a player typed has to be
cleaned of them before it goes into the path.

| Function | Does |
|---|---|
| `net_open(address)` | starts connecting to `address`, closing the connection opened before; 1 if the address is well formed, 0 otherwise |
| `net_status` | 1 while connecting, 2 when connected, 0 when closed (never opened, `net_close`, or closed by the server), -1 when connecting or the connection failed |
| `net_send(text)` | sends `text` and a line break, or `text` as one message over a WebSocket; 1 when queued, 0 when there is no connection |
| `net_write(text)` | sends `text` as it is, without a line break; the same as `net_send` over a WebSocket; returns as `net_send` |
| `net_lines` | the number of received lines or messages waiting |
| `net_read` | the next received line or message without its line break, an empty string when none is waiting |
| `net_error` | why the connection failed, as the runtime put it, or an empty string |
| `net_close` | closes the connection |

One connection at a time: `net_open` closes the one before it. Text sent while still connecting
is queued and goes out once the connection is up, so a program can open and send its greeting
straight away; whether it got through shows in `net_status`, which ends up at 2, or at -1 with
`net_error` saying why (*failed to connect to /10.0.2.2 (port 7778) ... ECONNREFUSED* on the
IDE's emulator). A refused connection fails at once, but one to a host that does not answer
at all lasts until the operating system gives up, which can take minutes, so a program that wants
a shorter limit counts it itself and calls `net_close`.

### Lines

A line ends at `chr(10)`, and a `chr(13)` before it is dropped, so servers that end lines either
way work. `net_send` ends lines with `chr(10)` alone; a protocol that wants `chr(13) + chr(10)`,
or a prompt answered on the same line, uses `net_write`. A last line the server sends without a
line break before it closes still arrives. Since an empty line is a line too, `net_lines` and not
an empty `net_read` tells whether one is waiting. Received lines stay readable after the
connection closes, until the next `net_open`; `net_close` drops text still waiting to be sent.
A line longer than 64 KB arrives in 64 KB pieces, and bytes that are not valid UTF-8 become
U+FFFD.

The server is anything that speaks lines over TCP. Between the IDE's emulator on a development
machine and a server on that machine, the address is `10.0.2.2`.

### WebSocket

A WebSocket begins as an HTTP request, so it passes where a bare TCP connection does not: through
Cloudflare, which hides the address of the server, through its tunnels to a machine with no open
port, and to hosts that only take HTTP. The server is any WebSocket server, the `ws` package of
Node.js for one.

What travels is messages rather than lines: one `net_send` arrives there as one text message, and
one message from the server is one `net_read`. A line break at the end of it is dropped, one in the
middle stays. A message sent as binary is read as UTF-8 text all the same, and one longer than 64 KB
arrives in 64 KB pieces. The library answers the pings of the server and sends one of its own after
30 seconds in which it sent nothing, since Cloudflare drops a connection that has been silent for
100. When the server refuses, `net_error` carries its answer, such as *no websocket there: HTTP/1.1
403 Forbidden*.

### Encryption

`socket://` and `ws://` are not encrypted, so nothing sent over them is private; `ssl://` and
`wss://` are. The IDE's emulator and exported apks also check that the certificate of the server is
valid, trusted by Android and issued for that host, and fail with -1 otherwise, so a self-signed
certificate is refused: a server under test is easier to reach over `ws://` or `socket://`. J2ME
Loader accepts any certificate, so there the connection is encrypted, but whoever sits on the way
can pose as the server.

The runtime opens the connection through the MIDP `socket://` and `ssl://`, which the IDE's emulator,
exported apks and J2ME Loader support; an old phone needs MIDP 2.0, may ask the user before
connecting, and rarely knows a version of TLS that a server of today still accepts.

## Building

`make` compiles every `src/Lib_*.java` against the stand-ins in `build-support/` (`M`, `FW` and
`P`, the classes a library links against, never shipped), preverifies the result for CLDC 1.0 and
copies it into `app/src/main/assets/libs/` as `Lib_<name>.bin`, which `AssetInstaller` installs
under its `.class` name again: bundletool silently drops every `.class` entry of an app bundle,
so a `.class` asset is missing from the Google Play build, and the bundle fails validation with
*"Targeted directory 'assets/libs' is empty"*. It needs JDK 8 and the Sun Wireless Toolkit that
[midletpascal-rtl](https://github.com/Helltar/midletpascal-rtl) installs into its
`toolchains/`; `WTK_HOME` and `JDK8_HOME` point elsewhere. The build is deterministic. After
changing a library, bump `AssetInstaller.ASSETS_VERSION`, or installed copies are not refreshed.

The compiler sees only the methods whose modifiers are exactly `public static`
(`read_library_file` in mp3cc's `structures/block.c`), so a helper has to be package-private,
and a `public static synchronized` function would silently vanish from the library.
