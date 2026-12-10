# MC-Phy Wiki & Technical Reference

MC-Phy simulates rigid-body vessels (boats, ships, submarines, and airships) in Minecraft using a native Rust physics core (`rapier3d` + shallow-water wave simulation + per-voxel fluid/aerodynamic forces) coupled to a Fabric mod.

---

## 1. Vessel Assembly, Live Editing & Dismantling

### Assembling a Craft
1. Build a contiguous structure of blocks.
2. Place a **Physics Helm** (`mc-phy:physics_helm`) on the craft.
3. **Right-click** the Physics Helm to scan and assemble the structure into a `PhysicsVesselEntity`.

### Assembly Rules & Limits
- **Connectivity:** 6-directional flood-fill from the Physics Helm. Non-solid/empty-collision blocks are ignored unless they are recognized mechanisms/sails (Banners, Wool Carpets, Levers, Buttons, Repeaters, Lecterns, Trapdoors, Fence Gates, Ladders, Redstone Wire, Redstone Blocks, Grindstones, Lightning Rods).
- **Size Limit:** Maximum **4,096 blocks** per vessel.
- **Bounds Limit:** Maximum radius of **24 blocks** (`±24`) on X, Y, and Z from the Physics Helm.
- **World Anchors:** Assembly aborts with flame particles if the flood-fill touches `minecraft:bedrock` or any block in `#mc-phy:world_anchor`.

### Live Editing & Dismantling to Barrels
While a vessel is active:
- **Place a block:** Right-click any vessel block while holding a `BlockItem` to attach a block directly to the moving vessel (including wall- and ceiling-mounted Redstone Dust). Mass, Center of Mass (CoM), hull form drag, colliders, and redstone circuits update immediately.
- **Break a block:** Left-click (punch) any non-helm block on the vessel to remove it.
- **Dismantle to Barrels:** **Shift + Right-click** the `Physics Helm` twice within 3 seconds while holding an **Axe** or **Pickaxe** to cleanly break down the vessel into a small floating platform with all blocks and furnace contents packed into barrels.

---

## 2. Mod Blocks & Functional Vanilla Blocks

### Mod Blocks
All 7 mod blocks are available in the **Functional Blocks** Creative tab:

| Block | ID | Density | Purpose & Behavior |
| :--- | :--- | :--- | :--- |
| **Physics Helm** | `mc-phy:physics_helm` | `0.6` | Origin/controller block used to assemble the craft. Dismantle via `Shift + Right-click` twice with an Axe/Pickaxe. Redstone into the helm toggles all anchors on the vessel at once. |
| **Ballast Block** | `mc-phy:ballast_block` | `4.0` | Heavy keel weight (`4×` water density). Lowers Center of Mass for roll/pitch stability and increases lateral keel drag (`CD_BALLAST_LATERAL = 3.2` vs `2.0`). |
| **Pontoon Block** | `mc-phy:pontoon_block` | `0.15` | Very light hull block (`0.15×` water density) for high-buoyancy floats, outriggers, and hydroplaning hulls. |
| **Lift Balloon** | `mc-phy:lift_balloon` | `0.15` | Airborne lifting envelope. Generates upward buoyancy in air scaled by redstone power (`0..15`). Conducts redstone signals **only to adjacent Lift Balloons**. |
| **Trim Ballast** | `mc-phy:trim_ballast` | `1.5` | Variable weight/buoyancy block with **9 levels (`0..8`, default `4` = Neutral)**. Shifts local downward/upward force by `(level - 4) * 2.0 * g` in both water and air. |
| **Aero-Lightning Rod** | `mc-phy:aero_rod` | `0.45` | Survival-craftable air propeller (`Lightning Rod + Feather + Redstone`). Pushes opposite to its `FACING` direction when powered and airborne, scaled by local barometric air density. |
| **Ship's Anchor** | `mc-phy:anchor_block` | `2.5` | Independent anchor winch (`Right-click` or direct redstone to drop/weigh). Pins horizontal drift to a depth-scaled chain scope while allowing wave pitch/heave; 2+ deployed anchors act as tension-leg tethers to damp storm roll/pitch. |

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

### Propulsion, Steering & Sail Blocks
| Block | Role | Orientation & Behavior |
| :--- | :--- | :--- |
| **Grindstone** | Water Propeller | Pushes along its `FACING` direction when powered. Cavitates above water (`alpha = 0`) and tapers thrust smoothly to a `18.0 m/s` pitch-speed ceiling. Emits bubble particles when submerged. |
| **Lightning Rod** | Water Propeller (Jet) | Pushes opposite to its `FACING` direction (exhaust out the tip) when powered. Cavitates above water and shares the `18.0 m/s` pitch-speed ceiling. |
| **Aero-Lightning Rod / End Rod** | Air Propeller | Pushes opposite to its `FACING` direction when powered and airborne (`1 - alpha`), scaled by local barometric air density (`baro / 1013.25`) up to a `22.0 m/s` pitch-speed ceiling. Works in all 6 directions. |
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
| **Furnace / Smoker / Blast Furnace** | `10` (when `LIT`) | Right-click to open the furnace GUI and load fuel (coal, planks, lava buckets, etc.). Burns fuel over time on the moving vessel. |
| **Lectern** | `0..15` (dial) | Right-click to cycle signal strength `0 → 15` as an engine-order telegraph or altitude dial. |

### Conductors & Isolation
- **Redstone Dust (`redstone_wire`):** Conducts to adjacent blocks and steps 1 block diagonally up/down, decaying by `1` per block of dust. Supports wall- and ceiling-mounted wiring on assembled vessels without inflating hull water-clipping bounds. Visually updates power level, attachment orientation, and connections.
- **Redstone Repeater:** Acts as a **one-way diode**. Accepts power only from its input (`FACING`) side and outputs power `15` only to its output (`FACING.getOpposite()`) side. Use repeaters to prevent port and starboard differential circuits from back-feeding into a shared bus.
- **Lift Balloon:** Conducts redstone power to adjacent `Lift Balloon` blocks without back-feeding into nearby propellers or rudders.

### How Actuators Respond to Signal Strength (`pwr = 0..15`)
- **Propellers (`Grindstone`, `Lightning Rod`, `End Rod`):**
  - Thrust scales **linearly** with signal strength: `pwr / 15.0` (if `pwr > 0`, otherwise `1.0` when directly powered without a specific level).
  - Base thrust: `45.0 * alpha * scale` (water props) and `48.0 * (1 - alpha) * scale` (air props).
- **Lift Balloons (`mc-phy:lift_balloon`):**
  - Upward lift per balloon: `(0.20 + 0.14 * lift_level) * 9.81 * air_frac * alt_scale`, where `lift_level` is directly the block's redstone power `pwr` (`0..15`).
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
  - **Manual vs. Redstone priority:** While powered (`pwr = 1..15`), redstone overrides manual clicks—mapping signal strength to `0..8` (`round((pwr - 1) * 8 / 14)`: `1 → 0` lightest, `8 → 4` neutral, `15 → 8` heaviest) and latching the redstone-driven bit. Removing redstone power resets a redstone-driven block back to neutral `4`. When unpowered (`pwr == 0`) with no active redstone latch, manual right-clicks cycle `0..8` (`-4` light to `+4` heavy) and persist across ticks.

---

## 4. Physics & Craft Behavior

### Buoyancy, Hull Pockets & Flooding (Watercraft)
1. **Exposed Surface Displacement:** Each exposed solid voxel computes submerged fraction `alpha = clamp(h_water - (p_world.y - 0.5), 0, 1)` against the local shallow-water wave field and receives upward Archimedes buoyancy (`alpha * 1.0 * 9.81`) plus anisotropic drag (`CD_FORWARD = 0.25`, `CD_LATERAL = 2.0` or `3.2` for Ballast, `CD_VERTICAL = 2.2`).
2. **Dry Interior Pockets:** A 3D flood-fill classifies enclosed air pockets inside the hull into compartments. Each dry compartment cell displaces water (`+alpha * 9.81`), keeping hollow hulls afloat.
3. **Breaches, Flooding & Bailing:**
   - If water rises above a compartment's rim or breach cells (`local_sea > breach_bottom`), water flows into that compartment (`inflow ∝ submerged_breaches * sqrt(head)`).
   - Trapped interior water adds downward weight (`-fill_frac * 9.81` per cell), causing the ship to list, settle deeper, and eventually sink (`is_wreck = true` once fully submerged and ≥95% flooded).
   - If breaches rise above outside water level, compartments drain automatically.
   - **Buckets:** Right-click a flooded vessel with an empty **Bucket** to bail 1 unit of water (fills the bucket), or use a **Water Bucket** to pour water in.

### Hull Form Drag, Keel Tracking & Hydrofoiling
- **Voxel Form Drag & Bow Taper:** Exposed forward/aft/side submerged voxel faces and step-neighbor bluntness are computed during assembly/editing. Flat bluff bows plow with higher pressure drag and bow waves, while stepped V-hulls or wedge bows slice cleanly.
- **Keel Aspect Ratio ($L/B$):** Long, narrow hulls track straight in crosswinds and carve smooth turns, whereas boxy hulls skid sideways in gusts.
- **Hydroplaning & Hydrofoiling:** Fast-moving planing hulls (`Pontoon`, `Slab`, `Stair`, `Trapdoor` undersides) and submerged foil configurations generate forward-gated (`v_fwd.max(0)`) dynamic lift that reduces wetted draft and form drag at speed, raising transom-mounted props out of the water unless mounted on lower struts or paired with air props.

### Anchors, Mooring Lines, Tow Lines & Body Collisions
- **Multi-Point Anchoring:** Each `Ship's Anchor` tracks its own sea-floor drop point and depth-scaled chain scope (`max_scope`), allowing realistic windward equilibrium drift on a single anchor or tension-leg roll/pitch damping when 2+ anchors are deployed.
- **Dock Mooring & Ship-to-Ship Towing:** Use a **Lead** to tie any vessel block to a dock fence post (elastic catenary mooring line) or to another vessel (tow line), rendered in world space.
- **Vessel-to-Vessel Collisions:** `rapier3d` compound colliders include tuned restitution, friction, and continuous collision detection (CCD) so vessels bump, rub along docks/hulls, and tow without tunneling or force explosions.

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

MC-Phy replaces static flat ocean water with a coupled **multi-tier shallow-water simulation** (`regional_water.rs`) plus **per-vessel local wake grids** (`fluid.rs`) that interact with terrain, weather, players, and buckets.

### 3-Tier Nested Shallow-Water Ocean (`RegionalWaveGrid`)
All three LOD tiers share a matched deep-water wave speed (`DEEP_WAVE_SPEED = 7.5 m/s`) and deterministic `AmbientWave` field so swells pass across LOD seams without artificial reflections or phase jumps on chunk scroll:
- **Tier 0 (Macro):** `64 × 64` cells at `16 × 16` blocks/cell (`1024 × 1024` blocks / `64 × 64` chunks) for long-wavelength open-ocean swells.
- **Tier 1 (Coarse):** `64 × 64` cells at `4 × 4` blocks/cell (`256 × 256` blocks) bridging macro swells to regional coastlines and bathymetry.
- **Tier 2 (Fine):** `96 × 96` cells at `1 × 1` block/cell (`96 × 96` blocks) resolving individual shorelines, harbors, seawalls, and overland wash.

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
  - **`Cyclone`:** Rotating low-pressure vortex with tangential + inward winds, heavy rain/thunder, barometric pressure drop, and intensifying over open ocean (`cell_role == 3`) while decaying faster over land.
  - **`SquallLine`:** Oriented linear front (`half_length` perpendicular to travel velocity) with sharp gust fronts and short, intense squall bursts.
  - **`Doldrums`:** High-pressure calm zone with weak winds and glassy seas.
- **Forerunner Swells & Gusts:** Macro (`64×64`) wave tiers receive directional storm swells ahead of approaching cells, while `sample_at` adds deterministic turbulence gusts (`±30%` speed, `±15°` direction jitter) and waterline-aware wind torque on exposed sails and upper structures.
- **Local Atmosphere, Audio & HUD:**
  - `WeatherSkyFogMixin` darkens sky/fog locally inside cells and shades horizon storm walls from afar.
  - `WeatherEffectRendererMixin` clamps vanilla rain/snow columns to vessel roof heights, while `WeatherAudioAndParticles` performs broadphase + local voxel segment impact (`FALLING_DROPS`) and carries surface rain splats in the vessel's reference frame (`ACTIVE_SPLATS`).
  - `WeatherSoundMuffleMixin` muffles all `SoundSource.WEATHER` audio (both vanilla `tickRain` and MC-Phy storm audio) when below deck (`0.24×` volume / `0.72×` pitch + `WEATHER_RAIN_ABOVE` when sealed, `0.52×` / `0.88×` when a trapdoor/door is open).
  - `WeatherHudOverlay` displays wind, barometer + trend arrow, and vessel speed/heading while aboard a vessel or holding a **Compass**.
- **Physical Wind Telltales:**
  - **Banners (`BannerBlock` / `WallBannerBlock`):** Swing downwind from their top pivot (`0°` calm up to `~78°` gale) with speed-scaled flutter.
  - **Hanging Lanterns, Chains & Bells:** Swing downwind as plumb-bobs (`atan(wind / g)`, capped at `48°`) with pendulum oscillation.
  - **Campfire Smoke (`CampfireWindMixin` + deck campfires):** `CAMPFIRE_COSY_SMOKE` bends downwind in strong gales and rises straight up in dead calm.
- **Commands (`/mcphy weather`):**
  - `/mcphy weather status` / `clear` / `wind <angleDeg> [breeze]`
  - `/mcphy weather spawn <cyclone|squall|doldrums> [radius] [intensity]`

### Wave Shadowing, Stokes Peaking, Surf & Overtopping
- Solid terrain and seawalls block wave flux—harbors behind breakwaters stay calm while storm surges can overtop low shoals and pool inland.
- **Stokes Wave Shaping & Smooth LOD Transitions (`RegionalWaveRenderer`):** Applies `C1`-smooth Stokes crest sharpening and trough broadening across all 3 LOD tiers, extends curvature-gated storm whitecaps into `Mid` (`4×4`) and `Macro` (`16×16`), feathers `Fine → Mid` over `24` blocks with per-frame temporal smoothing (`renderSmoothY`, `renderSmoothCurv`), and interpolates biome water colors bilinearly (`sampleBilerpColor`).
- **Targeted Foam & Velocity-Inherited Bow Spray:** Leaves ~2-second persistent swash foam on receding beaches (`swashFoam`), whitewater along `LocalFluid` bow waves/wakes (`cornerWakeFoam`), and `55%` hull-velocity-inherited bow spray (`tickSurfParticles`) gated against dry bilges (`isPointInDryHullList`).

### Per-Vessel Local Wake & Bow Waves (`LocalFluid`)
- Each vessel maintains its own 2D shallow-water grid (`HF_PAD = 8` blocks around its bounds) coupled to the regional wave field.
- Submerged hull blocks moving through water inject **bow waves** ahead of the hull, **wake troughs** behind it, and **heave ripples** when pitching or dropping into waves.

### Entity, Rendering & Bucket Coupling
- **Dynamic Swimming & Dry Hulls (`EntityWaterMixin`):** Players and entities sample the dynamic wave height (`WaveHeightBridge`) for swimming and buoyancy, while dry interior hull pockets (`DeckCollisionHandler.isInsideDryHull`) suppress vanilla water interaction and splash effects so passengers stay dry below deck even below the waterline.
- **Wave Rendering (`RegionalWaveRenderer` / `FluidRendererMixin` / `CameraMixin`):** Renders the animated 3D wave mesh with slope shading and aligns underwater camera fog/submersion to the wave surface.
- **Basin Bucket Interactions (`BasinInteractionHandler`):**
  - **Empty Bucket** on a transient Rust-owned storm pool (`waveY > blockY + 0.15`, no vanilla water block): scoops 1 unit of water out of the simulation and fills the bucket.
  - **Shift + Right-click with Water Bucket** on a `shore_mask` slope: injects runoff into the Rust basin (normal Right-click preserves standard vanilla water placement).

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
| **Right-click** | `Furnace` | Open furnace GUI to load fuel |
| **Right-click** | `Fence Gate` | Cycle rudder (`Center / Port / Starboard`) |
| **Right-click** | `Ship's Anchor` | Drop / weigh that individual anchor |
| **Right-click** (with `Lead`) | Vessel ↔ Fence / Vessel | Attach dock mooring line or ship-to-ship tow line |
| **Shift + Right-click** (empty hand / `Shears`) | Vessel | Untie all mooring / tow lines on the vessel (returns Leads) |
| **Right-click** | `Trim Ballast` | Cycle trim weight (`0..8`, `4` = Neutral) |
| **Right-click** (with `Bucket`) | Flooded vessel | Bail 1 bucket of interior water |
| **Right-click** (with `Water Bucket`) | Vessel | Pour 1 bucket of water into interior |

---

## 7. Deck Collision, Worldgen & Persistence

### Ship-Local Deck Collision & Passenger Anchoring (`DeckCollisionHandler`)
- **Swept-AABB Ship Reference Frame & Coulomb Friction:** Resolves player movement in the vessel's local grid (`Y → X → Z` sweeps + `0.60m` step-up, `1.48f` crouch / `1.78f` stand heights) with Coulomb static/kinetic deck friction ($\mu_s = 0.72$, $\mu_k = 0.55$) so `2×1` corridors, `1×1` gaps, stairs, slabs, and open trapdoor hatches behave identically to world blocks without ice-like drift during normal wave rocking.
- **Boarding, Yaw Carry, Raycasts & Vanilla Behaviors:** Uses a `1.25`-block hull margin for smooth boarding/disembarking, inherits horizontal jump-off momentum, applies ship-yaw rotation to facing, enforces `Shift` sneak-edge protection, stabilizes `onGround()` across minor wave troughs for normal mining speed, supports hull ladders (`LivingEntityClimbMixin`), skips non-interactive pass-through fixtures in `raycastLocalVoxel` so hatches/trapdoors open cleanly from ladders, and carries `LivingEntity` / `ItemEntity` deck passengers.
- **Dry Hull Clipping & Fog (`HullPocketHelper`, `RegionalWaveRenderer`, `CameraMixin`):** Excludes non-sealant interior fixtures (ladders, trapdoors, torches, redstone, etc.) from exterior hull walls, dices straddling `0.25m` water cells into triangles for clean hull-edge clipping, clears intersecting seaweed, and syncs underwater camera fog to `interiorWaterY` only when flooded.
- **Reconnect / Save Persistence:** Anchored passenger positions are saved to disk and automatically re-attached to their vessel when rejoining or reloading a world.

### Maritime Continents World Preset (`mc-phy:maritime`)
- Adds the **Maritime Continents** world generation preset (`generator.mc-phy.maritime`) to the standard world-type selector, tuned for large oceans, archipelagos, and coastal navigation.

### Native Physics Bridge & Persistence (`PhysicsWorldManager`)
- Runs the Rust `rapier3d` + shallow-water + weather simulation natively via Java's Foreign Function & Memory (FFM) API (`PhysicsNative`).
- **Mass & Inertia:** Total mass is the sum of all solid voxel densities (no hard upper mass clamp beyond the `4,096`-block / `±24`-radius assembly limits); diagonal inertia per axis is floored at `0.1` (`inertia_diag.max(0.1)`) in `validator.rs`.
- **Save/Load Rehydration:** Assembled vessels (voxel palette, rotation, velocities, furnace inventories, anchors) and active weather cells (`WeatherSystem`) serialize to world/entity NBT and rehydrate automatically on load.
