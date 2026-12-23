# Displaced Atmosphere and Fluids (DAF)

Build ships, airships, and floating bases from ordinary Minecraft blocks. Sail using redstone-powered propulsion, ride simulated waves, survive storms, manage flooding, and explore a world where water and atmosphere behave dynamically.

Under the hood, **Displaced Atmosphere and Fluids (DAF)** (`mc-phy`) is a Fabric mod for Minecraft `26.3` powered by a native Rust physics core (`rapier3d`, multi-tier shallow-water waves, and spatial weather cells) bridged via Java's Foreign Function & Memory (FFM) API.

For full technical details, formulas, and block tables, see [WIKI.md](WIKI.md).

## Key Features

- **Voxel Vessels (`Physics Helm`):** Turn any connected build up to `4,096` blocks (`±24` radius) into a working ship, submarine, or airship. Place or break blocks live while moving, or pack the whole vessel into a barrel platform (`Shift + Right-click` the helm twice with an Axe or Pickaxe).
- **Dynamic Oceans & Canals:** Multi-tier shallow-water waves with realistic bow wakes, shore surf, storm swells, whitecaps, dry-hull water masking (including bottom-open diving bells), and sea-connected canal filling.
- **Moving Weather & Storms:** Multi-day weather patterns and daily heating/cooling cycles spawn moving cyclones, squalls, cold fronts, supercells, and calm doldrums. Experience local storm skies, snow, hail, desert dust storms, smooth coastline transitions, roof-sheltered rain, muffled cabin audio, wind-bent campfire smoke, swaying lanterns/banners, and a compass weather HUD. Sleeping through the night advances the weather.
- **Buoyancy, Compartment Flooding & Collision Damage:** Real Archimedes buoyancy with isolated 3D compartments, diving-bell air pockets, progressive doorway/trapdoor flooding (`FLAG_PORTAL`), volume-conservative 2-DOF sloshing, independent breach inflow/outflow, and volumetric breach waterfall rendering with an exterior waterline face. Forgiving, material-aware collision damage lets wood hulls maroon safely on sandbars while high-speed rock or ship strikes crack blocks, drop items, and flood breached compartments—unless cushioned by **Dried Kelp**, **Hay Bale**, **Slime**, or **Honey** tugboat bumpers.
- **Vanilla Blocks & Farm Barges Aboard:** Use Double Chests, Barrels, Shulker Boxes, Ender Chests, Furnaces, Blast Furnaces, Smokers, Brewing Stands, Beds (including vessel respawn), Workstations, Signs, Jukeboxes, Campfires, Note Blocks, Cauldrons, Bells, Composters, Cake, Candles, TNT, and shipboard **Farmland/Crops** (hydrated by 1×1 sealed basins or open moon pools)—with recipe book unlocks and advancements. (**Experimental:** Hoppers, Dispensers, Droppers, and vessel Pistons are actively evolving.)
- **Redstone, Propulsion & Controls:** Wire up internal vessel circuits (even on walls and ceilings) using Repeaters, Comparators, Observers, Daylight Detectors, Pressure Plates, Lamps, Doors, and Trapdoors to drive water props, air props, rudders, lift balloons, and trim ballast.
- **Anchors, Mooring, Winches & Lifelines:** Drop individual `Ship's Anchors` (within `22` blocks of ground/water) with visible seabed chains that show slack and tension as you drift or moor with multiple anchors. Tie off to docks and other ships with a `Lead` (click either the dock post or the vessel first) and control line tension with a **`Winch Switch`** (`SLACK` / `LOCK` / `REEL`), analog redstone speed scaling, and optional lit-furnace overdrive (`2.2×` pulling force). Players can also clip a **personal Lifeline** onto any fence/wall/chain post (on land or on a vessel) or `Physics Helm` (`Shift + Right-click` with a `Lead`)—hold `Jump` while dangling to reel in, or `Sneak` to pay line out.
- **In-World Guidebooks:** Find **The Mariner's Handbook** (shipwrecks, buried treasure, Fisherman/Cartographer trades) and **The Skywright's Field Manual** (pillager outposts, cartographer/dungeon chests, Cartographer/Librarian trades).
- **Ship-Local Deck Physics & Maps:** Walk, jump, climb ladders, sleep, and fight smoothly on moving, rolling decks with ship-frame mobs, dropped items, live ship markers on maps, and safe reconnect/load-in anchoring.

## Mod Blocks (`Functional Blocks` Tab)

| Block | ID | Role |
| :--- | :--- | :--- |
| **Physics Helm** | `mc-phy:physics_helm` | Origin/controller block; Right-click to assemble, `Shift + Right-click` twice with Axe/Pickaxe to dismantle to barrels. |
| **Ballast Block** | `mc-phy:ballast_block` | Heavy keel weight (`4.0` density) for roll/pitch stability and lateral keel drag. |
| **Pontoon Block** | `mc-phy:pontoon_block` | Ultra-light (`0.15` density) hull/outrigger float and hydroplaning surface. |
| **Lift Balloon** | `mc-phy:lift_balloon` | Redstone-scaled airship lifting envelope. |
| **Trim Ballast** | `mc-phy:trim_ballast` | 9-level (`0..8`) variable weight/buoyancy trim block (manual or redstone). |
| **Aero-Lightning Rod** | `mc-phy:aero_rod` | Survival-craftable air propeller (`Lightning Rod + Feather + Redstone`). |
| **Ship's Anchor** | `mc-phy:anchor_block` | Independent sea-floor anchor tether with scope-based drift & multi-point tension. |
| **Winch Switch** | `mc-phy:winch_switch` | 3-state mooring/tow winch controller (`Lever + Lead + Redstone`; `SLACK` / `LOCK` / `REEL`) with analog redstone speed and lit-furnace overdrive. |

## Quick Start

1. **Build a hull or airframe:** Place a **Physics Helm** (`mc-phy:physics_helm`) on your connected structure (up to `4,096` blocks within `±24` blocks).
2. **Add propulsion & steering:**
   - **Watercraft:** Mount submerged `Grindstone` or `Lightning Rod` propellers and a `Fence Gate` rudder, wired to a `Lever`, `Button`, `Lectern`, or lit `Furnace` via Redstone Dust (wall/ceiling mounting supported on vessels).
   - **Airships:** Add `Lift Balloons` (`mc-phy:lift_balloon`) and `Aero-Lightning Rods` (`mc-phy:aero_rod`).
   - **Sailing & Mooring:** Add `Wool`/`Carpet`/`Banner` sails, `Ship's Anchors` (`mc-phy:anchor_block`), and tie off to dock fences or other ships with a `Lead` (`Shift + Right-click` with an empty hand or `Shears` to untie).
3. **Assemble & sail:** Right-click the `Physics Helm` to assemble. Hold a **Compass** (or stand aboard) to view the wind, barometer, and vessel HUD.
4. **Dismantle:** `Shift + Right-click` the `Physics Helm` twice within 3s using an Axe or Pickaxe to return it to a barrel platform.

## Client, Server & Platform Support

- **Single Universal JAR:** Works on both clients and dedicated servers (`environment: *`).
- **How Native Physics Loading Works:** The Rust physics, wave, and weather core (`PhysicsNative`) is only loaded on the server side (`PhysicsWorldManager` / `PhysicsHelmBlock`). If you connect to a remote server, your client never loads the native binary—it only renders synced state from the server. Singleplayer and LAN hosts run an integrated server locally, so they do use the bundled native library.
- **Bundled Native Libraries:** The release JAR includes prebuilt Rust natives under `natives/<os>-<arch>/` for Linux (`x86_64`, `aarch64`), Windows (`x86_64`), and macOS (`aarch64`, `x86_64`).
- **World Preset:** Includes the **Maritime Continents** (`mc-phy:maritime`) worldgen preset for large oceans and archipelagos.
- **Mod Compatibility:** Built-in client compatibility for **Sodium**, **Iris**, and **Better Combat** (vessel-aware melee targeting and occlusion).

### Dedicated Server Setup & Tuning

Launch with Java 25 and native-access enabled for FFM:

```bash
MCPHY_THREADS=8 java -Xms2G -Xmx4G --enable-native-access=ALL-UNNAMED -jar fabric-server.jar nogui
```

- **Thread Pool (`MCPHY_THREADS`):** Overrides the Rust worker pool size (used for multi-vessel fluid physics and multi-cluster water simulation). Default scales by available CPUs: `1–2 → 1`, `3–4 → 2`, `5–8 → CPUs - 2`, `9+ → 8`.
- **Server Config (`config/mc-phy-server.properties`):** Auto-generated on first boot. Tunes server-side weather richness without affecting client render LOD:
  - `weather.max_cells` (`12`, range `2..48`)
  - `weather.spawn_cooldown_scale` (`0.85`, range `0.1..4.0`)
  - `weather.cyclone_cooldown_sec` (`180.0`, range `15.0..1200.0`)
  - `weather.storminess_bias` (`0.10`, range `-0.5..0.8`)
  - `weather.intensity_scale` (`1.0`, range `0.25..2.5`)
  - `weather.wind_scale` (`1.0`, range `0.25..2.5`)
- **Linux `glibc` Note:** If a dedicated server has an older `glibc` than the machine that built the release JAR, rebuild `libmc_phy_core.so` on that OS (`cargo build --release --lib` in `rust/`) and replace `natives/linux-x86_64/libmc_phy_core.so` inside the JAR.
- **Tip (`server.properties`):** Set `pause-when-empty-seconds=0` when benchmarking an empty server. Use `/daf perf on|off|status` (or `/mcphy perf ...`) to inspect rolling P50/P95/P99/Max timings.

## Commands

Primary root is `/daf` (`/mcphy` is registered as an alias):

```text
/daf weather status
/daf weather clear
/daf weather reset
/daf weather wind <angleDeg> <breeze>
/daf weather spawn <high_pressure|doldrums|squall|cyclone|fair_cumulus|cold_front|supercell|super_cyclone> [distance] [intensity] [radius] [halfLength] [speed]
/daf weather place <high_pressure|doldrums|squall|cyclone|fair_cumulus|cold_front|supercell|super_cyclone> <x> <z> [intensity] [radius] [halfLength] [vx] [vz]
/daf weather edit <id> <pos <x> <z> | vel <vx> <vz> | radius <r> | length <halfLength> | intensity <val>>
/daf weather remove <id>
/daf perf <on|off|status>
/daf outline <on|off|status>
```

## Building & Testing

- **Requirements:** Java 25, Rust toolchain (`cargo`), Gradle.
- **Dev CLI:**
  ```bash
  ./dev build     # Build Rust cdylib + Fabric mod JAR
  ./dev test      # Run Rust + Java tests
  ./dev client    # Launch Fabric dev client
  ```
- **Manual commands:** `./gradlew build` and `cargo test --manifest-path rust/Cargo.toml`.
- **Target Versions (`gradle.properties`):** Minecraft `26.3`, Fabric Loader `0.20.1`, Fabric API `0.169.0+26.3`.
