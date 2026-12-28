# HyFuse Tool Catalog

> All **84 tools** of the HyFuse MCP surface, generated directly from
> `McpToolRegistry.java` by `tools/gen_tool_catalog.py` — this file never
> drifts from the code. Each entry: what it does, its arguments, and when
> an agent should reach for it.

<img src="images/tool-map.png" alt="The 84 tools grouped by category" width="720">

## Sensing & world <a id="sensing--world"></a>

Perception: everything the agent uses to build a picture of the world and itself before acting. Read-only, parallel-safe.

| Tool | Arguments | Description |
|---|---|---|
| [`get-agent-snapshot`](#get-agent-snapshot) | `detail` <sub>enum</sub>, `mapRadius` <sub>int</sub>, `includeEntities` <sub>bool</sub>, `includeInventory` <sub>bool</sub>, `includeMovement` <sub>bool</sub>, `includeDeath` <sub>bool</sub> | Combined fast sensing: one call returns position, vitals (health/food/oxygen), inventory counts, nearby hostiles/animals/players/drops, world time+weather, AND movement telemetry. Replaces separate get-position + get-vitals + get-world-time + get-weather + list-inventory + scan calls. Each… |
| [`get-block-info`](#get-block-info) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub> | Information about the block at x/y/z: name, isAir, canBeReplaced, destroySpeed (hardness), lightEmission, blockLight, skyLight and block-state properties (facing, open, powered, age, waterlogged...). |
| [`get-blocks`](#get-blocks) | `positions` <sub>array</sub> | Batch: get the block name at many positions in one call (survey a footprint/area). Cells in unloaded chunks report name='unloaded' (distinct from air). |
| [`get-block-light`](#get-block-light) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub> | Get the light levels (block light and sky light) at a position. Hostile mobs spawn at light level 0. |
| [`find-blocks`](#find-blocks) | `blockType` <sub>string</sub>, `maxDistance` <sub>number</sub>, `count` <sub>int</sub> | Find one or more nearby blocks of a specific type |
| [`find-ore-veins`](#find-ore-veins) | `oreType` <sub>string</sub>, `maxDistance` <sub>number</sub>, `maxVeins` <sub>int</sub>, `exposedOnly` <sub>bool</sub> | Find ore veins (connected groups of a tracked block) near the bot: scans every block within maxDistance (max 128; large radii freeze the client briefly, prefer 32-48), flood-fills 26-connected groups and returns [{type, center, count, exposed, nearestStand}] nearest-first. exposedOnly keeps… |
| [`scan-area`](#scan-area) | `radius` <sub>int</sub>, `yRange` <sub>int</sub>, `blockFilter` <sub>string</sub> | Survey the blocks around the bot: block type counts, hazards (lava, fire, cactus,...), and optional filter matches |
| [`scan-volume`](#scan-volume) | `x1` <sub>int</sub>, `y1` <sub>int</sub>, `z1` <sub>int</sub>, `x2` <sub>int</sub>, `y2` <sub>int</sub>, `z2` <sub>int</sub>, `resolution` <sub>enum</sub> | Scan a box (x1,y1,z1)-(x2,y2,z2) into a compact 2-bit grid (AIR/SOLID/WATER/AVOID) plus a notableBlocks list of ores/logs/containers. Caps at 32x16x32 cells. resolution compressed returns a base64 grid; block returns raw per-cell classes for small boxes. |
| [`raycast-look`](#raycast-look) | `maxDistance` <sub>number</sub> | Raycast from the bot's eyes to find the block and/or entity it is currently looking at |
| [`find-entity`](#find-entity) | `type` <sub>string</sub>, `maxDistance` <sub>number</sub> | Find the nearest entity of a specific type |
| [`scan-nearby-entities`](#scan-nearby-entities) | `radius` <sub>number</sub>, `filter` <sub>string</sub>, `maxCount` <sub>int</sub> | Scan all entities near the bot and return a structured list with position, distance, hostility, and health. Filter by 'hostile', 'passive', 'player', 'item', or a specific mob name. |
| [`get-events`](#get-events) | `filter` <sub>array</sub>, `sinceVersion` <sub>int</sub> | Get real-time game events since the last poll: damage taken, health changes, food-level changes, hostile mob spawns, deaths, oxygen loss, and weather changes. Poll this regularly to react to threats. Accepts filter:[types] to restrict by event type, and sinceVersion to drop events at-or-before a… |
| [`get-world-time`](#get-world-time) | — | Get the in-game time of day, day count, moon phase, and daylight cycle state |
| [`get-weather`](#get-weather) | — | Get the current weather (rain and thunder state) |
| [`detect-gamemode`](#detect-gamemode) | — | Detect the gamemode on game |
| [`get-last-death`](#get-last-death) | `includeHistory` <sub>bool</sub> | Read the most recent death the bot suffered: cause, position, and age in seconds, plus a per-cause count summary across the remembered history (last 8 deaths). Returns {died:false} when the bot has never died. Use to avoid returning to a lethal coordinate or to recognize a repeated cause (e.g.… |

## Movement & navigation <a id="movement--navigation"></a>

Getting from A to B — all pathfinding is delegated to Baritone. The reflexes (stuck recovery, water escape) run without an LLM in the loop.

| Tool | Arguments | Description |
|---|---|---|
| [`navigate-v2`](#navigate-v2) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `range` <sub>number</sub>, `profile` <sub>enum</sub>, `timeoutMs` <sub>int</sub>, `stallMs` <sub>int</sub>, `minimumProgress` <sub>number</sub>, `segmentLength` <sub>int</sub>, `retryPolicy` <sub>enum</sub> | Fire-and-forget Baritone #goto to x/y/z. Returns immediately with status 'dispatched' and completionObserved:false: it does NOT wait, detect stalls, segment routes or report arrival, and this build ignores goal, profile, range, timeoutMs, stallMs, minimumProgress, segmentLength and retryPolicy.… |
| [`goto-coords`](#goto-coords) | `x` <sub>int</sub>, `y` <sub>int</sub>, `z` <sub>int</sub> | Travel to exact x/y/z via Baritone #goto and wait for arrival within ~2.5 blocks (deadline scales ~2 s per block, at least 60 s, at most 5 min; wait.maxMs caps it). If the bot does not move for 5 s the #goto is re-issued once, then the call concedes (reason goto_not_executing or… |
| [`path-safely`](#path-safely) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `avoidMobs` <sub>bool</sub>, `avoidHazards` <sub>array</sub>, `safeDistance` <sub>number</sub>, `maxRetries` <sub>int</sub>, `timeoutMs` <sub>int</sub> | Report hazards (lava, fire, cactus...) and hostile mobs along the straight line to x/y/z, then #goto there and wait for arrival within 1 block or timeoutMs. Pathing is Baritone's own: nothing is actively avoided, and avoidHazards/maxRetries are ignored. Returns {arrived, finalPosition,… |
| [`find-safe-location`](#find-safe-location) | `maxDistance` <sub>number</sub>, `requireLit` <sub>bool</sub> | Find the nearest safe spot: standable, lit (mob-spawn-proof), enclosed if possible, and away from hostile mobs |
| [`explore`](#explore) | `direction` <sub>enum</sub>, `maxRadius` <sub>int</sub>, `maintainY` <sub>int</sub>, `maxChunks` <sub>int</sub>, `maxDurationMs` <sub>int</sub> | Walk maxRadius chunks (16 blocks each) in direction (default diagonal) via #goto for up to maxDurationMs (default 30 s), scanning a 4-block radius for notable blocks (ores, logs) as it goes. Blocking; stops at the deadline or on arrival. maxChunks and maintainY are ignored in this build. Returns… |
| [`get-to-block`](#get-to-block) | `block` <sub>string</sub>, `filter` <sub>array</sub>, `maxDistance` <sub>number</sub>, `rightClick` <sub>bool</sub>, `explore` <sub>bool</sub> | Walk to the nearest loaded block matching block/filter (local scan up to maxDistance, max 128) via Baritone #goto, wait up to 45 s for arrival, then optionally right-click it (opens chests, crafting tables, doors). Blocking. There is no blacklist or world cache, and the explore flag is not… |
| [`follow-player`](#follow-player) | `username` <sub>string</sub>, `entityId` <sub>int</sub>, `range` <sub>number</sub>, `maxDurationMs` <sub>int</sub> | Walk to a player (or a custom-named mob) with Baritone #follow and return as soon as the bot is within range (ok:true, reason in_range), when the target leaves (target_left), or after maxDurationMs (default 30000; reason timeout). Blocking; it does not keep following after it returns. Returns… |
| [`follow-entity`](#follow-entity) | `entityName` <sub>string</sub>, `distance` <sub>number</sub>, `timeoutMs` <sub>int</sub> | Follow a mob or player, maintaining a set distance, until timeout or the target disappears |
| [`move-in-direction`](#move-in-direction) | `direction` <sub>enum</sub>, `duration` <sub>number</sub> | Move the bot in a specific direction for a duration |
| [`recover-stuck`](#recover-stuck) | `maxDigBlocks` <sub>int</sub>, `maxDurationMs` <sub>int</sub>, `restoreProfile` <sub>enum</sub>, `previousTarget` <sub>object</sub>, `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub> | Stuck reflex: sends #stop, holds jump for 0.3 s, taps the block above the head when boxed in (one start/stop dig, so only instantly-breakable blocks clear), and if previousTarget is given re-issues #goto to it and waits up to maxDurationMs. Reports honestly: recovered, boxedIn, blocksCleared,… |
| [`escape-water`](#escape-water) | `maxDurationMs` <sub>int</sub>, `oxygenThreshold` <sub>int</sub>, `ringMax` <sub>int</sub> | Drowning reflex: if in water, ring-searches up to ringMax blocks for a dry standable cell, #goto's it and holds jump until out of water or maxDurationMs. The reactive policy layer normally runs this automatically on oxygen loss; this is the manual override. Returns {escaped, reason, startOxygen,… |
| [`fly-to`](#fly-to) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub> | Make the bot fly to a specific position |
| [`set-movement-profile`](#set-movement-profile) | `allowSprinting` <sub>bool</sub>, `allowJumping` <sub>bool</sub>, `canDig` <sub>bool</sub>, `maxDropDown` <sub>int</sub>, `blocksToAvoid` <sub>array</sub>, `digCost` <sub>number</sub>, `placeCost` <sub>number</sub>, `liquidCost` <sub>number</sub>, `entityCost` <sub>number</sub>, `populateScaffold` <sub>bool</sub> | Apply Baritone settings via #set: allowSprint (clamped false when food <= 6), allowParkour, allowBreak (canDig) and maxFallHeight (maxDropDown). The other fields (blocksToAvoid, digCost, placeCost, liquidCost, entityCost, populateScaffold) are accepted but NOT applied in this build. Returns… |

## Blocks & building <a id="blocks--building"></a>

Direct world manipulation, from single blocks to blueprint structures.

| Tool | Arguments | Description |
|---|---|---|
| [`dig-block`](#dig-block) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `timeoutMs` <sub>int</sub>, `autoTool` <sub>bool</sub>, `preserveDurability` <sub>bool</sub> | Dig a block at the specified position. Auto-equips the best tool from inventory by default (M1: autoTool), and reports the tool used + remaining durability. When autoTool is false, the bot digs with whatever it holds. |
| [`place-block`](#place-block) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `faceDirection` <sub>enum</sub>, `timeoutMs` <sub>int</sub>, `block` <sub>string</sub>, `fallbackBlocks` <sub>array</sub>, `family` <sub>string</sub> | Place a block at the specified position. M3 (materialPalette cap): pass `block` to name the desired block and the server resolves it through its material family using the bot's inventory (oak_planks → cherry_planks when that's what's held) + auto-equips the resolved item before placing.… |
| [`use-item-on-block`](#use-item-on-block) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `item` <sub>string</sub>, `faceDirection` <sub>enum</sub> | Right-click interaction primitive: hold an item (optional, auto-equipped when named) and use it against a block face. Covers nether-portal ignition (flint_and_steel on obsidian frames), doors, trapdoors, levers, buttons, and other right-clickable blocks. Reports the block state after use and… |
| [`bucket-fluid`](#bucket-fluid) | `action` <sub>enum</sub>, `fluid` <sub>enum</sub>, `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `faceDirection` <sub>enum</sub> | Bucket/fluid primitive: fill a bucket from a fluid source (water, lava, powder snow) or place a fluid from a filled bucket. fill auto-finds the nearest source when x/y/z are omitted; place clicks a block face and the fluid appears beside it (or at the position itself when replaceable).… |
| [`farm-plot`](#farm-plot) | `action` <sub>enum</sub>, `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `item` <sub>string</sub> | Farming primitive: till farmland with a hoe (grass/dirt → farmland), plant seeds on farmland, harvest a grown crop (breaking it so drops fall), or fertilize with bone meal. Auto-equips the required item (hoe, seed item, or bone meal). Verifies by block-state change and reports the block and crop… |
| [`build-structure`](#build-structure) | `origin` <sub>object</sub>, `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `maxPasses` <sub>int</sub> | Build a structure from a blueprint as a background process (Baritone navigation + placeBlock with per-pass re-diff, MaterialPalette family resolution, shortfall reporting by family). Blueprint = the agent's shelter_3x3.json wire format {blocks:[{x,y,z,block}], digs:[]}. MaterialPalette rewrites… |
| [`look-at`](#look-at) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub> | Make the bot look at a specific position |
| [`place-torch`](#place-torch) | — | Place a torch from the inventory on the ground (or a wall) next to the bot to prevent mob spawning |

## Crafting & processing <a id="crafting--processing"></a>

The recipe pipeline: resolution against the live recipe book, recursive dependency planning, furnace operation, and body maintenance.

| Tool | Arguments | Description |
|---|---|---|
| [`craft-item`](#craft-item) | `outputItem` <sub>string</sub>, `amount` <sub>int</sub>, `tableX` <sub>int</sub>, `tableY` <sub>int</sub>, `tableZ` <sub>int</sub> | Craft an item using a crafting recipe. Queue-safe (worker-thread + client transactions). Optional tableX/tableY/tableZ name a crafting table for 3x3 recipes (e.g. furnace) — the Fabric body auto-opens the table, crafts, and closes, so multi-step pipelines stay one enqueue-tasks call. |
| [`can-craft`](#can-craft) | `itemName` <sub>string</sub> | Check if the bot can craft a specific item with current inventory |
| [`craft-with-deps`](#craft-with-deps) | `item` <sub>string</sub>, `count` <sub>int</sub>, `maxDepth` <sub>int</sub>, `maxMs` <sub>int</sub> | Resolve what it takes to craft an item recursively: returns the `subCrafts` trail (deepest-first — gather/craft the leaves before the root) plus the gather-leaf `shortfall` after subtracting the bot's current inventory. Handles crafting AND smelting (raw_iron → iron_ingot via furnace). Cycles… |
| [`smelt-item`](#smelt-item) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `inputItem` <sub>string</sub>, `inputCount` <sub>int</sub>, `fuelItem` <sub>string</sub>, `fuelCount` <sub>int</sub>, `takeOutput` <sub>bool</sub>, `timeoutMs` <sub>int</sub> | Smelt items using a furnace-like block. Queue-safe (worker-thread + client transactions). |
| [`resolve-material`](#resolve-material) | `block` <sub>string</sub>, `count` <sub>int</sub> | Resolve a desired block through its material family using the bot's current inventory: oak_planks → cherry_planks when that's what's held. Returns the resolved block name + the family + a per-family BOM shortfall (empty when the bot holds enough, or holds count-less/unknown quantity). The… |
| [`eat-food`](#eat-food) | `foodName` <sub>string</sub>, `minCount` <sub>int</sub> | Eat food from the inventory until the food bar reaches the target level. Picks the most nutritious food automatically unless a specific one is named. |
| [`sleep-in-bed`](#sleep-in-bed) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub> | Sleep in a bed that is within 4 blocks (this tool does NOT walk: goto-coords next to the bed first). Without x/y/z it searches 16 blocks for a bed head. Fails in daytime unless thundering, or when the server refuses (e.g. monsters nearby). Returns {sleeping, bed, error?}. |

## Combat & survival <a id="combat--survival"></a>

Threat response. Doctrine: Meteor KillAura for combat when present, built-in handlers otherwise; Baritone for positioning.

| Tool | Arguments | Description |
|---|---|---|
| [`attack-entity`](#attack-entity) | `entityName` <sub>string</sub>, `strategy` <sub>enum</sub>, `timeoutMs` <sub>int</sub> | Attack an entity: equips the best sword/axe, enables Meteor KillAura when present, paths to the target (#goto) for up to half the timeout, then melee-attacks until it dies, disappears or the timeout expires. Melee only in this build: 'ranged' and 'hit_and_retreat' behave as melee. KillAura is… |
| [`entity-interact`](#entity-interact) | `entityName` <sub>string</sub>, `entityId` <sub>int</sub>, `item` <sub>string</sub>, `attempts` <sub>int</sub> | Right-click interaction primitive for entities: hold an item (optional, auto-equipped when named) and use it on a nearby entity. Covers breeding (wheat on cows/sheep), taming (bones on wolves), leading (lead), villager trading, and general entity right-clicks. Resolves the target by numeric id… |
| [`villager-trade`](#villager-trade) | `action` <sub>enum</sub>, `entityName` <sub>string</sub>, `entityId` <sub>int</sub>, `tradeIndex` <sub>int</sub> | Trade with a villager or wandering trader. Right-click opens the trade screen, then either list the offers (action=list, reports cost/result/out-of-stock per offer) or execute a trade (action=trade + tradeIndex): selects the offer, moves the payment items into the payment slots, and takes the… |
| [`guard-area`](#guard-area) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `radius` <sub>number</sub>, `strategy` <sub>enum</sub>, `maxDurationMs` <sub>int</sub> | Hold a post for maxDurationMs (default 30 s): attack hostiles that come within radius of the post (Meteor KillAura when present plus direct melee), then walk back to the post. Blocking. Ranged strategy is not implemented. KillAura is switched off afterwards. Returns {ok, threatsEngaged, attacks,… |
| [`flee-from`](#flee-from) | `fromType` <sub>string</sub>, `minDistance` <sub>number</sub>, `timeoutMs` <sub>int</sub> | Sprint away from a threat ('nearest_hostile' or a specific mob name) until a minimum distance is reached |
| [`toggle-meteor-module`](#toggle-meteor-module) | `module` <sub>string</sub>, `action` <sub>enum</sub> | Toggle, enable, or disable a Meteor Client module by name. Non-blocking — the module's own tick handler does the work (e.g. KillAura attacks on tick, AutoEat eats on tick). This replaces the laggy blocking attack-entity loop for combat: enable KillAura when hostiles are near, disable when clear.… |
| [`set-meteor-keybind`](#set-meteor-keybind) | `module` <sub>string</sub>, `key` <sub>string</sub>, `modifiers` <sub>array</sub> | Assign a keyboard hotkey to a Meteor Client module. Persists the keybind via Meteor's Systems.save() so it survives restarts. Use this to configure which key toggles a module (e.g. bind kill-aura to 'C'). Accepts single letters (A-Z, 0-9), function keys (F1-F25), named keys (SPACE, ENTER,… |
| [`list-meteor-modules`](#list-meteor-modules) | `filter` <sub>string</sub> | List all available Meteor Client modules with their active state and current keybind. Useful for discovering module names and verifying keybind assignments. Optional filter substring matches module names (case-insensitive). Requires Meteor Client installed. |
| [`auto-equip-best-gear`](#auto-equip-best-gear) | `armor` <sub>bool</sub>, `weapon` <sub>bool</sub>, `toolForCurrentTask` <sub>bool</sub>, `maxDurationMs` <sub>int</sub> | Equip the best available armor and weapon from inventory, ranked by material tier (leather < golden < chainmail/iron < diamond < netherite for armor; sword tiers + bow/crossbow/trident for weapons). Equips a slot ONLY when the candidate is strictly better than what is already worn — never… |

## Inventory & containers <a id="inventory--containers"></a>

Item management: self-inventory, chests and barrels, and honest move accounting (moved vs requested vs remaining).

| Tool | Arguments | Description |
|---|---|---|
| [`list-inventory`](#list-inventory) | — | List all items in the bot's inventory with durability, enchantments, and weapon damage (M1). Items without durability (blocks, non-tools) omit the durability field. |
| [`find-item`](#find-item) | `nameOrType` <sub>string</sub> | Find a specific item in the bot's inventory |
| [`equip-item`](#equip-item) | `itemName` <sub>string</sub>, `destination` <sub>string</sub> | Equip a specific item |
| [`move-item`](#move-item) | `sourceSlot` <sub>int</sub>, `destSlot` <sub>int</sub> | Move an item stack from one inventory slot to another (merges into same-name stacks, swaps otherwise). Slot map: 9-35 main storage, 36-44 hotbar, 45 offhand. Pure inventory shuffle — no container or engine needed. |
| [`organize-inventory`](#organize-inventory) | `strategy` <sub>enum</sub>, `preference` <sub>array</sub> | Reorganize the bot's own inventory with one of two strategies: 'compact' merges same-name stacks toward the hotbar/top of storage (frees slots); 'hotbar-preference' places named items into hotbar slots 36-44 in priority order (evicting occupants to main storage). Reports the plan and slots freed. |
| [`open-container`](#open-container) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `containerName` <sub>string</sub> | Open a chest/barrel/shulker box/etc and list its contents plus the bot's inventory as seen through the window. Pass `containerName` (e.g. 'chest') to find the nearest container block, or explicit `x,y,z`. The bot must be within reach (4.5 blocks) — out-of-reach containers error `out_of_reach`… |
| [`deposit-items`](#deposit-items) | `name` <sub>string</sub>, `count` <sub>int</sub>, `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `containerName` <sub>string</sub> | Move up to `count` of `name` from the bot's inventory into a container (chest/barrel/etc). Caps to what the bot holds and what the container can accept — reports `moved` + `remaining` honestly (never silently claims success). Target the container by `containerName` (nearest) or explicit `x,y,z`.… |
| [`withdraw-items`](#withdraw-items) | `name` <sub>string</sub>, `count` <sub>int</sub>, `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `containerName` <sub>string</sub> | Move up to `count` of `name` out of a container into the bot's inventory. Caps to what the container holds and what the bot can carry — reports `moved` + `remaining` honestly. Target the container by `containerName` (nearest storage) or explicit `x,y,z`. Storage only (I-127: a furnace or… |
| [`collect-drops`](#collect-drops) | `radius` <sub>number</sub>, `timeoutMs` <sub>int</sub>, `expectedItems` <sub>array</sub> | Collect dropped items near the bot: repeatedly #goto the nearest item entity within radius (optionally only expectedItems) and wait for pickup, up to 24 passes or timeoutMs. Reports what actually entered the inventory (inventory delta) and drops still on the ground. Returns {collected,… |

## Processes & queues <a id="processes--queues"></a>

The economics layer: run multi-tool goal chains as one server-side composite, and standing processes that keep working after the chat ends.

| Tool | Arguments | Description |
|---|---|---|
| [`enqueue-tasks`](#enqueue-tasks) | `tasks` <sub>array</sub>, `skill` <sub>string</sub>, `returnToOrigin` <sub>bool</sub> | Run a linear list of legs server-side, one after another, in a single blocking call. Legs: mine-blocks, build-structure, get-to-block, explore, follow-player, guard-area, hunt-hostile (find + goto + KillAura + collect loot), drop-items, break-entity, replace-blocks (Baritone #sel), place-block,… |
| [`mine-blocks`](#mine-blocks) | `block` <sub>string</sub>, `filter` <sub>array</sub>, `count` <sub>int</sub>, `mode` <sub>enum</sub>, `maxDistance` <sub>number</sub>, `yLevel` <sub>int</sub>, `length` <sub>int</sub>, `torchEvery` <sub>int</sub> | Mine count of a block (or filter list) with Baritone #mine, polling the inventory for the target's own drops (iron_ore counts raw_iron, stone counts cobblestone), then collect nearby drops. Blocking, up to 60 s (wait.maxMs caps it). Concedes when the bot leaves the maxDistance sphere (roam_bound… |
| [`get-to-block`](#get-to-block) | `block` <sub>string</sub>, `filter` <sub>array</sub>, `maxDistance` <sub>number</sub>, `rightClick` <sub>bool</sub>, `explore` <sub>bool</sub> | Walk to the nearest loaded block matching block/filter (local scan up to maxDistance, max 128) via Baritone #goto, wait up to 45 s for arrival, then optionally right-click it (opens chests, crafting tables, doors). Blocking. There is no blacklist or world cache, and the explore flag is not… |
| [`explore`](#explore) | `direction` <sub>enum</sub>, `maxRadius` <sub>int</sub>, `maintainY` <sub>int</sub>, `maxChunks` <sub>int</sub>, `maxDurationMs` <sub>int</sub> | Walk maxRadius chunks (16 blocks each) in direction (default diagonal) via #goto for up to maxDurationMs (default 30 s), scanning a 4-block radius for notable blocks (ores, logs) as it goes. Blocking; stops at the deadline or on arrival. maxChunks and maintainY are ignored in this build. Returns… |
| [`guard-area`](#guard-area) | `x` <sub>number</sub>, `y` <sub>number</sub>, `z` <sub>number</sub>, `radius` <sub>number</sub>, `strategy` <sub>enum</sub>, `maxDurationMs` <sub>int</sub> | Hold a post for maxDurationMs (default 30 s): attack hostiles that come within radius of the post (Meteor KillAura when present plus direct melee), then walk back to the post. Blocking. Ranged strategy is not implemented. KillAura is switched off afterwards. Returns {ok, threatsEngaged, attacks,… |
| [`standing-start`](#standing-start) | `name` <sub>string</sub>, `type` <sub>string</sub>, `intervalMs` <sub>int</sub> | Start (or resume) a named standing process that runs goal cycles in the background without LLM round-trips. Types: mine-and-deposit (mine-blocks -> goto base chest -> deposit, repeated), guard (guard-area bounded cycles at a post). Stop conditions: stopWhen {totalItems, maxDurationMs}. Recovery:… |
| [`standing-status`](#standing-status) | `name` <sub>string</sub> | Status of one standing process (name) or all (no args): state RUNNING/DONE/PARKED/STOPPED/INTERRUPTED, cycles, totalItems, consecutiveFailures, lastError, lastMessage, last cycle result. |
| [`standing-stop`](#standing-stop) | `name` <sub>string</sub>, `wait` <sub>bool</sub> | Gracefully stop a standing process: finishes or aborts the current cycle, final status preserved (STOPPED). wait=true blocks up to 120s for a clean stop. |
| [`cancel-current-action`](#cancel-current-action) | `reason` <sub>string</sub> | Stop whatever composite operation the bot is currently running (navigation/dig/place/collect). Cancels the in-world action — stops the pathfinder, stops digging, clears movement controls — not just the response. Returns what was cancelled and what cleanup ran. Safe to call when nothing is active. |
| [`get-current-action`](#get-current-action) | `operationId` <sub>string</sub> | Read-only telemetry of the currently running queue or composite operation: kind (enqueue-tasks or a standalone composite like mine-blocks), start time, last-progress timestamp, elapsed ms, and queue detail (current task index/tool, total tasks). Returns {active:false} when idle. |

## Memory, journal & policy <a id="memory--journal"></a>

Persistent state and reactive intelligence. Policies fire from the EventBuffer before the LLM is ever consulted.

| Tool | Arguments | Description |
|---|---|---|
| [`memory-save`](#memory-save) | `id` <sub>string</sub>, `kind` <sub>string</sub>, `note` <sub>string</sub>, `doNotAttack` <sub>bool</sub> | Upsert a record into the persistent memory store (per-server config/hyfuse_memory_<server>.json when connected to a server, else the global config/hyfuse_memory.json; survives restarts). Record = flat JSON {id, kind, position?, note?, ...extras} keyed by `id` (last-writer-wins). Suggested kinds:… |
| [`memory-read`](#memory-read) | `kind` <sub>string</sub>, `id` <sub>string</sub>, `x` <sub>int</sub>, `y` <sub>int</sub>, `z` <sub>int</sub> | Read records from the persistent memory store. Filter by kind, id, or exact position (x/y/z); no filters returns all. get-agent-snapshot carries a compact `memory` summary block (record count + kinds + first ids). |
| [`memory-forget`](#memory-forget) | `id` <sub>string</sub> | Delete a record from the persistent memory store by id. Returns ok:false honestly when the id was never stored. |
| [`journal-read`](#journal-read) | `offset` <sub>int</sub>, `maxChars` <sub>int</sub> | Read the per-server journal (goal, base layout, server facts, players, event log — the things that would be WRONG on a different server). Paged: pass offset (from the previous response) and maxChars (default 4000, cap 16000). Hard-capped at 100 KB total. Requires being connected to a server. |
| [`journal-append`](#journal-append) | `text` <sub>string</sub>, `section` <sub>int</sub> | Append an entry newest-first under a section of the per-server journal (1-10; default 9 = rolling event log; 1 = identity/goal; 2 = server facts; 8 = plans). Entry text ≤ 2000 chars; journal hard cap 100 KB (a journal_full rejection mutates nothing — prune stale entries first). Creates the… |
| [`policy-save`](#policy-save) | `id` <sub>string</sub>, `trigger` <sub>string</sub>, `threshold` <sub>int</sub>, `action` <sub>string</sub>, `cooldownMs` <sub>int</sub>, `enabled` <sub>bool</sub> | Upsert a policy row into the reactive policy layer. Row: {id, kind:'policy', trigger, threshold?, action?, args?, cooldownMs?, enabled}. trigger = EventBuffer event type (entityHurt, health, food, oxygen, death, entitySpawn, weatherUpdate); the event's `health` payload carries the level for… |
| [`policy-read`](#policy-read) | `id` <sub>string</sub> | List the reactive policy layer's rows (all by default, one by id) plus the audit ring (last 100 firings: trigger, policy, action, result, ok, timestamp). The audit shows WHY the bot ate/fled/escaped — audit-visible value. |
| [`policy-forget`](#policy-forget) | `id` <sub>string</sub> | Delete a policy row by id. Honest ok:false when the id was never stored. Forgetting every row restores the default seeds on the next boot. |
| [`get-playbook`](#get-playbook) | — | Returns the server-agnostic playbook (survival priorities, tool doctrine, memory discipline) from config/hyfuse/INTELLIGENCE.md (user-editable between releases) or the packaged default. Call this FIRST in a fresh chat, alongside get-agent-snapshot, to prime context before acting. |

## Agent & operator <a id="agent--operator"></a>

The embedded brain loop, capability negotiation, and chat I/O.

| Tool | Arguments | Description |
|---|---|---|
| [`agent-start`](#agent-start) | — | Start the embedded agent loop: the mod calls the OpenAI-compatible endpoint in config/hyfuse/agent.json (url, apiKey, model, maxIterations) with the playbook and a snapshot as the seed and the lean Ring-1 tool set (docs/AGENT_TOOLSET.md), dispatches the model's tool calls, and loops until it… |
| [`agent-stop`](#agent-stop) | — | Request the running agent loop to stop after the current iteration (local-only). Poll agent-status until active=false. |
| [`agent-status`](#agent-status) | — | Read-only status of the embedded agent loop: configured, active, iterations, toolCallsTotal, lastError, lastAssistant (truncated). |
| [`get-capabilities`](#get-capabilities) | — | Report which capability features this mod supports. The agent probes this once at startup and delegates to the server only for caps that are true; when false or absent, the agent uses its own fallback. Caps: toolSelector (dig-block autoTool+telemetry), blockInfo (get-block-info enrichment),… |
| [`send-chat`](#send-chat) | `message` <sub>string</sub> | Send a chat message in-game (max 200 characters, non-empty; rate-limited to one send per 3 seconds — violations are REJECTED with a CHAT_REJECTED tool error and never sent; the client hard-caps chat at 256 chars and would disconnect otherwise). A message starting with '/' is sent as a SERVER… |
| [`read-chat`](#read-chat) | `count` <sub>int</sub>, `mode` <sub>string</sub> | Get recent chat messages from players |

---

**84 tools total** (a few appear in more than one category).

### Queue-only task types

These four are not standalone tools — they run **only inside `enqueue-tasks`**
as task entries:

| Task type | What it does |
|---|---|
| `hunt-hostile` | find + goto + KillAura + collect loot, one composite |
| `drop-items` | drop a named list or all-non-hotbar, optional walkBlocks |
| `break-entity` | goto + attack until the target is removed, returns position |
| `replace-blocks` | Baritone `#sel pos1/pos2/replace <from> <with>` region edit |
