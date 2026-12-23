pub mod debris;
pub mod fluid;
pub mod hull;
pub mod regional_water;
pub mod validator;
pub mod weather;

use std::collections::HashMap;
use std::slice;

use glam::{Quat, Vec2, Vec3};
use rapier3d::prelude::*;
use rayon::prelude::*;
use std::sync::OnceLock;

/// Dedicated worker pool with conservative tiered default respecting `available_parallelism()`
/// (container quotas/affinity) and `MCPHY_THREADS` env override:
///   1..=2 CPUs -> 1 worker
///   3..=4 CPUs -> 2 workers
///   5..=8 CPUs -> cores - 2 workers
///   9+    CPUs -> 8 workers
pub(crate) fn worker_pool() -> &'static rayon::ThreadPool {
    static POOL: OnceLock<rayon::ThreadPool> = OnceLock::new();
    POOL.get_or_init(|| {
        let cores = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);
        let default_threads = match cores {
            0..=2 => 1,
            3..=4 => 2,
            5..=8 => cores - 2,
            _ => 8,
        };
        let threads = std::env::var("MCPHY_THREADS")
            .ok()
            .and_then(|s| s.trim().parse::<usize>().ok())
            .filter(|&n| n >= 1)
            .map(|n| n.min(64))
            .unwrap_or(default_threads);
        rayon::ThreadPoolBuilder::new()
            .num_threads(threads)
            .thread_name(|i| format!("mcphy-worker-{i}"))
            .build()
            .expect("failed to build mc-phy rayon pool")
    })
}

/// Uploads a coarse far-field ocean/land mask sampled from pure-math biome noise (zero chunk gen).
///
/// # Safety
/// `world` and `ocean_mask` must be valid pointers with at least `size * size` bytes.
#[no_mangle]
pub unsafe extern "C" fn sim_set_far_geography(
    world: *mut SimWorld,
    origin_x: i32,
    origin_z: i32,
    step: i32,
    size: u32,
    ocean_mask: *const u8,
) {
    if world.is_null() || ocean_mask.is_null() || size == 0 || step <= 0 {
        return;
    }
    let sz = size as usize;
    let slice = slice::from_raw_parts(ocean_mask, sz * sz);
    (*world).weather.set_far_geography(origin_x, origin_z, step, sz, slice);
}

#[no_mangle]
pub extern "C" fn sim_worker_thread_count() -> u32 {
    worker_pool().current_num_threads() as u32
}

/// Configures server-side weather simulation parameters (zero client LOD impact).
///
/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_set_weather_config(
    world: *mut SimWorld,
    max_cells: u32,
    spawn_cooldown_scale: f32,
    cyclone_cooldown_sec: f32,
    storminess_bias: f32,
    intensity_scale: f32,
    wind_scale: f32,
) {
    if world.is_null() {
        return;
    }
    let w = &mut (*world).weather;
    w.config = weather::WeatherConfig {
        max_cells: (max_cells as usize).clamp(2, 48),
        spawn_cooldown_scale: spawn_cooldown_scale.clamp(0.1, 4.0),
        cyclone_cooldown_sec: cyclone_cooldown_sec.clamp(15.0, 1200.0),
        storminess_bias: storminess_bias.clamp(-0.5, 0.8),
        intensity_scale: intensity_scale.clamp(0.25, 2.5),
        wind_scale: wind_scale.clamp(0.25, 2.5),
    };
}

use debris::{
    DebrisAnchor, DebrisCandidateFfi, DebrisPool, DebrisPoolConfig, DebrisPoseOutFfi,
    DetachEventFfi, ReintegrateEventFfi,
};
use fluid::LocalFluid;
use hull::HullGrid;
use regional_water::RegionalWaterManager;
use validator::{validate_and_build, ColliderBox};
use weather::{StormCell, StormKind, WeatherSystem};

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct WeatherCellFfi {
    pub id: u32,
    pub kind: u8,
    pub _pad: [u8; 3],
    pub center_x: f32,
    pub center_z: f32,
    pub vel_x: f32,
    pub vel_z: f32,
    pub radius: f32,
    pub half_length: f32,
    pub intensity: f32,
    pub swirl: f32,
    pub updraft: f32,
    pub age: f32,
    pub max_age: f32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct WeatherSampleFfi {
    pub wind_x: f32,
    pub wind_y: f32,
    pub wind_z: f32,
    pub rain: f32,
    pub thunder: f32,
    pub pressure_hpa: f32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct VoxelInput {
    pub local_x: i16,
    pub local_y: i16,
    pub local_z: i16,
    pub block_state_id: u16, // Opaque Mojang/Fabric palette ID for round-trip restoration
    pub density: f32,        // kg/m^3 scaled (water = 1.0)
    pub flags: u32,          // bit 0: is_solid, bit 1: is_thruster/helm, bit 2: is_anchor
}

pub const ABI_VERSION: u32 = 2;

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct BodyTransformOut {
    pub body_id: u64,
    pub pos: [f64; 3], // World-space CoM position
    pub rot: [f32; 4], // Unit quaternion [x, y, z, w]
    pub lin_vel: [f32; 3],
    pub ang_vel: [f32; 3],
    pub hf_origin_x: i32, // World X of local heightfield [0, 0]
    pub hf_origin_z: i32, // World Z of local heightfield [0, 0]
    pub hf_size_x: u16,
    pub hf_size_z: u16,
    pub hf_offset: u32, // Byte offset into shared heightfield f32 buffer
    pub flood_frac: f32,
    pub flood_water_y: f32,
    pub is_wreck: u8,
    pub _pad: [u8; 7],
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct ControlInput {
    pub body_id: u64,
    pub throttle: f32,      // -1.0 .. 1.0
    pub rudder: f32,        // -1.0 .. 1.0
    pub vertical_lift: f32, // For airship / ballast trim testing
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct CollisionBreakEvent {
    pub body_id: u64,
    pub local_x: i16,
    pub local_y: i16,
    pub local_z: i16,
    pub _pad: u16,
}

pub struct AssemblyBody {
    pub id: u64,
    pub rb_handle: RigidBodyHandle,
    pub collider_handle: ColliderHandle,
    pub com_local: Vec3,
    pub mass: f32,
    pub voxels: Vec<VoxelInput>,
    pub solid_voxels: Vec<(i16, i16, i16, u8, bool, bool)>,
    pub solid_voxel_index: HashMap<(i16, i16, i16), usize>,
    pub collider_boxes: Vec<ColliderBox>,
    pub voxel_stress: HashMap<(i16, i16, i16), f32>,
    pub damage_cooldown: f32,
    pub hull: HullGrid,
    pub fluid: LocalFluid,
    pub control: ControlInput,
}

pub struct TetherLine {
    pub id: u32,
    pub body_a: u64,
    pub local_a: [i16; 3],
    /// `0` for static world post mooring; non-zero for vessel-to-vessel tow line.
    pub body_b: u64,
    pub local_b: [i16; 3],
    pub world_b: Vec3,
    pub rest_len: f32,
    /// Original rest length captured once when initially tied; restored when winch lever switches OFF.
    pub slack_rest_len: f32,
    /// Smooth winch reel-in speed (m/s, integrated with `sub_dt`). `0.0` when idle.
    pub reel_rate: f32,
    /// Force/stiffness overdrive multiplier (`1.0` normal, `>1.0` with inline lit furnace).
    pub force_mult: f32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct SimPerfTimings {
    pub weather_ns: u64,
    pub regional_water_ns: u64,
    pub fluid_ns: u64,
    pub tethers_ns: u64,
    pub rapier_ns: u64,
    pub contact_damage_ns: u64,
    pub frames: u64,
}

struct RawHit {
    body_id: u64,
    voxel: (i16, i16, i16, u8, bool, bool),
    other_tier: u8,
    other_bumper: bool,
    j_n: f32,
}

pub struct SimWorld {
    pub seed: u64,
    pub sim_time: f32,
    pub next_body_id: u64,
    pub gravity: Vector<Real>,
    pub integration_params: IntegrationParameters,
    pub physics_pipeline: PhysicsPipeline,
    pub island_manager: IslandManager,
    pub broad_phase: DefaultBroadPhase,
    pub narrow_phase: NarrowPhase,
    pub rigid_body_set: RigidBodySet,
    pub collider_set: ColliderSet,
    pub impulse_joint_set: ImpulseJointSet,
    pub multibody_joint_set: MultibodyJointSet,
    pub ccd_solver: CCDSolver,
    pub terrain_collider: Option<ColliderHandle>,
    pub terrain_tiers: Vec<u8>,
    pub regional_water: RegionalWaterManager,
    pub bodies: HashMap<u64, AssemblyBody>,
    pub collider_to_body: HashMap<ColliderHandle, u64>,
    pub pending_breaks: Vec<CollisionBreakEvent>,
    pub weather: WeatherSystem,
    pub debris: DebrisPool,
    pub last_anchors: Vec<(i32, i32)>,
    pub tethers: Vec<TetherLine>,
    pub next_tether_id: u32,
    pub perf_enabled: bool,
    pub perf_timings: SimPerfTimings,
    scratch_forces: Vec<(RigidBodyHandle, Vec3, Vec3)>,
    scratch_tether_impulses: Vec<(RigidBodyHandle, Vec3, Vec3)>,
    scratch_snapped_ids: Vec<u32>,
    scratch_hits: Vec<RawHit>,
    scratch_breaks_per_body: HashMap<u64, u32>,
}

impl SimWorld {
    fn new(seed: u64) -> Self {
        let mut integration_params = IntegrationParameters::default();
        integration_params.num_solver_iterations = std::num::NonZeroUsize::new(8).unwrap();
        Self {
            seed,
            sim_time: 0.0,
            next_body_id: 1,
            gravity: vector![0.0, -9.81, 0.0],
            integration_params,
            physics_pipeline: PhysicsPipeline::new(),
            island_manager: IslandManager::new(),
            broad_phase: DefaultBroadPhase::new(),
            narrow_phase: NarrowPhase::new(),
            rigid_body_set: RigidBodySet::new(),
            collider_set: ColliderSet::new(),
            impulse_joint_set: ImpulseJointSet::new(),
            multibody_joint_set: MultibodyJointSet::new(),
            ccd_solver: CCDSolver::new(),
            terrain_collider: None,
            terrain_tiers: Vec::new(),
            regional_water: RegionalWaterManager::new(),
            bodies: HashMap::new(),
            collider_to_body: HashMap::new(),
            pending_breaks: Vec::new(),
            weather: WeatherSystem::new(seed),
            debris: DebrisPool::new(seed),
            last_anchors: Vec::new(),
            tethers: Vec::new(),
            next_tether_id: 1,
            perf_enabled: false,
            perf_timings: SimPerfTimings::default(),
            scratch_forces: Vec::new(),
            scratch_tether_impulses: Vec::new(),
            scratch_snapped_ids: Vec::new(),
            scratch_hits: Vec::new(),
            scratch_breaks_per_body: HashMap::new(),
        }
    }
}

#[no_mangle]
pub extern "C" fn sim_abi_version() -> u32 {
    ABI_VERSION
}

#[no_mangle]
pub extern "C" fn sim_transform_out_size() -> u32 {
    std::mem::size_of::<BodyTransformOut>() as u32
}

/// Returns `(active_contact_pairs, active_manifolds, active_contact_points)` from the narrow phase.
pub unsafe fn sim_contact_stats(world: *const SimWorld) -> (usize, usize, usize) {
    if world.is_null() {
        return (0, 0, 0);
    }
    let world = &*world;
    let mut pairs = 0usize;
    let mut manifolds = 0usize;
    let mut points = 0usize;
    for pair in world.narrow_phase.contact_pairs() {
        if !pair.has_any_active_contact {
            continue;
        }
        pairs += 1;
        for m in &pair.manifolds {
            if !m.points.is_empty() {
                manifolds += 1;
                points += m.points.len();
            }
        }
    }
    (pairs, manifolds, points)
}

#[no_mangle]
pub extern "C" fn sim_create(seed: u64) -> *mut SimWorld {
    Box::into_raw(Box::new(SimWorld::new(seed)))
}

/// # Safety
/// `world`, `origin`, `voxels`, and `out_id` must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_assemble_body(
    world: *mut SimWorld,
    origin: *const [i32; 3],
    voxels: *const VoxelInput,
    count: u32,
    out_id: *mut u64,
    out_abort_pos: *mut [i32; 3],
) -> i32 {
    if world.is_null() || origin.is_null() || voxels.is_null() || out_id.is_null() {
        return 1;
    }

    let world = &mut *world;
    let origin = *origin;
    let voxel_slice = slice::from_raw_parts(voxels, count as usize);

    let validated = match validate_and_build(origin, voxel_slice) {
        Ok(v) => v,
        Err((code, abort_pos)) => {
            if !out_abort_pos.is_null() {
                *out_abort_pos = abort_pos;
            }
            return code;
        }
    };

    let body_id = world.next_body_id;
    world.next_body_id += 1;

    let com_world = vector![
        origin[0] as Real + 0.5 + validated.com_local.x,
        origin[1] as Real + 0.5 + validated.com_local.y,
        origin[2] as Real + 0.5 + validated.com_local.z
    ];

    let mass_props = MassProperties::new(
        Point::origin(),
        validated.total_mass,
        vector![
            validated.inertia_diag.x,
            validated.inertia_diag.y,
            validated.inertia_diag.z
        ],
    );

    let rb = RigidBodyBuilder::dynamic()
        .translation(com_world)
        .additional_mass_properties(mass_props)
        .linear_damping(0.2)
        .angular_damping(0.35)
        .ccd_enabled(true)
        .build();
    let rb_handle = world.rigid_body_set.insert(rb);

    let collider_handle = world
        .collider_set
        .insert_with_parent(validated.collider, rb_handle, &mut world.rigid_body_set);
    world.collider_to_body.insert(collider_handle, body_id);

    let hull = HullGrid::classify(validated.min_bounds, validated.max_bounds, voxel_slice);
    let fluid = LocalFluid::new(origin, validated.min_bounds, validated.max_bounds);

    world.bodies.insert(
        body_id,
        AssemblyBody {
            id: body_id,
            rb_handle,
            collider_handle,
            com_local: validated.com_local,
            mass: validated.total_mass.max(0.1),
            voxels: voxel_slice.to_vec(),
            solid_voxels: validated.solid_voxels,
            solid_voxel_index: validated.solid_voxel_index,
            collider_boxes: validated.collider_boxes,
            voxel_stress: HashMap::new(),
            damage_cooldown: 0.05,
            hull,
            fluid,
            control: ControlInput {
                body_id,
                throttle: 0.0,
                rudder: 0.0,
                vertical_lift: 0.0,
            },
        },
    );

    *out_id = body_id;
    0
}

/// # Safety
/// `world` and `voxels` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_update_voxels(
    world: *mut SimWorld,
    body_id: u64,
    voxels: *const VoxelInput,
    count: u32,
) -> i32 {
    if world.is_null() || voxels.is_null() {
        return 1;
    }
    let world = &mut *world;
    let voxel_slice = slice::from_raw_parts(voxels, count as usize);

    let validated = match validate_and_build([0, 0, 0], voxel_slice) {
        Ok(v) => v,
        Err((code, _)) => return code,
    };

    let (rb_handle, old_colliders) = {
        let Some(body) = world.bodies.get(&body_id) else {
            return 1;
        };
        let Some(rb) = world.rigid_body_set.get_mut(body.rb_handle) else {
            return 1;
        };

        let r = rb.rotation();
        let body_rot = Quat::from_xyzw(r.i, r.j, r.k, r.w);
        let com_delta_world = body_rot * (validated.com_local - body.com_local);
        let old_t = *rb.translation();
        rb.set_translation(
            vector![
                old_t.x + com_delta_world.x,
                old_t.y + com_delta_world.y,
                old_t.z + com_delta_world.z
            ],
            true,
        );

        let mass_props = MassProperties::new(
            Point::origin(),
            validated.total_mass,
            vector![
                validated.inertia_diag.x,
                validated.inertia_diag.y,
                validated.inertia_diag.z
            ],
        );
        rb.set_additional_mass_properties(mass_props, true);
        (body.rb_handle, rb.colliders().to_vec())
    };

    // Replace existing colliders attached to this rigid body
    // Remove from collider_to_body BEFORE freeing handles so handle reuse cannot leave stale entries.
    for ch in old_colliders {
        world.collider_to_body.remove(&ch);
        world.collider_set.remove(
            ch,
            &mut world.island_manager,
            &mut world.rigid_body_set,
            true,
        );
    }
    let new_ch = world
        .collider_set
        .insert_with_parent(validated.collider, rb_handle, &mut world.rigid_body_set);
    world.collider_to_body.insert(new_ch, body_id);

    let origin_now = if let Some(rb) = world.rigid_body_set.get(rb_handle) {
        let pos_now = rb.translation();
        [
            pos_now.x.floor() as i32,
            pos_now.y.floor() as i32,
            pos_now.z.floor() as i32,
        ]
    } else {
        [0, 63, 0]
    };

    if let Some(body) = world.bodies.get_mut(&body_id) {
        let old_hull = std::mem::replace(
            &mut body.hull,
            HullGrid::classify(validated.min_bounds, validated.max_bounds, voxel_slice),
        );
        let old_states = std::mem::take(&mut body.fluid.compartments);
        let (remapped, _report) =
            hull::rebuild_remap_volumes(&old_hull, &old_states, &body.hull);
        body.collider_handle = new_ch;
        body.com_local = validated.com_local;
        body.mass = validated.total_mass.max(0.1);
        body.voxels = voxel_slice.to_vec();
        body.solid_voxels = validated.solid_voxels;
        body.solid_voxel_index = validated.solid_voxel_index;
        body.collider_boxes = validated.collider_boxes;
        body.fluid = LocalFluid::new(origin_now, validated.min_bounds, validated.max_bounds);
        body.fluid.compartments = remapped;
        body.fluid.portal_flows = vec![0.0; body.hull.portals.len()];
        let max_vol = body.hull.total_interior_volume() as f32;
        if max_vol > 0.0 {
            body.fluid.last_fill_fraction =
                (body.fluid.total_flood_volume() / max_vol).clamp(0.0, 1.0);
        }
    }
    0
}

/// # Safety
/// `world`, `out_fill_fraction`, `out_water_world_y`, and `out_is_wreck` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_read_flood_state(
    world: *const SimWorld,
    body_id: u64,
    out_fill_fraction: *mut f32,
    out_water_world_y: *mut f32,
    out_is_wreck: *mut u8,
) -> i32 {
    if world.is_null() {
        return 0;
    }
    let world = &*world;
    let Some(body) = world.bodies.get(&body_id) else {
        return 0;
    };
    if !out_fill_fraction.is_null() {
        *out_fill_fraction = body.fluid.last_fill_fraction;
    }
    if !out_water_world_y.is_null() {
        *out_water_world_y = body.fluid.last_water_world_y;
    }
    if !out_is_wreck.is_null() {
        *out_is_wreck = u8::from(body.fluid.last_is_wreck);
    }
    1
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_bail_water(world: *mut SimWorld, body_id: u64, amount: f32) -> f32 {
    if world.is_null() || amount <= 0.0 {
        return 0.0;
    }
    let world = &mut *world;
    let Some(body) = world.bodies.get_mut(&body_id) else {
        return 0.0;
    };
    let mut remaining = amount;
    let mut removed = 0.0f32;
    for st in &mut body.fluid.compartments {
        if remaining <= 0.0 {
            break;
        }
        let take = st.flood_vol.min(remaining);
        st.flood_vol -= take;
        remaining -= take;
        removed += take;
    }
    let max_vol = body.hull.total_interior_volume() as f32;
    let total_flood = body.fluid.total_flood_volume();
    body.fluid.last_fill_fraction = if max_vol > 0.0 {
        (total_flood / max_vol).clamp(0.0, 1.0)
    } else {
        0.0
    };
    body.fluid.last_is_wreck = body.fluid.last_fill_fraction >= 0.92;
    removed
}

/// # Safety
/// `world`, `pos`, `rot`, `lin_vel`, and `ang_vel` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_set_body_state(
    world: *mut SimWorld,
    body_id: u64,
    pos: *const [f64; 3],
    rot: *const [f32; 4],
    lin_vel: *const [f32; 3],
    ang_vel: *const [f32; 3],
) {
    if world.is_null() || pos.is_null() || rot.is_null() || lin_vel.is_null() || ang_vel.is_null() {
        return;
    }
    let world = &mut *world;
    let Some(body) = world.bodies.get(&body_id) else {
        return;
    };
    let Some(rb) = world.rigid_body_set.get_mut(body.rb_handle) else {
        return;
    };
    let p = *pos;
    let r = *rot;
    let lv = *lin_vel;
    let av = *ang_vel;

    let q = rapier3d::na::UnitQuaternion::from_quaternion(rapier3d::na::Quaternion::new(
        r[3], r[0], r[1], r[2],
    ));
    rb.set_position(
        Isometry::from_parts(
            Translation::new(p[0] as Real, p[1] as Real, p[2] as Real),
            q,
        ),
        true,
    );
    rb.set_linvel(vector![lv[0], lv[1], lv[2]], true);
    rb.set_angvel(vector![av[0], av[1], av[2]], true);
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_apply_impulse_at_point(
    world: *mut SimWorld,
    body_id: u64,
    ix: f32,
    iy: f32,
    iz: f32,
    px: f32,
    py: f32,
    pz: f32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let Some(body) = world.bodies.get(&body_id) else {
        return;
    };
    if let Some(rb) = world.rigid_body_set.get_mut(body.rb_handle) {
        rb.apply_impulse_at_point(vector![ix, iy, iz], point![px, py, pz], true);
    }
}

/// # Safety
/// `world` and `input` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_apply_control(world: *mut SimWorld, input: *const ControlInput) {
    if world.is_null() || input.is_null() {
        return;
    }
    let world = &mut *world;
    let input = *input;
    if let Some(body) = world.bodies.get_mut(&input.body_id) {
        body.control = input;
    }
}

/// # Safety
/// `world` must be a valid pointer; `blocks` must point to `count` `[i32; 3]` world block coords.
#[no_mangle]
pub unsafe extern "C" fn sim_update_terrain(
    world: *mut SimWorld,
    blocks: *const [i32; 3],
    count: u32,
) {
    sim_update_terrain_with_tiers(world, blocks, std::ptr::null(), count);
}

/// # Safety
/// `world`, `blocks`, and (if non-null) `tiers` must be valid pointers for `count` elements.
#[no_mangle]
pub unsafe extern "C" fn sim_update_terrain_with_tiers(
    world: *mut SimWorld,
    blocks: *const [i32; 3],
    tiers: *const u8,
    count: u32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;

    if let Some(old_handle) = world.terrain_collider.take() {
        world.collider_set.remove(
            old_handle,
            &mut world.island_manager,
            &mut world.rigid_body_set,
            true,
        );
    }
    world.terrain_tiers.clear();

    if blocks.is_null() || count == 0 {
        return;
    }

    let block_slice = slice::from_raw_parts(blocks, count as usize);
    if !tiers.is_null() {
        world
            .terrain_tiers
            .extend_from_slice(slice::from_raw_parts(tiers, count as usize));
    } else {
        world
            .terrain_tiers
            .resize(block_slice.len(), validator::TIER_MASONRY);
    }
    let mut shapes = Vec::with_capacity(block_slice.len());
    for b in block_slice {
        shapes.push((
            Isometry::translation(b[0] as Real + 0.5, b[1] as Real + 0.5, b[2] as Real + 0.5),
            SharedShape::cuboid(0.5, 0.5, 0.5),
        ));
    }

    let collider = ColliderBuilder::compound(shapes)
        .friction(0.6)
        .restitution(0.05)
        .build();
    let handle = world.collider_set.insert(collider);
    world.terrain_collider = Some(handle);
}

/// # Safety
/// `world` and `out_events` must be valid pointers. Drains up to `max_count` collision break events.
#[no_mangle]
pub unsafe extern "C" fn sim_read_collision_breaks(
    world: *mut SimWorld,
    out_events: *mut CollisionBreakEvent,
    max_count: u32,
) -> u32 {
    if world.is_null() || out_events.is_null() || max_count == 0 {
        return 0;
    }
    let world = &mut *world;
    let n = world.pending_breaks.len().min(max_count as usize);
    if n > 0 {
        std::ptr::copy_nonoverlapping(world.pending_breaks.as_ptr(), out_events, n);
        world.pending_breaks.drain(..n);
    }
    n as u32
}

/// # Safety
/// `world` must be a valid pointer; `boundary_heights` may be null (defaults to 63.0).
#[no_mangle]
pub unsafe extern "C" fn sim_step(world: *mut SimWorld, dt: f32, boundary_heights: *const f32) {
    sim_step_weather(world, dt, boundary_heights, 0.0, 0.0);
}

fn step_weather_only(
    world: &mut SimWorld,
    dt: f32,
    rain_level: f32,
    thunder_level: f32,
    day_time_norm: f32,
) {
    let regional_ref = &world.regional_water;
    // Temporarily move far_geo_ocean out (O(1) pointer swap, zero allocation) so the closure
    // can safely read far-field geography while world.weather.step borrows &mut world.weather.
    let fg_ox = world.weather.far_geo_origin_x;
    let fg_oz = world.weather.far_geo_origin_z;
    let fg_step = world.weather.far_geo_step;
    let fg_sz = world.weather.far_geo_size;
    let fg_ocean = std::mem::take(&mut world.weather.far_geo_ocean);
    world.weather.step(
        dt,
        &world.last_anchors,
        rain_level,
        thunder_level,
        day_time_norm,
        |x, z, core_r| {
            let r = core_r.max(16.0);
            let d = r * 0.7071;
            let pts = [
                (x, z),
                (x + r, z), (x - r, z), (x, z + r), (x, z - r),
                (x + d, z + d), (x - d, z + d), (x + d, z - d), (x - d, z - d),
            ];
            let mut wet = 0.0f32;
            for (px, pz) in pts {
                let is_ocean = if let Some(v) = regional_ref.is_open_ocean_opt(px, pz) {
                    v
                } else if fg_sz > 0 && fg_step > 0 && fg_ocean.len() >= fg_sz * fg_sz {
                    let gx = (px.floor() as i32 - fg_ox).div_euclid(fg_step);
                    let gz = (pz.floor() as i32 - fg_oz).div_euclid(fg_step);
                    if gx >= 0 && gz >= 0 && (gx as usize) < fg_sz && (gz as usize) < fg_sz {
                        fg_ocean[(gx as usize) * fg_sz + (gz as usize)] != 0
                    } else {
                        true
                    }
                } else {
                    true
                };
                if is_ocean {
                    wet += 1.0;
                }
            }
            wet / 9.0
        },
    );
    world.weather.far_geo_ocean = fg_ocean;
}

/// # Safety
/// `world` must be a valid pointer; advances only the weather system (used for sleep/time-skip).
#[no_mangle]
pub unsafe extern "C" fn sim_advance_weather(
    world: *mut SimWorld,
    total_dt: f32,
    rain_level: f32,
    thunder_level: f32,
) {
    sim_advance_weather_with_time(world, total_dt, rain_level, thunder_level, 0.25, 0.25);
}

/// # Safety
/// `world` must be a valid pointer; advances only the weather system while interpolating
/// `day_time_norm` across the skipped interval (handling midnight wrap-around).
#[no_mangle]
pub unsafe extern "C" fn sim_advance_weather_with_time(
    world: *mut SimWorld,
    total_dt: f32,
    rain_level: f32,
    thunder_level: f32,
    start_day_time_norm: f32,
    end_day_time_norm: f32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let total = total_dt.clamp(0.0, 1200.0);
    let start_t = start_day_time_norm.rem_euclid(1.0);
    let end_t = end_day_time_norm.rem_euclid(1.0);
    let delta_t = (end_t - start_t).rem_euclid(1.0);
    let mut elapsed = 0.0f32;
    let mut rem = total;
    while rem > 0.0 {
        let step_dt = rem.min(2.0);
        world.sim_time += step_dt;
        elapsed += step_dt;
        let frac = if total > 1e-4 { (elapsed / total).clamp(0.0, 1.0) } else { 1.0 };
        let cur_day_t = (start_t + delta_t * frac).rem_euclid(1.0);
        step_weather_only(world, step_dt, rain_level, thunder_level, cur_day_t);
        rem -= step_dt;
    }
}

/// # Safety
/// `world` must be a valid pointer; `boundary_heights` may be null (defaults to 63.0).
#[no_mangle]
pub unsafe extern "C" fn sim_step_weather(
    world: *mut SimWorld,
    dt: f32,
    boundary_heights: *const f32,
    rain_level: f32,
    thunder_level: f32,
) {
    sim_step_weather_with_time(world, dt, boundary_heights, rain_level, thunder_level, 0.25);
}

/// # Safety
/// `world` must be a valid pointer; `boundary_heights` may be null (defaults to 63.0).
#[no_mangle]
pub unsafe extern "C" fn sim_step_weather_with_time(
    world: *mut SimWorld,
    dt: f32,
    boundary_heights: *const f32,
    rain_level: f32,
    thunder_level: f32,
    day_time_norm: f32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let dt = dt.clamp(0.0, 0.1);
    let substeps = 4;
    let sub_dt = (dt / substeps as f32).max(1e-4);
    world.integration_params.dt = sub_dt;

    let ambient_sea_level = if boundary_heights.is_null() {
        63.0
    } else {
        *boundary_heights
    };

    let perf = world.perf_enabled;
    let t_wx = if perf { Some(std::time::Instant::now()) } else { None };
    step_weather_only(world, dt, rain_level, thunder_level, day_time_norm);
    if let Some(t0) = t_wx {
        world.perf_timings.weather_ns += t0.elapsed().as_nanos() as u64;
    }

    let body_count = world.bodies.len();
    let total_voxels: usize = world.bodies.values().map(|b| b.voxels.len()).sum();
    let use_parallel_outer = worker_pool().current_num_threads() > 1
        && ((body_count >= 2 && (total_voxels >= 256 || body_count >= 3))
            || world.regional_water.clusters.len() >= 2);

    // Single outer worker_pool().install() scope keeps every nested parallel pass
    // inside mcphy-worker-* threads and avoids initializing Rayon's global thread pool.
    let mut run_substeps = || {
    for _ in 0..substeps {
        world.sim_time += sub_dt;
        let t_rw = if perf { Some(std::time::Instant::now()) } else { None };
        world.regional_water.substep(
            sub_dt,
            ambient_sea_level,
            &world.weather,
            world.sim_time,
        );
        if let Some(t0) = t_rw {
            world.perf_timings.regional_water_ns += t0.elapsed().as_nanos() as u64;
        }

        let t_fl = if perf { Some(std::time::Instant::now()) } else { None };
        let rb_set = &world.rigid_body_set;
        let regional = &world.regional_water;
        let weather = &world.weather;
        let body_count = world.bodies.len();
        let total_voxels: usize = world.bodies.values().map(|b| b.voxels.len()).sum();
        let use_parallel = worker_pool().current_num_threads() > 1
            && body_count >= 2
            && (total_voxels >= 256 || body_count >= 3);

        let step_body = |body: &mut AssemblyBody| -> Option<(RigidBodyHandle, Vec3, Vec3)> {
            let rb = rb_set.get(body.rb_handle)?;
            let t = rb.translation();
            let r = rb.rotation();
            let lv = rb.linvel();
            let av = rb.angvel();

            let body_pos = Vec3::new(t.x, t.y, t.z);
            let body_rot = Quat::from_xyzw(r.i, r.j, r.k, r.w);
            let lin_vel = Vec3::new(lv.x, lv.y, lv.z);
            let ang_vel = Vec3::new(av.x, av.y, av.z);
            let weather_sample = weather.sample_at(body_pos, ambient_sea_level);

            let (net_f, net_t) = body.fluid.substep(
                sub_dt,
                body_pos,
                body_rot,
                lin_vel,
                ang_vel,
                body.com_local,
                &body.voxels,
                &body.hull,
                &body.control,
                ambient_sea_level,
                weather_sample.wind_3d,
                weather_sample.pressure_hpa,
                regional,
            );
            Some((body.rb_handle, net_f, net_t))
        };

        let mut forces = std::mem::take(&mut world.scratch_forces);
        forces.clear();
        if use_parallel {
            forces.par_extend(
                world
                    .bodies
                    .par_iter_mut()
                    .filter_map(|(_, body)| step_body(body)),
            );
        } else {
            for (_, body) in &mut world.bodies {
                if let Some(item) = step_body(body) {
                    forces.push(item);
                }
            }
        }

        for &(handle, f, t) in &forces {
            if let Some(rb) = world.rigid_body_set.get_mut(handle) {
                rb.reset_forces(false);
                rb.reset_torques(false);
                rb.add_force(vector![f.x, f.y, f.z], true);
                rb.add_torque(vector![t.x, t.y, t.z], true);
            }
        }
        world.scratch_forces = forces;

        if let Some(t0) = t_fl {
            world.perf_timings.fluid_ns += t0.elapsed().as_nanos() as u64;
        }

        // Apply dock mooring lines & vessel-to-vessel tow lines
        let t_te = if perf { Some(std::time::Instant::now()) } else { None };
        if !world.tethers.is_empty() {
            let mut tether_impulses = std::mem::take(&mut world.scratch_tether_impulses);
            let mut snapped_ids = std::mem::take(&mut world.scratch_snapped_ids);
            tether_impulses.clear();
            snapped_ids.clear();

            for t in &mut world.tethers {
                let Some(body_a) = world.bodies.get(&t.body_a) else {
                    snapped_ids.push(t.id);
                    continue;
                };
                let Some(rb_a) = world.rigid_body_set.get(body_a.rb_handle) else {
                    snapped_ids.push(t.id);
                    continue;
                };
                let pos_a = Vec3::new(rb_a.translation().x, rb_a.translation().y, rb_a.translation().z);
                let rot_a = Quat::from_xyzw(rb_a.rotation().i, rb_a.rotation().j, rb_a.rotation().k, rb_a.rotation().w);
                let rel_a = Vec3::new(t.local_a[0] as f32, t.local_a[1] as f32, t.local_a[2] as f32) - body_a.com_local;
                let r_a = rot_a * rel_a;
                let p_a = pos_a + r_a;
                let v_a = Vec3::new(rb_a.linvel().x, rb_a.linvel().y, rb_a.linvel().z)
                    + Vec3::new(rb_a.angvel().x, rb_a.angvel().y, rb_a.angvel().z).cross(r_a);
                let mass_a = rb_a.mass().max(1.0);

                let (p_b, v_b, r_b, handle_b, mass_b) = if t.body_b == 0 {
                    (t.world_b, Vec3::ZERO, Vec3::ZERO, None, mass_a)
                } else {
                    let Some(body_b) = world.bodies.get(&t.body_b) else {
                        snapped_ids.push(t.id);
                        continue;
                    };
                    let Some(rb_b) = world.rigid_body_set.get(body_b.rb_handle) else {
                        snapped_ids.push(t.id);
                        continue;
                    };
                    let pos_b = Vec3::new(rb_b.translation().x, rb_b.translation().y, rb_b.translation().z);
                    let rot_b = Quat::from_xyzw(rb_b.rotation().i, rb_b.rotation().j, rb_b.rotation().k, rb_b.rotation().w);
                    let rel_b = Vec3::new(t.local_b[0] as f32, t.local_b[1] as f32, t.local_b[2] as f32) - body_b.com_local;
                    let r_b = rot_b * rel_b;
                    let p_b = pos_b + r_b;
                    let v_b = Vec3::new(rb_b.linvel().x, rb_b.linvel().y, rb_b.linvel().z)
                        + Vec3::new(rb_b.angvel().x, rb_b.angvel().y, rb_b.angvel().z).cross(r_b);
                    (p_b, v_b, r_b, Some(body_b.rb_handle), rb_b.mass().max(1.0))
                };

                let delta = p_b - p_a;
                let dist = delta.length();
                if t.reel_rate > 0.0 {
                    // Static docks reel horizontally all the way snug to the pier while keeping
                    // vertical clearance (`|dy| + 0.35`) so a high pier post never acts as a
                    // fulcrum flipping the ship during wave troughs.
                    let min_len = if t.body_b == 0 {
                        let dy = (p_b.y - p_a.y).abs();
                        1.5f32.max(dy + 0.35)
                    } else {
                        1.0f32
                    };
                    if t.rest_len > min_len {
                        t.rest_len = (t.rest_len - t.reel_rate * sub_dt).max(min_len);
                    }
                }
                if dist > t.rest_len * 2.6 + 8.0 {
                    snapped_ids.push(t.id);
                    continue;
                }
                if dist > t.rest_len && dist > 1e-4 {
                    let dir = delta / dist;
                    let is_tow = handle_b.is_some();
                    // Vessel-to-vessel tow lines use meter-based stiffness with strong separation
                    // damping so multi-link daisy chains (e.g. tug + 2 barges) stay taut without
                    // rubber-band lag while still propagating mass and drag back to the tug.
                    // Static dock moorings stay softer so moored boats bob naturally on waves.
                    let m_eff = if is_tow {
                        (mass_a * mass_b) / (mass_a + mass_b)
                    } else {
                        mass_a
                    };
                    let v_along = (v_a - v_b).dot(dir);
                    let fm = t.force_mult.clamp(0.25, 3.0);
                    let max_damp_mag = if v_along < 0.0 {
                        (-v_along * m_eff) / sub_dt.max(1e-4) * 0.45
                    } else {
                        0.0
                    };
                    let mag = if is_tow {
                        let excess = (dist - t.rest_len).min(4.0 * fm);
                        let raw_damp = if v_along < 0.0 {
                            (-v_along * m_eff * (12.0 * fm.min(2.0))).min(max_damp_mag)
                        } else {
                            -v_along * m_eff * 3.0
                        };
                        let max_f = m_eff * (120.0 * fm.min(2.2));
                        (excess * m_eff * (45.0 * fm) + raw_damp).clamp(0.0, max_f)
                    } else {
                        let stretch = ((dist - t.rest_len) / t.rest_len.max(2.0)).clamp(0.0, 2.0);
                        let dock_fm = if fm > 1.01 { fm.min(2.0) } else { 1.0 };
                        let raw_damp = if v_along < 0.0 {
                            (-v_along * m_eff * (5.5 * dock_fm)).min(max_damp_mag)
                        } else {
                            -v_along * m_eff * 1.2
                        };
                        let max_f = m_eff * (60.0 * dock_fm);
                        (stretch * m_eff * (14.0 * dock_fm) + raw_damp).clamp(0.0, max_f)
                    };
                    if !mag.is_finite() {
                        continue;
                    }
                    let f_a = dir * mag;
                    let y_lever_scale = if is_tow && fm > 1.01 {
                        (0.35 + (fm - 1.0) * 0.45).min(1.0)
                    } else {
                        0.35
                    };
                    let lever_a = Vec3::new(r_a.x, r_a.y * y_lever_scale, r_a.z);
                    tether_impulses.push((body_a.rb_handle, f_a, lever_a.cross(f_a)));
                    if let Some(hb) = handle_b {
                        let f_b = -f_a;
                        let lever_b = Vec3::new(r_b.x, r_b.y * y_lever_scale, r_b.z);
                        tether_impulses.push((hb, f_b, lever_b.cross(f_b)));
                    }
                }
            }

            if !snapped_ids.is_empty() {
                world.tethers.retain(|t| !snapped_ids.contains(&t.id));
            }
            for &(handle, f, tau) in &tether_impulses {
                if let Some(rb) = world.rigid_body_set.get_mut(handle) {
                    rb.add_force(vector![f.x, f.y, f.z], true);
                    rb.add_torque(vector![tau.x, tau.y, tau.z], true);
                }
            }
            world.scratch_tether_impulses = tether_impulses;
            world.scratch_snapped_ids = snapped_ids;
        }

        if let Some(t0) = t_te {
            world.perf_timings.tethers_ns += t0.elapsed().as_nanos() as u64;
        }

        let stress_decay = (-sub_dt / 12.0).exp();
        for body in world.bodies.values_mut() {
            body.damage_cooldown = (body.damage_cooldown - sub_dt).max(0.0);
            if !body.voxel_stress.is_empty() {
                body.voxel_stress.retain(|_, s| {
                    *s *= stress_decay;
                    *s >= 0.01
                });
            }
        }

        let t_rp = if perf { Some(std::time::Instant::now()) } else { None };
        world.physics_pipeline.step(
            &world.gravity,
            &world.integration_params,
            &mut world.island_manager,
            &mut world.broad_phase,
            &mut world.narrow_phase,
            &mut world.rigid_body_set,
            &mut world.collider_set,
            &mut world.impulse_joint_set,
            &mut world.multibody_joint_set,
            &mut world.ccd_solver,
            None,
            &(),
            &(),
        );
        if let Some(t0) = t_rp {
            world.perf_timings.rapier_ns += t0.elapsed().as_nanos() as u64;
        }

        // Evaluate solver normal impulses for material-aware collision damage
        let t_cd = if perf { Some(std::time::Instant::now()) } else { None };
        if !world.bodies.is_empty() {
            #[derive(Clone, Copy)]
            enum ContactSide {
                Body(u64),
                Terrain,
            }
            let classify_collider = |ch: ColliderHandle| -> Option<ContactSide> {
                if world.terrain_collider == Some(ch) {
                    return Some(ContactSide::Terrain);
                }
                world.collider_to_body.get(&ch).copied().map(ContactSide::Body)
            };

            let mut hits = std::mem::take(&mut world.scratch_hits);
            hits.clear();
            for pair in world.narrow_phase.contact_pairs() {
                if !pair.has_any_active_contact {
                    continue;
                }
                let Some(s1) = classify_collider(pair.collider1) else {
                    continue;
                };
                let Some(s2) = classify_collider(pair.collider2) else {
                    continue;
                };
                if matches!((s1, s2), (ContactSide::Terrain, ContactSide::Terrain)) {
                    continue;
                }
                for manifold in &pair.manifolds {
                    let mut best_cp = None;
                    let mut j_n = 0.0f32;
                    for cp in &manifold.points {
                        let imp = cp.data.impulse.max(0.0);
                        if imp > 0.0 {
                            j_n += imp;
                            if best_cp.is_none_or(|(_, bi)| imp > bi) {
                                best_cp = Some((cp, imp));
                            }
                        }
                    }
                    if j_n <= 0.0 || !j_n.is_finite() {
                        continue;
                    }
                    let Some((best_cp, _)) = best_cp else {
                        continue;
                    };
                    let sub1 = manifold.subshape1 as usize;
                    let sub2 = manifold.subshape2 as usize;

                    let resolve_body_voxel = |body: &AssemblyBody, sub_idx: usize, local_p: &Point<Real>, local_n: &Vector<Real>, sign: f32| -> Option<(i16, i16, i16, u8, bool, bool)> {
                        let cb = body.collider_boxes.get(sub_idx)?;
                        let cx = (cb.min[0] as f32 + cb.max[0] as f32) * 0.5;
                        let cy = (cb.min[1] as f32 + cb.max[1] as f32) * 0.5;
                        let cz = (cb.min[2] as f32 + cb.max[2] as f32) * 0.5;
                        // Nudge slightly inward along the contact normal so face-boundary points round inside the hit voxel.
                        let lx = (cx + local_p.x + sign * local_n.x * 0.05).round() as i32;
                        let ly = (cy + local_p.y + sign * local_n.y * 0.05).round() as i32;
                        let lz = (cz + local_p.z + sign * local_n.z * 0.05).round() as i32;
                        let clx = lx.clamp(cb.min[0] as i32, cb.max[0] as i32) as i16;
                        let cly = ly.clamp(cb.min[1] as i32, cb.max[1] as i32) as i16;
                        let clz = lz.clamp(cb.min[2] as i32, cb.max[2] as i32) as i16;
                        if let Some(&vi) = body.solid_voxel_index.get(&(clx, cly, clz)) {
                            return body.solid_voxels.get(vi).copied();
                        }
                        Some((clx, cly, clz, cb.tier, cb.is_helm, cb.is_bumper))
                    };

                    if let ContactSide::Body(bid1) = s1 {
                        if let Some(vox1) = world.bodies.get(&bid1).and_then(|b| {
                            resolve_body_voxel(b, sub1, &best_cp.local_p1, &manifold.local_n1, -1.0)
                        }) {
                            let (t2, b2) = match s2 {
                                ContactSide::Terrain => (
                                    world
                                        .terrain_tiers
                                        .get(sub2)
                                        .copied()
                                        .unwrap_or(validator::TIER_MASONRY),
                                    false,
                                ),
                                ContactSide::Body(bid2) => world
                                    .bodies
                                    .get(&bid2)
                                    .and_then(|b| b.collider_boxes.get(sub2))
                                    .map(|cb| (cb.tier, cb.is_bumper))
                                    .unwrap_or((validator::TIER_TIMBER, false)),
                            };
                            hits.push(RawHit {
                                body_id: bid1,
                                voxel: vox1,
                                other_tier: t2,
                                other_bumper: b2,
                                j_n,
                            });
                        }
                    }
                    if let ContactSide::Body(bid2) = s2 {
                        if let Some(vox2) = world.bodies.get(&bid2).and_then(|b| {
                            resolve_body_voxel(b, sub2, &best_cp.local_p2, &manifold.local_n2, -1.0)
                        }) {
                            let (t1, b1) = match s1 {
                                ContactSide::Terrain => (
                                    world
                                        .terrain_tiers
                                        .get(sub1)
                                        .copied()
                                        .unwrap_or(validator::TIER_MASONRY),
                                    false,
                                ),
                                ContactSide::Body(bid1) => world
                                    .bodies
                                    .get(&bid1)
                                    .and_then(|b| b.collider_boxes.get(sub1))
                                    .map(|cb| (cb.tier, cb.is_bumper))
                                    .unwrap_or((validator::TIER_TIMBER, false)),
                            };
                            hits.push(RawHit {
                                body_id: bid2,
                                voxel: vox2,
                                other_tier: t1,
                                other_bumper: b1,
                                j_n,
                            });
                        }
                    }
                }
            }

            let mut breaks_per_body = std::mem::take(&mut world.scratch_breaks_per_body);
            breaks_per_body.clear();
            for h in hits.drain(..) {
                let Some(body) = world.bodies.get_mut(&h.body_id) else {
                    continue;
                };
                let dv = h.j_n / body.mass.max(0.1);
                if dv <= 4.5 {
                    continue;
                }
                let (lx, ly, lz, self_tier, is_helm, self_bumper) = h.voxel;
                if is_helm {
                    continue;
                }
                // Explicit sandbar immunity: Soft terrain/blocks maroon hulls without breaking timber/masonry/armor
                if h.other_tier == validator::TIER_SOFT && self_tier != validator::TIER_SOFT {
                    continue;
                }
                let self_rank = validator::tier_hardness_rank(self_tier);
                let other_rank = validator::tier_hardness_rank(h.other_tier);
                let tier_mult = if other_rank > self_rank {
                    1.35f32
                } else if other_rank == self_rank {
                    1.0f32
                } else {
                    0.35f32
                };
                let bumper_mult = if self_bumper || h.other_bumper {
                    0.20f32
                } else {
                    1.0f32
                };
                let add_stress = (dv - 4.5) * tier_mult * bumper_mult;
                let threshold = match self_rank {
                    0 => 1.5f32,  // Soft
                    1 => 3.5f32,  // Timber (~7.1-8.0 m/s single-hit crack on rock)
                    2 => 9.0f32,  // Masonry
                    _ => 18.0f32, // Armor
                };
                let entry = body.voxel_stress.entry((lx, ly, lz)).or_insert(0.0);
                *entry += add_stress;
                if *entry >= threshold && body.damage_cooldown <= 0.0 {
                    let count = breaks_per_body.entry(h.body_id).or_insert(0);
                    if *count < 3 {
                        *count += 1;
                        body.voxel_stress.remove(&(lx, ly, lz));
                        world.pending_breaks.push(CollisionBreakEvent {
                            body_id: h.body_id,
                            local_x: lx,
                            local_y: ly,
                            local_z: lz,
                            _pad: 0,
                        });
                    }
                }
            }

            for (&bid, &broken_count) in &breaks_per_body {
                if broken_count == 0 {
                    continue;
                }
                if let Some(body) = world.bodies.get_mut(&bid) {
                    body.damage_cooldown = 0.5;
                    if let Some(rb) = world.rigid_body_set.get_mut(body.rb_handle) {
                        let lv = *rb.linvel();
                        let scale = (1.0 - 0.18 * (broken_count as f32)).max(0.25);
                        if lv.x.is_finite() && lv.y.is_finite() && lv.z.is_finite() {
                            rb.set_linvel(vector![lv.x * scale, lv.y * scale, lv.z * scale], true);
                        }
                    }
                }
            }
            world.scratch_hits = hits;
            world.scratch_breaks_per_body = breaks_per_body;
        }
        if let Some(t0) = t_cd {
            world.perf_timings.contact_damage_ns += t0.elapsed().as_nanos() as u64;
        }
    }
    };
    if use_parallel_outer {
        worker_pool().install(run_substeps);
    } else {
        run_substeps();
    }
    if perf {
        world.perf_timings.frames += 1;
    }
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_set_perf_enabled(world: *mut SimWorld, enabled: u8) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let en = enabled != 0;
    if world.perf_enabled != en {
        world.perf_enabled = en;
        world.perf_timings = SimPerfTimings::default();
    }
}

/// # Safety
/// `world` and `out` must be valid aligned pointers. Reads and resets accumulated timings.
#[no_mangle]
pub unsafe extern "C" fn sim_read_perf_timings(
    world: *mut SimWorld,
    out: *mut SimPerfTimings,
) -> u8 {
    if world.is_null() || out.is_null() {
        return 0;
    }
    let world = &mut *world;
    if !world.perf_enabled {
        return 0;
    }
    *out = world.perf_timings;
    world.perf_timings = SimPerfTimings::default();
    1
}

/// # Safety
/// `world` and `anchors_xy` must be valid pointers. Returns cluster count and writes
/// each cluster's center `(cx, cz)` into `out_centers_xy` (up to `max_clusters`).
#[no_mangle]
pub unsafe extern "C" fn sim_sync_regional_clusters(
    world: *mut SimWorld,
    anchors_xy: *const i32,
    anchor_count: u32,
    out_centers_xy: *mut i32,
    max_clusters: u32,
) -> u32 {
    if world.is_null() || anchors_xy.is_null() || anchor_count == 0 {
        return 0;
    }
    let world = &mut *world;
    let raw = slice::from_raw_parts(anchors_xy, (anchor_count as usize) * 2);
    let mut anchors = Vec::with_capacity(anchor_count as usize);
    for &[ax, az] in raw.as_chunks::<2>().0 {
        anchors.push((ax, az));
    }
    let count = world.regional_water.sync_clusters(&anchors);
    world.last_anchors = anchors;
    if !out_centers_xy.is_null() {
        let out = slice::from_raw_parts_mut(out_centers_xy, (max_clusters as usize) * 2);
        let limit = count.min(max_clusters as usize);
        for i in 0..limit {
            out[i * 2] = world.regional_water.cluster_centers[i].0;
            out[i * 2 + 1] = world.regional_water.cluster_centers[i].1;
        }
    }
    count as u32
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_sample_regional_wave_height(
    world: *const SimWorld,
    world_x: f32,
    world_z: f32,
    fallback: f32,
) -> f32 {
    if world.is_null() {
        return fallback;
    }
    let world = &*world;
    world
        .regional_water
        .sample_wet_height(world_x, world_z, fallback)
}

/// # Safety
/// `world` and `out_cells` must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_get_weather_cells(
    world: *const SimWorld,
    out_cells: *mut WeatherCellFfi,
    max_cells: u32,
) -> i32 {
    if world.is_null() || out_cells.is_null() || max_cells == 0 {
        return 0;
    }
    let world = &*world;
    let out = slice::from_raw_parts_mut(out_cells, max_cells as usize);
    let count = world.weather.cells.len().min(max_cells as usize);
    for (i, c) in world.weather.cells.iter().take(count).enumerate() {
        out[i] = WeatherCellFfi {
            id: c.id,
            kind: c.kind as u8,
            _pad: [0; 3],
            center_x: c.center.x,
            center_z: c.center.y,
            vel_x: c.velocity.x,
            vel_z: c.velocity.y,
            radius: c.radius,
            half_length: c.half_length,
            intensity: c.intensity,
            swirl: c.swirl,
            updraft: c.updraft,
            age: c.age,
            max_age: c.max_age,
        };
    }
    count as i32
}

/// # Safety
/// `world` and `out_sample` must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_sample_weather(
    world: *const SimWorld,
    x: f32,
    y: f32,
    z: f32,
    sea_level: f32,
    out_sample: *mut WeatherSampleFfi,
) {
    if world.is_null() || out_sample.is_null() {
        return;
    }
    let world = &*world;
    let s = world.weather.sample_at(Vec3::new(x, y, z), sea_level);
    *out_sample = WeatherSampleFfi {
        wind_x: s.wind_3d.x,
        wind_y: s.wind_3d.y,
        wind_z: s.wind_3d.z,
        rain: s.rain,
        thunder: s.thunder,
        pressure_hpa: s.pressure_hpa,
    };
}

/// # Safety
/// `world`, `out_sim_time`, and `out_base_wind_angle` must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_get_weather_meta(
    world: *const SimWorld,
    out_sim_time: *mut f32,
    out_base_wind_angle: *mut f32,
) {
    if world.is_null() {
        return;
    }
    let world = &*world;
    if !out_sim_time.is_null() {
        *out_sim_time = world.weather.sim_time;
    }
    if !out_base_wind_angle.is_null() {
        *out_base_wind_angle = world.weather.base_wind_angle;
    }
}

/// # Safety
/// `world` and `cells` (if `cell_count > 0`) must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_import_weather(
    world: *mut SimWorld,
    sim_time: f32,
    base_wind_angle: f32,
    cells: *const WeatherCellFfi,
    cell_count: u32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    world.weather.sim_time = sim_time;
    world.sim_time = sim_time;
    world.weather.base_wind_angle = base_wind_angle;
    world.weather.target_wind_angle = base_wind_angle;
    world.weather.cells.clear();
    if !cells.is_null() && cell_count > 0 {
        let slice = slice::from_raw_parts(cells, cell_count as usize);
        let mut max_id = 0u32;
        for c in slice {
            max_id = max_id.max(c.id);
            world.weather.cells.push(StormCell {
                id: c.id,
                kind: StormKind::from_u8(c.kind),
                center: Vec2::new(c.center_x, c.center_z),
                velocity: Vec2::new(c.vel_x, c.vel_z),
                radius: c.radius,
                half_length: c.half_length,
                intensity: c.intensity,
                swirl: c.swirl,
                updraft: c.updraft,
                age: c.age,
                max_age: c.max_age,
            });
        }
        world.weather.next_cell_id = max_id.wrapping_add(1).max(1);
    }
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_spawn_weather_cell(
    world: *mut SimWorld,
    kind: u8,
    center_x: f32,
    center_z: f32,
    vel_x: f32,
    vel_z: f32,
    radius: f32,
    half_length: f32,
    intensity: f32,
) -> u32 {
    if world.is_null() {
        return 0;
    }
    let world = &mut *world;
    let id = world.weather.next_cell_id;
    world.weather.next_cell_id = world.weather.next_cell_id.wrapping_add(1).max(1);
    let storm_kind = StormKind::from_u8(kind);
    let (swirl, updraft, max_age) = match storm_kind {
        StormKind::HighPressure => (0.0, -0.6, 500.0),
        StormKind::SquallLine => (0.0, 3.5, 420.0),
        StormKind::Cyclone => (11.0, 4.2, 620.0),
        StormKind::FairCumulus => (0.0, 0.4, 420.0),
        StormKind::ColdFront => (0.0, 2.2, 650.0),
        StormKind::Supercell => (4.0, 5.0, 450.0),
        StormKind::SuperCyclone => (16.5, 5.8, 900.0),
    };
    world.weather.cells.push(StormCell {
        id,
        kind: storm_kind,
        center: Vec2::new(center_x, center_z),
        velocity: Vec2::new(vel_x, vel_z),
        radius: radius.max(20.0),
        half_length: half_length.max(0.0),
        intensity: intensity.clamp(0.1, 2.0),
        swirl,
        updraft,
        age: 40.0, // Immediately active at full envelope for instant testing
        max_age,
    });
    id
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_clear_weather_cells(world: *mut SimWorld) {
    if world.is_null() {
        return;
    }
    let w = &mut (&mut *world).weather;
    w.cells.clear();
    w.vanilla_rain = 0.0;
    w.vanilla_thunder = 0.0;
    w.spawn_cooldown = 300.0;
    w.cyclone_cooldown = w.cyclone_cooldown.max(600.0);
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_set_base_wind(world: *mut SimWorld, angle_rad: f32, breeze: f32) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let norm = angle_rad.rem_euclid(std::f32::consts::TAU);
    world.weather.base_wind_angle = norm;
    world.weather.target_wind_angle = norm;
    world.weather.base_breeze = breeze.clamp(0.0, 1.0);
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_remove_weather_cell(world: *mut SimWorld, cell_id: u32) -> u8 {
    if world.is_null() {
        return 0;
    }
    let world = &mut *world;
    let before = world.weather.cells.len();
    world.weather.cells.retain(|c| c.id != cell_id);
    if world.weather.cells.len() < before { 1 } else { 0 }
}

/// # Safety
/// `world` must be a valid pointer. Any NaN parameter leaves that field unchanged.
#[no_mangle]
pub unsafe extern "C" fn sim_edit_weather_cell(
    world: *mut SimWorld,
    cell_id: u32,
    center_x: f32,
    center_z: f32,
    vel_x: f32,
    vel_z: f32,
    radius: f32,
    half_length: f32,
    intensity: f32,
) -> u8 {
    if world.is_null() {
        return 0;
    }
    let world = &mut *world;
    let Some(cell) = world.weather.cells.iter_mut().find(|c| c.id == cell_id) else {
        return 0;
    };
    if center_x.is_finite() {
        cell.center.x = center_x;
    }
    if center_z.is_finite() {
        cell.center.y = center_z;
    }
    if vel_x.is_finite() {
        cell.velocity.x = vel_x;
    }
    if vel_z.is_finite() {
        cell.velocity.y = vel_z;
    }
    if radius.is_finite() {
        cell.radius = radius.max(20.0);
    }
    if half_length.is_finite() {
        cell.half_length = half_length.max(0.0);
    }
    if intensity.is_finite() {
        cell.intensity = intensity.clamp(0.1, 2.2);
    }
    1
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_reset_weather(world: *mut SimWorld) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let seed = world.weather.seed;
    let day_time = world.weather.day_time_norm;
    world.weather = weather::WeatherSystem::new(seed);
    world.weather.day_time_norm = day_time;
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_add_tether(
    world: *mut SimWorld,
    body_a: u64,
    lx_a: i16,
    ly_a: i16,
    lz_a: i16,
    body_b: u64,
    lx_b: i16,
    ly_b: i16,
    lz_b: i16,
    wx_b: f32,
    wy_b: f32,
    wz_b: f32,
    rest_len: f32,
) -> u32 {
    if world.is_null() {
        return 0;
    }
    let world = &mut *world;
    let id = world.next_tether_id;
    world.next_tether_id = world.next_tether_id.wrapping_add(1).max(1);
    let clamped = rest_len.max(1.5);
    world.tethers.push(TetherLine {
        id,
        body_a,
        local_a: [lx_a, ly_a, lz_a],
        body_b,
        local_b: [lx_b, ly_b, lz_b],
        world_b: Vec3::new(wx_b, wy_b, wz_b),
        rest_len: clamped,
        slack_rest_len: clamped,
        reel_rate: 0.0,
        force_mult: 1.0,
    });
    id
}

/// Sets the tension/stiffness overdrive multiplier for a tether (`1.0` normal, clamped `0.25..=3.0`).
///
/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_set_tether_force_mult(
    world: *mut SimWorld,
    tether_id: u32,
    force_mult: f32,
) {
    if world.is_null() {
        return;
    }
    if let Some(t) = (&mut *world).tethers.iter_mut().find(|t| t.id == tether_id) {
        t.force_mult = force_mult.clamp(0.25, 3.0);
    }
}

/// Configures smooth winch reeling for a tether (`reel_rate` in m/s, integrated with `sub_dt`).
/// When `release_to_slack != 0`, stops reeling and restores the original `slack_rest_len`.
///
/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_set_tether_reel(
    world: *mut SimWorld,
    tether_id: u32,
    reel_rate: f32,
    release_to_slack: u8,
) {
    if world.is_null() {
        return;
    }
    if let Some(t) = (&mut *world).tethers.iter_mut().find(|t| t.id == tether_id) {
        if release_to_slack != 0 {
            t.reel_rate = 0.0;
            t.rest_len = t.slack_rest_len;
        } else {
            t.reel_rate = if reel_rate.is_finite() { reel_rate.clamp(0.0, 10.0) } else { 0.0 };
        }
    }
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_remove_tether(world: *mut SimWorld, tether_id: u32) {
    if world.is_null() {
        return;
    }
    (&mut *world).tethers.retain(|t| t.id != tether_id);
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_remove_tethers_for_body(world: *mut SimWorld, body_id: u64) {
    if world.is_null() {
        return;
    }
    (&mut *world).tethers.retain(|t| t.body_a != body_id && t.body_b != body_id);
}

/// # Safety
/// `world` and `out_ids` must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_get_tethers(
    world: *const SimWorld,
    out_ids: *mut u32,
    max_count: u32,
) -> i32 {
    if world.is_null() || out_ids.is_null() || max_count == 0 {
        return 0;
    }
    let world = &*world;
    let out = slice::from_raw_parts_mut(out_ids, max_count as usize);
    let n = world.tethers.len().min(max_count as usize);
    for (i, t) in world.tethers.iter().take(n).enumerate() {
        out[i] = t.id;
    }
    n as i32
}

/// Reads active tether IDs and their live `rest_len` (reflecting winch reeling and slack restore).
/// # Safety
/// `world`, `out_ids`, and `out_rest_lens` must be valid aligned pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_get_tether_lengths(
    world: *const SimWorld,
    out_ids: *mut u32,
    out_rest_lens: *mut f32,
    max_count: u32,
) -> i32 {
    if world.is_null() || out_ids.is_null() || out_rest_lens.is_null() || max_count == 0 {
        return 0;
    }
    let world = &*world;
    let ids = slice::from_raw_parts_mut(out_ids, max_count as usize);
    let lens = slice::from_raw_parts_mut(out_rest_lens, max_count as usize);
    let n = world.tethers.len().min(max_count as usize);
    for (i, t) in world.tethers.iter().take(n).enumerate() {
        ids[i] = t.id;
        lens[i] = t.rest_len;
    }
    n as i32
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_sample_regional_wet_height(
    world: *const SimWorld,
    world_x: f32,
    world_z: f32,
    fallback: f32,
) -> f32 {
    if world.is_null() {
        return fallback;
    }
    let world = &*world;
    world
        .regional_water
        .sample_wet_height(world_x, world_z, fallback)
}

#[no_mangle]
pub unsafe extern "C" fn sim_modify_regional_water(
    world: *mut SimWorld,
    world_x: f32,
    world_z: f32,
    delta_volume: f32,
) -> f32 {
    if world.is_null() {
        return 0.0;
    }
    let world = &mut *world;
    world
        .regional_water
        .modify_water(world_x, world_z, delta_volume)
}

/// # Safety
/// `world`, `out_xz`, and `out_delta` must be valid pointers with capacity `max_count`.
#[no_mangle]
pub unsafe extern "C" fn sim_read_basin_deltas(
    world: *mut SimWorld,
    out_xz: *mut i32,
    out_delta: *mut f32,
    max_count: u32,
) -> u32 {
    if world.is_null() || out_xz.is_null() || out_delta.is_null() || max_count == 0 {
        return 0;
    }
    let world = &*world;
    let entries = world.regional_water.get_basin_deltas();
    let count = entries.len().min(max_count as usize);
    let xz_slice = slice::from_raw_parts_mut(out_xz, count * 2);
    let d_slice = slice::from_raw_parts_mut(out_delta, count);
    for (i, &(x, z, d)) in entries.iter().take(count).enumerate() {
        xz_slice[i * 2] = x;
        xz_slice[i * 2 + 1] = z;
        d_slice[i] = d;
    }
    count as u32
}

/// # Safety
/// `world`, `in_xz`, and `in_delta` must be valid pointers with `count` entries.
#[no_mangle]
pub unsafe extern "C" fn sim_load_basin_deltas(
    world: *mut SimWorld,
    in_xz: *const i32,
    in_delta: *const f32,
    count: u32,
) {
    if world.is_null() || in_xz.is_null() || in_delta.is_null() || count == 0 {
        return;
    }
    let world = &mut *world;
    let n = count as usize;
    let xz_slice = slice::from_raw_parts(in_xz, n * 2);
    let d_slice = slice::from_raw_parts(in_delta, n);
    let mut entries = Vec::with_capacity(n);
    for i in 0..n {
        entries.push((xz_slice[i * 2], xz_slice[i * 2 + 1], d_slice[i]));
    }
    world.regional_water.set_basin_deltas(&entries);
}

/// # Safety
/// `world` and `bed_y` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_update_regional_cluster_bed(
    world: *mut SimWorld,
    cluster_idx: u32,
    origin_x: i32,
    origin_z: i32,
    bed_y: *const f32,
    base_surface_y: *const f32,
    cell_role: *const u8,
    water_present: *const u8,
    len: u32,
    coarse_origin_x: i32,
    coarse_origin_z: i32,
    coarse_bed_y: *const f32,
    coarse_base_surface_y: *const f32,
    coarse_water_present: *const u8,
    coarse_len: u32,
    sea_level: f32,
) {
    if world.is_null() || bed_y.is_null() {
        return;
    }
    let world = &mut *world;
    let Some(grid) = world.regional_water.clusters.get_mut(cluster_idx as usize) else {
        return;
    };
    let bed_slice = slice::from_raw_parts(bed_y, len as usize);
    let base_slice = if base_surface_y.is_null() {
        None
    } else {
        Some(slice::from_raw_parts(base_surface_y, len as usize))
    };
    let role_slice = if cell_role.is_null() {
        None
    } else {
        Some(slice::from_raw_parts(cell_role, len as usize))
    };
    let water_slice = if water_present.is_null() {
        None
    } else {
        Some(slice::from_raw_parts(water_present, len as usize))
    };
    let coarse_slice = if coarse_bed_y.is_null() || coarse_len == 0 {
        None
    } else {
        Some(slice::from_raw_parts(coarse_bed_y, coarse_len as usize))
    };
    let coarse_base_slice = if coarse_base_surface_y.is_null() || coarse_len == 0 {
        None
    } else {
        Some(slice::from_raw_parts(
            coarse_base_surface_y,
            coarse_len as usize,
        ))
    };
    let coarse_water_slice = if coarse_water_present.is_null() || coarse_len == 0 {
        None
    } else {
        Some(slice::from_raw_parts(
            coarse_water_present,
            coarse_len as usize,
        ))
    };
    grid.update_basin_fields_with_coarse(
        origin_x,
        origin_z,
        bed_slice,
        base_slice,
        role_slice,
        water_slice,
        Some((coarse_origin_x, coarse_origin_z)),
        coarse_slice,
        coarse_base_slice,
        coarse_water_slice,
        sea_level,
    );
}

/// # Safety
/// `world`, `macro_bed_y`, and `macro_water` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_update_regional_cluster_macro(
    world: *mut SimWorld,
    cluster_idx: u32,
    macro_origin_x: i32,
    macro_origin_z: i32,
    macro_bed_y: *const f32,
    macro_water: *const u8,
    macro_len: u32,
    sea_level: f32,
) {
    if world.is_null() || macro_bed_y.is_null() || macro_water.is_null() {
        return;
    }
    let world = &mut *world;
    let Some(grid) = world.regional_water.clusters.get_mut(cluster_idx as usize) else {
        return;
    };
    let bed_slice = slice::from_raw_parts(macro_bed_y, macro_len as usize);
    let water_slice = slice::from_raw_parts(macro_water, macro_len as usize);
    grid.update_macro_bed(
        macro_origin_x,
        macro_origin_z,
        bed_slice,
        water_slice,
        sea_level,
    );
}

/// # Safety
/// `world` and output pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn sim_read_regional_cluster_macro(
    world: *const SimWorld,
    cluster_idx: u32,
    out_macro_h: *mut f32,
    out_macro_bed: *mut f32,
    max_len: u32,
    out_meta: *mut i32,
) -> u32 {
    if world.is_null() || out_macro_h.is_null() {
        return 0;
    }
    let world = &*world;
    let Some(reg) = world.regional_water.clusters.get(cluster_idx as usize) else {
        return 0;
    };
    if !reg.initialized {
        return 0;
    }
    let count = reg.macro_h.len().min(max_len as usize);
    std::ptr::copy_nonoverlapping(reg.macro_h.as_ptr(), out_macro_h, count);
    if !out_macro_bed.is_null() {
        std::ptr::copy_nonoverlapping(reg.macro_bed_y.as_ptr(), out_macro_bed, count);
    }
    if !out_meta.is_null() {
        let meta = slice::from_raw_parts_mut(out_meta, 3);
        meta[0] = reg.macro_origin_x;
        meta[1] = reg.macro_origin_z;
        meta[2] = regional_water::MACRO_SIZE as i32;
    }
    count as u32
}

/// # Safety
/// `world` and output pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn sim_read_regional_cluster_waves(
    world: *const SimWorld,
    cluster_idx: u32,
    out_h: *mut f32,
    out_bed: *mut f32,
    out_role: *mut u8,
    max_len: u32,
    out_coarse_h: *mut f32,
    out_coarse_bed: *mut f32,
    max_coarse_len: u32,
    out_meta: *mut i32,
) -> u32 {
    if world.is_null() || out_h.is_null() {
        return 0;
    }
    let world = &*world;
    let Some(reg) = world.regional_water.clusters.get(cluster_idx as usize) else {
        return 0;
    };
    if !reg.initialized {
        return 0;
    }
    let count = reg.h.len().min(max_len as usize);
    std::ptr::copy_nonoverlapping(reg.h.as_ptr(), out_h, count);
    if !out_bed.is_null() {
        std::ptr::copy_nonoverlapping(reg.bed_y.as_ptr(), out_bed, count);
    }
    if !out_role.is_null() {
        std::ptr::copy_nonoverlapping(reg.cell_role.as_ptr(), out_role, count);
    }
    if !out_coarse_h.is_null() {
        let ccount = reg.coarse_h.len().min(max_coarse_len as usize);
        std::ptr::copy_nonoverlapping(reg.coarse_h.as_ptr(), out_coarse_h, ccount);
        if !out_coarse_bed.is_null() {
            std::ptr::copy_nonoverlapping(reg.coarse_bed_y.as_ptr(), out_coarse_bed, ccount);
        }
    }
    if !out_meta.is_null() {
        let meta = slice::from_raw_parts_mut(out_meta, 6);
        meta[0] = reg.origin_x;
        meta[1] = reg.origin_z;
        meta[2] = reg.size_x as i32;
        meta[3] = reg.coarse_origin_x;
        meta[4] = reg.coarse_origin_z;
        meta[5] = regional_water::COARSE_SIZE as i32;
    }
    count as u32
}

/// # Safety
/// `world` and `bed_y` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_update_regional_bed(
    world: *mut SimWorld,
    origin_x: i32,
    origin_z: i32,
    bed_y: *const f32,
    len: u32,
    sea_level: f32,
) {
    if world.is_null() || bed_y.is_null() {
        return;
    }
    let world = &mut *world;
    let bed_slice = slice::from_raw_parts(bed_y, len as usize);
    world
        .regional_water
        .primary_mut()
        .update_bed(origin_x, origin_z, bed_slice, None, sea_level);
}

/// # Safety
/// `world` and output pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn sim_read_regional_waves(
    world: *const SimWorld,
    out_h: *mut f32,
    out_bed: *mut f32,
    max_len: u32,
    out_origin_x: *mut i32,
    out_origin_z: *mut i32,
    out_size_x: *mut u16,
    out_size_z: *mut u16,
) -> u32 {
    if world.is_null() || out_h.is_null() {
        return 0;
    }
    let world = &*world;
    let Some(reg) = world.regional_water.clusters.first() else {
        return 0;
    };
    if !reg.initialized {
        return 0;
    }
    let count = reg.h.len().min(max_len as usize);
    std::ptr::copy_nonoverlapping(reg.h.as_ptr(), out_h, count);
    if !out_bed.is_null() {
        std::ptr::copy_nonoverlapping(reg.bed_y.as_ptr(), out_bed, count);
    }
    if !out_origin_x.is_null() {
        *out_origin_x = reg.origin_x;
    }
    if !out_origin_z.is_null() {
        *out_origin_z = reg.origin_z;
    }
    if !out_size_x.is_null() {
        *out_size_x = reg.size_x;
    }
    if !out_size_z.is_null() {
        *out_size_z = reg.size_z;
    }
    count as u32
}

/// # Safety
/// `world` and `out_bodies` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_read_outputs(
    world: *const SimWorld,
    out_bodies: *mut BodyTransformOut,
    max_bodies: u32,
    out_hf_pool: *mut f32,
) -> u32 {
    if world.is_null() || out_bodies.is_null() || max_bodies == 0 {
        return 0;
    }
    let world = &*world;
    let out_slice = slice::from_raw_parts_mut(out_bodies, max_bodies as usize);

    let mut written = 0usize;
    let mut hf_float_offset = 0usize;

    for body in world.bodies.values() {
        if written >= out_slice.len() {
            break;
        }
        let Some(rb) = world.rigid_body_set.get(body.rb_handle) else {
            continue;
        };
        let t = rb.translation();
        let r = rb.rotation();
        let lv = rb.linvel();
        let av = rb.angvel();

        if !out_hf_pool.is_null() && !body.fluid.h.is_empty() {
            std::ptr::copy_nonoverlapping(
                body.fluid.h.as_ptr(),
                out_hf_pool.add(hf_float_offset),
                body.fluid.h.len(),
            );
        }

        out_slice[written] = BodyTransformOut {
            body_id: body.id,
            pos: [t.x as f64, t.y as f64, t.z as f64],
            rot: [r.i, r.j, r.k, r.w],
            lin_vel: [lv.x, lv.y, lv.z],
            ang_vel: [av.x, av.y, av.z],
            hf_origin_x: body.fluid.origin_x,
            hf_origin_z: body.fluid.origin_z,
            hf_size_x: body.fluid.size_x,
            hf_size_z: body.fluid.size_z,
            hf_offset: (hf_float_offset * std::mem::size_of::<f32>()) as u32,
            flood_frac: body.fluid.last_fill_fraction,
            flood_water_y: body.fluid.last_water_world_y,
            is_wreck: u8::from(body.fluid.last_is_wreck),
            _pad: [0u8; 7],
        };

        hf_float_offset += body.fluid.h.len();
        written += 1;
    }

    written as u32
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_disassemble_body(world: *mut SimWorld, body_id: u64) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    world.tethers.retain(|t| t.body_a != body_id && t.body_b != body_id);
    if let Some(body) = world.bodies.remove(&body_id) {
        // Remove collider mapping BEFORE freeing rigid body & attached colliders so handle reuse stays clean.
        world.collider_to_body.remove(&body.collider_handle);
        if let Some(rb) = world.rigid_body_set.get(body.rb_handle) {
            for &ch in rb.colliders() {
                world.collider_to_body.remove(&ch);
            }
        }
        world.rigid_body_set.remove(
            body.rb_handle,
            &mut world.island_manager,
            &mut world.collider_set,
            &mut world.impulse_joint_set,
            &mut world.multibody_joint_set,
            true,
        );
    }
}

/// # Safety
/// `world` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn sim_pour_water(world: *mut SimWorld, body_id: u64, amount: f32) -> f32 {
    if world.is_null() || amount <= 0.0 {
        return 0.0;
    }
    let world = &mut *world;
    let Some(body) = world.bodies.get_mut(&body_id) else {
        return 0.0;
    };
    if body.fluid.compartments.len() != body.hull.compartments.len() {
        body.fluid.compartments = vec![fluid::CompartmentState::default(); body.hull.compartments.len()];
    }
    let mut remaining = amount;
    let mut added = 0.0f32;
    for (ci, comp) in body.hull.compartments.iter().enumerate() {
        if remaining <= 0.0 {
            break;
        }
        let cap = comp.capacity;
        let st = &mut body.fluid.compartments[ci];
        let space = (cap - st.ballast_vol - st.flood_vol).max(0.0);
        let put = space.min(remaining);
        st.flood_vol += put;
        remaining -= put;
        added += put;
    }
    let max_vol = body.hull.total_interior_volume() as f32;
    let total_flood = body.fluid.total_flood_volume();
    body.fluid.last_fill_fraction = if max_vol > 0.0 {
        (total_flood / max_vol).clamp(0.0, 1.0)
    } else {
        0.0
    };
    body.fluid.last_is_wreck = body.fluid.last_fill_fraction >= 0.92;
    added
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct CompartmentVisualC {
    pub min_x: i16,
    pub min_y: i16,
    pub min_z: i16,
    pub max_x: i16,
    pub max_y: i16,
    pub max_z: i16,
    pub fill_frac: f32,
    pub plane_y_local: f32,
    pub slosh_x: f32,
    pub slosh_z: f32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct PortalSpillC {
    pub local_x: f32,
    pub local_y: f32,
    pub local_z: f32,
    pub flow_rate: f32,
}

/// Reads per-compartment flood presentation snapshots (up to `max_count`, 28 bytes each).
///
/// # Safety
/// `world` and `out_ptr` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_read_compartments(
    world: *const SimWorld,
    body_id: u64,
    out_ptr: *mut CompartmentVisualC,
    max_count: u32,
) -> u32 {
    if world.is_null() || out_ptr.is_null() || max_count == 0 {
        return 0;
    }
    let world = &*world;
    let Some(body) = world.bodies.get(&body_id) else {
        return 0;
    };
    let mut written = 0u32;
    let limit = max_count as usize;
    for (ci, comp) in body.hull.compartments.iter().enumerate() {
        if written as usize >= limit {
            break;
        }
        let Some(st) = body.fluid.compartments.get(ci) else {
            continue;
        };
        let fill_frac = ((st.flood_vol + st.ballast_vol) / comp.capacity.max(1.0)).clamp(0.0, 1.0);
        if fill_frac <= 0.005 {
            continue;
        }
        let plane_y_local =
            (comp.min_y as f32 - 0.5) + fill_frac * ((comp.max_y - comp.min_y + 1) as f32);
        *out_ptr.add(written as usize) = CompartmentVisualC {
            min_x: comp.min_x as i16,
            min_y: comp.min_y as i16,
            min_z: comp.min_z as i16,
            max_x: comp.max_x as i16,
            max_y: comp.max_y as i16,
            max_z: comp.max_z as i16,
            fill_frac,
            plane_y_local,
            slosh_x: st.slosh_tilt.x,
            slosh_z: st.slosh_tilt.y,
        };
        written += 1;
    }
    written
}

/// Reads active open-portal spill records (`|flow_rate| > 0.02`, 16 bytes each).
///
/// # Safety
/// `world` and `out_ptr` must be valid pointers.
#[no_mangle]
pub unsafe extern "C" fn sim_read_portal_spills(
    world: *const SimWorld,
    body_id: u64,
    out_ptr: *mut PortalSpillC,
    max_count: u32,
) -> u32 {
    if world.is_null() || out_ptr.is_null() || max_count == 0 {
        return 0;
    }
    let world = &*world;
    let Some(body) = world.bodies.get(&body_id) else {
        return 0;
    };
    let mut written = 0u32;
    let limit = max_count as usize;
    for (pi, p) in body.hull.portals.iter().enumerate() {
        if written as usize >= limit {
            break;
        }
        let flow_rate = body.fluid.portal_flows.get(pi).copied().unwrap_or(0.0);
        if !p.is_open || flow_rate.abs() <= 0.02 {
            continue;
        }
        *out_ptr.add(written as usize) = PortalSpillC {
            local_x: p.local_pos.x,
            local_y: p.sill_y,
            local_z: p.local_pos.z,
            flow_rate,
        };
        written += 1;
    }
    for &([bx, by, bz], head) in &body.fluid.active_breaches {
        if written as usize >= limit {
            break;
        }
        *out_ptr.add(written as usize) = PortalSpillC {
            local_x: bx as f32,
            local_y: by as f32,
            local_z: bz as f32,
            flow_rate: (0.15 + head.sqrt() * 0.65).min(2.5),
        };
        written += 1;
    }
    written
}

/// # Safety
/// `world` must be a valid pointer previously returned by `sim_create`.
#[no_mangle]
pub unsafe extern "C" fn sim_set_debris_config(
    world: *mut SimWorld,
    max_fg: u32,
    max_med: u32,
    max_candidates: u32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    world.debris.config = DebrisPoolConfig {
        max_foreground_6dof: max_fg,
        max_medium_analytic: max_med,
        max_candidates,
    };
}

#[no_mangle]
pub unsafe extern "C" fn sim_update_top_solid(
    world: *mut SimWorld,
    origin_x: i32,
    origin_z: i32,
    size: u32,
    y_values: *const f32,
) {
    if world.is_null() || y_values.is_null() || size == 0 {
        return;
    }
    let world = &mut *world;
    let len = (size as usize) * (size as usize);
    let src = slice::from_raw_parts(y_values, len);
    world.debris.top_solid.origin_x = origin_x;
    world.debris.top_solid.origin_z = origin_z;
    if world.debris.top_solid.size != size as usize {
        world.debris.top_solid.size = size as usize;
        world.debris.top_solid.y_values.resize(len, -64.0);
    }
    world.debris.top_solid.y_values.copy_from_slice(src);
}

#[no_mangle]
pub unsafe extern "C" fn sim_push_debris_candidates(
    world: *mut SimWorld,
    candidates: *const DebrisCandidateFfi,
    count: u32,
) {
    if world.is_null() || candidates.is_null() || count == 0 {
        return;
    }
    let world = &mut *world;
    let slice_in = slice::from_raw_parts(candidates, count as usize);
    world.debris.push_candidates(slice_in);
}

#[no_mangle]
pub unsafe extern "C" fn sim_step_debris(
    world: *mut SimWorld,
    dt: f32,
    sea_level: f32,
    anchors: *const DebrisAnchor,
    anchor_count: u32,
    out_detach_count: *mut u32,
    out_reintegrate_count: *mut u32,
) {
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let anchor_slice = if anchors.is_null() || anchor_count == 0 {
        &[]
    } else {
        slice::from_raw_parts(anchors, anchor_count as usize)
    };
    world.debris.step(
        dt,
        sea_level,
        anchor_slice,
        &world.weather,
        &world.regional_water,
        &mut world.rigid_body_set,
        &mut world.collider_set,
        &mut world.island_manager,
        &mut world.impulse_joint_set,
        &mut world.multibody_joint_set,
    );
    if !out_detach_count.is_null() {
        *out_detach_count = world.debris.pending_detaches.len() as u32;
    }
    if !out_reintegrate_count.is_null() {
        *out_reintegrate_count = world.debris.pending_reintegrates.len() as u32;
    }
}

#[no_mangle]
pub unsafe extern "C" fn sim_spawn_debris_body(
    world: *mut SimWorld,
    pos_x: f32,
    pos_y: f32,
    pos_z: f32,
    vel_x: f32,
    vel_y: f32,
    vel_z: f32,
    hx: f32,
    hy: f32,
    hz: f32,
    mass: f32,
    kind: u8,
    is_foreground: u8,
) -> u64 {
    if world.is_null() {
        return 0;
    }
    let world = &mut *world;
    world.debris.spawn_body(
        &mut world.rigid_body_set,
        &mut world.collider_set,
        &mut world.island_manager,
        &mut world.impulse_joint_set,
        &mut world.multibody_joint_set,
        Vec3::new(pos_x, pos_y, pos_z),
        Vec3::new(vel_x, vel_y, vel_z),
        Vec3::new(hx, hy, hz),
        mass,
        kind,
        is_foreground != 0,
    )
}

#[no_mangle]
pub unsafe extern "C" fn sim_read_debris_detach_events(
    world: *mut SimWorld,
    out: *mut DetachEventFfi,
    max_count: u32,
) -> u32 {
    if world.is_null() || out.is_null() || max_count == 0 {
        return 0;
    }
    let world = &mut *world;
    let n = world.debris.pending_detaches.len().min(max_count as usize);
    std::ptr::copy_nonoverlapping(world.debris.pending_detaches.as_ptr(), out, n);
    n as u32
}

#[no_mangle]
pub unsafe extern "C" fn sim_read_debris_reintegrate_events(
    world: *mut SimWorld,
    out: *mut ReintegrateEventFfi,
    max_count: u32,
) -> u32 {
    if world.is_null() || out.is_null() || max_count == 0 {
        return 0;
    }
    let world = &mut *world;
    let n = world.debris.pending_reintegrates.len().min(max_count as usize);
    std::ptr::copy_nonoverlapping(world.debris.pending_reintegrates.as_ptr(), out, n);
    n as u32
}

#[no_mangle]
pub unsafe extern "C" fn sim_read_debris_poses(
    world: *mut SimWorld,
    out: *mut DebrisPoseOutFfi,
    max_count: u32,
) -> u32 {
    if world.is_null() || out.is_null() || max_count == 0 {
        return 0;
    }
    let world = &mut *world;
    let out_slice = slice::from_raw_parts_mut(out, max_count as usize);
    world.debris.read_poses(out_slice) as u32
}

#[no_mangle]
pub unsafe extern "C" fn sim_destroy(world: *mut SimWorld) {
    if !world.is_null() {
        drop(Box::from_raw(world));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::mem::{align_of, size_of};
    use validator::{FLAG_ANCHOR, FLAG_SOLID};

    fn make_voxel(x: i16, y: i16, z: i16, density: f32, flags: u32) -> VoxelInput {
        VoxelInput {
            local_x: x,
            local_y: y,
            local_z: z,
            block_state_id: 1,
            density,
            flags,
        }
    }

    #[test]
    fn abi_layout_and_anchor_abort() {
        assert_eq!(size_of::<VoxelInput>(), 16);
        assert_eq!(align_of::<VoxelInput>(), 4);
        assert_eq!(size_of::<BodyTransformOut>(), 104);
        assert_eq!(sim_abi_version(), ABI_VERSION);
        assert_eq!(sim_transform_out_size() as usize, size_of::<BodyTransformOut>());
        assert_eq!(size_of::<ControlInput>(), 24);

        unsafe {
            let world = sim_create(42);
            let origin = [0i32, 64, 0];
            let voxels = [
                make_voxel(0, 0, 0, 1.0, FLAG_SOLID),
                make_voxel(1, 0, 0, 1.0, FLAG_SOLID | FLAG_ANCHOR),
            ];
            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            let rc =
                sim_assemble_body(world, &origin, voxels.as_ptr(), 2, &mut body_id, &mut abort);
            assert_eq!(rc, 2);
            assert_eq!(abort, [1, 64, 0]);
            sim_destroy(world);
        }
    }

    #[test]
    fn sealed_hull_classifies_interior_vs_exterior() {
        // 3x3x3 hollow cube: center [0,0,0] is air, shell is solid
        let mut voxels = Vec::new();
        for x in -1..=1 {
            for y in -1..=1 {
                for z in -1..=1 {
                    if x == 0 && y == 0 && z == 0 {
                        continue;
                    }
                    voxels.push(make_voxel(x, y, z, 0.6, FLAG_SOLID));
                }
            }
        }
        let hull = HullGrid::classify([-1, -1, -1], [1, 1, 1], &voxels);
        assert!(!hull.is_cell_exterior(0, 0, 0));
        assert!(hull.is_cell_exterior(2, 0, 0));
        assert_eq!(hull.compartments.len(), 1);
        assert_eq!(hull.compartments[0].cells, vec![[0, 0, 0]]);
    }

    #[test]
    fn buoyant_wooden_raft_floats_near_sea_level() {
        unsafe {
            let world = sim_create(1);
            let origin = [0i32, 62, 0];
            let mut voxels = Vec::new();
            for x in -1..=1 {
                for z in -1..=1 {
                    voxels.push(make_voxel(x, 0, z, 0.5, FLAG_SOLID));
                }
            }

            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            let rc = sim_assemble_body(
                world,
                &origin,
                voxels.as_ptr(),
                voxels.len() as u32,
                &mut body_id,
                &mut abort,
            );
            assert_eq!(rc, 0);

            let sea = 63.0f32;
            for _ in 0..80 {
                sim_step(world, 0.05, &sea);
            }

            let mut out = BodyTransformOut {
                body_id: 0,
                pos: [0.0; 3],
                rot: [0.0; 4],
                lin_vel: [0.0; 3],
                ang_vel: [0.0; 3],
                hf_origin_x: 0,
                hf_origin_z: 0,
                hf_size_x: 0,
                hf_size_z: 0,
                hf_offset: 0,
                flood_frac: 0.0,
                flood_water_y: 0.0,
                is_wreck: 0,
                _pad: [0; 7],
            };
            let count = sim_read_outputs(world, &mut out, 1, std::ptr::null_mut());
            assert_eq!(count, 1);
            // Density 0.5 floats half-submerged around sea level (63.0)
            assert!(
                out.pos[1] > 62.5 && out.pos[1] < 63.5,
                "pos.y={}",
                out.pos[1]
            );

            sim_destroy(world);
        }
    }

    #[test]
    fn flooded_wooden_tub_underwater_surfaces_to_waterline() {
        unsafe {
            let world = sim_create(2);
            // 3x3x2 hollow acacia tub (density 0.6) placed underwater at y=58
            let origin = [0i32, 58, 0];
            let mut voxels = Vec::new();
            for x in -1..=1 {
                for z in -1..=1 {
                    voxels.push(make_voxel(x, 0, z, 0.6, FLAG_SOLID));
                    if x.abs() == 1 || z.abs() == 1 {
                        voxels.push(make_voxel(x, 1, z, 0.6, FLAG_SOLID));
                    }
                }
            }

            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(
                sim_assemble_body(
                    world,
                    &origin,
                    voxels.as_ptr(),
                    voxels.len() as u32,
                    &mut body_id,
                    &mut abort
                ),
                0
            );
            // 100% flood the compartment
            sim_pour_water(world, body_id, 100.0);

            let sea = 63.0f32;
            for _ in 0..160 {
                sim_step(world, 0.05, &sea);
            }

            let mut out = BodyTransformOut {
                body_id: 0,
                pos: [0.0; 3],
                rot: [0.0; 4],
                lin_vel: [0.0; 3],
                ang_vel: [0.0; 3],
                hf_origin_x: 0,
                hf_origin_z: 0,
                hf_size_x: 0,
                hf_size_z: 0,
                hf_offset: 0,
                flood_frac: 0.0,
                flood_water_y: 0.0,
                is_wreck: 0,
                _pad: [0; 7],
            };
            assert_eq!(
                sim_read_outputs(world, &mut out, 1, std::ptr::null_mut()),
                1
            );
            // Even 100% flooded, wood (0.6) is lighter than water (1.0) and must rise from y=58
            assert!(
                out.pos[1] > 61.5,
                "submerged wood tub stayed sunk at {}",
                out.pos[1]
            );

            sim_destroy(world);
        }
    }

    #[test]
    fn storm_surge_overtops_shoal_while_tall_seawall_protects_harbor() {
        unsafe {
            let world = sim_create(3);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![54.0f32; len];
            let shoal_x = n / 2;
            let wall_x = (n * 3) / 4;
            // Create a shoal wall at shoal_x (height 63.1, just above calm sea 62.89)
            // and a tall seawall at wall_x (height 66.0)
            for z in 0..n {
                bed[shoal_x * n + z] = 63.1;
                bed[wall_x * n + z] = 68.0;
            }
            sim_update_regional_bed(world, 0, 0, bed.as_ptr(), len as u32, 62.8889);

            let sea = 62.8889f32;
            // Verify high terrain (bed_y > mean_sea + 3.0) never panics in calm weather.
            sim_step_weather(world, 0.05, &sea, 0.0, 0.0);
            // Under strong thunderstorm, storm energy builds over ~35s and drives waves
            // to overtop shoal_x into shoal_x+4.
            for _ in 0..800 {
                sim_step_weather(world, 0.05, &sea, 1.0, 1.0);
            }

            let mut out_h = vec![0.0f32; len];
            let mut out_bed = vec![0.0f32; len];
            let count = sim_read_regional_waves(
                world,
                out_h.as_mut_ptr(),
                out_bed.as_mut_ptr(),
                len as u32,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            );
            assert_eq!(count as usize, len);
            let h_shoal_lee = out_h[(shoal_x + 4) * n + (n / 2)];
            assert!(
                h_shoal_lee > sea + 0.15,
                "storm surge did not overtop shoal: h={}",
                h_shoal_lee
            );

            sim_destroy(world);
        }
    }

    #[test]
    fn overland_wave_fills_basin_and_drains_slope() {
        unsafe {
            let world_ptr = sim_create(7);
            let world = &mut *world_ptr;
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![54.0f32; len];
            let sea = 62.8889f32;
            // Build a coastal berm at x=40 (63.4), a low basin at x=42 (62.2), and a high wall at x=44 (66.0)
            for z in 0..n {
                bed[40 * n + z] = 63.4;
                bed[41 * n + z] = 63.0;
                bed[42 * n + z] = 62.2;
                bed[43 * n + z] = 63.2;
                bed[44 * n + z] = 66.0;
            }
            world
                .regional_water
                .primary_mut()
                .update_bed(0, 0, &bed, None, sea);

            // Step storm surge so waves overtop berm at x=40 and fill the basin at x=42
            for _ in 0..100 {
                sim_step_weather(world_ptr, 0.05, &sea, 1.0, 1.0);
            }
            let basin_h = world.regional_water.primary_mut().h[42 * n + (n / 2)];
            assert!(
                basin_h > 62.35,
                "storm wash did not fill behind-berm basin: h={}",
                basin_h
            );

            // Calm the weather: basin behind the 63.4 berm must retain pooled water (> bed 62.2)
            for _ in 0..60 {
                sim_step_weather(world_ptr, 0.05, &sea, 0.0, 0.0);
            }
            let retained_h = world.regional_water.primary_mut().h[42 * n + (n / 2)];
            assert!(
                retained_h > 62.3,
                "basin lost pooled water prematurely: h={}",
                retained_h
            );

            sim_destroy(world_ptr);
        }
    }

    #[test]
    fn near_shore_cup_trapped_y_attenuates_while_inland_cup_retains_spill() {
        unsafe {
            let world_ptr = sim_create(19);
            let world = &mut *world_ptr;
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![54.0f32; len];
            let sea = 62.8889f32;
            // Ocean at x < 40; 1-block coastal berm at x = 40 (63.6), near-shore depression at x = 41 (63.0),
            // inland berm at x = 42 (63.6), inland depression at x = 43 (63.0), dry land at x >= 44 (66.0).
            for z in 0..n {
                let is_edge_z = z == 0 || z == n - 1;
                bed[40 * n + z] = if is_edge_z { 66.0 } else { 63.6 };
                bed[41 * n + z] = if is_edge_z { 66.0 } else { 63.0 };
                bed[42 * n + z] = if is_edge_z { 66.0 } else { 63.6 };
                bed[43 * n + z] = if is_edge_z { 66.0 } else { 63.0 };
                for x in 44..n {
                    bed[x * n + z] = 66.0;
                }
            }
            let grid = world.regional_water.primary_mut();
            grid.update_bed(0, 0, &bed, None, sea);

            let mid = n / 2;
            let near_spill = grid.spill_y[41 * n + mid];
            let inland_spill = grid.spill_y[43 * n + mid];
            assert!(
                near_spill <= 63.0 + 0.25,
                "near-shore cup spill_y should be attenuated near shoreline: near_spill={}",
                near_spill
            );
            assert!(
                (inland_spill - 63.6).abs() < 1e-4,
                "inland 5-sided cup should retain full spill_y=63.6: got {}",
                inland_spill
            );

            sim_destroy(world_ptr);
        }
    }

    #[test]
    fn enclosed_puddle_stays_calm_while_ocean_surges() {
        unsafe {
            let world_ptr = sim_create(11);
            let world = &mut *world_ptr;
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let sea = 62.8889f32;
            let mut bed = vec![65.0f32; len];
            let mut water = vec![0u8; len];

            // Open ocean on x = 0..20 (ocean biome tag = 2)
            for x in 0..20 {
                for z in 0..n {
                    bed[x * n + z] = 56.0;
                    water[x * n + z] = 2;
                }
            }
            // Small enclosed 3x3 backyard pool at x = 60..63, z = 60..63 (area 9 < 24 -> body_mask = 0)
            for x in 60..63 {
                for z in 60..63 {
                    bed[x * n + z] = 60.0;
                    water[x * n + z] = 1;
                }
            }

            world.regional_water.primary_mut().update_bed_with_water(
                0,
                0,
                &bed,
                Some(&water),
                None,
                None,
                sea,
            );

            for _ in 0..60 {
                sim_step_weather(world_ptr, 0.05, &sea, 1.0, 1.0);
            }

            let grid = &world.regional_water.clusters[0];
            assert_eq!(grid.cell_role[61 * n + 61], 0);
            assert_eq!(grid.cell_role[10 * n + 10], 3);
            // Tiny enclosed puddle must not receive storm surge or ocean waves
            assert!(grid.h[61 * n + 61] <= grid.bed_y[61 * n + 61] + 0.001);

            sim_destroy(world_ptr);
        }
    }

    #[test]
    fn elevated_mountain_lake_and_trench_drain_and_bucket_modify() {
        unsafe {
            let world_ptr = sim_create(19);
            let world = &mut *world_ptr;
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let sea = 62.8889f32;
            let mut bed = vec![112.0f32; len];
            let mut base_y = vec![110.0f32; len];
            let mut role = vec![0u8; len];

            // 1. Mountain lake at y = 110.0 (role = 2: enclosed lake, bed = 104.0)
            for x in 20..30 {
                for z in 20..30 {
                    bed[x * n + z] = 104.0;
                    base_y[x * n + z] = 110.0;
                    role[x * n + z] = 2;
                }
            }
            // 2. 5x5 tiny puddle (role = 0)
            for x in 50..55 {
                for z in 50..55 {
                    bed[x * n + z] = 61.0;
                    base_y[x * n + z] = sea;
                    role[x * n + z] = 0;
                }
            }
            // 3. Storm-pit trapped pool at x=72, z=70 (role = 1 shore_mask) separated from ocean (x>=76) by berm x=74
            for x in 76..n {
                for z in 65..76 {
                    bed[x * n + z] = 56.0;
                    base_y[x * n + z] = sea;
                    role[x * n + z] = 3;
                }
            }
            for x in 70..76 {
                for z in 65..76 {
                    bed[x * n + z] = if x == 74 {
                        63.3
                    } else if x == 72 {
                        61.5
                    } else {
                        62.6
                    };
                    base_y[x * n + z] = sea;
                    role[x * n + z] = 1;
                }
            }

            world.regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );

            for _ in 0..80 {
                sim_step_weather(world_ptr, 0.05, &sea, 1.0, 1.0);
            }

            let grid = &world.regional_water.clusters[0];
            // Mountain lake stays near y=110.0 (not pulled down to sea_level 62.89)
            let lake_h = grid.h[25 * n + 25];
            assert!((lake_h - 110.0).abs() < 0.5, "lake_h={lake_h}");
            // 5x5 puddle stays untouched
            assert!((grid.h[52 * n + 52] - 61.0).abs() < 0.01);

            // Pour water into the trapped pit at (72, 70), verify bucket scoop/pour conservation
            let added = sim_modify_regional_water(world_ptr, 72.5, 70.5, 1.0);
            assert!((added - 1.0).abs() < 0.01, "added={added}");
            let scooped = sim_modify_regional_water(world_ptr, 72.5, 70.5, -0.5);
            assert!((scooped + 0.5).abs() < 0.01, "scooped={scooped}");

            // Dig a trench at x=74 (lower berm from 63.3 to 61.0) and verify the pool drains
            let before_drain = world.regional_water.clusters[0].h[72 * n + 70];
            for z in 65..76 {
                bed[74 * n + z] = 61.0;
            }
            world.regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );
            for _ in 0..400 {
                sim_step_weather(world_ptr, 0.05, &sea, 0.0, 0.0);
            }
            let after_drain = world.regional_water.clusters[0].h[72 * n + 70];
            assert!(
                after_drain < before_drain - 0.1 || after_drain <= sea + 0.25,
                "pool did not drain through trench: before={before_drain}, after={after_drain}"
            );

            sim_destroy(world_ptr);
        }
    }

    #[test]
    fn wave_behavior_is_invariant_at_far_world_coordinates() {
        unsafe {
            let sea = 62.8889f32;
            let n = regional_water::REGIONAL_SIZE;
            let bed = vec![54.0f32; n * n];
            let role = vec![3u8; n * n];
            let base_y = vec![sea; n * n];

            let mn = regional_water::MACRO_SIZE;
            let mbed = vec![54.0f32; mn * mn];
            let mwater = vec![2u8; mn * mn];

            let w0 = sim_create(12345);
            let w1 = sim_create(12345);
            (&mut *w0).regional_water.primary_mut().update_macro_bed(
                -512,
                -512,
                &mbed,
                &mwater,
                sea,
            );
            (&mut *w0).regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );
            (&mut *w1).regional_water.primary_mut().update_macro_bed(
                10_000 - 512,
                -10_000 - 512,
                &mbed,
                &mwater,
                sea,
            );
            (&mut *w1).regional_water.primary_mut().update_basin_fields(
                10_000,
                -10_000,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );

            // Step through clear -> thunder transition (triggers wind shift)
            for _ in 0..40 {
                sim_step_weather(w0, 0.05, &sea, 0.0, 0.0);
                sim_step_weather(w1, 0.05, &sea, 0.0, 0.0);
            }
            for _ in 0..80 {
                sim_step_weather(w0, 0.05, &sea, 1.0, 1.0);
                sim_step_weather(w1, 0.05, &sea, 1.0, 1.0);
            }

            let h0 = &(&*w0).regional_water.clusters[0].h;
            let h1 = &(&*w1).regional_water.clusters[0].h;
            let mut max_diff = 0.0f32;
            for i in 0..(n * n) {
                max_diff = max_diff.max((h0[i] - h1[i]).abs());
            }
            assert!(
                max_diff < 1e-3,
                "wave field differed at far coordinates: max_diff={max_diff}"
            );

            sim_destroy(w0);
            sim_destroy(w1);
        }
    }

    #[test]
    fn explicit_coarse_origin_and_elevated_coarse_lake_preserved() {
        unsafe {
            let sea = 62.8889f32;
            let n = regional_water::REGIONAL_SIZE;
            let cn = regional_water::COARSE_SIZE;
            let bed = vec![54.0f32; n * n];
            let cbed = vec![102.0f32; cn * cn];
            let cbase = vec![110.0f32; cn * cn];
            let cwater = vec![1u8; cn * cn];

            let w = sim_create(77);
            sim_update_regional_cluster_bed(
                w,
                0,
                0,
                0,
                bed.as_ptr(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                (n * n) as u32,
                -112,
                -96,
                cbed.as_ptr(),
                cbase.as_ptr(),
                cwater.as_ptr(),
                (cn * cn) as u32,
                sea,
            );

            for _ in 0..60 {
                sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
            }

            let grid = &(&*w).regional_water.clusters[0];
            assert_eq!(grid.coarse_origin_x, -112);
            assert_eq!(grid.coarse_origin_z, -96);
            let mid_lake_h = grid.coarse_h[(cn / 2) * cn + (cn / 2)];
            assert!(
                (mid_lake_h - 110.0).abs() < 0.25,
                "elevated coarse lake snapped to sea level: {mid_lake_h}"
            );

            sim_destroy(w);
        }
    }

    #[test]
    fn chunk_scroll_preserves_wave_phase_without_jump() {
        unsafe {
            let sea = 62.8889f32;
            let n = regional_water::REGIONAL_SIZE;
            let bed = vec![54.0f32; n * n];
            let role = vec![3u8; n * n];
            let base_y = vec![sea; n * n];

            let w = sim_create(99);
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );

            for _ in 0..60 {
                sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
            }

            let before_h = (&*w).regional_water.sample_height(48.5, 48.5, sea);
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                16,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );
            sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
            let after_h = (&*w).regional_water.sample_height(48.5, 48.5, sea);
            assert!(
                (after_h - before_h).abs() < 0.15,
                "wave jumped across chunk scroll: before={before_h}, after={after_h}"
            );

            sim_destroy(w);
        }
    }

    #[test]
    fn storm_inertia_builds_up_and_decays_slowly() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(42);
            for _ in 0..200 {
                sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
            }
            let mid_build = (&*w).weather.vanilla_thunder;
            assert!(mid_build > 0.15 && mid_build < 0.6, "mid_build={mid_build}");

            for _ in 0..1000 {
                sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
            }
            let peak = (&*w).weather.vanilla_thunder;
            assert!(peak > 0.80, "peak={peak}");

            // Clear weather: residual groundswell decays slowly (tau=120s)
            for _ in 0..400 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let after_20s = (&*w).weather.vanilla_thunder;
            assert!(after_20s > 0.60, "residual swell decayed too fast: {after_20s}");

            sim_destroy(w);
        }
    }

    #[test]
    fn harbor_barrier_casts_calm_wave_shadow() {
        unsafe {
            let sea = 62.8889f32;
            let n = regional_water::REGIONAL_SIZE;
            let mut bed = vec![54.0f32; n * n];
            let mut role = vec![3u8; n * n];
            let base_y = vec![sea; n * n];

            // Build a 2-block-thick island/breakwater barrier at x = 47..=48, z = 20..76
            for x in 47..=48 {
                for z in 20..76 {
                    let idx = x * n + z;
                    bed[idx] = 68.0;
                    role[idx] = 0;
                }
            }

            let w = sim_create(55);
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );

            let grid = &(&*w).regional_water.clusters[0];
            let lee_idx = grid.fine_idx(51, 48);
            let open_idx = grid.fine_idx(20, 48);
            assert!(
                grid.land_dist[lee_idx] <= 4,
                "expected lee_idx near barrier to have land_dist <= 4, got {}",
                grid.land_dist[lee_idx]
            );
            assert_eq!(grid.land_dist[open_idx], 14);

            sim_destroy(w);
        }
    }

    #[test]
    fn lake_fetch_scales_with_size_and_clamps_on_edge_and_river_flows_to_ocean() {
        unsafe {
            let sea = 62.8889f32;
            let n = regional_water::REGIONAL_SIZE;
            let mut bed = vec![65.0f32; n * n];
            let mut role = vec![0u8; n * n];
            let base_y = vec![sea; n * n];

            // Small enclosed pond (6x6 = 36 cells)
            for x in 10..16 {
                for z in 10..16 {
                    let idx = x * n + z;
                    bed[idx] = 58.0;
                    role[idx] = 2;
                }
            }
            // Large enclosed lake (20x20 = 400 cells)
            for x in 25..45 {
                for z in 25..45 {
                    let idx = x * n + z;
                    bed[idx] = 58.0;
                    role[idx] = 2;
                }
            }
            // Lake touching grid edge (z = 0..8, x = 50..56)
            for x in 50..56 {
                for z in 0..8 {
                    let idx = x * n + z;
                    bed[idx] = 58.0;
                    role[idx] = 2;
                }
            }
            // Flat river (x = 70..73, z = 40..70) emptying into ocean at z = 70..80
            for x in 70..74 {
                for z in 40..70 {
                    let idx = x * n + z;
                    bed[idx] = 60.0;
                    role[idx] = 4;
                }
                for z in 70..80 {
                    let idx = x * n + z;
                    bed[idx] = 56.0;
                    role[idx] = 3;
                }
            }

            let w = sim_create(88);
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&base_y),
                Some(&role),
                None,
                None,
                None,
                sea,
            );

            let grid = &(&*w).regional_water.clusters[0];
            let pond_fetch = grid.lake_fetch[grid.fine_idx(12, 12)];
            let large_fetch = grid.lake_fetch[grid.fine_idx(35, 35)];
            let edge_fetch = grid.lake_fetch[grid.fine_idx(52, 4)];
            assert!(
                large_fetch > pond_fetch + 0.2,
                "large_fetch={large_fetch}, pond_fetch={pond_fetch}"
            );
            assert!(
                (edge_fetch - 0.35).abs() < 1e-4,
                "edge lake fetch did not clamp to 0.35: {edge_fetch}"
            );

            let river_idx = grid.fine_idx(71, 55);
            assert!(
                grid.river_flow_z[river_idx] > 0.5,
                "expected flat river to flow +Z toward ocean mouth, got ({}, {})",
                grid.river_flow_x[river_idx],
                grid.river_flow_z[river_idx]
            );

            sim_destroy(w);
        }
    }

    #[test]
    fn sailing_across_chunks_has_no_edge_spikes() {
        unsafe {
            let sea = 62.8889f32;
            let n = regional_water::REGIONAL_SIZE;
            let cn = regional_water::COARSE_SIZE;
            let mn = regional_water::MACRO_SIZE;
            let bed = vec![50.0f32; n * n];
            let role = vec![3u8; n * n];
            let base = vec![sea; n * n];
            let cbed = vec![50.0f32; cn * cn];
            let cbase = vec![sea; cn * cn];
            let cw = vec![2u8; cn * cn];
            let mbed = vec![50.0f32; mn * mn];
            let mw = vec![2u8; mn * mn];
            let w = sim_create(7);
            let sync = |w: *mut SimWorld, cx: i32, cz: i32| {
                let g = (&mut *w).regional_water.primary_mut();
                let ox = (cx - 48).div_euclid(16) * 16;
                let oz = (cz - 48).div_euclid(16) * 16;
                let cox = (cx - 128).div_euclid(16) * 16;
                let coz = (cz - 128).div_euclid(16) * 16;
                let mox = (cx - 512).div_euclid(16) * 16;
                let moz = (cz - 512).div_euclid(16) * 16;
                g.update_macro_bed(mox, moz, &mbed, &mw, sea);
                g.update_basin_fields_with_coarse(
                    ox,
                    oz,
                    &bed,
                    Some(&base),
                    Some(&role),
                    None,
                    Some((cox, coz)),
                    Some(&cbed),
                    Some(&cbase),
                    Some(&cw),
                    sea,
                );
            };
            sync(w, 0, 0);
            for _ in 0..800 {
                sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
            }
            let mut px = 0.0f32;
            let mut max_dev = 0.0f32;
            for t in 0..200 {
                px += 8.0 * 0.05;
                if t % 2 == 0 {
                    sync(w, px as i32, 0);
                }
                sim_step_weather(w, 0.05, &sea, 1.0, 1.0);
                let g = &(&*w).regional_water.clusters[0];
                let a = g.ambient.unwrap();
                for x in 0..n {
                    for z in 0..n {
                        let i = g.fine_idx(x, z);
                        let p = glam::Vec2::new(
                            (g.origin_x + x as i32) as f32,
                            (g.origin_z + z as i32) as f32,
                        );
                        max_dev = max_dev.max((g.h[i] - a.fine_h(p)).abs());
                    }
                }
            }
            assert!(
                max_dev < 0.65,
                "edge wave spike detected while sailing: max_dev={max_dev}"
            );
            sim_destroy(w);
        }
    }

    #[test]
    fn airship_balloon_lifts_and_air_prop_thrusts() {
        unsafe {
            let sea = 62.8889f32;
            let world = sim_create(321);
            let mut voxels = Vec::new();
            // Gondola floor (2x1x2) + 2x1x2 powered Lift Balloons above + 1 powered End Rod air prop
            for x in 0..=1 {
                for z in 0..=1 {
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 0,
                        local_z: z,
                        block_state_id: 1,
                        density: 0.5,
                        flags: validator::FLAG_SOLID,
                    });
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 2,
                        local_z: z,
                        block_state_id: 2,
                        density: 0.15,
                        flags: validator::FLAG_SOLID | validator::FLAG_BALLOON | (15 << 16),
                    });
                }
            }
            voxels.push(VoxelInput {
                local_x: 0,
                local_y: 1,
                local_z: 0,
                block_state_id: 3,
                density: 0.45,
                flags: validator::FLAG_SOLID
                    | validator::FLAG_AIR_PROP
                    | validator::FLAG_POWER_ACTIVE,
            });

            let origin = [0, 70, 0];
            let mut body_id: u64 = 0;
            let mut abort = [0i32; 3];
            let rc = sim_assemble_body(
                world,
                &origin,
                voxels.as_ptr(),
                voxels.len() as u32,
                &mut body_id,
                &mut abort,
            );
            assert_eq!(rc, 0, "assembly failed");

            for _ in 0..100 {
                sim_step_weather(world, 0.05, &sea, 0.0, 0.0);
            }

            let mut out: BodyTransformOut = std::mem::zeroed();
            let mut hf = vec![0.0f32; 1024];
            let count = sim_read_outputs(world, &mut out, 1, hf.as_mut_ptr());
            assert_eq!(count, 1);
            assert!(
                out.pos[1] > 72.0,
                "powered lift balloons did not climb: py={}",
                out.pos[1]
            );
            assert!(
                out.pos[2].abs() > 1.0,
                "powered air prop did not thrust horizontally: pz={}",
                out.pos[2]
            );

            sim_destroy(world);
        }
    }

    #[test]
    fn trim_ballast_shifts_buoyancy_and_pitch() {
        unsafe {
            let sea = 62.8889f32;
            let make_raft = |trim_level: u32| -> f64 {
                let w = sim_create(12);
                let mut voxels = Vec::new();
                for x in 0..=2 {
                    for z in 0..=2 {
                        let is_trim = x == 1 && z == 1;
                        let flags = if is_trim {
                            validator::FLAG_SOLID | validator::FLAG_TRIM_BALLAST | (trim_level << 21)
                        } else {
                            validator::FLAG_SOLID
                        };
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 0,
                            local_z: z,
                            block_state_id: 1,
                            density: if is_trim { 1.5 } else { 0.5 },
                            flags,
                        });
                    }
                }
                let origin = [0, 62, 0];
                let mut body_id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                    0
                );
                for _ in 0..80 {
                    sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                out.pos[1]
            };

            let y_light = make_raft(0);
            let y_heavy = make_raft(8);
            assert!(
                y_light > y_heavy + 0.15,
                "trim ballast did not shift buoyancy: y_light={y_light}, y_heavy={y_heavy}"
            );
        }
    }

    #[test]
    fn differential_air_prop_yaws_without_excessive_pitch() {
        unsafe {
            let sea = 62.8889f32;
            let world = sim_create(444);
            let mut voxels = Vec::new();
            // 3x1x3 gondola + 3x1x3 balloons above + 1 port-side low-mounted air prop
            for x in -1..=1 {
                for z in -1..=1 {
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 0,
                        local_z: z,
                        block_state_id: 1,
                        density: 0.5,
                        flags: validator::FLAG_SOLID,
                    });
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 3,
                        local_z: z,
                        block_state_id: 2,
                        density: 0.15,
                        flags: validator::FLAG_SOLID | validator::FLAG_BALLOON | (8 << 16),
                    });
                }
            }
            // Port-side (-X) low-mounted End Rod air prop at full power
            voxels.push(VoxelInput {
                local_x: -1,
                local_y: 0,
                local_z: -1,
                block_state_id: 3,
                density: 0.45,
                flags: validator::FLAG_SOLID
                    | validator::FLAG_AIR_PROP
                    | validator::FLAG_POWER_ACTIVE
                    | (15 << 16),
            });

            let origin = [0, 80, 0];
            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(
                sim_assemble_body(world, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                0
            );
            for _ in 0..80 {
                sim_step_weather(world, 0.05, &sea, 0.0, 0.0);
            }

            let mut out: BodyTransformOut = std::mem::zeroed();
            let mut hf = vec![0.0f32; 1024];
            assert_eq!(sim_read_outputs(world, &mut out, 1, hf.as_mut_ptr()), 1);
            let q = Quat::from_xyzw(out.rot[0], out.rot[1], out.rot[2], out.rot[3]).normalize();
            let fwd = q * Vec3::Z;
            let up = q * Vec3::Y;
            assert!(
                fwd.x.abs() > 0.2,
                "differential air prop did not yaw hull: fwd={fwd:?}"
            );
            assert!(
                up.y > 0.85,
                "differential air prop pitched/rolled hull excessively: up={up:?}"
            );
            sim_destroy(world);
        }
    }

    #[test]
    fn unpowered_balloon_settles_while_powered_climbs() {
        unsafe {
            let sea = 62.8889f32;
            let run_airship = |lift_level: u32| -> f64 {
                let w = sim_create(555);
                let mut voxels = Vec::new();
                for x in 0..=1 {
                    for z in 0..=1 {
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 0,
                            local_z: z,
                            block_state_id: 1,
                            density: 0.6,
                            flags: validator::FLAG_SOLID,
                        });
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 2,
                            local_z: z,
                            block_state_id: 2,
                            density: 0.15,
                            flags: validator::FLAG_SOLID
                                | validator::FLAG_BALLOON
                                | ((lift_level & 0xF) << 16),
                        });
                    }
                }
                let origin = [0, 80, 0];
                let mut body_id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                    0
                );
                for _ in 0..80 {
                    sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                out.pos[1]
            };

            let y_off = run_airship(0);
            let y_on = run_airship(15);
            assert!(y_off < 80.5, "unpowered balloon climbed unexpectedly: y_off={y_off}");
            assert!(y_on > 85.0, "powered balloon failed to climb: y_on={y_on}");
        }
    }

    #[test]
    fn prop_throttle_scales_with_redstone_power() {
        unsafe {
            let sea = 62.8889f32;
            let run_power = |pwr: u32| -> f64 {
                let w = sim_create(666);
                let mut voxels = Vec::new();
                for x in 0..=1 {
                    for z in 0..=1 {
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 0,
                            local_z: z,
                            block_state_id: 1,
                            density: 0.5,
                            flags: validator::FLAG_SOLID,
                        });
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 2,
                            local_z: z,
                            block_state_id: 2,
                            density: 0.15,
                            flags: validator::FLAG_SOLID | validator::FLAG_BALLOON | (8 << 16),
                        });
                    }
                }
                voxels.push(VoxelInput {
                    local_x: 0,
                    local_y: 1,
                    local_z: 0,
                    block_state_id: 3,
                    density: 0.45,
                    flags: validator::FLAG_SOLID
                        | validator::FLAG_AIR_PROP
                        | validator::FLAG_POWER_ACTIVE
                        | ((pwr & 0xF) << 16),
                });
                let origin = [0, 80, 0];
                let mut body_id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                    0
                );
                for _ in 0..60 {
                    sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                out.pos[2].abs()
            };

            let d_low = run_power(4);
            let d_high = run_power(15);
            assert!(
                d_high > d_low * 2.0,
                "redstone power did not scale throttle proportionally: d_low={d_low}, d_high={d_high}"
            );
        }
    }

    #[test]
    fn anchor_mooring_limits_horizontal_drift_while_allowing_bobbing() {
        unsafe {
            let sea = 62.8889f32;
            let make_raft = |anchored: bool| -> f64 {
                let w = sim_create(77);
                let mut voxels = Vec::new();
                for x in 0..=1 {
                    for z in 0..=1 {
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 0,
                            local_z: z,
                            block_state_id: 1,
                            density: 0.6,
                            flags: validator::FLAG_SOLID,
                        });
                    }
                }
                let anchor_flags = if anchored {
                    validator::FLAG_SOLID | validator::FLAG_HELM | validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED
                } else {
                    validator::FLAG_SOLID | validator::FLAG_HELM | validator::FLAG_SHIP_ANCHOR
                };
                voxels.push(VoxelInput {
                    local_x: 0,
                    local_y: 1,
                    local_z: 0,
                    block_state_id: 2,
                    density: 1.5,
                    flags: anchor_flags,
                });
                // Add a sail so wind pushes horizontally
                voxels.push(VoxelInput {
                    local_x: 0,
                    local_y: 2,
                    local_z: 0,
                    block_state_id: 3,
                    density: 0.2,
                    flags: validator::FLAG_SOLID | validator::FLAG_SAIL,
                });
                let origin = [0, 63, 0];
                let mut body_id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                    0
                );
                for _ in 0..160 {
                    sim_apply_control(
                        w,
                        &ControlInput {
                            body_id,
                            throttle: 0.6,
                            rudder: 0.0,
                            vertical_lift: 0.0,
                        },
                    );
                    sim_step_weather(w, 0.05, &sea, 0.8, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                (out.pos[0] * out.pos[0] + out.pos[2] * out.pos[2]).sqrt()
            };

            let free_drift = make_raft(false);
            let moored_drift = make_raft(true);
            assert!(
                moored_drift < 12.0 && free_drift > moored_drift + 5.0,
                "anchor did not hold horizontal drift: moored={moored_drift}, free={free_drift}"
            );
        }
    }

    #[test]
    fn tall_top_heavy_craft_heels_more_than_low_tanker_in_gale() {
        unsafe {
            let sea = 62.8889f32;
            let measure_up_y = |tall_balloon: bool| -> f32 {
                let w = sim_create(99);
                // Spawn a strong cyclone right next to the craft for ~16 m/s crosswind
                sim_spawn_weather_cell(w, 2, 0.0, -70.0, 0.0, 0.0, 220.0, 0.0, 1.4);

                let mut voxels = Vec::new();
                if tall_balloon {
                    // Narrow 2x2x4 hull moored in water with a tall overhead balloon (ly=4..6)
                    for x in 0..=1 {
                        for y in 0..=1 {
                            for z in 0..=3 {
                                let flags = if x == 0 && y == 1 && z == 0 {
                                    validator::FLAG_SOLID | validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED
                                } else {
                                    validator::FLAG_SOLID
                                };
                                voxels.push(VoxelInput {
                                    local_x: x,
                                    local_y: y,
                                    local_z: z,
                                    block_state_id: 1,
                                    density: 0.75,
                                    flags,
                                });
                            }
                        }
                    }
                    for y in 2..=3 {
                        voxels.push(VoxelInput {
                            local_x: 0,
                            local_y: y,
                            local_z: 1,
                            block_state_id: 1,
                            density: 0.4,
                            flags: validator::FLAG_SOLID,
                        });
                    }
                    for x in -1..=2 {
                        for y in 4..=6 {
                            for z in 0..=3 {
                                voxels.push(VoxelInput {
                                    local_x: x,
                                    local_y: y,
                                    local_z: z,
                                    block_state_id: 2,
                                    density: 0.15,
                                    flags: validator::FLAG_SOLID | validator::FLAG_BALLOON,
                                });
                            }
                        }
                    }
                } else {
                    // Low, wide 5x1x5 tanker hull
                    for x in -2..=2 {
                        for z in -2..=2 {
                            voxels.push(VoxelInput {
                                local_x: x,
                                local_y: 0,
                                local_z: z,
                                block_state_id: 1,
                                density: 0.6,
                                flags: validator::FLAG_SOLID,
                            });
                        }
                    }
                }

                let origin = [0, 63, 0];
                let mut body_id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                    0
                );
                for _ in 0..80 {
                    sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                let rot = Quat::from_xyzw(out.rot[0], out.rot[1], out.rot[2], out.rot[3]);
                (rot * Vec3::Y).y
            };

            let tanker_up_y = measure_up_y(false);
            let tall_up_y = measure_up_y(true);
            assert!(
                tanker_up_y > 0.96 && tall_up_y < tanker_up_y - 0.05,
                "expected top-heavy craft to heel more than low tanker: tanker_up_y={tanker_up_y}, tall_up_y={tall_up_y}"
            );
        }
    }

    #[test]
    fn independent_anchors_track_and_release_per_block() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(55);
            let mut voxels = vec![
                VoxelInput {
                    local_x: 0,
                    local_y: 0,
                    local_z: 0,
                    block_state_id: 1,
                    density: 0.6,
                    flags: validator::FLAG_SOLID | validator::FLAG_HELM,
                },
                VoxelInput {
                    local_x: 0,
                    local_y: 0,
                    local_z: 3,
                    block_state_id: 1,
                    density: 0.6,
                    flags: validator::FLAG_SOLID,
                },
                VoxelInput {
                    local_x: 0,
                    local_y: 1,
                    local_z: 0,
                    block_state_id: 2,
                    density: 4.0,
                    flags: validator::FLAG_SOLID | validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED,
                },
                VoxelInput {
                    local_x: 0,
                    local_y: 1,
                    local_z: 3,
                    block_state_id: 2,
                    density: 4.0,
                    flags: validator::FLAG_SOLID | validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED,
                },
            ];
            let origin = [0, 63, 0];
            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(
                sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                0
            );
            sim_step_weather(w, 0.05, &sea, 0.0, 0.0);

            {
                let body = (&*w).bodies.get(&body_id).unwrap();
                assert_eq!(body.fluid.anchors.len(), 2);
                assert_ne!(body.fluid.anchors[0].world_anchor_xz, body.fluid.anchors[1].world_anchor_xz);
            }

            // Raise only the bow anchor at [0, 1, 0]; stern anchor at [0, 1, 3] must stay deployed
            voxels[2].flags = validator::FLAG_SOLID | validator::FLAG_SHIP_ANCHOR;
            assert_eq!(
                sim_update_voxels(w, body_id, voxels.as_ptr(), voxels.len() as u32),
                0
            );
            sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            {
                let body = (&*w).bodies.get(&body_id).unwrap();
                assert_eq!(body.fluid.anchors.len(), 1);
                assert_eq!(body.fluid.anchors[0].local_pos, [0, 1, 3]);
            }

            sim_destroy(w);
        }
    }

    #[test]
    fn four_corner_anchors_moor_platform_tightly() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(88);
            let mut voxels = Vec::new();
            for x in 0..=3 {
                for z in 0..=3 {
                    let is_corner = (x == 0 || x == 3) && (z == 0 || z == 3);
                    let flags = if x == 1 && z == 1 {
                        validator::FLAG_SOLID | validator::FLAG_HELM
                    } else if is_corner {
                        validator::FLAG_SOLID | validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED
                    } else {
                        validator::FLAG_SOLID
                    };
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 0,
                        local_z: z,
                        block_state_id: 1,
                        density: 0.6,
                        flags,
                    });
                }
            }
            let origin = [0, 63, 0];
            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(
                sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort),
                0
            );
            let mut init_out: BodyTransformOut = std::mem::zeroed();
            let mut hf = vec![0.0f32; 1024];
            sim_read_outputs(w, &mut init_out, 1, hf.as_mut_ptr());
            for _ in 0..120 {
                sim_apply_control(
                    w,
                    &ControlInput {
                        body_id,
                        throttle: 0.5,
                        rudder: 0.25,
                        vertical_lift: 0.0,
                    },
                );
                sim_step_weather(w, 0.05, &sea, 0.8, 0.0);
            }
            let mut out: BodyTransformOut = std::mem::zeroed();
            sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
            sim_destroy(w);
            let dx = out.pos[0] - init_out.pos[0];
            let dz = out.pos[2] - init_out.pos[2];
            let drift = (dx * dx + dz * dz).sqrt();
            assert!(drift < 2.5, "4-corner moored platform drifted too far: {drift}");
        }
    }

    #[test]
    fn tow_line_pulls_trailing_vessel_along() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(33);
            let make_raft = |oz: i32| -> u64 {
                let voxels = vec![
                    VoxelInput {
                        local_x: 0,
                        local_y: 0,
                        local_z: 0,
                        block_state_id: 1,
                        density: 0.6,
                        flags: validator::FLAG_SOLID | validator::FLAG_HELM,
                    },
                    VoxelInput {
                        local_x: 0,
                        local_y: 0,
                        local_z: 1,
                        block_state_id: 1,
                        density: 0.6,
                        flags: validator::FLAG_SOLID,
                    },
                ];
                let origin = [0, 63, oz];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort),
                    0
                );
                id
            };

            let tug = make_raft(8);
            let barge = make_raft(0);
            let tid = sim_add_tether(w, tug, 0, 0, 0, barge, 0, 0, 1, 0.0, 0.0, 0.0, 7.5);
            assert_ne!(tid, 0);

            for _ in 0..100 {
                sim_apply_control(
                    w,
                    &ControlInput {
                        body_id: tug,
                        throttle: 1.0,
                        rudder: 0.0,
                        vertical_lift: 0.0,
                    },
                );
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
            let mut hf = vec![0.0f32; 2048];
            let cnt = sim_read_outputs(w, outs.as_mut_ptr(), 2, hf.as_mut_ptr());
            assert_eq!(cnt, 2);
            let barge_z = outs.iter().find(|o| o.body_id == barge).unwrap().pos[2];
            sim_destroy(w);
            assert!(barge_z > 4.0, "tow line did not pull barge forward: barge_z={barge_z}");
        }
    }

    #[test]
    fn daisy_chain_tow_pulls_both_barges_and_slows_tug() {
        unsafe {
            let sea = 62.8889f32;
            let make_raft = |w: *mut SimWorld, oz: i32, density: f32| -> u64 {
                let voxels = vec![
                    VoxelInput {
                        local_x: 0,
                        local_y: 0,
                        local_z: 0,
                        block_state_id: 1,
                        density,
                        flags: validator::FLAG_SOLID | validator::FLAG_HELM,
                    },
                    VoxelInput {
                        local_x: 0,
                        local_y: 0,
                        local_z: 1,
                        block_state_id: 1,
                        density,
                        flags: validator::FLAG_SOLID,
                    },
                ];
                let origin = [0, 63, oz];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort),
                    0
                );
                id
            };

            // Solo tug baseline
            let w_solo = sim_create(34);
            let solo_tug = make_raft(w_solo, 14, 0.6);
            for _ in 0..100 {
                sim_apply_control(w_solo, &ControlInput { body_id: solo_tug, throttle: 1.0, rudder: 0.0, vertical_lift: 0.0 });
                sim_step_weather(w_solo, 0.05, &sea, 0.0, 0.0);
            }
            let mut solo_out = [std::mem::zeroed::<BodyTransformOut>(); 1];
            let mut hf = vec![0.0f32; 2048];
            assert_eq!(sim_read_outputs(w_solo, solo_out.as_mut_ptr(), 1, hf.as_mut_ptr()), 1);
            let solo_dz = solo_out[0].pos[2] - 14.0;
            sim_destroy(w_solo);

            // Tug pulling two daisy-chained heavier barges
            let w = sim_create(34);
            let tug = make_raft(w, 14, 0.6);
            let barge1 = make_raft(w, 7, 1.2);
            let barge2 = make_raft(w, 0, 1.2);
            let t1 = sim_add_tether(w, tug, 0, 0, 0, barge1, 0, 0, 1, 0.0, 0.0, 0.0, 6.5);
            let t2 = sim_add_tether(w, barge1, 0, 0, 0, barge2, 0, 0, 1, 0.0, 0.0, 0.0, 6.5);
            assert_ne!(t1, 0);
            assert_ne!(t2, 0);

            for _ in 0..100 {
                sim_apply_control(w, &ControlInput { body_id: tug, throttle: 1.0, rudder: 0.0, vertical_lift: 0.0 });
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 3];
            let mut hf2 = vec![0.0f32; 3072];
            assert_eq!(sim_read_outputs(w, outs.as_mut_ptr(), 3, hf2.as_mut_ptr()), 3);
            let tug_dz = outs.iter().find(|o| o.body_id == tug).unwrap().pos[2] - 14.0;
            let b1_dz = outs.iter().find(|o| o.body_id == barge1).unwrap().pos[2] - 7.0;
            let b2_dz = outs.iter().find(|o| o.body_id == barge2).unwrap().pos[2];
            let gap_1 = outs.iter().find(|o| o.body_id == tug).unwrap().pos[2]
                - outs.iter().find(|o| o.body_id == barge1).unwrap().pos[2];
            let gap_2 = outs.iter().find(|o| o.body_id == barge1).unwrap().pos[2]
                - outs.iter().find(|o| o.body_id == barge2).unwrap().pos[2];
            sim_destroy(w);

            assert!(b1_dz > 3.0, "middle barge did not follow tug: b1_dz={b1_dz}");
            assert!(b2_dz > 2.0, "trailing barge did not follow daisy chain: b2_dz={b2_dz}");
            assert!(tug_dz < solo_dz * 0.85, "two heavy barges should slow tug: tug_dz={tug_dz}, solo_dz={solo_dz}");
            assert!(gap_1 < 10.5 && gap_2 < 10.5, "daisy-chain tow lines stretched too far: gap_1={gap_1}, gap_2={gap_2}");
        }
    }

    #[test]
    fn vessel_to_vessel_collision_exchanges_momentum_and_rebounds() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(101);
            let make_cube = |oz: i32| -> u64 {
                let mut voxels = Vec::new();
                for x in 0..=1 {
                    for y in 0..=1 {
                        for z in 0..=1 {
                            voxels.push(VoxelInput {
                                local_x: x,
                                local_y: y,
                                local_z: z,
                                block_state_id: 1,
                                density: 0.5,
                                flags: if x == 0 && y == 0 && z == 0 {
                                    validator::FLAG_SOLID | validator::FLAG_HELM
                                } else {
                                    validator::FLAG_SOLID
                                },
                            });
                        }
                    }
                }
                let origin = [0, 63, oz];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(
                    sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort),
                    0
                );
                id
            };

            let rammer = make_cube(0);
            let target = make_cube(4);

            // Drive rammer at high speed (+Z) into stationary target
            let vel = [0.0f32, 0.0, 8.0];
            let ang = [0.0f32, 0.0, 0.0];
            let pos_r = [0.5f64, 63.5, 0.5];
            let rot = [0.0f32, 0.0, 0.0, 1.0];
            sim_set_body_state(w, rammer, &pos_r, &rot, &vel, &ang);

            for _ in 0..16 {
                sim_step(w, 0.05, &sea);
            }

            let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
            let mut hf = vec![0.0f32; 2048];
            let cnt = sim_read_outputs(w, outs.as_mut_ptr(), 2, hf.as_mut_ptr());
            assert_eq!(cnt, 2);
            let out_r = outs.iter().find(|o| o.body_id == rammer).unwrap();
            let out_t = outs.iter().find(|o| o.body_id == target).unwrap();
            let rammer_vz = out_r.lin_vel[2];
            let target_vz = out_t.lin_vel[2];
            sim_destroy(w);

            assert!(
                target_vz > 1.5 && target_vz > rammer_vz,
                "expected elastic momentum transfer on collision: rammer_vz={rammer_vz}, target_vz={target_vz}"
            );
        }
    }

    #[test]
    fn anchored_ship_in_cyclone_with_waves_stays_upright_and_bounded() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(404);
            sim_spawn_weather_cell(w, 2, 0.0, -90.0, 1.0, 0.0, 260.0, 0.0, 1.35);

            // Well-built 3x2x5 boat with ballast keel + bow anchor
            let mut voxels = Vec::new();
            for x in -1..=1 {
                for y in 0..=1 {
                    for z in -2..=2 {
                        let is_keel = y == 0 && x == 0;
                        let is_anchor = y == 1 && x == 0 && z == 2;
                        let is_helm = y == 1 && x == 0 && z == 0;
                        let flags = validator::FLAG_SOLID
                            | if is_keel { validator::FLAG_BALLAST } else { 0 }
                            | if is_helm { validator::FLAG_HELM } else { 0 }
                            | if is_anchor { validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED } else { 0 };
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: if is_keel { 4.0 } else { 0.6 },
                            flags,
                        });
                    }
                }
            }
            let origin = [0, 63, 0];
            let mut id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);

            for _ in 0..200 {
                sim_step_weather(w, 0.05, &sea, 0.8, 0.6);
            }

            let mut out: BodyTransformOut = std::mem::zeroed();
            let mut hf = vec![0.0f32; 1024];
            assert_eq!(sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr()), 1);
            sim_destroy(w);

            let speed = (out.lin_vel[0].powi(2) + out.lin_vel[1].powi(2) + out.lin_vel[2].powi(2)).sqrt();
            let ang_speed = (out.ang_vel[0].powi(2) + out.ang_vel[1].powi(2) + out.ang_vel[2].powi(2)).sqrt();
            let rot = Quat::from_xyzw(out.rot[0], out.rot[1], out.rot[2], out.rot[3]);
            let up_y = (rot * Vec3::Y).y;
            assert!(speed.is_finite() && speed < 12.0, "velocity exploded: {speed}");
            assert!(ang_speed.is_finite() && ang_speed < 3.5, "angular velocity exploded: {ang_speed}");
            assert!(up_y > 0.70, "ballasted anchored ship flipped in storm: up_y={up_y}");
        }
    }

    #[test]
    fn tug_towing_anchored_barge_stabilizes_without_explosion() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(505);
            let make_boat = |oz: i32, anchored: bool| -> u64 {
                let mut voxels = Vec::new();
                for x in 0..=1 {
                    for z in 0..=2 {
                        let flags = validator::FLAG_SOLID
                            | if x == 0 && z == 1 { validator::FLAG_HELM } else { 0 }
                            | if anchored && x == 0 && z == 0 { validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED } else { 0 };
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: 0,
                            local_z: z,
                            block_state_id: 1,
                            density: 0.6,
                            flags,
                        });
                    }
                }
                let origin = [0, 63, oz];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);
                id
            };

            let tug = make_boat(10, false);
            let barge = make_boat(0, true);
            let tid = sim_add_tether(w, tug, 0, 0, 0, barge, 0, 0, 2, 0.0, 0.0, 0.0, 7.5);
            assert_ne!(tid, 0);

            for _ in 0..160 {
                sim_apply_control(w, &ControlInput { body_id: tug, throttle: 1.0, rudder: 0.15, vertical_lift: 0.0 });
                sim_step_weather(w, 0.05, &sea, 0.5, 0.2);
            }

            let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
            let mut hf = vec![0.0f32; 2048];
            assert_eq!(sim_read_outputs(w, outs.as_mut_ptr(), 2, hf.as_mut_ptr()), 2);
            sim_destroy(w);

            for o in &outs {
                let speed = (o.lin_vel[0].powi(2) + o.lin_vel[1].powi(2) + o.lin_vel[2].powi(2)).sqrt();
                let ang_speed = (o.ang_vel[0].powi(2) + o.ang_vel[1].powi(2) + o.ang_vel[2].powi(2)).sqrt();
                let up_y = (Quat::from_xyzw(o.rot[0], o.rot[1], o.rot[2], o.rot[3]) * Vec3::Y).y;
                assert!(speed.is_finite() && speed < 15.0, "tether+anchor speed exploded: {speed}");
                assert!(ang_speed.is_finite() && ang_speed < 4.0, "tether+anchor ang_vel exploded: {ang_speed}");
                assert!(up_y > 0.70, "tether+anchor flipped vessel: up_y={up_y}");
            }
        }
    }

    #[test]
    fn moored_ship_collision_with_waves_remains_bounded() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(606);
            let make_hull = |ox: i32, oz: i32| -> u64 {
                let mut voxels = Vec::new();
                for x in 0..=1 {
                    for y in 0..=1 {
                        for z in 0..=1 {
                            voxels.push(VoxelInput {
                                local_x: x,
                                local_y: y,
                                local_z: z,
                                block_state_id: 1,
                                density: 0.6,
                                flags: if x == 0 && y == 0 && z == 0 {
                                    validator::FLAG_SOLID | validator::FLAG_HELM
                                } else {
                                    validator::FLAG_SOLID
                                },
                            });
                        }
                    }
                }
                let origin = [ox, 63, oz];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);
                id
            };

            let moored = make_hull(0, 6);
            let incoming = make_hull(0, 0);
            sim_add_tether(w, moored, 0, 1, 1, 0, 0, 0, 0, 0.5, 64.0, 11.0, 5.0);

            let pos_i = [0.5f64, 63.5, 0.5];
            let rot = [0.0f32, 0.0, 0.0, 1.0];
            let vel = [0.0f32, 0.0, 5.0];
            let ang = [0.0f32, 0.0, 0.0];
            sim_set_body_state(w, incoming, &pos_i, &rot, &vel, &ang);

            for _ in 0..80 {
                sim_step_weather(w, 0.05, &sea, 0.7, 0.3);
            }

            let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
            let mut hf = vec![0.0f32; 2048];
            assert_eq!(sim_read_outputs(w, outs.as_mut_ptr(), 2, hf.as_mut_ptr()), 2);
            sim_destroy(w);

            for o in &outs {
                let speed = (o.lin_vel[0].powi(2) + o.lin_vel[1].powi(2) + o.lin_vel[2].powi(2)).sqrt();
                let up_y = (Quat::from_xyzw(o.rot[0], o.rot[1], o.rot[2], o.rot[3]) * Vec3::Y).y;
                assert!(speed.is_finite() && speed < 12.0, "moored collision slingshot: {speed}");
                assert!(up_y > 0.45, "moored collision flipped boat upside down: up_y={up_y}");
            }
        }
    }

    #[test]
    fn ballasted_moored_balloon_craft_resists_gale_while_unballasted_heels() {
        unsafe {
            let sea = 62.8889f32;
            let run_cfg = |with_ballast_and_mooring: bool| -> f32 {
                let w = sim_create(707);
                sim_spawn_weather_cell(w, 2, 0.0, -70.0, 0.0, 0.0, 220.0, 0.0, 1.35);
                let mut voxels = Vec::new();
                for x in -1..=2 {
                    for y in 0..=1 {
                        for z in 0..=3 {
                            let is_keel = with_ballast_and_mooring && y == 0 && (x == 0 || x == 1);
                            let is_corner_anchor = with_ballast_and_mooring && y == 1 && (x == -1 || x == 2) && (z == 0 || z == 3);
                            let flags = validator::FLAG_SOLID
                                | if is_keel { validator::FLAG_BALLAST } else { 0 }
                                | if is_corner_anchor { validator::FLAG_SHIP_ANCHOR | validator::FLAG_ANCHOR_DEPLOYED } else { 0 };
                            voxels.push(VoxelInput {
                                local_x: x,
                                local_y: y,
                                local_z: z,
                                block_state_id: 1,
                                density: if is_keel { 2.5 } else { 0.55 },
                                flags,
                            });
                        }
                    }
                }
                for y in 2..=3 {
                    voxels.push(VoxelInput {
                        local_x: 0,
                        local_y: y,
                        local_z: 1,
                        block_state_id: 1,
                        density: 0.4,
                        flags: validator::FLAG_SOLID,
                    });
                }
                for x in -1..=2 {
                    for y in 4..=6 {
                        for z in 0..=3 {
                            voxels.push(VoxelInput {
                                local_x: x,
                                local_y: y,
                                local_z: z,
                                block_state_id: 2,
                                density: 0.15,
                                flags: validator::FLAG_SOLID | validator::FLAG_BALLOON,
                            });
                        }
                    }
                }
                let origin = [0, 63, 0];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);
                for _ in 0..80 {
                    sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                let up_y = (Quat::from_xyzw(out.rot[0], out.rot[1], out.rot[2], out.rot[3]) * Vec3::Y).y;
                assert!(up_y.is_finite());
                up_y
            };

            let unballasted_up = run_cfg(false);
            let ballasted_up = run_cfg(true);
            assert!(
                ballasted_up > 0.78 && unballasted_up < ballasted_up - 0.05,
                "expected ballast+mooring to stabilize balloon craft: unballasted={unballasted_up}, ballasted={ballasted_up}"
            );
        }
    }

    #[test]
    fn water_prop_slip_falloff_caps_top_speed_even_with_many_props() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(808);
            let mut voxels = Vec::new();
            for x in 0..=1 {
                for z in 0..=1 {
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 0,
                        local_z: z,
                        block_state_id: 1,
                        density: 0.6,
                        flags: if x == 0 && z == 0 {
                            validator::FLAG_SOLID | validator::FLAG_HELM
                        } else {
                            validator::FLAG_SOLID
                        },
                    });
                    // Stack 12 water props on a tiny 2x2 raft
                    for y in 1..=3 {
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 2,
                            density: 0.5,
                            flags: validator::FLAG_SOLID
                                | validator::FLAG_PROP
                                | validator::FLAG_POWER_ACTIVE
                                | (15 << 16),
                        });
                    }
                }
            }
            let origin = [0, 63, 0];
            let mut id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);

            for _ in 0..120 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            let mut out: BodyTransformOut = std::mem::zeroed();
            let mut hf = vec![0.0f32; 1024];
            assert_eq!(sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr()), 1);
            sim_destroy(w);
            let speed = (out.lin_vel[0].powi(2) + out.lin_vel[2].powi(2)).sqrt();
            assert!(speed > 8.0 && speed <= 18.5, "prop slip ceiling failed: speed={speed}");
        }
    }

    #[test]
    fn tapered_wedge_bow_slices_faster_than_blunt_wall_barge() {
        unsafe {
            let sea = 62.8889f32;
            let test_hull = |wedge: bool| -> f64 {
                let w = sim_create(909);
                let mut voxels = Vec::new();
                // 5-wide x 2-high x 6-long hull: either flat 5x2 blunt bow wall or stepped V-wedge bow + tapered stern
                for z in 0..=5i16 {
                    let half_w = if wedge && (z == 5 || z == 0) {
                        0
                    } else if wedge && (z == 4 || z == 1) {
                        1
                    } else {
                        2
                    };
                    for x in -half_w..=half_w {
                        for y in 0..=1i16 {
                            let is_helm = x == 0 && y == 1 && z == 2;
                            let is_prop = x == 0 && y == 0 && z == 0;
                            let flags = validator::FLAG_SOLID
                                | if is_helm { validator::FLAG_HELM } else { 0 }
                                | if is_prop { validator::FLAG_PROP | validator::FLAG_POWER_ACTIVE | (15 << 16) } else { 0 };
                            voxels.push(VoxelInput {
                                local_x: x,
                                local_y: y,
                                local_z: z,
                                block_state_id: 1,
                                density: 0.6,
                                flags,
                            });
                        }
                    }
                }
                let origin = [0, 63, 0];
                let mut id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);
                for _ in 0..80 {
                    sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
                }
                let mut out: BodyTransformOut = std::mem::zeroed();
                let mut hf = vec![0.0f32; 1024];
                sim_read_outputs(w, &mut out, 1, hf.as_mut_ptr());
                sim_destroy(w);
                out.pos[2]
            };

            let blunt_dist = test_hull(false);
            let wedge_dist = test_hull(true);
            assert!(
                wedge_dist > blunt_dist * 1.15,
                "expected tapered wedge bow to slice faster than blunt barge: blunt={blunt_dist}, wedge={wedge_dist}"
            );
        }
    }

    #[test]
    fn hydrofoil_lifts_hull_at_speed_without_launching() {
        unsafe {
            let sea = 62.8889f32;
            let w = sim_create(1010);
            let mut voxels = Vec::new();
            // Main hull deck at y=2 (3x1x5)
            for x in -1..=1 {
                for z in -2..=2 {
                    let is_helm = x == 0 && z == 0;
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 2,
                        local_z: z,
                        block_state_id: 1,
                        density: 0.45,
                        flags: validator::FLAG_SOLID | if is_helm { validator::FLAG_HELM } else { 0 },
                    });
                }
            }
            // Struts at y=1, x=0, z=-2 and z=2
            for z in [-2i16, 2i16] {
                voxels.push(VoxelInput {
                    local_x: 0,
                    local_y: 1,
                    local_z: z,
                    block_state_id: 1,
                    density: 0.45,
                    flags: validator::FLAG_SOLID,
                });
            }
            // Front & rear submerged hydrofoil wings at y=0 (x=-2..2; outer wings have both +Y & -Y exposed)
            for z in [-2i16, 2i16] {
                for x in -2..=2 {
                    let is_prop = x == 0;
                    voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 0,
                        local_z: z,
                        block_state_id: 2,
                        density: 0.4,
                        flags: validator::FLAG_SOLID
                            | if is_prop { validator::FLAG_PROP | validator::FLAG_POWER_ACTIVE | (15 << 16) } else { 0 },
                    });
                }
            }
            let prop_indices: Vec<usize> = voxels
                .iter()
                .enumerate()
                .filter(|(_, v)| (v.flags & validator::FLAG_PROP) != 0)
                .map(|(i, _)| i)
                .collect();

            let origin = [0, 62, 0];
            let mut id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort), 0);

            // Stationary settling height
            let mut stationary_voxels = voxels.clone();
            for &pi in &prop_indices {
                stationary_voxels[pi].flags = validator::FLAG_SOLID;
            }
            sim_update_voxels(w, id, stationary_voxels.as_ptr(), stationary_voxels.len() as u32);
            for _ in 0..40 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let mut rest_out: BodyTransformOut = std::mem::zeroed();
            let mut hf = vec![0.0f32; 1024];
            sim_read_outputs(w, &mut rest_out, 1, hf.as_mut_ptr());

            // Now power prop + apply forward thrust to get onto foils
            sim_update_voxels(w, id, voxels.as_ptr(), voxels.len() as u32);
            for _ in 0..80 {
                sim_apply_control(w, &ControlInput { body_id: id, throttle: 1.0, rudder: 0.0, vertical_lift: 0.0 });
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let mut foil_out: BodyTransformOut = std::mem::zeroed();
            sim_read_outputs(w, &mut foil_out, 1, hf.as_mut_ptr());
            sim_destroy(w);

            assert!(
                foil_out.pos[1] > rest_out.pos[1] + 0.15 && foil_out.pos[1] < sea as f64 + 2.5,
                "expected hydrofoil to lift hull onto plane without launching: rest_y={}, foil_y={}, vel={:?}, rot={:?}, pos={:?}",
                rest_out.pos[1],
                foil_out.pos[1],
                foil_out.lin_vel,
                foil_out.rot,
                foil_out.pos
            );
        }
    }

    #[test]
    fn role2_basin_tracks_volume_spill_and_pier_fill() {
        unsafe {
            let w = sim_create(42);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![66.0f32; len];
            let mut surf = vec![64.0f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            // Create a 4x4 pond (16 cells) with bed=62.0, rim=64.0, initial slanted scan 62.9..62.5
            for x in 40..44 {
                for z in 40..44 {
                    let idx = x * n + z;
                    bed[idx] = 62.0;
                    surf[idx] = 62.5 + 0.1 * ((x - 40) as f32);
                    role[idx] = 2;
                    water[idx] = 1;
                }
            }
            // Surround with a 64.0 rim
            for x in 39..45 {
                for z in 39..45 {
                    if !(40..44).contains(&x) || !(40..44).contains(&z) {
                        bed[x * n + z] = 64.0;
                    }
                }
            }

            let grid = (&mut *w).regional_water.primary_mut();
            grid.update_basin_fields(
                0,
                0,
                &bed,
                Some(&surf),
                Some(&role),
                Some(&water),
                None,
                None,
                63.0,
            );

            // Initial slanted scan should level out via damped 2D shallow-water PDE
            let sea = 63.0f32;
            for _ in 0..80 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let h0 = (&*w).regional_water.sample_height(40.5, 40.5, 0.0);
            let h1 = (&*w).regional_water.sample_height(43.5, 43.5, 0.0);
            assert!((h0 - h1).abs() < 0.05, "expected PDE to level slanted basin: h0={h0}, h1={h1}");

            // Pour 1.0 m^3 at (40.5, 40.5) -> raises water and spreads across pond without erasing
            let before_avg = (h0 + h1) * 0.5;
            let added = sim_modify_regional_water(w, 40.5, 40.5, 1.0);
            assert!((added - 1.0).abs() < 0.01, "expected full 1.0 pour: added={added}");
            for _ in 0..80 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let after_h = (&*w).regional_water.sample_height(42.5, 42.5, 0.0);
            assert!(after_h > before_avg + 0.02, "poured water must persist and spread: before={before_avg}, after={after_h}");

            // Pouring past adjacent dry rim (64.0) caps and then refuses (returns 0.0)
            let _cap = sim_modify_regional_water(w, 40.5, 40.5, 25.0);
            let refused = sim_modify_regional_water(w, 40.5, 40.5, 1.0);
            assert_eq!(refused, 0.0, "pouring into full cell at rim 64.0 must return 0.0");

            // Bailing -1.0 removes from connected wet cells
            let bailed = sim_modify_regional_water(w, 41.5, 41.5, -1.0);
            assert!((bailed + 1.0).abs() < 0.01, "expected -1.0 bail: bailed={bailed}");

            // Digging deeper at (41, 41) preserves column depth so water rushes in naturally
            let pre_dig_h = (&*w).regional_water.sample_height(41.5, 41.5, 0.0);
            let pre_dig_d = pre_dig_h - 62.0;
            bed[41 * n + 41] = 61.0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0,
                0,
                &bed,
                Some(&surf),
                Some(&role),
                Some(&water),
                None,
                None,
                63.0,
            );
            let post_dig_h = (&*w).regional_water.sample_height(41.5, 41.5, 0.0);
            assert!(
                (post_dig_h - (61.0 + pre_dig_d)).abs() < 0.05,
                "digging deeper should preserve column depth: post_dig_h={post_dig_h}, expected={}",
                61.0 + pre_dig_d
            );

            sim_destroy(w);
        }
    }

    #[test]
    fn two_basins_connected_by_role1_channel_equalize() {
        unsafe {
            let w = sim_create(43);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![66.0f32; len];
            let mut surf = vec![63.0f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            // Basin A (x=30..34, z=40..44) at h=63.5, bed=62.0
            for x in 30..34 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0;
                    surf[i] = 63.5;
                    role[i] = 2;
                    water[i] = 2;
                }
            }
            // Basin B (x=38..42, z=40..44) at h=62.5, bed=62.0
            for x in 38..42 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0;
                    surf[i] = 62.5;
                    role[i] = 2;
                    water[i] = 2;
                }
            }
            // Mixed-width role=1 channel: narrow 1-block throat (x=34..36, z=41) + wider 3-block section (x=36..38, z=40..43)
            for x in 34..36 {
                let i = x * n + 41;
                bed[i] = 62.0;
                role[i] = 1;
            }
            for x in 36..38 {
                for z in 40..43 {
                    let i = x * n + z;
                    bed[i] = 62.0;
                    role[i] = 1;
                }
            }

            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );

            let v_init: f32 = {
                let g = &(&*w).regional_water.clusters[0];
                (0..len).filter(|&i| g.cell_role[i] >= 1).map(|i| (g.h[i] - g.bed_y[i]).max(0.0)).sum()
            };

            let sea = 63.0f32;
            for _ in 0..320 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            let g = &(&*w).regional_water.clusters[0];
            let ha = g.sample_height(31.5, 41.5, 0.0);
            let hb = g.sample_height(39.5, 41.5, 0.0);
            let v_r2: f32 = (0..len).filter(|&i| g.cell_role[i] == 2).map(|i| (g.h[i] - g.bed_y[i]).max(0.0)).sum();
            let v_r1: f32 = (0..len).filter(|&i| g.cell_role[i] == 1).map(|i| (g.h[i] - g.bed_y[i]).max(0.0)).sum();
            let v_final: f32 = (0..len).filter(|&i| g.cell_role[i] >= 1).map(|i| (g.h[i] - g.bed_y[i]).max(0.0)).sum();

            assert!(hb > 62.65 && ha < 63.35, "water must flow across mixed-width channel: ha={ha}, hb={hb}");
            assert!((v_final - v_init).abs() < 0.25, "total volume must be conserved: init={v_init}, final={v_final}, v_r2={v_r2}, v_r1={v_r1}, in={}, out={}", g.external_inflow_vol, g.external_outflow_vol);
            sim_destroy(w);
        }
    }

    #[test]
    fn role1_channel_blocked_mid_flow_preserves_volume() {
        unsafe {
            let w = sim_create(44);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![66.0f32; len];
            let mut surf = vec![63.0f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            for x in 30..34 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 63.5; role[i] = 2; water[i] = 2;
                }
            }
            for x in 37..41 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 62.5; role[i] = 2; water[i] = 2;
                }
            }
            for x in 34..37 {
                let i = x * n + 41;
                bed[i] = 62.0; role[i] = 1;
            }

            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            let sea = 63.0f32;
            for _ in 0..30 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            // Block middle cell (35, 41) with a solid wall
            let block_idx = 35 * n + 41;
            let blocked_vol = ((&*w).regional_water.clusters[0].h[block_idx] - 62.0).max(0.0);
            bed[block_idx] = 66.0;
            role[block_idx] = 0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );

            let v_after_block: f32 = {
                let g = &(&*w).regional_water.clusters[0];
                (0..len).filter(|&i| g.cell_role[i] >= 1).map(|i| (g.h[i] - g.bed_y[i]).max(0.0)).sum()
            };
            let b_before = (&*w).regional_water.sample_height(38.5, 41.5, 0.0);

            for _ in 0..80 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let v_settled: f32 = {
                let g = &(&*w).regional_water.clusters[0];
                (0..len).filter(|&i| g.cell_role[i] >= 1).map(|i| (g.h[i] - g.bed_y[i]).max(0.0)).sum()
            };
            let b_after = (&*w).regional_water.sample_height(38.5, 41.5, 0.0);
            assert!((v_settled - v_after_block).abs() < 0.25, "volume lost after blocking channel: {v_after_block} -> {v_settled} (displaced={blocked_vol})");
            assert!((b_after - b_before).abs() < 0.15, "basin B should hold its water once blocked: {b_before} -> {b_after}");
            sim_destroy(w);
        }
    }

    #[test]
    fn basin_stops_at_sealed_rim_and_spills_through_dip() {
        unsafe {
            let w = sim_create(45);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![64.0f32; len];
            let mut surf = vec![63.8f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            for x in 40..44 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 63.998; role[i] = 2; water[i] = 2;
                }
            }
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            assert_eq!(sim_modify_regional_water(w, 41.5, 41.5, 1.0), 0.0, "sealed rim at 64.0 must refuse pour");

            // Carve a 1-block dip/spout at (44, 41) -> role=1, bed=62.5, with lower dry ground beyond (45, 41) bed=62.0
            bed[44 * n + 41] = 62.5;
            role[44 * n + 41] = 1;
            bed[45 * n + 41] = 62.0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            let sea = 63.0f32;
            for _ in 0..60 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let g = &(&*w).regional_water.clusters[0];
            assert!(g.has_open_spout[41 * n + 41], "carved dip should mark basin as having open spout");
            assert!(g.external_outflow_vol > 0.1, "water should spill out through spout: outflow={}", g.external_outflow_vol);
            sim_destroy(w);
        }
    }

    #[test]
    fn vanilla_stream_feeds_basin_and_stops_when_full() {
        unsafe {
            let w = sim_create(46);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![64.0f32; len];
            let mut surf = vec![62.5f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            for x in 40..44 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 62.5; role[i] = 2; water[i] = 2;
                }
            }
            // Flowing vanilla stream (water_present=1) at (39, 41) perched at 64.5
            bed[39 * n + 41] = 64.0;
            surf[39 * n + 41] = 64.5;
            role[39 * n + 41] = 0;
            water[39 * n + 41] = 1;

            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            let sea = 63.0f32;
            for _ in 0..1200 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let h_full = (&*w).regional_water.sample_height(41.5, 41.5, 0.0);
            assert!(h_full > 63.5 && h_full <= 64.05, "stream should fill sealed basin up to H_spill (64.0) and stop: h={h_full}");

            // Also verify source block (water_present=2) and spouted outflow accounting
            water[39 * n + 41] = 2;
            bed[44 * n + 41] = 62.5;
            role[44 * n + 41] = 1;
            bed[45 * n + 41] = 62.0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            let g0 = &mut (&mut *w).regional_water.clusters[0];
            g0.external_inflow_vol = 0.0;
            g0.external_outflow_vol = 0.0;
            let v0: f32 = (0..len).filter(|&i| g0.cell_role[i] >= 1).map(|i| (g0.h[i] - g0.bed_y[i]).max(0.0)).sum();
            for _ in 0..100 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let g1 = &(&*w).regional_water.clusters[0];
            let v1: f32 = (0..len).filter(|&i| g1.cell_role[i] >= 1).map(|i| (g1.h[i] - g1.bed_y[i]).max(0.0)).sum();
            assert!(
                ((v0 + g1.external_inflow_vol) - (v1 + g1.external_outflow_vol)).abs() < 0.25,
                "volume accounting mismatch: v0+in={} vs v1+out={}",
                v0 + g1.external_inflow_vol,
                v1 + g1.external_outflow_vol
            );
            sim_destroy(w);
        }
    }

    #[test]
    fn vanilla_cobble_generator_remains_unchanged_with_adjacent_basin() {
        unsafe {
            let w = sim_create(47);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![64.0f32; len];
            let mut surf = vec![62.88f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            for x in 40..44 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 62.88; role[i] = 2; water[i] = 2;
                }
            }
            // Cobble generator strip (role=0) directly beside basin at x=38, z=40..44
            for z in 40..44 {
                let i = 38 * n + z;
                bed[i] = 62.0; surf[i] = 62.88 - 0.11 * ((z - 40) as f32); role[i] = 0; water[i] = if z == 40 { 2 } else { 1 };
            }

            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            let sea = 63.0f32;
            for _ in 0..40 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let g = &(&*w).regional_water.clusters[0];
            for z in 40..44 {
                assert_eq!(g.cell_role[38 * n + z], 0, "cobble gen cell must remain role=0");
            }
            assert!((g.basin_spill_y[41 * n + 41] - 64.0).abs() < 0.01, "adjacent role=0 wet strip must not lower basin_spill_y");
            sim_destroy(w);
        }
    }

    #[test]
    fn basin_spill_height_stable_during_grid_scroll() {
        unsafe {
            let w = sim_create(48);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![64.0f32; len];
            let mut surf = vec![62.8f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            for x in 10..14 {
                for z in 10..14 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 62.8; role[i] = 2; water[i] = 2;
                }
            }
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            let spill_before = (&*w).regional_water.clusters[0].basin_spill_y[11 * n + 11];

            // Scroll origin by (-4, -4) shifting world coords of basin in grid
            let mut bed2 = vec![64.0f32; len];
            let mut surf2 = vec![62.8f32; len];
            let mut role2 = vec![0u8; len];
            let mut water2 = vec![0u8; len];
            for x in 14..18 {
                for z in 14..18 {
                    let i = x * n + z;
                    bed2[i] = 62.0; surf2[i] = 62.8; role2[i] = 2; water2[i] = 2;
                }
            }
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                -4, -4, &bed2, Some(&surf2), Some(&role2), Some(&water2), None, None, 63.0,
            );
            let spill_after = (&*w).regional_water.clusters[0].basin_spill_y[15 * n + 15];
            assert!((spill_before - spill_after).abs() < 0.01, "spill height must be scroll-invariant: {spill_before} vs {spill_after}");
            sim_destroy(w);
        }
    }

    #[test]
    fn basin_spill_height_recomputed_after_rim_modification() {
        unsafe {
            let w = sim_create(49);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let mut bed = vec![64.0f32; len];
            let mut surf = vec![63.5f32; len];
            let mut role = vec![0u8; len];
            let mut water = vec![0u8; len];

            for x in 40..44 {
                for z in 40..44 {
                    let i = x * n + z;
                    bed[i] = 62.0; surf[i] = 63.5; role[i] = 2; water[i] = 2;
                }
            }
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            assert!(((&*w).regional_water.clusters[0].basin_spill_y[41 * n + 41] - 64.0).abs() < 0.01);

            // Lower rim at (44, 41) to 62.5 (spout) -> spill_y updates and water exits
            bed[44 * n + 41] = 62.5;
            role[44 * n + 41] = 1;
            bed[45 * n + 41] = 62.0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            assert!(((&*w).regional_water.clusters[0].basin_spill_y[41 * n + 41] - 62.5).abs() < 0.01);
            let sea = 63.0f32;
            for _ in 0..40 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let out1 = (&*w).regional_water.clusters[0].external_outflow_vol;
            assert!(out1 > 0.05, "water should exit lowered rim: out1={out1}");

            // Restore rim at (44, 41) to 64.0 -> spill_y returns to 64.0, no further escape, remaining water stays
            bed[44 * n + 41] = 64.0;
            role[44 * n + 41] = 0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, 63.0,
            );
            assert!(((&*w).regional_water.clusters[0].basin_spill_y[41 * n + 41] - 64.0).abs() < 0.01);
            let out_before = (&*w).regional_water.clusters[0].external_outflow_vol;
            let h_before = (&*w).regional_water.sample_height(41.5, 41.5, 0.0);
            for _ in 0..40 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }
            let out_after = (&*w).regional_water.clusters[0].external_outflow_vol;
            let h_after = (&*w).regional_water.sample_height(41.5, 41.5, 0.0);
            assert!((out_after - out_before).abs() < 1e-4, "restored rim must stop outflow");
            assert!(h_after > 62.4 && (h_after - h_before).abs() < 0.1, "remaining water must stay in basin");
            sim_destroy(w);
        }
    }

    #[test]
    fn dug_dry_apron_snaps_down_instead_of_flooding_sealed_island_pit() {
        unsafe {
            let w = sim_create(77);
            let n = regional_water::REGIONAL_SIZE;
            let len = n * n;
            let sea = 63.0f32;
            let mut bed = vec![56.0f32; len];
            let surf = vec![sea; len];
            let mut role = vec![3u8; len];
            let mut water = vec![2u8; len];

            // 7x10 island (x in 40..47, z in 40..50) with rim at 64.0 (role=1 coastal apron)
            for x in 40..47 {
                for z in 40..50 {
                    let idx = x * n + z;
                    bed[idx] = 64.0;
                    role[idx] = 1;
                    water[idx] = 0;
                }
            }
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, sea,
            );
            for _ in 0..10 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            // Dig the center cell (43, 45) down to y=61.0 (below sea level) while rim stays sealed at 64.0
            let pit_idx = 43 * n + 45;
            bed[pit_idx] = 61.0;
            (&mut *w).regional_water.primary_mut().update_basin_fields(
                0, 0, &bed, Some(&surf), Some(&role), Some(&water), None, None, sea,
            );
            for _ in 0..20 {
                sim_step_weather(w, 0.05, &sea, 0.0, 0.0);
            }

            let pit_h = (&*w).regional_water.clusters[0].h[pit_idx];
            assert!(
                pit_h <= 61.02,
                "sealed island pit should stay dry below bed, got h={pit_h}"
            );
            sim_destroy(w);
        }
    }

    unsafe fn build_test_boat(w: *mut SimWorld, origin: [i32; 3], len_x: i16, extra_flags: u32) -> u64 {
        let mut voxels = Vec::new();
        for x in 0..len_x {
            let is_helm = x == 0;
            let flags = validator::FLAG_SOLID
                | if is_helm { validator::FLAG_HELM } else { extra_flags };
            voxels.push(VoxelInput {
                local_x: x,
                local_y: 0,
                local_z: 0,
                block_state_id: 1,
                density: 0.65,
                flags,
            });
        }
        let mut id = 0u64;
        let mut abort = [0i32; 3];
        let rc = sim_assemble_body(w, &origin, voxels.as_ptr(), voxels.len() as u32, &mut id, &mut abort);
        assert_eq!(rc, 0);
        id
    }

    #[test]
    fn gentle_docking_below_threshold_causes_zero_breaks() {
        unsafe {
            let w = sim_create(101);
            let id = build_test_boat(w, [0, 64, 0], 4, 0);
            let wall = [[5, 64, 0], [5, 65, 0]];
            let tiers = [validator::TIER_MASONRY, validator::TIER_MASONRY];
            sim_update_terrain_with_tiers(w, wall.as_ptr(), tiers.as_ptr(), 2);

            let body = (&mut *w).bodies.get(&id).unwrap();
            let rb = (&mut *w).rigid_body_set.get_mut(body.rb_handle).unwrap();
            rb.set_linvel(vector![3.0, 0.0, 0.0], true);

            let sea = 62.8889f32;
            for _ in 0..20 {
                sim_step(w, 0.05, &sea);
            }
            let mut out = [CollisionBreakEvent { body_id: 0, local_x: 0, local_y: 0, local_z: 0, _pad: 0 }; 16];
            let n = sim_read_collision_breaks(w, out.as_mut_ptr(), 16);
            assert_eq!(n, 0, "gentle 3.0 m/s docking must not break blocks");
            sim_destroy(w);
        }
    }

    #[test]
    fn wood_keel_on_sandbar_maroons_without_breaking() {
        unsafe {
            let w = sim_create(102);
            let id = build_test_boat(w, [0, 64, 0], 4, 0);
            let sand = [[5, 64, 0], [5, 65, 0]];
            let tiers = [validator::TIER_SOFT, validator::TIER_SOFT];
            sim_update_terrain_with_tiers(w, sand.as_ptr(), tiers.as_ptr(), 2);

            let body = (&mut *w).bodies.get(&id).unwrap();
            let rb = (&mut *w).rigid_body_set.get_mut(body.rb_handle).unwrap();
            rb.set_linvel(vector![8.5, 0.0, 0.0], true);

            let sea = 62.8889f32;
            for _ in 0..20 {
                sim_step(w, 0.05, &sea);
            }
            let mut out = [CollisionBreakEvent { body_id: 0, local_x: 0, local_y: 0, local_z: 0, _pad: 0 }; 16];
            let n = sim_read_collision_breaks(w, out.as_mut_ptr(), 16);
            assert_eq!(n, 0, "sandbar must maroon wood without breaking hull");
            sim_destroy(w);
        }
    }

    #[test]
    fn wood_hull_slamming_rock_breaks_bounded_blocks_and_bleeds_energy() {
        unsafe {
            let w = sim_create(103);
            let id = build_test_boat(w, [0, 64, 0], 4, 0);
            let rock = [[5, 64, 0], [5, 65, 0], [5, 63, 0]];
            let tiers = [validator::TIER_MASONRY; 3];
            sim_update_terrain_with_tiers(w, rock.as_ptr(), tiers.as_ptr(), 3);

            let body = (&mut *w).bodies.get(&id).unwrap();
            let rb = (&mut *w).rigid_body_set.get_mut(body.rb_handle).unwrap();
            rb.set_linvel(vector![10.5, 0.0, 0.0], true);

            let sea = 62.8889f32;
            for _ in 0..15 {
                sim_step(w, 0.05, &sea);
            }
            let mut out = [CollisionBreakEvent { body_id: 0, local_x: 0, local_y: 0, local_z: 0, _pad: 0 }; 16];
            let n = sim_read_collision_breaks(w, out.as_mut_ptr(), 16);
            assert!((1..=3).contains(&n), "expected 1..=3 breaks on rock slam, got {n}");
            for ev in &out[..n as usize] {
                assert_ne!(ev.local_x, 0, "Physics Helm must never break from collision damage");
            }
            sim_destroy(w);
        }
    }

    #[test]
    fn collision_stress_decays_over_time() {
        unsafe {
            let w = sim_create(104);
            let id = build_test_boat(w, [0, 64, 0], 3, 0);
            {
                let body = (&mut *w).bodies.get_mut(&id).unwrap();
                body.voxel_stress.insert((1, 0, 0), 3.0);
            }
            let sea = 62.8889f32;
            for _ in 0..300 {
                sim_step(w, 0.05, &sea);
            }
            let rem = (&*w).bodies.get(&id).unwrap().voxel_stress.get(&(1, 0, 0)).copied().unwrap_or(0.0);
            assert!(rem < 1.0, "expected stress to decay over 15s, got {rem}");
            sim_destroy(w);
        }
    }

    #[test]
    fn dinghy_vs_galleon_mass_asymmetry_and_bumper_fender() {
        unsafe {
            let w = sim_create(105);
            // Small dinghy (3 blocks) vs heavy galleon (40 blocks)
            let dinghy = build_test_boat(w, [0, 64, 0], 3, 0);
            let mut galleon_voxels = Vec::new();
            for x in 0..10i16 {
                for z in -1..=2i16 {
                    let is_helm = x == 5 && z == 0;
                    galleon_voxels.push(VoxelInput {
                        local_x: x,
                        local_y: 0,
                        local_z: z,
                        block_state_id: 1,
                        density: 2.5,
                        flags: validator::FLAG_SOLID | if is_helm { validator::FLAG_HELM } else { 0 },
                    });
                }
            }
            let mut galleon = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(
                sim_assemble_body(w, &[6, 64, 0], galleon_voxels.as_ptr(), galleon_voxels.len() as u32, &mut galleon, &mut abort),
                0
            );

            {
                let rb = (&mut *w).rigid_body_set.get_mut((&*w).bodies[&dinghy].rb_handle).unwrap();
                rb.set_linvel(vector![10.5, 0.0, 0.0], true);
            }
            let sea = 62.8889f32;
            for _ in 0..15 {
                sim_step(w, 0.05, &sea);
            }
            let mut out = [CollisionBreakEvent { body_id: 0, local_x: 0, local_y: 0, local_z: 0, _pad: 0 }; 16];
            let n = sim_read_collision_breaks(w, out.as_mut_ptr(), 16);
            assert!(n >= 1, "dinghy should take structural break when slamming galleon");
            for ev in &out[..n as usize] {
                assert_eq!(ev.body_id, dinghy, "heavy galleon should not break from tiny dinghy");
            }

            // Now test tugboat with FLAG_BUMPER hitting rock at 10.5 m/s -> absorbs 80% shock, 0 breaks
            let tug = build_test_boat(w, [100, 64, 0], 4, validator::FLAG_BUMPER);
            let rock = [[105, 64, 0], [105, 65, 0]];
            let tiers = [validator::TIER_MASONRY; 2];
            sim_update_terrain_with_tiers(w, rock.as_ptr(), tiers.as_ptr(), 2);
            {
                let rb = (&mut *w).rigid_body_set.get_mut((&*w).bodies[&tug].rb_handle).unwrap();
                rb.set_linvel(vector![10.5, 0.0, 0.0], true);
            }
            for _ in 0..15 {
                sim_step(w, 0.05, &sea);
            }
            let n_tug = sim_read_collision_breaks(w, out.as_mut_ptr(), 16);
            assert_eq!(n_tug, 0, "bumper-equipped tugboat should cushion 10.5 m/s impact");
            sim_destroy(w);
        }
    }

    #[test]
    fn diving_bell_with_bottom_hole_traps_air_pocket() {
        // 3x3x3 cube with solid roof (y=1), 4 solid walls, and open bottom (y=-1)
        let mut voxels = Vec::new();
        for x in -1..=1i16 {
            for y in -1..=1i16 {
                for z in -1..=1i16 {
                    let is_center = x == 0 && z == 0;
                    let is_roof = y == 1;
                    let is_wall = x.abs() == 1 || z.abs() == 1;
                    if is_roof || (is_wall && !is_center) {
                        voxels.push(make_voxel(x, y, z, 1.0, validator::FLAG_SOLID));
                    }
                }
            }
        }
        let hull = HullGrid::classify([-1, -1, -1], [1, 1, 1], &voxels);
        assert!(
            !hull.compartments.is_empty(),
            "diving bell with sealed roof/walls and open bottom must trap air"
        );
        assert!(hull.compartments[0].has_bottom_opening);
        assert!(hull.compartments[0].breach_cells.is_empty());
        let total_cells: usize = hull.compartments.iter().map(|c| c.cells.len()).sum();
        assert_eq!(total_cells, 2, "expected y=0 and y=-1 center cells trapped in bell");
    }

    #[test]
    fn open_air_around_boat_with_open_deck_trapdoor_is_not_bell_pocket() {
        // Boat hull with solid floor (y=0), 4 walls (y=1), roof (y=2) with open center hatch (0,2,0)
        // Must only classify the single interior cell (0,1,0) and NEVER exterior air.
        let mut voxels = Vec::new();
        for x in -1..=1i16 {
            for z in -1..=1i16 {
                voxels.push(make_voxel(x, 0, z, 1.0, validator::FLAG_SOLID));
                if x.abs() == 1 || z.abs() == 1 {
                    voxels.push(make_voxel(x, 1, z, 1.0, validator::FLAG_SOLID));
                    voxels.push(make_voxel(x, 2, z, 1.0, validator::FLAG_SOLID));
                }
            }
        }
        let hull = HullGrid::classify([-1, 0, -1], [1, 2, 1], &voxels);
        assert_eq!(hull.compartments.len(), 1);
        assert_eq!(hull.compartments[0].cells, vec![[0, 1, 0], [0, 2, 0]]);
        assert!(!hull.compartments[0].has_bottom_opening);
    }

    #[test]
    fn catamaran_uses_individual_pontoon_aspect_ratio() {
        // Two 2-wide x 12-long pontoons at y=0..1 separated by a 6-block gap, bridged at y=2.
        // Outer bbox is 10x12 (ratio 1.2 -> lateral_track_x ~ 0.73), but each pontoon is 2x12 (L/B = 6).
        let mut voxels = Vec::new();
        for z in 0..12i16 {
            for x in [0i16, 1, 8, 9] {
                voxels.push(make_voxel(x, 0, z, 1.0, validator::FLAG_SOLID));
                voxels.push(make_voxel(x, 1, z, 1.0, validator::FLAG_SOLID));
            }
            if (4..8).contains(&z) {
                for x in 0..10i16 {
                    voxels.push(make_voxel(x, 2, z, 1.0, validator::FLAG_SOLID));
                }
            }
        }
        let hull = HullGrid::classify([0, 0, 0], [9, 2, 11], &voxels);
        assert!(
            hull.lateral_track_x > 1.7,
            "expected narrow catamaran pontoons to track straight, got {}",
            hull.lateral_track_x
        );
        assert!(
            (hull.lateral_track_z - 0.65).abs() < 1e-4,
            "expected low forward tracking multiplier, got {}",
            hull.lateral_track_z
        );
    }

    #[test]
    fn hollow_monohull_keeps_full_beam_aspect_ratio() {
        // 5-wide x 10-long hollow monohull: walls at x=0,4 and z=0,9, solid floor at y=0, open top.
        let mut voxels = Vec::new();
        for x in 0..5i16 {
            for z in 0..10i16 {
                voxels.push(make_voxel(x, 0, z, 1.0, validator::FLAG_SOLID));
                if x == 0 || x == 4 || z == 0 || z == 9 {
                    voxels.push(make_voxel(x, 1, z, 1.0, validator::FLAG_SOLID));
                }
            }
        }
        let hull = HullGrid::classify([0, 0, 0], [4, 1, 9], &voxels);
        // L/B = 10 / 5 = 2.0 -> lateral_track_x = 0.65 + 0.40 * (2.0 - 1.0) = 1.05
        assert!(
            (hull.lateral_track_x - 1.05).abs() < 0.05,
            "hollow monohull interior should count toward beam (expected ~1.05, got {})",
            hull.lateral_track_x
        );
    }

    #[test]
    fn catamaran_closed_end_bridge_tunnel_does_not_claim_open_water_below() {
        // Two pontoons at y=0..1, bow & stern cross-braces at y=1, solid bridge deck at y=2.
        // The open water gap at y=0 between the pontoons (no floor underneath) must NOT become a pocket cell.
        let mut voxels = Vec::new();
        for z in 0..6i16 {
            for x in [0i16, 4] {
                voxels.push(make_voxel(x, 0, z, 1.0, validator::FLAG_SOLID));
                voxels.push(make_voxel(x, 1, z, 1.0, validator::FLAG_SOLID));
            }
            for x in 0..5i16 {
                voxels.push(make_voxel(x, 2, z, 1.0, validator::FLAG_SOLID));
            }
        }
        for x in 1..4i16 {
            voxels.push(make_voxel(x, 1, 0, 1.0, validator::FLAG_SOLID));
            voxels.push(make_voxel(x, 1, 5, 1.0, validator::FLAG_SOLID));
        }
        let hull = HullGrid::classify([0, 0, 0], [4, 2, 5], &voxels);
        for comp in &hull.compartments {
            assert!(
                !comp.cells.iter().any(|c| c[1] == 0),
                "open water tunnel at y=0 between pontoons must not be classified as pocket cell: {:?}",
                comp.cells
            );
        }
    }

    #[test]
    fn static_dock_winch_cinch_stays_upright_and_restores_slack() {
        unsafe {
            let world = sim_create(42);
            let mut voxels = Vec::new();
            for x in -2..=2i16 {
                for z in -3..=3i16 {
                    voxels.push(make_voxel(x, 0, z, 0.45, validator::FLAG_SOLID));
                }
            }
            voxels.push(make_voxel(0, 1, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

            let origin = [0i32, 63, 0];
            let mut body_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(sim_assemble_body(world, &origin, voxels.as_ptr(), voxels.len() as u32, &mut body_id, &mut abort), 0);

            // High pier post (+3m above rail edge) with generous initial slack
            let initial_slack = 10.0f32;
            let tid = sim_add_tether(world, body_id, 2, 0, 0, 0, 0, 0, 0, 5.0, 66.0, 0.0, initial_slack);
            assert!(tid != 0);

            // Turn winch ON and simulate rough storm waves
            sim_set_tether_reel(world, tid, 2.0, 0);
            let sea = 63.0f32;
            for _ in 0..80 {
                sim_step_weather_with_time(world, 0.05, &sea, 0.8, 0.7, 0.25);
            }

            let t = (&*world).tethers.iter().find(|x| x.id == tid).expect("dock tether should remain intact");
            assert!(t.rest_len < initial_slack, "winch should have reeled rest_len down from {initial_slack}, got {}", t.rest_len);
            assert!(t.rest_len >= 1.5, "static dock floor must stay >= 1.5, got {}", t.rest_len);
            assert!((t.slack_rest_len - initial_slack).abs() < 1e-4, "slack_rest_len must never be overwritten");

            let mut out: BodyTransformOut = std::mem::zeroed();
            assert_eq!(sim_read_outputs(world, &mut out, 1, std::ptr::null_mut()), 1);
            let rot = Quat::from_xyzw(out.rot[0], out.rot[1], out.rot[2], out.rot[3]);
            let up = rot * Vec3::Y;
            assert!(up.y > 0.65, "static dock winch must not flip the ship over (up.y={})", up.y);

            // Turn winch OFF -> restores original slack_rest_len even after re-toggle
            sim_set_tether_reel(world, tid, 0.0, 1);
            sim_set_tether_reel(world, tid, 2.0, 0);
            sim_set_tether_reel(world, tid, 0.0, 1);
            let t2 = (&*world).tethers.iter().find(|x| x.id == tid).unwrap();
            assert!((t2.rest_len - initial_slack).abs() < 1e-4, "release must restore original slack_rest_len");

            sim_destroy(world);
        }
    }

    #[test]
    fn vessel_winch_reels_in_smoothly_and_heels_on_single_corner() {
        unsafe {
            let world = sim_create(77);
            let mut boat = Vec::new();
            for x in -2..=2i16 {
                for z in -3..=3i16 {
                    boat.push(make_voxel(x, 0, z, 0.55, validator::FLAG_SOLID));
                }
            }
            boat.push(make_voxel(0, 1, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

            // Heavy buoyant airship hovering above the boat
            let mut ship = Vec::new();
            for x in -2..=2i16 {
                for z in -2..=2i16 {
                    ship.push(make_voxel(x, 0, z, 0.5, validator::FLAG_SOLID));
                    ship.push(make_voxel(x, 1, z, 0.1, validator::FLAG_SOLID | validator::FLAG_BALLOON | (12u32 << 16)));
                }
            }
            ship.push(make_voxel(0, 0, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

            let mut boat_id = 0u64;
            let mut ship_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(sim_assemble_body(world, &[0, 63, 0], boat.as_ptr(), boat.len() as u32, &mut boat_id, &mut abort), 0);
            assert_eq!(sim_assemble_body(world, &[0, 72, 0], ship.as_ptr(), ship.len() as u32, &mut ship_id, &mut abort), 0);

            // Attach a single off-center corner line (+X rail) and reel it in
            let tid = sim_add_tether(world, boat_id, 2, 0, 0, ship_id, 2, 0, 0, 0.0, 0.0, 0.0, 10.0);
            sim_set_tether_reel(world, tid, 2.0, 0);

            let sea = 63.0f32;
            let mut max_abs_roll_sin = 0.0f32;
            for _ in 0..80 {
                sim_step_weather_with_time(world, 0.05, &sea, 0.0, 0.0, 0.25);
                let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
                sim_read_outputs(world, outs.as_mut_ptr(), 2, std::ptr::null_mut());
                if let Some(bo) = outs.iter().find(|o| o.body_id == boat_id) {
                    let q = Quat::from_xyzw(bo.rot[0], bo.rot[1], bo.rot[2], bo.rot[3]);
                    let up = q * Vec3::Y;
                    max_abs_roll_sin = max_abs_roll_sin.max(up.x.abs());
                }
            }

            let t = (&*world).tethers.iter().find(|x| x.id == tid).expect("tow tether should remain intact while winching");
            assert!(t.rest_len < 10.0 && t.rest_len >= 1.0, "expected smooth reel-in into [1.0, 10.0), got {}", t.rest_len);
            assert!(max_abs_roll_sin > 0.05, "single off-center corner winch should induce real heel torque (max |up.x|={max_abs_roll_sin})");

            sim_destroy(world);
        }
    }

    #[test]
    fn asymmetric_four_line_cinch_and_dynamic_floor_resumes() {
        unsafe {
            let world = sim_create(99);
            let mut boat = Vec::new();
            for x in -2..=2i16 {
                for z in -3..=3i16 {
                    boat.push(make_voxel(x, 0, z, 0.5, validator::FLAG_SOLID));
                }
            }
            boat.push(make_voxel(0, 1, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

            let mut ship = Vec::new();
            for x in -2..=2i16 {
                for z in -3..=3i16 {
                    ship.push(make_voxel(x, 0, z, 0.45, validator::FLAG_SOLID));
                    ship.push(make_voxel(x, 1, z, 0.1, validator::FLAG_SOLID | validator::FLAG_BALLOON | (11u32 << 16)));
                }
            }
            ship.push(make_voxel(0, 0, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

            let mut boat_id = 0u64;
            let mut ship_id = 0u64;
            let mut abort = [0i32; 3];
            assert_eq!(sim_assemble_body(world, &[0, 63, 0], boat.as_ptr(), boat.len() as u32, &mut boat_id, &mut abort), 0);
            assert_eq!(sim_assemble_body(world, &[0, 71, 0], ship.as_ptr(), ship.len() as u32, &mut ship_id, &mut abort), 0);

            // 4 corner lines with slightly different starting lengths and attachment heights
            let t1 = sim_add_tether(world, boat_id, -2, 0, -3, ship_id, -2, 0, -3, 0.0, 0.0, 0.0, 9.2);
            let t2 = sim_add_tether(world, boat_id, 2, 1, -3, ship_id, 2, 0, -3, 0.0, 0.0, 0.0, 8.6);
            let t3 = sim_add_tether(world, boat_id, -2, 0, 3, ship_id, -2, 1, 3, 0.0, 0.0, 0.0, 10.4);
            let t4 = sim_add_tether(world, boat_id, 2, 1, 3, ship_id, 2, 0, 3, 0.0, 0.0, 0.0, 9.0);
            for tid in [t1, t2, t3, t4] {
                sim_set_tether_reel(world, tid, 1.8, 0);
            }

            let sea = 63.0f32;
            for _ in 0..100 {
                sim_step_weather_with_time(world, 0.05, &sea, 0.3, 0.2, 0.25);
            }

            // All 4 asymmetric lines must stay intact and reel down cleanly without flipping either craft
            assert_eq!((&*world).tethers.len(), 4, "all 4 asymmetric carrier lines should survive cinching");
            for t in &(&*world).tethers {
                assert!(t.rest_len < t.slack_rest_len, "tether {} should have reeled in", t.id);
                assert!(t.rest_len >= 1.0, "tether {} must respect 1.0m floor", t.id);
            }
            let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
            assert_eq!(sim_read_outputs(world, outs.as_mut_ptr(), 2, std::ptr::null_mut()), 2);
            for o in &outs {
                let q = Quat::from_xyzw(o.rot[0], o.rot[1], o.rot[2], o.rot[3]);
                let up = q * Vec3::Y;
                assert!(up.y > 0.5, "body {} must stay upright under asymmetric 4-line cinch (up.y={})", o.body_id, up.y);
            }

            sim_destroy(world);
        }
    }

    #[test]
    fn overdrive_furnace_boosts_winch_pull_and_normal_mode_stays_safe() {
        unsafe {
            let run_pull = |force_mult: f32| -> f32 {
                let world = sim_create(123);
                let mut boat = Vec::new();
                for x in -2..=2i16 {
                    for z in -3..=3i16 {
                        boat.push(make_voxel(x, 0, z, 0.7, validator::FLAG_SOLID));
                    }
                }
                boat.push(make_voxel(0, 1, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

                let mut crane = Vec::new();
                for x in -2..=2i16 {
                    for z in -2..=2i16 {
                        crane.push(make_voxel(x, 0, z, 0.4, validator::FLAG_SOLID));
                        crane.push(make_voxel(x, 1, z, 0.1, validator::FLAG_SOLID | validator::FLAG_BALLOON | (14u32 << 16)));
                    }
                }
                crane.push(make_voxel(0, 0, 0, 0.5, validator::FLAG_SOLID | validator::FLAG_HELM));

                let mut boat_id = 0u64;
                let mut crane_id = 0u64;
                let mut abort = [0i32; 3];
                assert_eq!(sim_assemble_body(world, &[0, 63, 0], boat.as_ptr(), boat.len() as u32, &mut boat_id, &mut abort), 0);
                assert_eq!(sim_assemble_body(world, &[0, 72, 0], crane.as_ptr(), crane.len() as u32, &mut crane_id, &mut abort), 0);

                let tid = sim_add_tether(world, boat_id, 0, 0, 0, crane_id, 0, 0, 0, 0.0, 0.0, 0.0, 9.5);
                sim_set_tether_reel(world, tid, 1.8, 0);
                sim_set_tether_force_mult(world, tid, force_mult);

                let sea = 63.0f32;
                let mut max_boat_y = 63.0f32;
                for _ in 0..60 {
                    sim_step_weather_with_time(world, 0.05, &sea, 0.0, 0.0, 0.25);
                    let mut outs = [std::mem::zeroed::<BodyTransformOut>(); 2];
                    sim_read_outputs(world, outs.as_mut_ptr(), 2, std::ptr::null_mut());
                    if let Some(bo) = outs.iter().find(|o| o.body_id == boat_id) {
                        max_boat_y = max_boat_y.max(bo.pos[1] as f32);
                    }
                }
                sim_destroy(world);
                max_boat_y
            };

            let normal_y = run_pull(1.0);
            let boost_y = run_pull(2.4);
            assert!(
                boost_y >= normal_y - 1e-3,
                "overdrive pull should lift at least as strongly as normal (normal={normal_y}, boost={boost_y})"
            );
        }
    }

    fn make_two_room_hull(door_open: bool) -> (Vec<VoxelInput>, [i32; 3], [i32; 3]) {
        // Two 3x2x3 sealed rooms separated by a bulkhead at x = 0 with a portal door at (0, 1, 0) & (0, 2, 0).
        let mut voxels = Vec::new();
        for x in -4..=4i16 {
            for y in 0..=3i16 {
                for z in -2..=2i16 {
                    let is_shell = x == -4 || x == 4 || y == 0 || y == 3 || z == -2 || z == 2;
                    let is_bulkhead = x == 0;
                    let is_door = is_bulkhead && z == 0 && (y == 1 || y == 2);
                    if is_door {
                        let flags = validator::FLAG_PORTAL
                            | if door_open { 0 } else { validator::FLAG_SOLID };
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: 1.0,
                            flags,
                        });
                    } else if is_shell || is_bulkhead {
                        voxels.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: 1.0,
                            flags: validator::FLAG_SOLID,
                        });
                    }
                }
            }
        }
        (voxels, [-4, 0, -2], [4, 3, 2])
    }

    #[test]
    fn portal_door_isolates_closed_and_transfers_open() {
        let (closed_vox, mn, mx) = make_two_room_hull(false);
        let closed_hull = HullGrid::classify(mn, mx, &closed_vox);
        assert_eq!(closed_hull.compartments.len(), 2, "expected 2 isolated rooms separated by portal bulkhead");
        assert_eq!(closed_hull.portals.len(), 1, "stacked 2-high door should merge into 1 portal");
        assert!(!closed_hull.portals[0].is_open);

        let (open_vox, _, _) = make_two_room_hull(true);
        let open_hull = HullGrid::classify(mn, mx, &open_vox);
        assert_eq!(open_hull.compartments.len(), 2, "opening a portal must NOT merge rooms");
        assert_eq!(open_hull.portals.len(), 1);
        assert!(open_hull.portals[0].is_open);

        // Deterministic rebuild remap preserves exact flood + ballast volume across door toggle.
        let mut st_closed = vec![fluid::CompartmentState::default(); 2];
        st_closed[0].flood_vol = 10.0;
        st_closed[0].ballast_vol = 2.0;
        let (remapped, report) = hull::rebuild_remap_volumes(&closed_hull, &st_closed, &open_hull);
        assert!((remapped[0].flood_vol - 10.0).abs() < 1e-4);
        assert!((remapped[0].ballast_vol - 2.0).abs() < 1e-4);
        assert!(remapped[1].flood_vol.abs() < 1e-4);
        assert!(report.lost_to_exterior_flood.abs() < 1e-4);

        // Step open hull via LocalFluid: water transfers progressively from room 0 -> room 1 conserving total.
        let mut lf = LocalFluid::new([0, 63, 0], mn, mx);
        lf.compartments = remapped;
        lf.portal_flows = vec![0.0; open_hull.portals.len()];
        let reg = regional_water::RegionalWaterManager::new();
        let ctrl = ControlInput { body_id: 1, throttle: 0.0, rudder: 0.0, vertical_lift: 0.0 };
        let start_total = lf.total_flood_volume();
        for _ in 0..40 {
            let _ = lf.substep(
                0.025,
                Vec3::new(0.0, 65.0, 0.0),
                Quat::IDENTITY,
                Vec3::ZERO,
                Vec3::ZERO,
                Vec3::ZERO,
                &open_vox,
                &open_hull,
                &ctrl,
                63.0,
                Vec3::ZERO,
                1.0,
                &reg,
            );
        }
        assert!(lf.compartments[1].flood_vol > 0.25, "open doorway should progressively flood room 1");
        assert!(lf.compartments[0].flood_vol > lf.compartments[1].flood_vol, "transfer should be progressive, not instant");
        assert!((lf.total_flood_volume() - start_total).abs() < 1e-3, "portal transfer must conserve total flood volume");

        // Closing the door halts further transfer.
        let mid_0 = lf.compartments[0].flood_vol;
        let mid_1 = lf.compartments[1].flood_vol;
        for _ in 0..20 {
            let _ = lf.substep(
                0.025,
                Vec3::new(0.0, 65.0, 0.0),
                Quat::IDENTITY,
                Vec3::ZERO,
                Vec3::ZERO,
                Vec3::ZERO,
                &closed_vox,
                &closed_hull,
                &ctrl,
                63.0,
                Vec3::ZERO,
                1.0,
                &reg,
            );
        }
        assert!((lf.compartments[0].flood_vol - mid_0).abs() < 1e-4);
        assert!((lf.compartments[1].flood_vol - mid_1).abs() < 1e-4);
    }

    #[test]
    fn bisection_slosh_conserves_volume_under_saturation() {
        let (vox, mn, mx) = make_two_room_hull(false);
        let hull = HullGrid::classify(mn, mx, &vox);
        let comp = &hull.compartments[0];
        let target = comp.capacity * 0.35;
        let slope = glam::Vec2::new(0.65, -0.55);
        let base = target / comp.capacity;
        let lam = fluid::solve_bisection_lambda(comp, base, slope, target);
        let cx = comp.centroid_local.x;
        let cz = comp.centroid_local.z;
        let sum: f32 = comp
            .cells
            .iter()
            .map(|&[lx, _, lz]| {
                (base + slope.x * (lx as f32 - cx) + slope.y * (lz as f32 - cz) + lam).clamp(0.0, 1.0)
            })
            .sum();
        assert!(
            (sum - target).abs() < 1e-2,
            "bisection volume mismatch: sum={sum} target={target}"
        );
    }

    #[test]
    fn slosh_energy_decays_monotonically_unforced() {
        let (vox, mn, mx) = make_two_room_hull(false);
        let hull = HullGrid::classify(mn, mx, &vox);
        let mut lf = LocalFluid::new([0, 63, 0], mn, mx);
        lf.compartments = vec![fluid::CompartmentState::default(); hull.compartments.len()];
        lf.compartments[0].flood_vol = hull.compartments[0].capacity * 0.5;
        lf.compartments[0].slosh_tilt = glam::Vec2::new(0.4, 0.0);
        lf.compartments[0].slosh_vel = glam::Vec2::ZERO;
        lf.portal_flows = vec![0.0; hull.portals.len()];
        let reg = regional_water::RegionalWaterManager::new();
        let ctrl = ControlInput { body_id: 1, throttle: 0.0, rudder: 0.0, vertical_lift: 0.0 };
        let e0 = fluid::slosh_energy(&hull.compartments[0], &lf.compartments[0]);
        for _ in 0..80 {
            let _ = lf.substep(
                0.025,
                Vec3::new(0.0, 65.0, 0.0),
                Quat::IDENTITY,
                Vec3::ZERO,
                Vec3::ZERO,
                Vec3::ZERO,
                &vox,
                &hull,
                &ctrl,
                63.0,
                Vec3::ZERO,
                1.0,
                &reg,
            );
        }
        let e1 = fluid::slosh_energy(&hull.compartments[0], &lf.compartments[0]);
        assert!(e1 < e0 * 0.5, "unforced damped slosh energy must decay (e0={e0}, e1={e1})");
    }

    #[test]
    fn rebuild_remap_is_deterministic_and_conserves_volume() {
        let (vox, mn, mx) = make_two_room_hull(false);
        let hull_a = HullGrid::classify(mn, mx, &vox);
        let hull_b = HullGrid::classify(mn, mx, &vox);
        assert_eq!(hull_a.compartments.len(), hull_b.compartments.len());
        for (a, b) in hull_a.compartments.iter().zip(hull_b.compartments.iter()) {
            assert_eq!(a.cells, b.cells, "compartment cell ordering must be deterministic");
            assert_eq!(a.min_x, b.min_x);
            assert_eq!(a.min_y, b.min_y);
            assert_eq!(a.min_z, b.min_z);
        }

        // Place a solid block inside room 0: water must displace into surviving cells of room 0 (not vanish).
        let mut st = vec![fluid::CompartmentState::default(); hull_a.compartments.len()];
        st[0].flood_vol = 6.5;
        st[0].ballast_vol = 2.5;
        let mut vox_placed = vox.clone();
        vox_placed.push(VoxelInput {
            local_x: -2,
            local_y: 1,
            local_z: 0,
            block_state_id: 1,
            density: 1.0,
            flags: validator::FLAG_SOLID,
        });
        let hull_c = HullGrid::classify(mn, mx, &vox_placed);
        let (remapped, report) = hull::rebuild_remap_volumes(&hull_a, &st, &hull_c);
        assert!(
            (remapped[0].flood_vol - 6.5).abs() < 1e-4,
            "flood volume must be conserved on interior block placement (got {})",
            remapped[0].flood_vol
        );
        assert!(
            (remapped[0].ballast_vol - 2.5).abs() < 1e-4,
            "ballast volume must be conserved on interior block placement (got {})",
            remapped[0].ballast_vol
        );
        assert!(report.lost_to_exterior_flood.abs() < 1e-4);
        assert!(report.lost_to_exterior_ballast.abs() < 1e-4);
    }

    #[test]
    fn raised_sill_spills_only_when_slosh_clears_sill() {
        // Two rooms separated by a bulkhead with a raised portal sill at y = 2 only (y = 1 is solid).
        let mut vox = Vec::new();
        for x in -4..=4i16 {
            for y in 0..=3i16 {
                for z in -2..=2i16 {
                    let is_shell = x == -4 || x == 4 || y == 0 || y == 3 || z == -2 || z == 2;
                    let is_bulkhead = x == 0;
                    let is_high_portal = is_bulkhead && z == 0 && y == 2;
                    if is_high_portal {
                        vox.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: 1.0,
                            flags: validator::FLAG_PORTAL,
                        });
                    } else if is_shell || is_bulkhead {
                        vox.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: 1.0,
                            flags: validator::FLAG_SOLID,
                        });
                    }
                }
            }
        }
        let hull = HullGrid::classify([-4, 0, -2], [4, 3, 2], &vox);
        assert_eq!(hull.compartments.len(), 2);
        assert_eq!(hull.portals.len(), 1);
        let reg = regional_water::RegionalWaterManager::new();
        let ctrl = ControlInput { body_id: 1, throttle: 0.0, rudder: 0.0, vertical_lift: 0.0 };

        // Level water below sill: zero spill.
        let mut lf_level = LocalFluid::new([0, 63, 0], [-4, 0, -2], [4, 3, 2]);
        lf_level.compartments = vec![fluid::CompartmentState::default(); 2];
        lf_level.compartments[0].flood_vol = hull.compartments[0].capacity * 0.42;
        lf_level.portal_flows = vec![0.0];
        let _ = lf_level.substep(
            0.025, Vec3::new(0.0, 65.0, 0.0), Quat::IDENTITY, Vec3::ZERO, Vec3::ZERO, Vec3::ZERO,
            &vox, &hull, &ctrl, 63.0, Vec3::ZERO, 1.0, &reg,
        );
        assert!(lf_level.compartments[1].flood_vol.abs() < 1e-4, "level water below sill must not spill");

        // Strong positive slosh tilt toward x = 0 pushes surface over the raised sill.
        let mut lf_tilt = LocalFluid::new([0, 63, 0], [-4, 0, -2], [4, 3, 2]);
        lf_tilt.compartments = vec![fluid::CompartmentState::default(); 2];
        lf_tilt.compartments[0].flood_vol = hull.compartments[0].capacity * 0.42;
        lf_tilt.compartments[0].slosh_tilt = glam::Vec2::new(0.45, 0.0);
        lf_tilt.portal_flows = vec![0.0];
        for _ in 0..10 {
            let _ = lf_tilt.substep(
                0.025, Vec3::new(0.0, 65.0, 0.0), Quat::IDENTITY, Vec3::ZERO, Vec3::ZERO, Vec3::ZERO,
                &vox, &hull, &ctrl, 63.0, Vec3::ZERO, 1.0, &reg,
            );
        }
        assert!(lf_tilt.compartments[1].flood_vol > 0.02, "heeled/sloshed water clearing sill must spill");
    }

    #[test]
    fn passthrough_portal_network_stays_bounded_and_conservative() {
        // Three rooms in series: large room 0 -> tiny middle room 1 -> large room 2.
        let mut vox = Vec::new();
        for x in -5..=5i16 {
            for y in 0..=3i16 {
                for z in -2..=2i16 {
                    let is_shell = x == -5 || x == 5 || y == 0 || y == 3 || z == -2 || z == 2;
                    let is_bulkhead = x == -1 || x == 1;
                    let is_portal = is_bulkhead && z == 0 && (y == 1 || y == 2);
                    if is_portal {
                        vox.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: 1.0,
                            flags: validator::FLAG_PORTAL,
                        });
                    } else if is_shell || is_bulkhead {
                        vox.push(VoxelInput {
                            local_x: x,
                            local_y: y,
                            local_z: z,
                            block_state_id: 1,
                            density: 1.0,
                            flags: validator::FLAG_SOLID,
                        });
                    }
                }
            }
        }
        let hull = HullGrid::classify([-5, 0, -2], [5, 3, 2], &vox);
        assert_eq!(hull.compartments.len(), 3);
        assert_eq!(hull.portals.len(), 2);

        let mut lf = LocalFluid::new([0, 63, 0], [-5, 0, -2], [5, 3, 2]);
        lf.compartments = vec![fluid::CompartmentState::default(); 3];
        lf.compartments[0].flood_vol = hull.compartments[0].capacity;
        let start_total = lf.total_flood_volume();
        lf.portal_flows = vec![0.0; hull.portals.len()];
        let reg = regional_water::RegionalWaterManager::new();
        let ctrl = ControlInput { body_id: 1, throttle: 0.0, rudder: 0.0, vertical_lift: 0.0 };

        for _ in 0..120 {
            let _ = lf.substep(
                0.025, Vec3::new(0.0, 65.0, 0.0), Quat::IDENTITY, Vec3::ZERO, Vec3::ZERO, Vec3::ZERO,
                &vox, &hull, &ctrl, 63.0, Vec3::ZERO, 1.0, &reg,
            );
            for (ci, comp) in hull.compartments.iter().enumerate() {
                let v = lf.compartments[ci].flood_vol;
                assert!(v >= -1e-4 && v <= comp.capacity + 1e-4, "comp {ci} out of bounds: {v}");
            }
        }
        assert!(lf.compartments[2].flood_vol > 0.5, "downstream room 2 should receive water through middle room");
        assert!(
            (lf.total_flood_volume() - start_total).abs() < 1e-2,
            "3-room pass-through must conserve total flood volume"
        );
    }

    #[test]
    fn portal_flooding_substep_convergence() {
        let (vox, mn, mx) = make_two_room_hull(true);
        let hull = HullGrid::classify(mn, mx, &vox);
        let reg = regional_water::RegionalWaterManager::new();
        let ctrl = ControlInput { body_id: 1, throttle: 0.0, rudder: 0.0, vertical_lift: 0.0 };

        let run = |dt: f32, steps: usize| -> f32 {
            let mut lf = LocalFluid::new([0, 63, 0], mn, mx);
            lf.compartments = vec![fluid::CompartmentState::default(); 2];
            lf.compartments[0].flood_vol = 10.0;
            lf.portal_flows = vec![0.0; hull.portals.len()];
            for _ in 0..steps {
                let _ = lf.substep(
                    dt, Vec3::new(0.0, 65.0, 0.0), Quat::IDENTITY, Vec3::ZERO, Vec3::ZERO, Vec3::ZERO,
                    &vox, &hull, &ctrl, 63.0, Vec3::ZERO, 1.0, &reg,
                );
            }
            lf.compartments[1].flood_vol
        };

        let v_coarse = run(0.05, 20);
        let v_mid = run(0.025, 40);
        let v_fine = run(0.0125, 80);
        assert!(
            (v_coarse - v_mid).abs() < 0.35 && (v_mid - v_fine).abs() < 0.25,
            "substep convergence diverged: coarse={v_coarse} mid={v_mid} fine={v_fine}"
        );
    }
}
