# SCC ⇄ MineColonies Bridge

Server-side NeoForge 1.21.1 mod: a Storage Cable Connector (SCC) Cable Bus next to a MineColonies Warehouse fills colony requests from the SCC network, and can ask an SCC Requester to auto-craft what is missing.

![How it works](fluxo.png)

**Status:** beta (0.2.0). Item delivery and auto-craft tested in a real colony; quality selection and request filters are new.

## Requirements
NeoForge 1.21.1 · SCC 1.7.0+ · MineColonies 1.1+ (server only)

## Build
Put the SCC, MineColonies, Structurize, BlockUI and Domum Ornamentum jars in a `libs/` folder (compile-only, not redistributed), then run `gradle build`. The jar is created in `build/libs/`.

## Commands (op)
- `/sccbridge status`: colonies, warehouses, pending requests, SCC network state, Requester count.
- `/sccbridge config`: show the current settings.
- `/sccbridge restaurant <true|false>`: handle Restaurant (cook) requests. **Default: false**, so the fisher -> courier -> cook cycle keeps working.
- `/sccbridge unimportant <true|false>`: handle requests MineColonies hides under *Only show important requests*. Default: true.
- `/sccbridge all <true|false>`: set both at once.

## Category requests
For requests like *any pickaxe*, the best matching item in SCC is delivered; if none is in stock, the best candidate that looks craftable is requested from the Requester. The mod then reads the Requester row's own verdict (the same "no buildable path" / missing-materials status you see in the tooltip); if SCC rejects it, that item is dropped for the request and the next best is tried, ending with the cheapest recipes.

## License
MIT. Downloads: see the Modrinth and CurseForge pages.
