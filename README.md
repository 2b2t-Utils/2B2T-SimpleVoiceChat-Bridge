# 2B2T-SimpleVoiceChat-Bridge

Brought to you by dynamica!

An addon mod for simplevoicechat to bridge to the pre hosted dynamica voice chat API

API for self hosting: https://github.com/2b2t-Utils/2B2T-Voice-Chat-API

## What it is

**Voice Chat Bridge** is a small Fabric mod that lets the **official, unmodified
[Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) mod** work on 2b2t. On 2b2t it sends Simple Voice
Chat's messages to the dynamica relay (`wss://2b2tvc.fun`) instead of the Minecraft server, so you get Simple Voice
Chat's own proximity voice, menus and keys with the players near you. On every other server it does nothing.

## Requirements

| Minecraft | Bridge jar | Simple Voice Chat (Fabric) | Java |
|---|---|---|---|
| 1.21 / 1.21.1 | `voicechat-bridge-0.2.1-mc1.21.1.jar` | 1.21.1-2.6.x | 21 |
| 1.21.4 | `voicechat-bridge-0.2.1-mc1.21.4.jar` | 1.21.4-2.6.x | 21 |
| 1.21.7 / 1.21.8 | `voicechat-bridge-0.2.1-mc1.21.8.jar` | 1.21.8-2.6.x | 21 |
| 1.21.11 | `voicechat-bridge-0.2.1-mc1.21.11.jar` | 1.21.11-2.6.x | 21 |
| 26.1.x | `voicechat-bridge-0.2.1-mc26.1.jar` | 2.6.x for 26.1 | 25 |
| 26.2.x | `voicechat-bridge-0.2.1-mc26.2.jar` | 2.6.x for 26.2 | 25 |
| 26.3.x | `voicechat-bridge-0.2.1-mc26.3.jar` | 2.6.x for 26.3 | 25 |
| 26.4.x | `voicechat-bridge-0.2.1-mc26.4.jar` | 2.6.x for 26.4 | 25 |

Plus [Fabric Loader](https://fabricmc.net/use/) 0.16 or newer. Fabric API isn't needed: Simple Voice Chat bundles the
parts the bridge uses. Fabric refuses to load the bridge next to any other Simple Voice Chat version, so an update can't
silently break it. Don't install another 2b2tVC client next to it.

## Setup

1. Install Fabric Loader for your Minecraft version.
2. Download the bridge jar for your version from [Releases](../../releases), and Simple Voice Chat's Fabric jar for the
   same version from [Modrinth](https://modrinth.com/plugin/simple-voice-chat). Put both in `.minecraft/mods/`.
   If you had the older `vcrelay-shim.jar`, delete it: it's the same mod under its old name.
3. Join 2b2t. Once you're on the main server (not the queue), chat shows `connected to voice relay 2b2tvc.fun` and
   Simple Voice Chat works as usual: push to talk, whisper, volumes, the lot.

Voice is end-to-end encrypted, which uses your account's Minecraft chat key: if chat is turned off for your account
(Microsoft account settings), nobody can hear you. The chat key only signs your voice identity, inside your game: all
that's sent is its public half, the same one Minecraft already gives every server you join. If No Chat Reports is
installed, the bridge says so in chat: remove it, or allow chat signing for 2b2t in its settings. `/vcbridge debug`
shows why voice works or doesn't, for you and for each player near you. Everyone needs bridge 0.2.0 or newer, or another
2b2tVC client from after end-to-end voice; older ones can't connect to the relay any more.

Settings are in `.minecraft/config/vcrelay-shim.properties` (written on first start): `relay_url` (empty = the
built-in relay), `servers` (default `2b2t.org, *.2b2t.org`), `enabled`. Details are in [docs/bridge.md](docs/bridge.md).

## Build guide

You need a JDK 25 (it also compiles the Java 21 jars). Everything else comes through Gradle, including each version's
Simple Voice Chat jar from Modrinth, so the first build takes a few minutes.

```bash
./gradlew build          # -> build/libs/voicechat-bridge-0.2.1-mc<version>.jar for all 8 versions
./gradlew hookCheck      # checks every version against its own Simple Voice Chat jar
```

On Windows: `.\gradlew.bat build`. To build one version: `./gradlew :versions:1.21.11:collectJar`.

The relay the jars connect to is in `src/main/resources/vcrelay-default-relay.txt`. To use your own relay (see the
API), change that line and rebuild.

## How it works

The bridge hooks the point where Simple Voice Chat sends its messages to the server, serializes them with Simple Voice
Chat's own code, and sends them to the relay over a websocket. Replies from the relay are handed to Simple Voice Chat's
own handlers, as if the server had sent them. Simple Voice Chat then talks voice over UDP to the relay exactly as it
would to a normal voice server, through a socket the bridge hands it with Simple Voice Chat's own plugin API. That
socket seals every microphone frame with your own key before it leaves, and opens every frame you receive, so the relay
only ever forwards ciphertext and can't listen in. Your client alone hands your key to the players it sees within
range, and every key is tied to a Mojang-signed account, so a relay can't sneak in a listener of its own.

It treats the relay and the Minecraft server as untrusted: every relay message is checked before Simple Voice Chat sees
it, a voice secret is only accepted when asked for and only if it points at the relay, the Mojang login is bound to the
relay's name (your access token never leaves your PC), and proximity goes out as bands, never coordinates.
[docs/bridge.md](docs/bridge.md) has the full list.

```
src/main/java/vcrelay/
  shim/fabric/      the Fabric side: Simple Voice Chat hooks (SvcBridge), Minecraft access (Mc), entrypoints,
                    and the end-to-end socket (E2ePlugin, E2eSocket)
  shim/mixin/       the two mixins into Simple Voice Chat
  shim/             the relay link and its checks (a copy of the API's client core)
  codec/            the relay + voice wire codec (a copy of the API's)
src/hookcheck/      the per-version check against Simple Voice Chat's real classes
versions/<mc>/      one Gradle project per Minecraft version: just its version numbers
```

## License

MIT, see [LICENSE](LICENSE).
