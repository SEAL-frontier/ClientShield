# ClientShield

Detects **hacked clients** (Meteor, ThunderHack, Wurst, LiquidBounce, ...) when players join a
Paper / Leaf / Folia server, and punishes them with a configurable ban ladder.

## Detection

| Method | How | Catches |
|---|---|---|
| Brand | the client name sent on join | clients that don't spoof their brand (25 names in config) |
| Channels | mod network channels the client registers | clients that register their own channels |
| Sign probe | a fake sign is shown for one tick whose lines are translation keys that only exist in a hack client's language file. A clean client sends the raw key back; one with the hack installed sends the translated text | **Meteor**, **ThunderHack** - even with the brand spoofed and the module turned off |

Probe keys come from the clients' own language files. Clients that keep no Minecraft-readable
translations (Wurst, LiquidBounce, closed-source clients) can't be probed; pair ClientShield with a
movement/combat anti-cheat for those. Bedrock (Geyser) players are skipped.

## Punishment ladder

`actions.ladder` in `config.yml` runs console commands by offense number (kept per player in
`offenses.yml`). Default, matching the server's rule 2 (no hacks):

1. `tempban <player> 14d`
2. `tempban <player> 30d`
3. `ban <player>` + `banip <player>`

Every detection is also logged to `detections.log` and sent to staff with `clientshield.alerts`.

## Commands

- `/cshield check <player>` - run the brand/channel scan and the probe now
- `/cshield info <player>` - brand, channels, last probe result
- `/cshield reload` - reload config.yml

## Permissions

- `clientshield.admin` (op) - commands, includes alerts
- `clientshield.alerts` (op) - see alerts
- `clientshield.bypass` - never checked

## Build

```
mvn package
```

Requires Java 21 and the Paper API (uses `Player#openVirtualSign` and `UncheckedSignChangeEvent`).

Author: KhangPlayMusic
