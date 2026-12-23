# Displaced Atmosphere and Fluids (DAF) Wiki & Technical Reference

Build ships, airships, and floating bases from ordinary Minecraft blocks. Sail using redstone-powered propulsion, ride simulated waves, survive storms, manage flooding, and explore a world where water and atmosphere behave dynamically.

Under the hood, **Displaced Atmosphere and Fluids (DAF)** (`mc-phy`) simulates rigid-body vessels (boats, ships, submarines, and airships) in Minecraft using a native Rust physics core (`rapier3d` + shallow-water wave simulation + per-voxel fluid/aerodynamic forces) coupled to a Fabric mod.

> **Feature Status Key:** **Vanilla-Parity** = matches standard land-block behavior on vessels · **Supported** = stable vessel-adapted behavior · **Experimental** = newly added / actively tuned behavior (currently `Hopper`, `Dispenser`, `Dropper`, and vessel `Piston` logistics).

---

## First-Session Guide

New to DAF? Gathering basic shipbuilding materials (planks, iron, copper, or a boat) unlocks the **Naval Engineering** advancement tree and recipe book discoveries, and you can find two in-world guidebooks—**The Mariner's Handbook** (shipwrecks, buried treasure, Fisherman/Cartographer trades) and **The Skywright's Field Manual** (pillager outposts, cartographer/dungeon chests, Cartographer/Librarian trades)—to guide you in-game:

1. **Build your first vessel:** Frame a hollow hull out of planks or light blocks, keeping it within `4,096` blocks and `±24` blocks of where you'll place the helm (and clear of bedrock). Add low `Ballast` or heavy stone at the keel so it resists rolling.
2. **Assemble it with a Physics Helm:** Place the `Physics Helm` on deck and **Right-click** it to wake the vessel as a rigid body.
3. **Add propulsion and steering:** Mount submerged `Grindstone` or `Lightning Rod` water props (`18.0 m/s` ceiling), a `Fence Gate` rudder, and wire them with Redstone Dust to a `Lever`, `Button`, `Lectern`, or lit `Furnace`.
4. **Anchor or moor it:** Place a `Ship's Anchor` (`mc-phy:anchor_block`) and Right-click to drop a seabed chain (reaches up to `22` blocks below), or tie off to a dock fence or another ship with a `Lead`.
5. **Learn about flooding and weather:** Keep an empty `Bucket` or `Sponge` handy to bail out breached compartments, and carry a **Compass** (or stand aboard) to watch wind, barometric pressure drops, and storm warnings.
6. **Build an airship:** Wire `Lift Balloons` (`mc-phy:lift_balloon`) on their own circuit, add `Trim Ballast` for pitch control, and mount `Aero-Lightning Rods` (`mc-phy:aero_rod`) for airborne thrust (`22.0 m/s` ceiling).

---

## 1. Vessel Assembly, Live Editing & Dismantling

### Assembling a Craft
1. Build a contiguous structure of blocks.
2. Place a **Physics Helm** (`mc-phy:physics_helm`) on the craft.
3. **Right-click** the Physics Helm to scan and assemble the structure into a `PhysicsVesselEntity`.

### Assembly Rules & Limits
- **Connectivity:** 6-directional flood-fill from the Physics Helm. Non-solid/empty-collision blocks are ignored unless they are recognized mechanisms/sails (Banners, Wool Carpets, Levers, Buttons, Repeaters, Comparators, Observers, Lecterns, Doors, Trapdoors, Signs, Fence Gates, Ladders, Redstone Wire, Redstone Blocks, Grindstones, Lightning Rods).
- **Size & Bounds Limits:** Maximum **4,096 blocks** and **±24 blocks** radius from the Physics Helm. Exceeding either aborts assembly with an action-bar message showing the block count/coordinate, and live editing displays a warning once you reach ~90% (`3,686` blocks or `±22` radius).
- **World Anchors:** Assembly aborts with flame particles and an action-bar coordinate message if the flood-fill touches `minecraft:bedrock` or any block in `#mc-phy:world_anchor`.
- **Recipe Book, Advancements & Guidebooks:** Gathering shipbuilding materials (planks, iron/copper ingots, wool, boats, or mod blocks) unlocks the **Naval Engineering** advancement tree (`root`, `craft_helm`, `assemble_vessel`, `moor_vessel`, `craft_buoyancy`, `craft_anchor`, `craft_airship`, `craft_advanced`) and Crafting Table recipe book unlocks for all 8 mod recipes; all 8 mod blocks include item tooltips. Two in-world written guidebooks are also available via loot and villager trades: **The Mariner's Handbook** (Shipwrecks, Buried Treasure, Fisherman/Cartographer) and **The Skywright's Field Manual** (Pillager Outposts, Village Cartographer chests, Dungeons, Cartographer/Librarian).

### Live Editing & Dismantling to Barrels
While a vessel is active:
- **Place a block:** Right-click any vessel block while holding a `BlockItem` to attach a block directly to the moving vessel (including wall- and ceiling-mounted Redstone Dust). Mass, Center of Mass (CoM), hull form drag, colliders, and redstone circuits update immediately. (Non-vessel items like food, potions, or bows pass through normally when aiming at non-interactive blocks.)
- **Break a block:** Left-click (punch) any non-helm block on the vessel to remove it (with aimed-voxel selection wireframe and vanilla-paced mining cracks/sounds).
- **Dismantle to Barrels:** **Shift + Right-click** the `Physics Helm` with an **Axe** or **Pickaxe** (first click prompts `"Click again within 3s to dismantle vessel into barrels"`) to break down the vessel into a floating platform with all blocks and container contents packed into labeled barrels (`Vessel #<id> (1/N)`).

---

## 2. Mod Blocks & Functional Vanilla Blocks

### Mod Blocks
All 8 mod blocks are available in the **Functional Blocks** Creative tab:

| Block | ID | Density | Purpose & Behavior |
| :--- | :--- | :--- | :--- |
| **Physics Helm** | `mc-phy:physics_helm` | `0.6` | Origin/controller block used to assemble the craft. Dismantle via `Shift + Right-click` twice with an Axe/Pickaxe. Redstone into the helm toggles all anchors on the vessel at once. |
| **Ballast Block** | `mc-phy:ballast_block` | `4.0` | Heavy keel weight (`4×` water density). Lowers Center of Mass for roll/pitch stability and increases lateral keel drag (`CD_BALLAST_LATERAL = 3.2` vs `2.0`). |
| **Pontoon Block** | `mc-phy:pontoon_block` | `0.15` | Very light hull block (`0.15×` water density) for high-buoyancy floats, outriggers, and hydroplaning hulls. |
| **Lift Balloon** | `mc-phy:lift_balloon` | `0.15` | Airborne lifting envelope. Generates upward buoyancy in air scaled by redstone power (`0..15`). Conducts redstone signals **only to adjacent Lift Balloons**. |
| **Trim Ballast** | `mc-phy:trim_ballast` | `1.5` | Variable weight/buoyancy block with **9 levels (`0..8`, default `4` = Neutral)**. Shifts local downward/upward force by `(level - 4) * 2.0 * g` in both water and air. |
| **Aero-Lightning Rod** | `mc-phy:aero_rod` | `0.45` | Survival-craftable air propeller (`Lightning Rod + Feather + Redstone`). Pushes opposite to its `FACING` direction when powered and airborne, scaled by local barometric air density. |
| **Ship's Anchor** | `mc-phy:anchor_block` | `2.5` | Independent anchor winch (`Right-click` or direct redstone to drop/weigh). Pins horizontal drift to a depth-scaled chain scope while allowing wave pitch/heave; 2+ deployed anchors act as tension-leg tethers to damp storm roll/pitch. |
| **Winch Switch** | `mc-phy:winch_switch` | — | Dedicated 3-state mooring/tow winch control (`Lever + Lead + Redstone`, shapeless; `SLACK` / `LOCK` / `REEL`). Works adjacent to dock mooring posts or on vessel decks (`±2` horizontal, `±1` vertical local range) with analog redstone reel speed and optional lit-furnace overdrive (`2.2×` force). |

### Vanilla Block Densities
| Block Category | Density |
| :--- | :--- |
| Redstone Wire | `0.02` |
| Levers, Buttons, Repeaters, Pressure Plates, Banners, Carpets | `0.05` |
| Trapdoors, Fence Gates, Fences, Slabs, Lecterns | `0.25` |
| Wool, Sponge | `0.20` |
| End Rods | `0.45` |
| Grindstones, Lightning Rods | `0.50` |
| Planks, Logs | `0.60` |
| Furnaces / Blast Furnaces / Smokers | `2.00` |
| Stone, Cobblestone, Iron Block, Ore Replaceables | `2.50` |
| Other solid blocks | `1.00` |

### Functional Vanilla Blocks on Vessels
| Category | Blocks | Behavior & Persistence | Status |
| :--- | :--- | :--- | :--- |
| **Storage** | `Chest`, `Barrel`, `Shulker Box`, `Ender Chest` | Opens storage GUI (`Chest` merges into 54-slot double chests and unpairs cleanly on break); `Chest`/`Barrel`/`Shulker Box` persist in `VesselStorages` NBT and import on assembly. | **Vanilla-Parity** |
| **Logistics** | `Hopper`, `Dispenser`, `Dropper` | 5/9-slot GUIs persisted in `VesselStorages`; Hoppers transfer every 8 ticks; Dispensers/Droppers fire on rising redstone edge. | **Experimental** |
| **Workstations** | `Crafting Table`, `Anvil`, `Stonecutter`, `Loom`, `Cartography Table`, `Enchanting Table`, `Grindstone`, `Smithing Table` | Opens full workstation GUI while within 8 blocks of the vessel (`Grindstone` also acts as a water propeller when powered). | **Vanilla-Parity** |
| **Processing** | `Furnace`, `Blast Furnace`, `Smoker`, `Brewing Stand`, `Campfire` | Ticks smelting, brewing, and campfire cooking on moving vessels; inventories & progress persist in NBT and import on assembly. | **Supported** |
| **Rest & Respawn** | `Bed` (all colors) | 2-block placement/breaking, sleeping (advances weather), and persistent vessel-anchored respawn (`mc-phy-respawns.properties`). | **Supported** |
| **Interactive & Utility** | `Sign`, `Jukebox`, `Note Block`, `Cauldron`, `Sponge`, `Bell`, `Composter`, `Cake`, `Candles`, `Flower Pot`, `TNT` | Custom Sign edit UI & persistence; Jukebox disc playback; Sponge & Cauldron water interaction; Flower Pot potting/unpotting; TNT ignition via Flint & Steel, Fire Charge, or redstone. | **Supported** |
| **Farming & Basins** | `Farmland`, `Crops`, `Sugar Cane`, `Water` (1×1 sealed / `WATERLOGGED` / moon pool) | Till `Dirt`/`Grass` with a Hoe; hydrate `Farmland` within `±4` blocks via sealed 1×1 `Blocks.WATER` basins, `WATERLOGGED` blocks, or open moon-pool cutouts; grow crops under sky or shipboard `localBlockLights`. | **Supported** |
| **Doors & Hatches** | `Door`, `Trapdoor`, `Fence Gate` | Toggle open/closed (`Door`/`Trapdoor` act as watertight bulkheads when closed and update `FLAG_SOLID` when open, requiring 2-door airlocks for underwater side/top exits; `Fence Gate` acts as vessel rudder). | **Supported** |

### Propulsion, Steering & Sail Blocks
| Block | Role | Orientation & Behavior |
| :--- | :--- | :--- |
| **Grindstone** | Water Propeller | Pushes along its `FACING` direction when powered. Cavitates above water (`alpha = 0`) and tapers thrust smoothly to a `18.0 m/s` pitch-speed ceiling. Emits bubble particles when submerged. |
| **Lightning Rod** | Water Propeller (Jet) | Pushes opposite to its `FACING` direction (exhaust out the tip) when powered. Cavitates above water and shares the `18.0 m/s` pitch-speed ceiling. |
| **Aero-Lightning Rod** (`mc-phy:aero_rod`) | Air Propeller | Pushes opposite to its `FACING` direction when powered and airborne (`1 - alpha`), scaled by local barometric air density (`baro / 1013.25`) up to a `22.0 m/s` pitch-speed ceiling. Works in all 6 directions. |
| **Fence Gate** | Rudder (Water & Air) | Generates lateral lift (`rudder_angle * v_fwd * abs(v_fwd) * 1.8 * alpha` in water, or `* 0.85 * air_frac` when airborne) proportional to forward speed squared. Click to cycle (`Center → Port → Starboard`) or drive with redstone. (`Trapdoor` remains a regular deck hatch.) |
| **Wool / Carpet / Banner** | Sail (+ Wind Sock) | `Wool` counts as a sail when at `ly >= 2` or directly above a fence; `Carpets` and `Banners` always count as `FLAG_SAIL` (Banners also render as physical wind-sock telltales). All sail voxels share uniform aerodynamic coefficients: `wind_exposure = air_frac * (0.20 + 0.80 * clamp(freeboard / 1.5, 0, 1))` with quadratic apparent-wind drag (`0.045 * q`) plus forward projected drive (`0.055 * q * max(0, dot(app_dir, facing_fwd))`), reduced to `0.18×` efficiency when in irons (`dot(facing_fwd, wind_dir) < -0.7`). |

---

## 3. Redstone Circuit System

Vessels run an internal redstone propagation pass (`PhysicsHelmBlock.propagateRedstone`) on assembly, block edits, and state ticks. Signals only energize actuators connected to that circuit, allowing **independent port/starboard differential thrust** and separate lift/rudder circuits.

### Redstone Sources
| Block | Signal Strength | How It Works on a Vessel |
| :--- | :--- | :--- |
| **Lever** | `15` (ON) / `0` (OFF) | Right-click to toggle. |
| **Button** | `15` (20 ticks / 1s) | Right-click to fire a 1-second maneuvering pulse; automatically resets to OFF. |
| **Redstone Block** | `15` (constant) | Always-on power source. |
| **Furnace / Smoker / Blast Furnace** | `10` (when `LIT`) | Right-click to open the furnace GUI and load fuel/smeltables. Burns fuel and smelts items over time on the moving vessel. |
| **Lectern** | `0..15` (dial) | Right-click to cycle signal strength `0 → 15` as an engine-order telegraph or altitude dial. |
| **Daylight Detector** | `0..15` | Outputs sky-light level; right-click to invert (night mode). |
| **Pressure Plate** | `15` (weighted: `0..15`) | Activates when players/mobs/items stand on it. |
| **Redstone Torch** | `15` (when `LIT`) | Emits power when lit. |
| **Observer** | `15` (2-tick pulse) | Fires a 2-tick pulse out of `FACING.getOpposite()` when the observed neighbor voxel changes. |

### Conductors & Isolation
- **Redstone Dust (`redstone_wire`):** Conducts to adjacent blocks and steps 1 block diagonally up/down, decaying by `1` per block of dust. Supports wall- and ceiling-mounted wiring on assembled vessels without inflating hull water-clipping bounds. Visually updates power level, attachment orientation, and connections.
- **Redstone Repeater:** Acts as a **one-way diode**. Accepts power only from its input (`FACING`) side and outputs power `15` only to its output (`FACING.getOpposite()`) side. Right-click to cycle delay (`1..4`). Use repeaters to prevent port and starboard differential circuits from back-feeding into a shared bus.
- **Redstone Comparator:** Conducts directionally (`FACING` → `FACING.getOpposite()`); right-click to toggle `COMPARE` / `SUBTRACT` mode.
- **Lift Balloon:** Conducts redstone power to adjacent `Lift Balloon` blocks without back-feeding into nearby propellers or rudders.
- **Redstone Lamp / Door / Trapdoor / Dispenser / Dropper / Piston / TNT:** Lamps light when powered; Doors and Trapdoors open/close and update `FLAG_SOLID` for hull pockets; Dispensers & Droppers fire or transfer 1 item on rising edge; Pistons & Sticky Pistons push/pull movable vessel blocks (see **Pistons & Piston World Transfer** below); powered TNT ignites into `PrimedTnt`.

### Pistons & Piston World Transfer *(Experimental)*
- **Vessel Piston Mechanics:** Powered `Piston` and `Sticky Piston` blocks operate in the vessel's local frame, pushing up to **11 movable blocks** in one atomic pass (within the `±24` radius and `4,096` block limits). `Sticky Pistons` pull 1 adjacent movable block on retraction.
  - **Immovable on vessels:** `Physics Helm`, `Obsidian`, `Crying Obsidian`, `Bedrock`, extended pistons/heads, `Door`s, `Bed`s, and stateful/block-entity blocks (containers, furnaces, brewing stands, campfires, jukeboxes, signs).
- **Detached Islands:** After a piston stroke, any blocks no longer 6-directionally connected to the `Physics Helm` are pruned as a detached island—either solidifying into the world via **Piston World Transfer** or dropping as items.
- **Piston World Transfer (Vessel → World):** Enables deploying sky docks, piers, or construction platforms from a steady vessel without a special mode or UI. The entire detached island transfers transactionally only if all gates pass:
  - **Attitude & Cardinal Alignment:** Angular speed `<= 0.35 rad/s`, nearly level (`up.y >= 0.965`, `|up · fwd| <= 0.05`), and aligned within `>= 0.965` of a 90° cardinal axis. Block positions preserve exact relative integer offsets (`P_i = P_root + R_90(L_i - L_root)`) with directional blockstates rotated to match.
  - **Ejection-Point Velocity:** Every block's world-space speed `v_point = v_lin + omega × r` (using its offset `r` from the vessel's center of mass) must be `<= 0.75 m/s`.
  - **Legal World Targets:** Every target cell must be unique, within build height, in a loaded chunk, replaceable (`canBeReplaced()`), clear of `LivingEntity` hitboxes, and outside the vessel's own voxel grid.
  - **Two-Pass Commit & Vanilla Consequences:** Placed blocks are committed together (`UPDATE_CLIENTS | UPDATE_KNOWN_SHAPE`) before running neighbor updates (`updateNeighborsAt`) and invalidating vessel-world collision chunks, so attachments stay intact and vanilla behaviors—such as **Sand**, **Gravel**, **Anvils**, and **Concrete Powder** falling—trigger naturally.
  - **Drop-Only Exceptions (`isTransferDropOnly`):** `Sponge`, `Wet Sponge`, `Door`s, `Bed`s, and block-entity/stateful blocks never solidify into world blocks and instead fall back to `ItemEntity` drops for the detached island.
  - **Ownership Boundary:** Piston World Transfer only moves blocks from **Vessel → World**; adjacent world blocks are never auto-merged back into a vessel (**World → Vessel** always requires explicit `Physics Helm` assembly).

### How Actuators Respond to Signal Strength (`pwr = 0..15`)
- **Propellers (`Grindstone`, `Lightning Rod`, `Aero-Lightning Rod`):**
  - Thrust scales **linearly** with signal strength: `pwr / 15.0` (if `pwr > 0`, otherwise `1.0` when directly powered without a specific level).
  - Base thrust: `45.0 * alpha * scale` (water props) and `48.0 * (1 - alpha) * scale` (air props).
- **Lift Balloons (`mc-phy:lift_balloon`):**
  - Upward lift per balloon: `(0.20 + 0.14 * pwr) * 9.81 * air_frac * alt_scale * air_density_ratio` (where `pwr` is `0..15` and `air_density_ratio = clamp(pressure_hpa / 1013.25, 0.85, 1.05)`).
  - **Unpowered (`0`):** Near-neutral (`0.20 * 9.81` lift vs. `0.15` mass), so an unpowered airship gently settles under the weight of its gondola/hull.
  - **Furnace-heated (`10`):** Strong cruise lift (`1.60 * 9.81` per balloon).
  - **Full redstone (`15`):** Maximum climb (`2.30 * 9.81` per balloon).
  - Heated balloons (`pwr >= 8`) emit cozy smoke particles.
- **Rudders (`Fence Gate`):**
  - Checks adjacent redstone power on Port (`-X`, `-Z`, or `+Y`) vs. Starboard (`+X` or `+Z`).
  - Port signal only → Port rudder; Starboard signal only → Starboard rudder; both or neither → returns to Center (if previously redstone-driven).
- **Ship's Anchor (`mc-phy:anchor_block`):**
  - Direct redstone into an `Anchor Block` toggles that individual anchor; redstone into the `Physics Helm` toggles all anchors on the vessel together.
- **Trim Ballast (`mc-phy:trim_ballast`):**
  - **Manual vs. Redstone priority:** While powered (`pwr = 1..15`), redstone overrides manual clicks: signal strength maps to `0..8` (`round((pwr - 1) * 8 / 14)`, so `1` is lightest `0`, `8` is neutral `4`, `15` is heaviest `8`) and sets the redstone-driven latch. Removing redstone power resets a redstone-driven block back to neutral `4`. When unpowered (`pwr == 0`) with no active redstone latch, manual right-clicks cycle `0..8` (`-4` light to `+4` heavy) and persist across ticks.

---

## 4. Physics & Craft Behavior

### Buoyancy, Hull Pockets & Flooding (Watercraft)
1. **Exposed Surface Displacement:** Each exposed solid voxel computes submerged fraction `alpha = clamp(h_water - (p_world.y - 0.5), 0, 1)` against the local shallow-water wave field and receives upward Archimedes buoyancy (`alpha * 1.0 * 9.81`) plus anisotropic drag (`CD_FORWARD = 0.25`, `CD_LATERAL = 2.0` or `3.2` for Ballast, `CD_VERTICAL = 2.2`).
2. **Dry Interior Pockets & Compartments (`HullGrid`):** A 3D flood-fill classifies enclosed air pockets inside the hull into deterministically ordered **compartments** (tracking bounds, centroid, capacity, and span), including an upward ceiling-capped pocket pass (so breaking an upper plank never collapses cabin volume) and a diving-bell pass (`has_bottom_opening`) so sealed cabins with an open bottom hatch trap air while upright. Non-sealant fixtures (ladders, torches, redstone, etc.) are excluded consistently in both Rust and Java (`FLAG_NON_SEALANT`). Doors and trapdoors are tagged with `FLAG_PORTAL` and act as room boundaries whether open or closed, so opening a door never merges compartments—it opens a hydraulic **portal** between them.
3. **Breaches, Progressive Flooding, Slosh & Bailing (`LocalFluid`):**
   - **Independent Breach Exchange:** Breaches are filtered to openings touching open water beyond the hull floor (eliminating false positives on interior shelves/furniture). Submerged breaches flood independently with waterline equilibrium and small wave-lip forgiveness (`inflow ∝ sqrt(head)`), while breaches lifted above sea level drain simultaneously. Hull rebuilds conservatively remap both `flood_vol` and `ballast_vol` by fractional cell overlap (displacing volume when blocks are placed inside a flooded room).
   - **Ballast Rupture & Diving Bells:** Damaged tanks with an active exterior breach drain `ballast_vol` alongside flood exchange rather than staying locked. Bottom-open diving bells vent air gently only when capsized past `~68°` (`up.y < 0.37` via a smoothstep curve at up to `14%/s` inverted).
   - **Progressive Portal Flooding:** Open doors/trapdoors (`FLAG_PORTAL`, merged for stacked 2-high doors) transfer water progressively using submerged sill height, hydraulic head, and a two-pass net-`ΔV_i` limiter that keeps every compartment strictly within `[0, capacity]` with exact equal-and-opposite transfers. Closing a door mid-flood immediately isolates the rooms and preserves water levels.
   - **2-DOF Slosh & Free-Surface Torque:** Each partially filled compartment runs a damped 2-DOF slosh oscillator driven by effective gravity at its centroid, using deterministic 16-iteration bisection to guarantee exact volume conservation across saturated cells. Both static free-surface tilt torque and dynamic slosh reaction torque act on the rigid body (reducing roll stability for wide partially filled hulls).
   - **Sinking & Wreck State:** Trapped interior water adds downward weight (`-fill_frac * 9.81` per cell), causing the ship to list, settle deeper, and eventually sink (`is_wreck = true` once fully submerged and ≥95% flooded).
   - **Buckets:** Right-click a flooded vessel (including looking down through a hatch) with an empty **Bucket** to bail 1 unit of interior water (fills the bucket), or use a **Water Bucket** to pour water into a sealed 1×1 basin (`isSealedBasinCell`), waterlog a block, or flood an open hull pocket.

### Hull Form Drag, Keel Tracking & Hydrofoiling
- **Voxel Form Drag & Bow Taper:** Exposed forward/aft/side submerged voxel faces and step-neighbor bluntness are computed during assembly/editing. Flat bluff bows plow with higher pressure drag and bow waves, while stepped V-hulls or wedge bows slice cleanly.
- **Keel Aspect Ratio ($L/B$):** Long, narrow hulls track straight in crosswinds and carve smooth turns, whereas boxy hulls skid sideways in gusts.
- **Hydroplaning & Hydrofoiling:** Fast-moving planing hulls (`Pontoon`, `Slab`, `Stair`, `Trapdoor` undersides) and submerged foil configurations generate forward-gated (`v_fwd.max(0)`) dynamic lift that reduces wetted draft and form drag at speed, raising transom-mounted props out of the water unless mounted on lower struts or paired with air props.

### Anchors, Mooring Lines, Tow Lines & Body Collisions
- **Multi-Point Anchoring:** Each `Ship's Anchor` tracks its own sea-floor/ground drop point and depth-scaled chain scope (`4.0..22.0` blocks over water, `5.0` blocks over dry/elevated ground), allowing realistic windward equilibrium drift on a single anchor or tension-leg roll/pitch damping when 2+ opposing anchors are deployed. Anchors require solid ground or water within **22 blocks** below the anchor block (clicking higher up shows `"Anchor out of reach (max 22 blocks above ground/water)"`).
- **Dock Mooring & Ship-to-Ship Towing:** Use a **Lead** to tie any vessel block to a dock fence/wall/chain post (in either order: vessel-first or post-first) or to another vessel (tow line), rendered in world space (`MAX_LINE_RANGE = 36` blocks). When initially tied, the default rest length is `max(1.5, dist + 0.35)` and is stored as `slack_rest_len`.
- **Winch Controls (`Winch Switch` & Analog Redstone):** Place a **`Winch Switch`** (`mc-phy:winch_switch`) adjacent to a dock mooring post or on a vessel deck (matches attached lines within `±2` horizontal and `±1` vertical blocks in vessel-local space). Right-click cycles through three modes:
  - **`SLACK`:** Stops reeling (`rate = 0`) and restores the line's original `slack_rest_len` (captured once when tied, never overwritten by repeated toggles).
  - **`LOCK` (`LOCKED`):** Stops reeling (`rate = 0`) and holds the current line length.
  - **`REEL` (`REELING`):** Reels in continuously at `0.95 m/s`, integrated with the physics substep timestep (`sub_dt`). When redstone power (`1..15`) is applied to the switch or post, reel speed scales analogically (`0.95 × power / 15.0 m/s`). Vanilla levers on posts or decks can also drive analog redstone reeling.
  - **Lit-Furnace Overdrive:** An adjacent lit `Furnace`, `Blast Furnace`, or `Smoker` (next to the switch or post) applies a `2.2×` force multiplier (`WINCH_OVERDRIVE_FORCE_MULT = 2.2`) for heavy pulling and lifting.
  - **Static Dock vs. Vessel-to-Vessel Physics:** Static dock lines enforce a dynamic anti-flip floor (`max(1.5, dist + 0.35)`) so a high pier post does not artificially roll a ship over. Vessel-to-vessel lines can reel down to `1.0 m` with full reduced-mass pulling and torque, enabling airship/carrier crane lifts—balanced multi-line rigs lift evenly while uneven tension induces real heel and swing.
  - **Break Safety:** Destroying a `Winch Switch` or lever immediately sets affected lines to `LOCK` (`rate = 0`) so ropes never remain stuck reeling.
- **Player Lifelines (Personal Safety Tether):** `Shift + Right-click` any fence/wall/chain post (on land or on a vessel) or a **`Physics Helm`** with a **`Lead`** to clip a personal safety lifeline onto yourself (or re-anchor an existing one). Standing `Right-click` keeps normal Lead/mooring behavior.
  - **Physics & Wrap Solver:** Server-authoritative tension-only damped spring (`k = 0.08`, `c = 0.35`, default slack `6.5` blocks) attached at waist height (`y + 0.9`). Includes a single-level ship-local wrap/hang solver so lines draped over deck edges, railings, or crossbeams pull **up and over** the rim instead of pinning you under the hull, plus tangential carry velocity so moving vessels tow dangling players smoothly.
  - **Fall Protection, Reeling & Payout:** While taut, `fallDistance` is reset to `0`. While airborne or in water (or on a deck/ground below an anchor more than `1.4` blocks overhead), **hold `Jump`** to reel in (`3.0` blocks/s, with `2.5×` faster slack take-up and a `0.16` pull floor against water drag) down to `1.5` blocks min slack, or **hold `Sneak`/`Shift`** to pay line out at `3.0` blocks/s up to **`20.0` blocks** (safely inside the `24.0` snap limit) for controlled descents/rappelling. Returning aboard the attached vessel (or standing safely near the world post without holding `Jump`) resets slack to `6.5` blocks.
  - **Snap & Unclip:** Lines snap and detach automatically beyond **`24.0` blocks** (or when the vessel is dismantled). `Shift + Right-click` with an empty hand or `Shears` unclips your **own lifeline first** before untying any dock/tow moorings. While hanging taut (airborne or in water), an unclip click is ignored (`"Land first to unclip lifeline"` / `"Climb out first to unclip lifeline"` in water) so holding `Sneak` to rappel cannot accidentally cut your rope.
- **Vessel-to-Vessel Collisions & Forgiving Structural Damage:** `rapier3d` compound colliders include tuned restitution, friction, and continuous collision detection (CCD). Post-step solver normal impulses (`Δv = J_n / mass`) drive material-aware hull damage:
  - **Safe Docking Deadzone:** Impacts with `Δv <= 4.5 m/s` add **0** stress.
  - **Material Tiers & Sandbar Immunity:** `Soft` (sand/gravel/dirt/snow/leaves), `Timber` (planks/logs/pontoons), `Masonry` (stone/bricks/trim), and `Armor` (ballast/iron/obsidian/helm). `Soft` terrain never breaks `Timber`/`Masonry`/`Armor` hulls—sandbars maroon wooden keels cleanly with zero world-block destruction—while high-speed rock slams (`~7.5–8.0+ m/s`) crack up to **3** contacting hull blocks (`0.5s` cooldown, `0.05s` spawn grace, `Physics Helm` immune) into raw item drops and bleed residual velocity.
  - **Decaying Stress & Tugboat Bumpers:** Excess stress decays over time (`tau = 12s`). Mounting **Dried Kelp Blocks**, **Hay Bales**, **Slime Blocks**, or **Honey Blocks** (`FLAG_BUMPER`) absorbs **80%** of impact shock on both the bumper and the struck vessel voxel.

### Differential Thrust & Steering
- Propellers apply force at their voxel position relative to Center of Mass (`r_world`).
- To make port/starboard differential steering behave predictably when engines are mounted below or above CoM, horizontal yaw lever arms (`r_world.x`, `r_world.z`) apply at full `1.0×` strength while the vertical pitch lever arm (`r_world.y`) is attenuated to `0.25×`.
- Rudders provide speed-dependent turning torque (`v_fwd * |v_fwd|`) in both water and air, while differential thrust provides turning authority even at zero forward speed (hovering or docking).

### Flight, Altitude & Aerodynamics (Airships)
- **Atmospheric Density Lapse:** Balloon lift tapers smoothly with altitude above sea level: `alt_scale = clamp(exp(-(y - sea_level) / 140), 0.15, 1.0)`. Heavier builds naturally have a lower ceiling than lighter builds.
- **Anisotropic Air Drag & Heave Damping:** Airborne hulls and balloons experience linear + capped quadratic drag (`v * |v|`) with higher lateral and vertical damping than forward drag, reducing sideways drift in turns and preventing altitude bobbing.
- **Wind Coupling:** Airborne hulls (`20%` wind factor) and balloons (`35%` wind factor) drift gently with weather wind.
- **Passive Attitude Stability:** Ballooned craft receive quadratic angular damping plus gentle pitch/roll self-righting (`up_axis × Y`) so they stay level while trimmed.

---

## 5. Ocean, Weather & Atmosphere Tech

DAF replaces static flat ocean water with a coupled **multi-tier shallow-water simulation** (`regional_water.rs`) plus **per-vessel local wake grids** (`fluid.rs`) that interact with terrain, weather, players, and buckets.

### 3-Tier Nested Shallow-Water Ocean (`RegionalWaveGrid`)
All three LOD tiers share a matched deep-water wave speed (`DEEP_WAVE_SPEED = 7.5 m/s`) and deterministic `AmbientWave` field so swells pass across LOD seams without artificial reflections or phase jumps on chunk scroll:
- **Tier 0 (Macro):** `64 × 64` cells at `16 × 16` blocks/cell (`1024 × 1024` blocks / `64 × 64` chunks) for long-wavelength open-ocean swells.
- **Tier 1 (Coarse):** `64 × 64` cells at `4 × 4` blocks/cell (`256 × 256` blocks) bridging macro swells to regional coastlines and bathymetry.
- **Tier 2 (Fine):** `128 × 128` cells at `1 × 1` block/cell (`128 × 128` blocks) resolving individual shorelines, harbors, seawalls, and overland wash.

### Water Body Roles (`cell_role`)
Terrain and water blocks are classified into distinct behaviors:
- **`0` (Untouched / Vanilla):** Outside simulated basins; vanilla water behaves normally.
- **`1` (`shore_mask`):** Dry coastal slopes and low basins that can be temporarily flooded by storm surge/overtopping waves and drain back downslope when seas calm.
- **`2` (Enclosed Lake / Pond):** Isolated water bodies (including elevated mountain lakes) whose wave amplitude scales with fetch size rather than ocean swell.
- **`3` (Open Ocean):** Full multi-band swells, chop, shoaling friction over sandbars, and storm surge.
- **`4` (River):** Advects ripples along downstream river flow (`river_flow_x/z`) and dampens ocean swells at estuaries.

### Spatial Moving Weather & Storm Systems (`weather.rs`)
Weather runs as independent moving cells coupled to the regional ocean and vessel physics, rather than waiting on global vanilla rain:
- **Storm Cell Types:**
  - **`Cyclone` & `SuperCyclone`:** Rotating low-pressure vortices with tangential + inward winds, heavy rain/thunder, barometric pressure drops, and intensification over open ocean (`cell_role == 3`) while decaying faster over land.
  - **`SquallLine` & `ColdFront`:** Oriented linear fronts (`half_length` perpendicular to travel velocity) with sharp gust fronts and squall bursts.
  - **`Supercell`:** Intense rotating convective storm capable of producing heavy thunder and hail.
  - **`FairCumulus`:** Mild fair-weather convective puffs.
  - **`HighPressure` (`Doldrums`):** High-pressure calm/steering barrier with weak winds and glassy seas that deflects approaching storms.
- **Forerunner Swells & Gusts:** Macro (`64×64`) wave tiers receive directional storm swells ahead of approaching cells, while `sample_at` adds deterministic turbulence gusts (`±30%` speed, `±15°` direction jitter) and waterline-aware wind torque on exposed sails and upper structures.
- **Synoptic Regimes, Diurnal Cycle & Priority Cap *(Implemented)*:** `SynopticRegime` transitions modulate background breeze (`target_breeze`) and storm frequency (`storm_count_bias`), while `diurnal_thermal(day_time_norm)` peaks mid-afternoon (`~0.375`) and troughs pre-dawn (`~0.875`) to drive afternoon convection. Priority-based eviction (`eviction_priority`) at the 9-cell cap prevents chained storms or regime shifts from being starved.
- **Local Atmosphere, Precipitation, Audio & HUD *(Implemented)*:**
  - `WeatherSkyFogMixin` darkens sky/fog locally inside cells (scaled by synced `fogDensity`), shades horizon storm walls from afar, and blends warm arid dust haze smoothly across coastlines via a 5-tap `±12`-block `aridFactor` (`localTemp > 1.20`, `windSpeed > 7.5`).
  - `StormRainRenderer` renders rain, snow (`localTemp < 0.15`), hail (intense `Supercell` storms), and arid dust curtains on a single normalized `[0.0, 1.0]` precipitation scale (`getNormalizedRain` mapping `[0.04, 1.45]` → `[0.0, 1.0]`, calibrated so OG-MC density sits around `0.55–0.65`) with `±8`-block column biome blending, while `WeatherEffectRendererMixin` suppresses duplicate vanilla rain/snow columns (keeping `WeatherLevelMixin` driving sky/cloud/wetness shaders for Sodium/Iris/BSL without double-layering) and `WeatherAudioAndParticles` performs broadphase + local voxel segment impact (`FALLING_DROPS`) with ship-frame hull splats (`ACTIVE_SPLATS`).
  - `WeatherSoundMuffleMixin` muffles all `SoundSource.WEATHER` audio (both vanilla `tickRain` and DAF storm audio) when below deck (`0.24×` volume / `0.72×` pitch + `WEATHER_RAIN_ABOVE` when sealed, `0.52×` / `0.88×` when a trapdoor/door is open).
  - `WeatherHudOverlay` displays wind direction/knots with vertical storm draft arrows (updraft/downdraft), barometer (`hPa`) with trend arrow (pulsing red on rapid drops) and storm-watch tags (`[Eye]`, `[Dust]`, `[Squall]`, `[Cyclone]`, `[Front]`, `[Supercell]`, `[SuperCyc]`), plus vessel speed, altitude, flood percentage, and anchor status (`| Anchored`) while aboard a vessel or holding a **Compass**.
- **Physical Wind Telltales:**
  - **Banners (`BannerBlock` / `WallBannerBlock`):** Swing downwind from their top pivot (`0°` calm up to `~78°` gale) with speed-scaled flutter.
  - **Hanging Lanterns, Chains & Bells:** Swing downwind as plumb-bobs (`atan(wind / g)`, capped at `48°`) with pendulum oscillation.
  - **Campfire Smoke (`CampfireWindMixin` + deck campfires):** `CAMPFIRE_COSY_SMOKE` bends downwind in strong gales and rises straight up in dead calm.
- **Commands (`/daf weather`, alias `/mcphy weather`):**
  - `/daf weather status` / `clear` / `reset` (`clear` and `reset` also clear vanilla `WeatherData`)
  - `/daf weather wind <angleDeg> <breeze>`
  - `/daf weather spawn <high_pressure|doldrums|squall|cyclone|fair_cumulus|cold_front|supercell|super_cyclone> [distance] [intensity] [radius] [halfLength] [speed]`
  - `/daf weather place <high_pressure|doldrums|squall|cyclone|fair_cumulus|cold_front|supercell|super_cyclone> <x> <z> [intensity] [radius] [halfLength] [vx] [vz]`
  - `/daf weather edit <id> <pos <x> <z> | vel <vx> <vz> | radius <r> | length <halfLength> | intensity <val>>`
  - `/daf weather remove <id>`

### Wave Shadowing, Stokes Peaking, Surf & Overtopping
- Solid terrain and seawalls block wave flux: harbors behind breakwaters stay calm while storm surges can overtop low shoals and pool inland.
- **Stokes Wave Shaping & Smooth LOD Transitions (`RegionalWaveRenderer`):** Applies `C1`-smooth Stokes crest sharpening and trough broadening across all 3 LOD tiers, extends curvature-gated storm whitecaps into `Mid` (`4×4`) and `Macro` (`16×16`), feathers `Fine → Mid` over `24` blocks with per-frame temporal smoothing (`renderSmoothY`, `renderSmoothCurv`), and interpolates biome water colors bilinearly (`sampleBilerpColor`).
- **Targeted Foam & Velocity-Inherited Bow Spray:** Leaves ~2-second persistent swash foam on receding beaches (`swashFoam`), whitewater along `LocalFluid` bow waves/wakes (`cornerWakeFoam`), and `55%` hull-velocity-inherited bow spray (`tickSurfParticles`) gated against dry bilges (`isPointInDryHullList`).

### Per-Vessel Local Wake & Bow Waves (`LocalFluid`)
- Each vessel maintains its own 2D shallow-water grid (`HF_PAD = 8` blocks around its bounds) coupled to the regional wave field.
- Submerged hull blocks moving through water inject **bow waves** ahead of the hull, **wake troughs** behind it, and **heave ripples** when pitching or dropping into waves.

### Entity, Rendering & Bucket Coupling
- **Dynamic Swimming & Dry Hulls (`EntityWaterMixin`):** Players and entities sample the dynamic wave height (`WaveHeightBridge`) for swimming and buoyancy, while dry interior hull pockets (`DeckCollisionHandler.isInsideDryHull`) suppress vanilla water interaction and splash effects so passengers stay dry below deck even below the waterline.
- **Wave Rendering (`RegionalWaveRenderer` / `FluidRendererMixin` / `CameraMixin`):** Renders the animated 3D wave mesh with slope shading and aligns underwater camera fog/submersion to the wave surface.
- **Sea-Connected Canals & Sealed Islands:** Sky-exposed channels dug below sea level (`bed <= seaLevel - 0.5`) that connect to `role == 3` ocean (including across vanilla flowing-water mouths `fineTag <= 1`) fill with `Blocks.WATER` source blocks (`48` columns/pass), while sealed island pits (`is_coastal_apron`) snap dry when dug so disconnected interiors never flood.
- **Basin Bucket Interactions (`BasinInteractionHandler`):**
  - **Empty Bucket (normal Right-click)** on a transient Rust-owned storm pool (`waveY > blockY + 0.15`, no vanilla water block): scoops 1 unit of water out of the simulation and fills the bucket.
  - **Water Bucket (normal Right-click)** aimed at open water/waves (no solid block in reach): dumps overboard cleanly; on blocks, normal vanilla water placement and `Sponge` absorption trigger an immediate chunk rescan so basin volumes stay aligned.
  - **Shift + Right-click with `Water Bucket` or `Bucket`** on regional water/basins: directly adds (`+1.0 m³`) or removes (`-1.0 m³`) conserved Rust basin volume (`sim_modify_regional_water`).

---

## 6. Interactive Vessel Controls Quick Reference

| Action | Target | Result |
| :--- | :--- | :--- |
| **Right-click** | `Physics Helm` (world) | Assemble structure into a Physics Vessel |
| **Shift + Right-click** (Axe/Pickaxe, twice in 3s) | `Physics Helm` (vessel) | Dismantle vessel into a barrel platform |
| **Right-click** (holding block) | Vessel block face | Attach block to vessel (walls/ceilings supported for Redstone Dust) |
| **Left-click** | Vessel block | Remove block from vessel |
| **Right-click** (non-block item / empty) | `Lever` | Toggle thruster/lift circuit ON/OFF |
| **Right-click** | `Button` | Fire 1-second (20-tick) redstone pulse |
| **Right-click** | `Lectern` | Cycle telegraph/dial power (`0..15`) |
| **Right-click** | `Furnace` / `Blast Furnace` / `Smoker` / `Brewing Stand` | Open smelting/brewing GUI |
| **Right-click** | `Chest` / `Barrel` / `Shulker Box` / `Ender Chest` | Open persistent ship storage or Ender Chest |
| **Right-click** | `Hopper` / `Dispenser` / `Dropper` | Open logistics container GUI (8-tick Hopper transfer; redstone-triggered dispense) |
| **Right-click** | `Crafting Table` / `Anvil` / `Stonecutter` / `Loom` / `Cartography` / `Enchanting` / `Grindstone` / `Smithing` | Open workstation GUI (`Grindstone` also acts as a water propeller when redstone-powered) |
| **Right-click** | `Bed` / `Sign` / `Jukebox` / `Campfire` / `Note Block` / `Bell` | Sleep & set vessel respawn / edit sign / play disc / cook / ring |
| **Right-click** | `Composter` / `Cake` / `Candle` / `TNT` | Compost (`DataComponents.COMPOSTABLE`), eat slices, light/extinguish, or ignite |
| **Right-click** | `Fence Gate` | Cycle rudder (`Center / Port / Starboard`) |
| **Right-click** | `Winch Switch` | Cycle mooring/tow winch mode (`SLACK` / `LOCK` / `REEL`) for adjacent dock post or nearby vessel lines (`±2` horiz, `±1` vert) |
| **Right-click** | `Ship's Anchor` | Drop / weigh that individual anchor (visual seabed chain reflects scope & opposition slack) |
| **Right-click** (with `Hoe`) | `Dirt` / `Grass` / `Dirt Path` | Till into `Farmland` (or `Coarse Dirt` → `Dirt`) for shipboard farming |
| **Right-click** (with `Lead`) | Vessel ↔ Fence / Vessel | Attach dock mooring line (vessel-first or post-first) or ship-to-ship tow line |
| **Shift + Right-click** (with `Lead`) | Any fence/wall/chain post (land or vessel) / `Physics Helm` | Clip or re-anchor a personal **Lifeline** (`6.5` slack, `1.5..20.0` range, `24.0` snap; `Jump` reels in, `Sneak` pays out at `3.0` blocks/s) |
| **Shift + Right-click** (empty hand / `Shears`) | Vessel | Unclip your personal lifeline first, or untie mooring / tow lines on the vessel (returns Leads) |
| **Right-click** | `Trim Ballast` | Cycle trim weight (`0..8`, `4` = Neutral) |
| **Right-click** (with `Bucket` / `Sponge`) | Flooded vessel / 1×1 basin | Bail 1 bucket of interior water, scoop a 1×1 basin water block, or absorb with Sponge |
| **Right-click** (with `Water Bucket`) | Vessel / Basin / Open water | Fill sealed 1×1 basin, waterlog block, pour into interior, or dump overboard onto open ocean/waves |

---

## 7. Deck Collision, Worldgen & Persistence

### Ship-Local Deck Collision & Passenger Anchoring (`DeckCollisionHandler`)
- **Swept-AABB Ship Reference Frame & Coulomb Friction:** Resolves player movement in the vessel's local grid (`Y → X → Z` sweeps + `0.60m` step-up, `1.48f` crouch / `1.78f` stand heights) with Coulomb static/kinetic deck friction ($\mu_s = 0.72$, $\mu_k = 0.55$) so `2×1` corridors, `1×1` gaps, stairs, slabs, and open trapdoor hatches behave identically to world blocks without ice-like drift during normal wave rocking.
- **Boarding, Yaw Carry, Raycasts & Vanilla Behaviors:** Uses a `1.25`-block hull margin for smooth boarding/disembarking, inherits horizontal jump-off momentum, applies ship-yaw rotation to facing, enforces `Shift` sneak-edge protection, stabilizes `onGround()` across minor wave troughs for normal mining speed, supports hull ladders (`LivingEntityClimbMixin`), skips non-interactive pass-through fixtures in `raycastLocalVoxel` so hatches/trapdoors open cleanly from ladders, and carries `LivingEntity` / `ItemEntity` deck passengers.
- **Dry Hull Clipping, Compartment Visuals & Fog (`HullPocketHelper`, `RegionalWaveRenderer`, `PhysicsVesselRenderer`, `CameraMixin`):** Excludes non-sealant interior fixtures from exterior hull walls, dices straddling `0.25m` water cells into triangles for clean hull-edge clipping, clears intersecting seaweed, syncs compact per-compartment `CompartmentVisual` & `PortalSpill` snapshots (empty when dry) with client-side snapshot interpolation, renders volumetric 3D breach inflow streams emerging from an exterior waterline face, and checks underwater camera fog per compartment so cabins stay bright until eyes drop below the compartment's water plane.
- **Reconnect / Save Persistence:** Anchored passenger positions (`mc-phy-player-anchors.properties`), vessel bed respawns (`mc-phy-respawns.properties`), and mooring tethers (`mc-phy-tethers.properties`) are saved to disk. On join/respawn, players are held with `NoGravity` and synced to the vessel's exact local deck frame before ticks run so they never fall through while the ship loads.
- **EntityCulling, Targeting & Maps:** `PhysicsVesselRenderer` disables occlusion culling (`affectedByCulling -> false`), suppresses unintended entity `outlineColor` glow, draws a vanilla-style selection wireframe on the aimed ship voxel, and passes non-vessel item uses (`InteractionResult.PASS`) through cleanly. `MapRendererMixin` renders live `PhysicsVesselEntity` hulls onto held and item-frame maps (with `MapCenterSyncPayload` / `MapCenterRequestPayload` synchronization).

### Maritime Continents World Preset (`mc-phy:maritime`)
- Adds the **Maritime Continents** world generation preset (`generator.mc-phy.maritime`) to the standard world-type selector, tuned for large oceans, archipelagos, and coastal navigation.

### Dedicated Server Setup, Config & Performance
- **Launch Command:** Run dedicated servers on Java 25 with native access enabled for FFM:
  ```bash
  MCPHY_THREADS=8 java -Xms2G -Xmx4G --enable-native-access=ALL-UNNAMED -jar fabric-server.jar nogui
  ```
- **Rust Worker Pool (`MCPHY_THREADS`):** Controls the single shared Rayon worker pool used for multi-vessel fluid physics and multi-cluster water simulation. When unset, defaults scale conservatively by `available_parallelism()`: `1–2 CPUs → 1`, `3–4 → 2`, `5–8 → CPUs - 2`, `9+ → 8`.
- **Server Config (`config/mc-phy-server.properties`):** Auto-created on first server startup (`McPhyServerConfig`). Tunes server-side weather simulation without changing client render LOD:

  | Property | Default | Range | Description |
  | :--- | :---: | :---: | :--- |
  | `weather.max_cells` | `12` | `2..48` | Maximum simultaneous weather cells |
  | `weather.spawn_cooldown_scale` | `0.85` | `0.1..4.0` | Scales spawn interval between weather systems |
  | `weather.cyclone_cooldown_sec` | `180.0` | `15.0..1200.0` | Minimum cooldown between cyclone spawns |
  | `weather.storminess_bias` | `0.10` | `-0.5..0.8` | Biases synoptic storminess regimes |
  | `weather.intensity_scale` | `1.0` | `0.25..2.5` | Scales storm system intensity |
  | `weather.wind_scale` | `1.0` | `0.25..2.5` | Scales simulated wind speeds |

- **Far-Field Geography (Zero Chunk Gen):** On the server, weather samples a `32×32` ocean/land mask (`128 m` spacing, `4,096×4,096` blocks) directly from `biomeSource.createUncachedResolver(randomState)` so cyclones and storms react naturally to oceans and continents without generating chunks.
- **Native Library & Linux `glibc`:** Prebuilt natives are bundled under `natives/<os>-<arch>/`. If a Linux server uses an older `glibc` than the build host, rebuild `libmc_phy_core.so` inside the target environment (`cargo build --release --lib` in `rust/`) and replace `natives/linux-x86_64/libmc_phy_core.so` in the mod JAR.
- **Profiling & Benchmarks:** `/daf perf on|off|status` (alias `/mcphy perf ...`) logs 200-tick rolling wall & CPU timings (`P50`/`P95`/`P99`/`Max`), Rust sub-stages (`wx`/`rw`/`fl`/`te`/`rp`/`cd`), and Java vessel-tick subsystem breakdowns (`furn`/`brew`/`camp`/`logi`/`crop`/`btn`/`plt`/`day`/`prt`/`sea`). Single-cluster `128×128` fine water uses a separable `sin_cos` wave table and deep-ocean fast path serially, while multiple distant clusters parallelize across `worker_pool()`.

### Native Physics Bridge & Persistence (`PhysicsWorldManager`)
- Runs the Rust `rapier3d` + shallow-water + weather simulation natively via Java's Foreign Function & Memory (FFM) API (`PhysicsNative`), with startup ABI version and `BodyTransformOut` size guards (`sim_abi_version()`, `sim_transform_out_size()`).
- **Mass, Inertia & Colliders:** Total mass is the sum of all solid voxel densities (no hard upper mass clamp beyond the `4,096`-block / `±24`-radius assembly limits); diagonal inertia per axis is floored at `0.1` (`inertia_diag.max(0.1)`) in `validator.rs`. Solid voxels are 3D greedy-meshed into merged compound collider cuboids while preserving individual logical voxels for contact damage and interaction.
- **Save/Load Rehydration:** Assembled vessels (voxel palette, rotation, velocities, container/furnace/brewing/campfire/jukebox/sign states, anchors), active weather cells (`WeatherSystem`), and conserved basin deltas (`data/mc-phy-basins.properties`) serialize to disk/NBT and rehydrate automatically on load. `/daf outline on|off|status` toggles the optional moving-block debug outline.
