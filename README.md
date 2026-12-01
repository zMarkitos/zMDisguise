# zMDisguise

A modern and fully configurable disguise plugin for **Paper, Folia, and Velocity** servers.

zMDisguise allows players to change their identity by disguising themselves as other players, including their **display name**, **skin**, and optionally their **LuckPerms groups**. It features an intuitive GUI, disguise persistence, PlaceholderAPI support, and much more.

## ✨ Features

- **Multi-Platform Support**: Works on Paper, Folia, and integrates with Velocity/BungeeCord proxies for network-wide disguises!
- Complete and intuitive GUI.
- Change display name and skin.
- Copy another player's complete identity.
- Save and reuse disguises.
- Admin menu with disguised player list.
- Teleport to disguised players.
- Configurable BossBar and ActionBar.
- Chat displays the disguise name.
- Optional disguise persistence after reconnecting.
- Admin disguise notifications.
- `/whois` command.
- LuckPerms integration.
- PlaceholderAPI expansion.
- SkinsRestorer support.
- Automatic update checker.
- Fully customizable GUIs.
- Base64 custom head support.

## 📦 Requirements

- Java 21+
- Paper 1.19+ (or Folia or Velocity)

### Optional Dependencies

- LuckPerms
- PlaceholderAPI
- SkinsRestorer
- Velocity (proxy side for cross-server state sync; the backend companion is still required for GUIs and commands)

## 📥 Installation

1. Download the latest release.
2. Place `zMDisguise.jar` into your `plugins/` folder.
3. Restart your server.
4. Configure `config.yml` if desired.

### Velocity / network deployment

The same jar works on Paper/Folia and Velocity:

- Copy it to the proxy `plugins/` folder (Velocity reads `velocity-plugin.json`).
- Copy it to **every backend** that should support disguises (Bukkit reads
  `plugin.yml`). Use the same jar/version on the proxy and every backend.
- On each backend set `network.enabled: true` in `config.yml`.
- Velocity displays a colored startup and shutdown banner matching the
  Paper/Folia console style.

The proxy owns only the active disguise state, persistence and the companion
handshake. It never opens inventories. The backends own the player layer:
GUIs, items, pagination, confirmations, `/disguise`, `/undisguise`, skins,
names, LuckPerms, PlaceholderAPI and saved disguises. Velocity registers
`/zmdisguise` so console commands can reload proxy settings and relay a
configuration reload to connected backend servers.

Run `/zmdisguise reload` from the Velocity console to reload the proxy and
request a reload on each backend with a connected player and an active plugin
handshake. Plugin messaging needs a connected player as its carrier, so a
backend without one is skipped until a player connects. In-game reload requests
are permission-checked by that player's backend.

A backend without the plugin has no commands or GUI. The proxy detects this
with the handshake, warns the player (“this server does not support disguises”)
and does not send it any disguise state. When the player moves to a backend
with the companion, the proxy sends the state again and it is reapplied.

#### Roles

| Velocity (proxy) | Backend (Paper/Folia) |
|------------------|-----------------------|
| Active disguise state | GUIs and inventory items |
| `proxy-disguises.properties` | `/disguise`, `/undisguise`, `/zmdisguise` |
| `SYNC_REQUEST` / `DISGUISE` / `NO_STATE` | Skin and display name application |
| Companion handshake + heartbeat | LuckPerms and PlaceholderAPI hooks |
| Warning for unsupported backends | Saved disguises and account directory |
| Keeps state across server switches | Real execution of the disguise |

Proxy keys: `language`, `keep-disguise-on-relog`, `proxy.warn-unsupported-server`,
`proxy.unsupported-server-message`, `proxy.handshake-timeout-ms`,
`proxy.companion-timeout-ms`. Proxy command messages are read from the bundled
`langs/lang_<code>.yml` selected by `language` (English fallback), so the proxy
no longer contains hardcoded Spanish responses.
Backend keys: `network.enabled`, `network.sync-timeout-ms`,
`network.heartbeat-seconds`, `network.require-sync-nonce`.

`network.require-sync-nonce` (default `true`) makes the backend accept
`DISGUISE`/`NO_STATE` replies only when they echo the random nonce from its
latest `SYNC_REQUEST`. This stops a modified client from forging its own
disguise. Keep it enabled; disable it only while temporarily mixing old and
new plugin builds on the proxy and backends.

#### Configuration migration and backups

On startup (and on `/zmdisguise reload`) the plugin checks
`config-version` and `message-version`. Old files are merged with the bundled
defaults: **all existing values and translations are preserved**, only missing
keys are added, and the version marker is updated. The merged file is written
to a temporary file, validated, and only then atomically replaces the original.
A timestamped copy such as `config.yml.bak-20260101-120000` is created first.
If the original is malformed, is newer than the plugin, or the write fails, it
is left untouched and a warning is logged. Files already at the current version
are only rewritten when a newer build added a missing key; complete files stay
byte-for-byte untouched.

The backend waits for the proxy response with a short timeout. If the proxy
does not answer, it continues with **no disguise** instead of blocking the
connection. In network mode the backend never reads its local `YamlStorage`;
that storage is used only in standalone mode (`network.enabled: false`).

Active-disguise persistence across reconnects is controlled by the **proxy's**
`keep-disguise-on-relog`. The backend copy of that option only applies when
`network.enabled` is false (standalone).

Saved disguises and the account directory are backend-local. They are not
shared across servers in this phase; sharing them would need a future central
store (MySQL/Redis) or a proxy API. The active disguise itself is shared.

No MySQL is needed for this phase. A single Velocity proxy plus plugin messaging
and the persisted proxy state is enough. MySQL would only be useful later for
multiple proxies, failover or shared history.

## ⚙️ Skin resolution (offline-mode)

Skins are resolved in this order: TTL cache → SkinsRestorer local storage →
Mojang name/UUID lookup (signed textures) → local online profile. No call blocks
the server thread. GUI pages are prefetched with Mojang's bulk name endpoint
(10 names per request) and the signed texture requests run on a small bounded
pool, so a page of 45 heads no longer fires 90 sequential lookups. Transient
429/5xx failures use a short negative cache (60s by default) instead of hiding
the skin for the full positive TTL.

## 📖 Commands

| Command | Description |
|---------|-------------|
| `/disguise` | Open the main menu. |
| `/disguise <player> <name>` | Apply a disguise. |
| `/disguise save <name>` | Save the current disguise. |
| `/undisguise` | Remove your disguise. |
| `/undisguise <player>` | Remove another player's disguise. |
| `/zmdisguise reload` | Reload the plugin; from Velocity console, also reloads reachable backends. |
| `/zmdisguise whois <fakeName>` | Reveal the real identity. |

## 🔐 Permissions

| Permission | Description |
|------------|-------------|
| `zmdisguise.use` | Use the disguise system. |
| `zmdisguise.admin` | Admin commands and menus. |
| `zmdisguise.notify` | Receive disguise notifications. |
| `zmdisguise.reload` | Reload the plugin. |

## 🔗 PlaceholderAPI

```
%zmdisguise_disguised%
%zmdisguise_name%
%zmdisguise_real_name%
%zmdisguise_prefix%
%zmdisguise_suffix%
%zmdisguise_group%
%zmdisguise_skin%
```

## 🔌 Detection by other plugins

zMDisguise applies the disguise through Paper's official
`Player#setPlayerProfile`, so the client-visible profile name, skin, tab list
entry and nametag are re-registered for every viewer. The real **UUID never
changes**; only the visible name and profile properties do. This keeps player
data, permissions and LuckPerms safe.

Other plugins can detect the disguise in three ways:

1. **Listen to the API events** (fired on the backend after apply/remove):
   - `dev.zm.disguise.api.event.PlayerDisguiseEvent`
   - `dev.zm.disguise.api.event.PlayerUndisguiseEvent`

   Use them to refresh scoreboards, nametags, NPCs, chat prefixes or any cache
   keyed by player name.

2. **Use `DisguiseAPI`**:
   ```java
   DisguiseAPI.isDisguised(player);
   DisguiseAPI.getDisguiseName(player);
   DisguiseAPI.getRealName(player);
   DisguiseAPI.resolvePlayer(name);      // real or disguised name
   DisguiseAPI.getOriginalProfile(player);
   ```

3. **Read `Player#getName()` / `Player#getPlayerProfile()`** after the event.
   Plugins that cached the name at join time should refresh their cache from
   the event instead.

### What Velocity can and cannot do

Velocity owns the active disguise state and replays it on every backend switch,
so the disguise survives server changes and relogs. It **cannot safely rewrite
the player's login name** after the player is already connected: Velocity only
allows changing game-profile properties at login and exposes no public setter
for the profile name of an online player. Doing that through reflection or
packet hacks would desync the current session, break UUID-keyed data and leave
a fake profile on the next server switch after `/undisguise`.

For that reason zMDisguise applies the real identity change on the backend with
the official Paper API, immediately after the proxy sends the state. The proxy
only coordinates which disguise is active across servers.

## ❤️ Support

If you encounter a bug or have a feature request, please open an Issue on GitHub.

## 📄 License

This project is licensed under the MIT License. See the `LICENSE` file for details.
