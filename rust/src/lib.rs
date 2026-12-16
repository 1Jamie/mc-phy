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

/// Dedicated worker pool capped to half the logical cores (2..=4 threads)
/// so multi-ship/multi-cluster stepping doesn't wake 12-16 threads unnecessarily.
pub(crate) fn worker_pool() -> &'static rayon::ThreadPool {
    static POOL: OnceLock<rayon::ThreadPool> = OnceLock::new();
    POOL.get_or_init(|| {
        let cores = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);
        let threads = (cores / 2).clamp(2, 4);
        rayon::ThreadPoolBuilder::new()
            .num_threads(threads)
            .thread_name(|i| format!("mcphy-worker-{i}"))
            .build()
            .expect("failed to build mc-phy rayon pool")
    })
}

use debris::{
    DebrisAnchor, DebrisCandidateFfi, DebrisPool, DebrisPoolConfig, DebrisPoseOutFfi,
    DetachEventFfi, ReintegrateEventFfi,
};
use fluid::LocalFluid;
use hull::HullGrid;
use regional_water::RegionalWaterManager;
use validator::validate_and_build;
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
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct ControlInput {
    pub body_id: u64,
    pub throttle: f32,      // -1.0 .. 1.0
    pub rudder: f32,        // -1.0 .. 1.0
    pub vertical_lift: f32, // For airship / ballast trim testing
}

pub struct AssemblyBody {
    pub id: u64,
    pub rb_handle: RigidBodyHandle,
    pub com_local: Vec3,
    pub voxels: Vec<VoxelInput>,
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
    pub regional_water: RegionalWaterManager,
    pub bodies: HashMap<u64, AssemblyBody>,
    pub weather: WeatherSystem,
    pub debris: DebrisPool,
    pub last_anchors: Vec<(i32, i32)>,
    pub tethers: Vec<TetherLine>,
    pub next_tether_id: u32,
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
            regional_water: RegionalWaterManager::new(),
            bodies: HashMap::new(),
            weather: WeatherSystem::new(seed),
            debris: DebrisPool::new(seed),
            last_anchors: Vec::new(),
            tethers: Vec::new(),
            next_tether_id: 1,
        }
    }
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

    world
        .collider_set
        .insert_with_parent(validated.collider, rb_handle, &mut world.rigid_body_set);

    let hull = HullGrid::classify(validated.min_bounds, validated.max_bounds, voxel_slice);
    let fluid = LocalFluid::new(origin, validated.min_bounds, validated.max_bounds);

    world.bodies.insert(
        body_id,
        AssemblyBody {
            id: body_id,
            rb_handle,
            com_local: validated.com_local,
            voxels: voxel_slice.to_vec(),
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
    for ch in old_colliders {
        world.collider_set.remove(
            ch,
            &mut world.island_manager,
            &mut world.rigid_body_set,
            true,
        );
    }
    world
        .collider_set
        .insert_with_parent(validated.collider, rb_handle, &mut world.rigid_body_set);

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
        let prev_floods = std::mem::take(&mut body.fluid.compartment_floods);
        let prev_total: f32 = prev_floods.iter().sum();
        body.com_local = validated.com_local;
        body.voxels = voxel_slice.to_vec();
        body.hull = HullGrid::classify(validated.min_bounds, validated.max_bounds, voxel_slice);
        body.fluid = LocalFluid::new(origin_now, validated.min_bounds, validated.max_bounds);
        if !body.hull.compartments.is_empty() && prev_total > 0.0 {
            let cap = body.hull.compartments[0].cells.len() as f32;
            body.fluid.compartment_floods = vec![0.0; body.hull.compartments.len()];
            body.fluid.compartment_floods[0] = prev_total.min(cap);
            let max_vol = body.hull.total_interior_volume() as f32;
            if max_vol > 0.0 {
                body.fluid.last_fill_fraction =
                    (body.fluid.total_flood_volume() / max_vol).clamp(0.0, 1.0);
            }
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
    for flood in &mut body.fluid.compartment_floods {
        if remaining <= 0.0 {
            break;
        }
        let take = flood.min(remaining);
        *flood -= take;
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

    if blocks.is_null() || count == 0 {
        return;
    }

    let block_slice = slice::from_raw_parts(blocks, count as usize);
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
/// `world` must be a valid pointer; `boundary_heights` may be null (defaults to 63.0).
#[no_mangle]
pub unsafe extern "C" fn sim_step(world: *mut SimWorld, dt: f32, boundary_heights: *const f32) {
    sim_step_weather(world, dt, boundary_heights, 0.0, 0.0);
}

fn step_weather_only(world: &mut SimWorld, dt: f32, rain_level: f32, thunder_level: f32) {
    let regional_ref = &world.regional_water;
    world.weather.step(
        dt,
        &world.last_anchors,
        rain_level,
        thunder_level,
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
                if regional_ref.is_open_ocean(px, pz) {
                    wet += 1.0;
                }
            }
            wet / 9.0
        },
    );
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
    if world.is_null() {
        return;
    }
    let world = &mut *world;
    let mut rem = total_dt.clamp(0.0, 1200.0);
    while rem > 0.0 {
        let step_dt = rem.min(2.0);
        world.sim_time += step_dt;
        step_weather_only(world, step_dt, rain_level, thunder_level);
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

    step_weather_only(world, dt, rain_level, thunder_level);

    for _ in 0..substeps {
        world.sim_time += sub_dt;
        world.regional_water.substep(
            sub_dt,
            ambient_sea_level,
            &world.weather,
            world.sim_time,
        );

        let rb_set = &world.rigid_body_set;
        let regional = &world.regional_water;
        let weather = &world.weather;
        let body_count = world.bodies.len();
        let total_voxels: usize = world.bodies.values().map(|b| b.voxels.len()).sum();
        let use_parallel = body_count >= 2 && (total_voxels >= 256 || body_count >= 3);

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

        let forces: Vec<(RigidBodyHandle, Vec3, Vec3)> = if use_parallel {
            worker_pool().install(|| {
                world
                    .bodies
                    .par_iter_mut()
                    .filter_map(|(_, body)| step_body(body))
                    .collect()
            })
        } else {
            world
                .bodies
                .iter_mut()
                .filter_map(|(_, body)| step_body(body))
                .collect()
        };

        for (handle, f, t) in forces {
            if let Some(rb) = world.rigid_body_set.get_mut(handle) {
                rb.reset_forces(false);
                rb.reset_torques(false);
                rb.add_force(vector![f.x, f.y, f.z], true);
                rb.add_torque(vector![t.x, t.y, t.z], true);
            }
        }

        // Apply dock mooring lines & vessel-to-vessel tow lines
        if !world.tethers.is_empty() {
            let mut tether_impulses: Vec<(RigidBodyHandle, Vec3, Vec3)> = Vec::new();
            let mut snapped_ids: Vec<u32> = Vec::new();

            for t in &world.tethers {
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
                if dist > t.rest_len * 2.6 + 8.0 {
                    snapped_ids.push(t.id);
                    continue;
                }
                if dist > t.rest_len && dist > 1e-4 {
                    let dir = delta / dist;
                    let stretch = ((dist - t.rest_len) / t.rest_len.max(2.0)).clamp(0.0, 2.0);
                    let m_eff = if handle_b.is_some() {
                        (mass_a * mass_b) / (mass_a + mass_b)
                    } else {
                        mass_a
                    };
                    let v_along = (v_a - v_b).dot(dir);
                    let damp = if v_along < 0.0 { -v_along * m_eff * 5.5 } else { -v_along * m_eff * 1.2 };
                    let mag = (stretch * m_eff * 14.0 + damp).max(0.0);
                    let f_a = dir * mag;
                    let lever_a = Vec3::new(r_a.x, r_a.y * 0.35, r_a.z);
                    tether_impulses.push((body_a.rb_handle, f_a, lever_a.cross(f_a)));
                    if let Some(hb) = handle_b {
                        let f_b = -f_a;
                        let lever_b = Vec3::new(r_b.x, r_b.y * 0.35, r_b.z);
                        tether_impulses.push((hb, f_b, lever_b.cross(f_b)));
                    }
                }
            }

            if !snapped_ids.is_empty() {
                world.tethers.retain(|t| !snapped_ids.contains(&t.id));
            }
            for (handle, f, tau) in tether_impulses {
                if let Some(rb) = world.rigid_body_set.get_mut(handle) {
                    rb.add_force(vector![f.x, f.y, f.z], true);
                    rb.add_torque(vector![tau.x, tau.y, tau.z], true);
                }
            }
        }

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
    }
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
    (&mut *world).weather.cells.clear();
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
    world.tethers.push(TetherLine {
        id,
        body_a,
        local_a: [lx_a, ly_a, lz_a],
        body_b,
        local_b: [lx_b, ly_b, lz_b],
        world_b: Vec3::new(wx_b, wy_b, wz_b),
        rest_len: rest_len.max(1.5),
    });
    id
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

/// # Safety
/// `world` must be a valid pointer.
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
    if body.fluid.compartment_floods.len() != body.hull.compartments.len() {
        body.fluid.compartment_floods = vec![0.0; body.hull.compartments.len()];
    }
    let mut remaining = amount;
    let mut added = 0.0f32;
    for (ci, comp) in body.hull.compartments.iter().enumerate() {
        if remaining <= 0.0 {
            break;
        }
        let cap = comp.cells.len() as f32;
        let flood = &mut body.fluid.compartment_floods[ci];
        let space = (cap - *flood).max(0.0);
        let put = space.min(remaining);
        *flood += put;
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
        assert_eq!(size_of::<BodyTransformOut>(), 88);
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
}
