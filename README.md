# MC-Phy

MC-Phy is a Fabric mod for Minecraft `26.3` powered by a native Rust physics core (`rapier3d` + multi-tier shallow-water wave simulation + spatial weather cells) bridged via Java's Foreign Function & Memory (FFM) API. Build navigable boats, submarines, hydrofoils, and airships out of regular blocks—complete with internal redstone circuits, flooding compartments, moving storm systems, and ship-local deck physics.

For full technical details, formulas, and block tables, see [WIKI.md](WIKI.md).

## Key Features

- **Voxel Vessels (`Physics Helm`):** Assemble up to `4,096` blocks (`±24` radius) into a rigid-body ship, submarine, or airship. Edit blocks live while sailing/flying, or dismantle cleanly into a barrel platform (`Shift + Right-click` the helm twice with an Axe or Pickaxe).
- **Coupled Multi-Tier Ocean & Wakes:** 3-tier nested shallow-water simulation (`1024×1024` Macro swells, `256×256` Coarse, `96×96` Fine shorelines) with `C1`-smooth Stokes wave peaking, curvature-gated storm whitecaps across all LOD tiers, persistent beach swash foam, bow/wake whitewater with velocity-inherited bow spray, bilinear biome color blending, and dry-hull interior masking.
- **Spatial Moving Weather & Storms:** Independent `Cyclone`, `SquallLine`, and `Doldrums` systems that drift, intensify over open ocean, decay over land, drive forerunner swells, and render local sky darkening, horizon storm walls, roof-clamped rain curtains, ship-frame hull rain splats, cabin/hatch-muffled weather audio, physical wind telltales (wind-sock banners, swinging lanterns/chains/bells, wind-bent campfire smoke), and a compass/vessel weather HUD.
- **Buoyancy, Flooding & Hull Hydrodynamics:** Exposed-surface Archimedes buoyancy, 3D interior dry compartments, breach flooding and bucket bailing, voxel bow bluntness & keel $L/B$ tracking, and forward-gated hydroplaning/hydrofoiling.
- **Propulsion, Redstone & Control:** Internal vessel redstone circuits (including wall- and ceiling-mounted redstone dust), `Grindstone` / `Lightning Rod` water props, `Aero-Lightning Rod` / `End Rod` air props with realistic slip ceilings, `Fence Gate` rudders, `Lift Balloons`, `Trim Ballast`, and `Wool` / `Carpet` / `Banner` sails.
- **Anchors, Mooring & Tow Lines:** Independent multi-point `Ship's Anchor` tethers (`Anchor Block` + master helm redstone control) and `Lead`-based dock mooring & ship-to-ship towing with `rapier3d` vessel-to-vessel collisions.
- **Ship-Local Deck Physics:** Swept-AABB walking (`2×1` corridors, `1×1` gaps, `0.60m` step-up), Coulomb deck friction ($\mu_s = 0.72$), hull ladders with non-blocking interaction raycasts, sneak-edge protection, ship-yaw camera carry, smooth `1.25`-block boarding/disembarking, and deck-riding mobs & dropped items.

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

## Quick Start

1. **Build a hull or airframe:** Place a **Physics Helm** (`mc-phy:physics_helm`) on your connected structure (up to `4,096` blocks within `±24` blocks).
2. **Add propulsion & steering:**
   - **Watercraft:** Mount submerged `Grindstone` or `Lightning Rod` propellers and a `Fence Gate` rudder, wired to a `Lever`, `Button`, `Lectern`, or lit `Furnace` via Redstone Dust (wall/ceiling mounting supported on vessels).
   - **Airships:** Add `Lift Balloons` (`mc-phy:lift_balloon`) and `Aero-Lightning Rods` (`mc-phy:aero_rod`) or `End Rods`.
   - **Sailing & Mooring:** Add `Wool`/`Carpet`/`Banner` sails, `Ship's Anchors` (`mc-phy:anchor_block`), and tie off to dock fences or other ships with a `Lead` (`Shift + Right-click` with an empty hand or `Shears` to untie).
3. **Assemble & sail:** Right-click the `Physics Helm` to assemble. Hold a **Compass** (or stand aboard) to view the wind, barometer, and vessel HUD.
4. **Dismantle:** `Shift + Right-click` the `Physics Helm` twice within 3s using an Axe or Pickaxe to return it to a barrel platform.

## Client, Server & Platform Support

- **Single Universal JAR:** Works on both singleplayer/multiplayer clients and dedicated servers (`environment: *`). Pure multiplayer clients do not require a local native binary when connecting to a remote server.
- **Native Libraries:** Bundles Rust FFM native libraries under `natives/<os>-<arch>/` for Linux (`x86_64`, `aarch64`), Windows (`x86_64`), and macOS (`aarch64`, `x86_64`).
- **World Preset:** Includes the **Maritime Continents** (`mc-phy:maritime`) worldgen preset for large oceans and archipelagos.

## Weather Commands

```text
/mcphy weather status
/mcphy weather clear
/mcphy weather wind <angleDeg> [breeze]
/mcphy weather spawn cyclone [radius] [intensity]
/mcphy weather spawn squall [radius] [intensity]
/mcphy weather spawn doldrums [radius] [intensity]
```

## Building & Testing

- **Requirements:** Java 25, Rust toolchain (`cargo`), Gradle.
- **Build mod (compiles Rust native library + Fabric jar):**
  ```bash
  ./gradlew build
  ```
- **Run Rust physics unit tests:**
  ```bash
  cargo test --manifest-path rust/Cargo.toml
  ```
- **Target Versions (`gradle.properties`):** Minecraft `26.3`, Fabric Loader `0.20.1`, Fabric API `0.169.0+26.3`.
