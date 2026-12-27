# LuminolSpoof (AntiSpoof 1.5.0)

Pure-Java **Paper / Folia 1.20.x** anti-spoof and client-verification plugin powered by **PacketEvents**.

Detects spoofed client brands, forbidden plugin channels, blocked virtual hosts, and hidden client mods using packet-level Sign & Anvil translation/keybind probing with canary, nonce, and double-probe verification.

---

## Features

### Brand, Channel & Virtual Host Checks (`BrandChannelListener`)
- Inspects Handshake virtual host, Configuration/Play plugin messages (`minecraft:brand`, `minecraft:register`, `minecraft:unregister`, client API channels), `CLIENT_SETTINGS` locale, and Configuration known-packs trace.
- Configurable checks (each with `enabled`, `discord-alert`, `punish`, and `punishments`):
  - `no-brand-check` — missing client brand
  - `vanillaspoof-check` — vanilla brand registering non-vanilla channels
  - `non-vanilla-check` — non-vanilla clients (disabled by default)
  - `unknown-brand-check` — brands not matching configured rules
  - `blocked-channels` — forbidden channels (e.g. `wdl:init`, `litematica:main`, `schematica:main`)
  - `channel-whitelist` — enforce allowed channel list (disabled by default)
  - `geyser-spoof-check` — Geyser/Bedrock spoofing detection
  - `blocked-virtual-hosts` — blocked join hostnames

### Sign & Anvil Translation / Keybind Probing (`TranslationProbeManager`)
- Sends virtual PacketEvents Sign (`4` lines, line `0` reserved for canary) and Anvil (`NAME_ITEM`) probes with canary keys, nonces, vanilla baseline keys (`gui.stats`, `selectServer.refresh`, `itemGroup.combat`, `narrator.screen.title`), and double-probe verification.
- Group-packed empty-fallback narrowing for fast detection (`SIGN`, `ANVIL`, or `BOTH` modes).
- Includes **128** mod/client signature entries in `key.yml` (per-mod `enabled`, `type`, `mode`, `keys`, `notify-staff`, `discord-alert`, `punish`, `log-only`, and `punishments`).

### Join Verification Hold & Optional Limbo
- Holds joining players until terrain loading completes (supports modern client `PLAYER_LOADED` signal plus a configurable fallback timeout), preventing movement/interactions/commands/chat during verification.
- Optionally teleports players to a configured limbo location (`/antispoof limbo set`) for verification and returns them once done.

### Surge Guard (`SurgeGuardManager`)
- Tracks join bursts (`joins-per-window`, `window-seconds`, `action`) to protect the server during sudden join spikes, with manual override (`/antispoof guard [status|on|off|auto]`).

### Client API Hooks & Bedrock Detection (`ClientApiHookManager`)
- Supports **Lunar Client**, **Feather**, **Badlion**, and **LabyMod** API integrations (with spoof check and blocked mod/addon settings).
- Bedrock player detection via **Floodgate** / **Geyser**.

### Alerts, Punishments, Logs & GUI
- Weighted threat level tracking and structured per-player logs (`PlayerLogManager`, `PlayerStorageManager`).
- In-game staff alerts (`antispoof.alerts`) with persistent toggle support (`/antispoof alerts consistent [on|off]`).
- Optional async Discord webhook alerts (`discord.yml`, disabled by default).
- Cancellable `AntiSpoofPrePunishmentEvent` before running configured console punishment commands, plus a built-in temporary IP-ban fallback when no `/banip` plugin is installed.
- In-game management GUIs: `MainMenuGui`, `ConfigGui`, `ClientBrandsGui`, `PlayerListGui`, `PlayerInfoGui`, and `LogSnapshotGui`.
- Public Java API (`com.chauw9.api.AntiSpoofAPI` and `EventBus`).

---

## Configuration

Split into 5 YAML files generated in `plugins/AntiSpoof/`:

| File | Purpose |
|---|---|
| `config.yml` | Core settings, surge guard, brand/channel checks, anvil probe, limbo, client hooks |
| `brand-channel.yml` | Allowed/blocked client brand matchers, required/blocked/whitelisted channels |
| `key.yml` | Translation & keybind probe settings and mod signature rules |
| `message.yml` | Prefixes, alert formats, and per-check alert/Discord messages |
| `discord.yml` | Discord webhook toggle and URL |

---

## Commands (`/antispoof`, alias `/as`)

`gui`, `alerts`, `guard`, `channels`, `brand`, `host`, `mods`, `translate`, `keybind`, `check`, `runcheck`, `runmods`, `stopmods`, `verify`, `search`, `client`, `logs`, `listchannels`, `listbrands`, `limbo`, `reload`, `config`, `help`.

---

## Placeholders (`PlaceholderAPI`)

`%antispoof_brand%` (`client_brand`), `%antispoof_version%` (`client_version`), `%antispoof_locale%`, `%antispoof_os%` (`operating_system`), `%antispoof_os_confidence%`, `%antispoof_bedrock%`, `%antispoof_channels%`, `%antispoof_mods%` (`detected_mods`), `%antispoof_violations%`, `%antispoof_violation_count%`, `%antispoof_threat_level%`, `%antispoof_host%` (`virtual_host`).

---

## Build

### Requirements
- **JDK 21+** (`--release 21`)
- Server: **Paper / Folia 1.20.6+** with **PacketEvents 2.7.0+**

### Build command
```powershell
.\gradlew.bat clean build --no-daemon
```

Output JAR: `build/libs/AntiSpoofFake.jar`
