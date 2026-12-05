<p align="center">
  <img src="docs/banner.svg" alt="SCC ⇄ MineColonies Bridge" width="100%">
</p>

<p align="center">
  <img alt="Minecraft" src="https://img.shields.io/badge/Minecraft-1.21.1-62b47a?style=for-the-badge">
  <img alt="NeoForge" src="https://img.shields.io/badge/NeoForge-21.1-e8742f?style=for-the-badge">
  <img alt="Side" src="https://img.shields.io/badge/side-server%20only-3ad4ff?style=for-the-badge">
  <img alt="Status" src="https://img.shields.io/badge/status-beta-f0b429?style=for-the-badge">
  <img alt="License" src="https://img.shields.io/badge/license-MIT-lightgrey?style=for-the-badge">
</p>

<p align="center"><b>Put an SCC Cable Bus on your MineColonies Warehouse, and the colony pulls from your storage network.</b></p>

---

## What it does

When a citizen or builder asks the Warehouse for something it does not have, this server-side mod looks for it in your **Storage Cable Connector (SCC)** network, moves it into the Warehouse racks and lets MineColonies deliver it as usual. If SCC does not have enough, it can ask an SCC **Requester** to craft the rest.

<p align="center"><img src="docs/fluxo.svg" alt="How the Bridge works" width="100%"></p>

## Features

| | |
|---|---|
| 📦 **Fills requests from SCC** | Anything the Warehouse cannot supply is taken from the SCC network. Partial amounts are delivered too, and the colony asks again for the rest. |
| 🔁 **Minimum stock refills itself** | Warehouse minimum-stock requests are served from SCC, so you no longer haul items by hand. |
| ⚙️ **Auto-craft via Requester** | For what is still missing, a *free* Requester row is set up and cleared when the request ends. Rows you configured yourself are never touched. |
| 🩺 **Diagnostics** | `/sccbridge status` (op) shows colonies, warehouses, racks, pending requests, SCC network state and the Requester count. |
| 🖥️ **Server-side only** | Players install nothing. |

> **Beta (0.1.0).** Item delivery is tested in a real colony. Auto-crafting is implemented but only lightly tested. Please report what you see.

## Requirements

- Minecraft **1.21.1** with **NeoForge**
- **SCC 1.7.0+**
- **MineColonies 1.1+**
- Installed on the **server** only

## Setup

1. Drop the jar into the server's `mods` folder.
2. Place an SCC **Cable Bus** touching the Warehouse building or one of its racks. The network must be connected and powered, and remote parts such as wireless links need their chunks loaded.
3. *(Optional, for crafting)* Add an SCC **Requester** on the same network and keep at least one row free.

## Good to know

- The Warehouse chunks must be loaded, as with MineColonies itself. With nobody around, nothing happens.
- SCC plans crafts on a player's client, so **auto-craft needs a player online**.
- Only requests for a specific item are auto-crafted, not category requests such as "any tool".

## Build from source

Put the SCC, MineColonies, Structurize, BlockUI and Domum Ornamentum jars in a `libs/` folder (compile-only, not redistributed), then run `gradle build`. The jar is created in `build/libs/`.

## License

MIT. Downloads: see the Modrinth and CurseForge pages.
# SCC ⇄ MineColonies Bridge

Server-side NeoForge 1.21.1 mod: a Storage Cable Connector (SCC) Cable Bus next to a MineColonies Warehouse fills colony requests from the SCC network, and can ask an SCC Requester to auto-craft what is missing.

**Status:** beta (0.1.0). Item delivery tested; auto-craft lightly tested.

## Requirements
NeoForge 1.21.1 · SCC 1.7.0+ · MineColonies 1.1+ (server only)

## Build
Put the SCC, MineColonies, Structurize, BlockUI and Domum Ornamentum jars in a `libs/` folder (compile-only, not redistributed), then run `gradle build`. The jar is created in `build/libs/`.

## Command
`/sccbridge status` (op): colonies, warehouses, pending requests, SCC network state, Requester count.

## License
MIT. Downloads: see the Modrinth and CurseForge pages.
