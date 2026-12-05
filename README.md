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
