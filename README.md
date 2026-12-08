# ClientShield

Detects **hacked clients** (Meteor, ThunderHack, Wurst, LiquidBounce, ...) on a
Paper / Purpur / Folia server and punishes them with a configurable ban ladder.

## Detection

| Method | How | Catches |
|---|---|---|
| Brand | the client name sent on join | clients that don't spoof their brand (25 names in config) |
| Channels | mod network channels the client registers | clients that register their own channels |
| Sign probe | a fake sign is shown for one tick whose lines are translation keys / key-binding names that only exist inside a hack client. A clean client sends the raw name back; one with the hack installed sends the translated text or its bound key | **Meteor**, **ThunderHack**, older **Wurst** - even with the brand spoofed and the module turned off |
| Behaviour checks | built-in Reach, KillAura (off-aim hits, two targets in one tick), AutoClicker, Fly, Speed, Velocity (anti-knockback), FastPlace and FastBreak | **Wurst**, **LiquidBounce**, closed-source clients (Future, Boze, Sigma, ...) and injected ghost clients like **Drip** by what they do |

Behaviour checks are set to `auto`: they switch themselves **off** when another anti-cheat
(GuardAC, Grim, Vulcan, NoCheatPlus, ...) is installed, so nothing gets flagged twice. They cancel
hits and set players back; they only run the ban ladder if you turn on `behavior.punish`.
Bedrock (Geyser) players are skipped.

### Probe blockers

Some client mods (ExploitPreventer, OpSec, ...) stop the sign probe from working by sending the
sign text back raw or blank. A server cannot stop a client from doing that, but it can notice it:
every probe sign also carries one vanilla line (Jump key, Inventory, ...) that a normal client always
shows resolved, in any language. If that line comes back raw or blank, the probe is being blocked.
`probe.blocked.action` decides what happens: `alert` (default), `kick` or `punish`. Honest players
also use these mods for privacy, so think before picking kick or punish. A blocker that only hides
hack keys and leaves vanilla keys alone is not caught this way - that is what the behaviour checks
(or your anti-cheat) are for.

### Performance

The behaviour checks only do work when a player actually moves (head turns are skipped), skip
exempt players entirely, and read block types without building block objects. The probe and the
brand/channel checks run only on join, so with behaviour checks off ClientShield costs almost nothing.

## Punishment ladder

`actions.ladder` in `config.yml` runs console commands by offense number (kept per player in
`offenses.yml`):

1. `tempban <player> 14d`
2. `tempban <player> 30d`
3. `ban <player>` + `banip <player>`

Every detection is also logged to `detections.log` and sent to staff with `clientshield.alerts`.

## Commands

- `/cshield check <player>` - run the brand/channel scan and the probe now
- `/cshield info <player>` - brand, channels, last probe result, behaviour-check state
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
Runs on Minecraft 1.21 - 1.21.11 and 26.1 - 26.3.

Author: KhangPlayMusic
