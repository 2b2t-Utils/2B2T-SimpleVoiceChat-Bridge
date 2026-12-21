# Voice Chat Bridge (Fabric client mod)

A small client-side mod that sits next to the **official, unmodified** Simple Voice Chat (SVC) mod. On servers you
list (2b2t by default) it tunnels SVC's control messages to a vcrelay server instead of the Minecraft server. SVC
then does voice over UDP to the relay exactly as it would to a normal SVC server. On every other server SVC behaves
normally and the bridge does nothing.

## Requirements

| | |
|---|---|
| Minecraft | 1.21.1, 1.21.4, 1.21.8, 1.21.11, 26.1, 26.2, 26.3 or 26.4 (one jar each) |
| Fabric Loader | 0.16 or newer |
| Simple Voice Chat | its Fabric build for the same Minecraft version, 2.6.x (compatibility version 20), from Modrinth/CurseForge |
| Fabric API | not required: SVC bundles the two modules the bridge uses |
| Java | Minecraft's own runtime (21 for 1.21.x, 25 for 26.x) |

Fabric refuses to load the bridge next to any other SVC version, so a big SVC update can't silently break it.

## Install

1. Put the bridge jar for your Minecraft version (`voicechat-bridge-0.2.0-mc<version>.jar`) in `.minecraft/mods/`, next
   to Simple Voice Chat's Fabric jar for the same version.
2. If the jar has no relay built in (see "A built-in relay" below), start the game once and set `relay_url` in
   `.minecraft/config/vcrelay-shim.properties` to your relay, e.g. `relay_url=wss://vc.example.com/v1/control`.
3. Join 2b2t. Chat shows `[Voice Chat] connected to voice relay vc.example.com`, and SVC works as usual:
   push-to-talk, whisper, volume, the lot. (SVC's group calls stay off unless the relay operator turns on
   `groups.enabled`; the default deployment is proximity chat only.)

## Config (`config/vcrelay-shim.properties`)

| Key | Default | |
|---|---|---|
| `enabled` | `true` | master switch |
| `relay_url` | the jar's built-in relay, if any | the relay to use, `wss://host/v1/control`. Empty = the built-in relay; with none, the bridge stays off |
| `servers` | `2b2t.org, *.2b2t.org` | where to tunnel; `*.x` = subdomains of x, `*` = everywhere. Never list a server that runs SVC itself |
| `allow_insecure` | `false` | allow plain `ws://` to a non-local relay (it would expose your voice key) |

The file is written with these defaults on first start. A config the bridge can't use never crashes the game. The
bridge just stays off and logs why to `latest.log`.

### A built-in relay

The relay a jar connects to with nothing configured is in `src/main/resources/vcrelay-default-relay.txt` (one line):
`wss://2b2tvc.fun/v1/control`, the community relay. To ship jars for your own relay, change that line and rebuild.
`relay_url` in a player's config still overrides it.

## What players see

- `connected to voice relay <host>` when it works.
- `lost connection to the voice relay, reconnecting` then `reconnected to the voice relay`: drops are handled
  automatically (backoff up to 60 s). Voice comes back on its own, with no need to rejoin.
- `this voice relay doesn't serve this server`, `your account connected from somewhere else`: the bridge stops until
  the next server join.
- `session expired please restart`: Mojang refused the game's login session (it expires after long play). Restart
  the game; voice stays off until then.

## How it works

| Hook | Where | What |
|---|---|---|
| outgoing | mixin, `HEAD` of `ClientServerNetManager.sendToServer(Packet)` (static, SVC) | on a tunnelled server: serialize with the packet's own `toBytes`, send on the websocket, cancel, so nothing voice-related reaches the MC server |
| incoming | `ClientServerChannel.onClientPacket(player, packet)` on the matching `NetManager` channel | relay frames are decoded with SVC's own packet classes and handed to SVC's own handlers, as if the MC server had sent them |
| auth | the game's session service: `joinServer(profileId, accessToken, serverId)` | the exact call vanilla makes when joining an online-mode server; the token goes to Mojang only. The bridge derives `serverId` itself from the relay host it dialled, so even a hostile relay can't use your login elsewhere |
| reconnect | `ClientManager.onJoinWorld()` (private, via reflection) | after a relay drop, re-runs SVC's own "joined a world" flow: close UDP, request a fresh secret |
| proximity | client tick, twice a second, only while SVC is connected and voice isn't disabled | `vcrelay:visible`: only players within voice range, as a band (within 24 / within 48). No exact distances, never coordinates |
| end-to-end | SVC's plugin API: `ClientVoicechatInitializationEvent.setSocketImplementation` (the `voicechat` entrypoint, `E2ePlugin`) | on a tunnelled server, SVC's UDP socket is wrapped in `E2eSocket`: microphone frames are sealed with the client core's `E2e` before they leave, sound frames opened before SVC decodes them, group and location sounds dropped. If SVC ever talks to the relay over a socket that isn't ours, the bridge closes SVC's voice connection |
| chat key | `Minecraft.getProfileKeyPairManager().prepareKeyPair()`; Mojang's validator found by type (`getProfileKeySignatureValidator()` up to 1.21.8, `services()` after) | signs this session's end-to-end identity, and checks everyone else's against Mojang |
| `/vcbridge` | a mixin on `ClientPacketListener.sendCommand` (optional: if it ever stops matching, only the command is missing) | answers `/vcbridge debug` on this PC; never sent to the server |
| player names | `Level.getPlayerByUUID` | names in the `/vcbridge debug` readout |

The wire protocol is in [control-protocol.md](../../docs/control-protocol.md). Minecraft is used through Fabric's intermediary
names (`class_310` = `Minecraft`, ...), all in one file, [`Mc.java`](../src/main/java/vcrelay/shim/fabric/Mc.java),
each with its Mojang name.

**What the Minecraft server sees:** no voice packets, no secret requests, no group traffic. Fabric may still announce
SVC's channel names when you join (it does that for every mod's channels), so a server can tell SVC is installed.

## Security

The bridge treats the relay as untrusted, and treats the Minecraft server as untrusted while tunnelling. Reviewed
independently. Each protection below is covered by `HostileRelayTests`, which runs the bridge against a scripted
malicious relay:

- **Can't crash or freeze your game.** Every relay message is decoded and checked by the bridge's own bounded codec
  before Simple Voice Chat sees it. SVC's own decoders pre-size lists from counts in the packet, so one 25-byte message
  could otherwise make the game try to allocate gigabytes. Inbound messages are capped at 100/s, and player-list
  updates at 5/s (each one makes SVC rewrite a cache file). They're handed to the game at most 32 per tick, from a
  bounded queue. A relay that sends invalid data, or floods, is disconnected for the rest of the session.
- **Can't redirect your voice.** A voice secret is only accepted when the bridge asked for one, and only if it points
  at the relay itself, with sane settings and your own UUID. While tunnelling, SVC packets that the Minecraft server
  sends are ignored, so 2b2t or anything in between can't inject one either.
- **Can't use your account.** The Mojang login is bound to the relay's name (see the control protocol). The bridge
  answers one login challenge per connection, makes at most 3 Mojang logins per 10 minutes, and only resets its
  reconnect backoff after a link stayed up for 60 s. Your access token goes to Mojang only.
- **Can't spoof chat.** Known relay errors are shown as fixed local text. Anything else has formatting codes, line
  breaks, control and bidi characters stripped, is shortened, and is rate-limited.
- **Shares as little as possible.** Proximity goes out as bands for players within voice range only (see above), and
  never as coordinates. The bridge writes no files besides its config and logs no tokens, secrets or UUIDs.
- **Can't be talked into reconnecting forever.** After a fatal error (wrong relay name, invalid data, account
  connected elsewhere, ...) the link stays off until you rejoin the server. SVC's packets are still swallowed, so
  nothing goes to 2b2t instead.

- **Can't listen in.** Voice is end-to-end encrypted (see the control protocol): the relay forwards frames sealed
  with keys it never gets, can't pass off audio as someone else's or replay it, and can't add a listener, because
  only your client decides who gets your key and every key is tied to a Mojang-signed account. Covered by `E2eTests`.

What any relay you use can still see, by design: your IP, your UUID, when you're online, when you talk and roughly how
much, and which other relay users are within 48 blocks of you. It can drop your voice, or rename players in SVC's UI.
Never set `allow_insecure=true` for a remote relay.

## Building

You need a JDK 25 (it also compiles the Java 21 jars). Everything else comes through Gradle: Minecraft, the mappings,
Fabric, and each version's Simple Voice Chat jar from Modrinth's maven, so the first build takes a few minutes.

```bash
./gradlew build          # -> build/libs/voicechat-bridge-0.2.0-mc<version>.jar, one per Minecraft version
./gradlew hookCheck      # checks every version against its own Simple Voice Chat jar
```

On Windows: `.\gradlew.bat build`. One source tree builds every version: it's written with Mojang's names, and each
`versions/<mc>/` project compiles it against that version (remapped to Fabric's intermediary names for 1.21.x). The one
call Minecraft renamed between versions (the session service) is found by its type. Each jar is ~100 KB: our classes
only, never Simple Voice Chat's.

`hookCheck` runs `src/hookcheck/java/vcrelay/bridge/HookCheck.java` against each version's real Simple Voice Chat
classes:

- the mixin target, the reflective rejoin hook, the dispatch method and the channel fields exist with the expected
  shapes;
- Simple Voice Chat's compatibility version is 20;
- the `voicechat` dependency range in our `fabric.mod.json` accepts that build and rejects 2.7 and other Minecraft
  versions (using Fabric Loader's own semver code);
- every message the bridge tunnels (all 7 inbound and 5 outbound channels, with optional-field variants) decodes and
  re-encodes **byte-identically** through Simple Voice Chat's packet classes and Minecraft's own `FriendlyByteBuf`, and
  Simple Voice Chat registers each under the channel id the bridge uses.

The relay protocol code (`src/main/java/vcrelay/codec` and `vcrelay/shim`) is a copy of the API's, where its tests live:
https://github.com/2b2t-Utils/2B2T-Voice-Chat-API

## Updating for a new Minecraft or Simple Voice Chat release

Add a `versions/<mc>/` folder (copy the nearest one, then set the Minecraft, Fabric API and Simple Voice Chat versions
in its `gradle.properties`), add it to `settings.gradle`, and run `./gradlew hookCheck`. If it passes, ship it. If it
fails, it names the hook or the message that changed. For a 2.7 / compatibility-version bump, the relay has to support
it first.

## Known limitations

- After a relay reconnect, SVC's *mute on join* setting (if on) applies again, because the bridge replays SVC's join flow.
- You only hear players your client has loaded (render/entity distance), which is also all SVC can play anyway.
