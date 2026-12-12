use crate::regional_water::RegionalWaterManager;
use crate::weather::WeatherSystem;
use glam::{Mat3, Quat, Vec3};
use rapier3d::prelude::*;
use rayon::prelude::*;
use std::collections::HashMap;

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct DebrisPoolConfig {
    pub max_foreground_6dof: u32,
    pub max_medium_analytic: u32,
    pub max_candidates: u32,
}

impl Default for DebrisPoolConfig {
    fn default() -> Self {
        Self {
            max_foreground_6dof: 128,
            max_medium_analytic: 128,
            max_candidates: 2048,
        }
    }
}

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct DebrisAnchor {
    pub x: f32,
    pub z: f32,
    pub weight: f32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct DebrisCandidateFfi {
    pub x: i32,
    pub y: i32,
    pub z: i32,
    /// 1 = Tree base, 2 = Weak exterior block
    pub kind: u8,
    pub _pad: [u8; 3],
}

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct DetachEventFfi {
    pub x: i32,
    pub y: i32,
    pub z: i32,
    pub kind: u8,
    pub is_foreground: u8,
    pub _pad: [u8; 2],
    pub impulse_x: f32,
    pub impulse_y: f32,
    pub impulse_z: f32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct ReintegrateEventFfi {
    pub debris_id: u64,
    pub target_x: i32,
    pub target_y: i32,
    pub target_z: i32,
    pub rot_quat: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct DebrisPoseOutFfi {
    pub debris_id: u64,
    pub pos_x: f64,
    pub pos_y: f64,
    pub pos_z: f64,
    pub rot_quat: [f32; 4],
    /// 0.0 during active/sleep, ramps 0.0 -> 1.0 over the final 8 ticks before commit
    pub reintegrate_t: f32,
    pub is_sleeping: u8,
    pub _pad: [u8; 3],
}

#[derive(Clone, Copy, Debug)]
struct CandidateSlot {
    x: i32,
    y: i32,
    z: i32,
    kind: u8,
    stress: f32,
    last_seen_tick: u32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DebrisMode {
    Foreground6Dof,
    MediumAnalytic,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DebrisLife {
    Active,
    Sleeping,
    Reintegrating,
}

struct DebrisSlot {
    id: u64,
    kind: u8,
    mode: DebrisMode,
    life: DebrisLife,
    rb_handle: Option<RigidBodyHandle>,
    pos: Vec3,
    vel: Vec3,
    rot: Quat,
    ang_vel: Vec3,
    half_extents: Vec3,
    mass: f32,
    sleep_ticks: u32,
    reintegrate_ticks: u32,
    target_grid: [i32; 3],
    target_rot: Quat,
}

pub struct TopSolidField {
    pub origin_x: i32,
    pub origin_z: i32,
    pub size: usize,
    pub y_values: Vec<f32>,
}

impl TopSolidField {
    pub fn new(size: usize) -> Self {
        Self {
            origin_x: 0,
            origin_z: 0,
            size,
            y_values: vec![-64.0; size * size],
        }
    }

    #[inline]
    pub fn sample(&self, wx: f32, wz: f32, fallback: f32) -> f32 {
        let gx = (wx.floor() as i32) - self.origin_x;
        let gz = (wz.floor() as i32) - self.origin_z;
        if gx >= 0 && gz >= 0 && gx < self.size as i32 && gz < self.size as i32 {
            let v = self.y_values[(gx as usize) * self.size + (gz as usize)];
            if v > -60.0 {
                return v;
            }
        }
        fallback
    }
}

pub struct DebrisPool {
    pub config: DebrisPoolConfig,
    pub top_solid: TopSolidField,
    candidates: Vec<CandidateSlot>,
    candidate_index: HashMap<(i32, i32, i32), usize>,
    slots: Vec<DebrisSlot>,
    next_debris_id: u64,
    tick_counter: u32,
    rng_state: u64,
    pub pending_detaches: Vec<DetachEventFfi>,
    pub pending_reintegrates: Vec<ReintegrateEventFfi>,
}

impl DebrisPool {
    pub fn new(seed: u64) -> Self {
        Self {
            config: DebrisPoolConfig::default(),
            top_solid: TopSolidField::new(128),
            candidates: Vec::with_capacity(512),
            candidate_index: HashMap::with_capacity(512),
            slots: Vec::with_capacity(256),
            next_debris_id: 1,
            tick_counter: 0,
            rng_state: seed ^ 0x9E37_79B9_7F4A_7C15,
            pending_detaches: Vec::with_capacity(32),
            pending_reintegrates: Vec::with_capacity(32),
        }
    }

    #[inline]
    fn next_rand_f32(&mut self) -> f32 {
        self.rng_state = self.rng_state.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        ((self.rng_state >> 40) as f32) / 16_777_216.0
    }

    pub fn push_candidates(&mut self, incoming: &[DebrisCandidateFfi]) {
        let max_c = self.config.max_candidates as usize;
        for c in incoming {
            let key = (c.x, c.y, c.z);
            if let Some(&idx) = self.candidate_index.get(&key) {
                if idx < self.candidates.len() {
                    self.candidates[idx].last_seen_tick = self.tick_counter;
                    self.candidates[idx].kind = c.kind;
                }
            } else if self.candidates.len() < max_c {
                let idx = self.candidates.len();
                self.candidates.push(CandidateSlot {
                    x: c.x,
                    y: c.y,
                    z: c.z,
                    kind: c.kind,
                    stress: 0.0,
                    last_seen_tick: self.tick_counter,
                });
                self.candidate_index.insert(key, idx);
            }
        }
    }

    pub fn spawn_body(
        &mut self,
        rigid_body_set: &mut RigidBodySet,
        collider_set: &mut ColliderSet,
        island_manager: &mut IslandManager,
        impulse_joint_set: &mut ImpulseJointSet,
        multibody_joint_set: &mut MultibodyJointSet,
        pos: Vec3,
        vel: Vec3,
        half_extents: Vec3,
        mass: f32,
        kind: u8,
        is_foreground: bool,
    ) -> u64 {
        let max_fg = self.config.max_foreground_6dof as usize;
        let max_med = self.config.max_medium_analytic as usize;
        let fg_count = self.slots.iter().filter(|s| s.mode == DebrisMode::Foreground6Dof).count();
        let med_count = self.slots.iter().filter(|s| s.mode == DebrisMode::MediumAnalytic).count();

        let mode = if is_foreground && fg_count < max_fg {
            DebrisMode::Foreground6Dof
        } else if med_count < max_med {
            DebrisMode::MediumAnalytic
        } else {
            // Evict oldest sleeping/oldest slot if pool is full
            if let Some(evict_idx) = self.slots.iter().position(|s| s.life == DebrisLife::Sleeping) {
                let old = self.slots.swap_remove(evict_idx);
                if let Some(h) = old.rb_handle {
                    rigid_body_set.remove(h, island_manager, collider_set, impulse_joint_set, multibody_joint_set, true);
                }
            } else if !self.slots.is_empty() {
                let old = self.slots.swap_remove(0);
                if let Some(h) = old.rb_handle {
                    rigid_body_set.remove(h, island_manager, collider_set, impulse_joint_set, multibody_joint_set, true);
                }
            }
            if is_foreground {
                DebrisMode::Foreground6Dof
            } else {
                DebrisMode::MediumAnalytic
            }
        };

        let rb_handle = if mode == DebrisMode::Foreground6Dof {
            let rb = RigidBodyBuilder::dynamic()
                .translation(vector![pos.x as Real, pos.y as Real, pos.z as Real])
                .linvel(vector![vel.x as Real, vel.y as Real, vel.z as Real])
                .additional_mass(mass.max(5.0))
                .linear_damping(0.25)
                .angular_damping(0.45)
                .build();
            let h = rigid_body_set.insert(rb);
            let col = ColliderBuilder::cuboid(
                half_extents.x.max(0.25) as Real,
                half_extents.y.max(0.25) as Real,
                half_extents.z.max(0.25) as Real,
            )
            .friction(0.7)
            .restitution(0.1)
            .build();
            collider_set.insert_with_parent(col, h, rigid_body_set);
            Some(h)
        } else {
            None
        };

        let id = self.next_debris_id;
        self.next_debris_id = self.next_debris_id.wrapping_add(1).max(1);
        self.slots.push(DebrisSlot {
            id,
            kind,
            mode,
            life: DebrisLife::Active,
            rb_handle,
            pos,
            vel,
            rot: Quat::IDENTITY,
            ang_vel: Vec3::ZERO,
            half_extents,
            mass: mass.max(5.0),
            sleep_ticks: 0,
            reintegrate_ticks: 0,
            target_grid: [pos.x.floor() as i32, pos.y.floor() as i32, pos.z.floor() as i32],
            target_rot: Quat::IDENTITY,
        });
        id
    }

    pub fn step(
        &mut self,
        dt: f32,
        sea_level: f32,
        anchors: &[DebrisAnchor],
        weather: &WeatherSystem,
        regional_water: &RegionalWaterManager,
        rigid_body_set: &mut RigidBodySet,
        collider_set: &mut ColliderSet,
        island_manager: &mut IslandManager,
        impulse_joint_set: &mut ImpulseJointSet,
        multibody_joint_set: &mut MultibodyJointSet,
    ) {
        self.tick_counter = self.tick_counter.wrapping_add(1);
        self.pending_detaches.clear();
        self.pending_reintegrates.clear();

        // 1. Prune stale candidates & accumulate stress every 4 ticks on worker_pool()
        if (self.tick_counter & 3) == 0 && !self.candidates.is_empty() {
            let cutoff = self.tick_counter.saturating_sub(200);
            let old_len = self.candidates.len();
            self.candidates.retain(|c| c.last_seen_tick >= cutoff);
            if self.candidates.len() != old_len {
                self.candidate_index.clear();
                for (i, c) in self.candidates.iter().enumerate() {
                    self.candidate_index.insert((c.x, c.y, c.z), i);
                }
            }

            let step_dt = dt * 4.0;
            let rng_seed = self.rng_state;
            crate::worker_pool().install(|| {
                self.candidates.par_iter_mut().enumerate().for_each(|(i, c)| {
                    let p = Vec3::new(c.x as f32 + 0.5, c.y as f32 + 0.5, c.z as f32 + 0.5);
                    let sample = weather.sample_at(p, sea_level);
                    let wind_xz = Vec3::new(sample.wind_3d.x, 0.0, sample.wind_3d.z);
                    let speed = wind_xz.length();

                    let shear_thresh = shear_threshold(c.kind);
                    if speed > shear_thresh {
                        let excess = speed - shear_thresh;
                        c.stress += (excess * excess * 0.012) * step_dt;
                    } else {
                        c.stress = 0.0; // below threshold: fatigue fully resets
                    }

                    if sample.thunder > 0.65 && c.kind == 1 && speed > shear_thresh {
                        let h = (rng_seed ^ (i as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15))
                            .wrapping_mul(6364136223846793005);
                        let roll = ((h >> 40) as f32) / 16_777_216.0;
                        if roll < sample.thunder * 0.0025 * step_dt {
                            c.stress = 1.5;
                        }
                    }
                });
            });
            self.rng_state = self.rng_state.wrapping_add(1);

            let mut detach_indices: Vec<(usize, Vec3, bool)> = Vec::new();
            for i in 0..self.candidates.len() {
                if self.candidates[i].stress >= 1.0 && detach_indices.len() < 16 {
                    let c = &self.candidates[i];
                    let p = Vec3::new(c.x as f32 + 0.5, c.y as f32 + 0.5, c.z as f32 + 0.5);
                    let sample = weather.sample_at(p, sea_level);
                    let wind_xz = Vec3::new(sample.wind_3d.x, 0.0, sample.wind_3d.z);
                    let speed = wind_xz.length();
                    let mut best_dist_sq = f32::MAX;
                    for a in anchors {
                        let dx = p.x - a.x;
                        let dz = p.z - a.z;
                        let d2 = (dx * dx + dz * dz) / a.weight.max(0.25);
                        if d2 < best_dist_sq {
                            best_dist_sq = d2;
                        }
                    }
                    let is_fg = best_dist_sq <= 96.0 * 96.0;
                    let imp = wind_xz.normalize_or_zero() * (speed * 0.45) + Vec3::new(0.0, 2.2, 0.0);
                    detach_indices.push((i, imp, is_fg));
                }
            }
            for &(idx, imp, is_fg) in detach_indices.iter().rev() {
                let c = self.candidates.swap_remove(idx);
                self.candidate_index.remove(&(c.x, c.y, c.z));
                if idx < self.candidates.len() {
                    let swapped = self.candidates[idx];
                    self.candidate_index.insert((swapped.x, swapped.y, swapped.z), idx);
                }
                self.pending_detaches.push(DetachEventFfi {
                    x: c.x,
                    y: c.y,
                    z: c.z,
                    kind: c.kind,
                    is_foreground: if is_fg { 1 } else { 0 },
                    _pad: [0; 2],
                    impulse_x: imp.x,
                    impulse_y: imp.y,
                    impulse_z: imp.z,
                });
            }
        }

        // 3. Step active & sleeping debris slots
        let mut to_remove: Vec<usize> = Vec::new();
        for idx in 0..self.slots.len() {
            let s = &mut self.slots[idx];
            if s.mode == DebrisMode::Foreground6Dof {
                if let Some(h) = s.rb_handle {
                    if let Some(rb) = rigid_body_set.get(h) {
                        let t = rb.translation();
                        s.pos = Vec3::new(t.x as f32, t.y as f32, t.z as f32);
                    }
                }
            }
            {
                let out_of_world = !(-80.0..=600.0).contains(&s.pos.y) || !s.pos.is_finite();
                let far = !anchors.is_empty()
                    && anchors.iter().all(|a| {
                        let dx = s.pos.x - a.x;
                        let dz = s.pos.z - a.z;
                        dx * dx + dz * dz > 128.0 * 128.0
                    });
                if out_of_world || far {
                    to_remove.push(idx);
                    continue;
                }
            }
            if s.mode == DebrisMode::Foreground6Dof {
                if let Some(h) = s.rb_handle {
                    if let Some(rb) = rigid_body_set.get_mut(h) {
                        let t = rb.translation();
                        let r = rb.rotation();
                        let lv = rb.linvel();
                        let av = rb.angvel();
                        s.pos = Vec3::new(t.x as f32, t.y as f32, t.z as f32);
                        s.rot = Quat::from_xyzw(r.i as f32, r.j as f32, r.k as f32, r.w as f32);
                        s.vel = Vec3::new(lv.x as f32, lv.y as f32, lv.z as f32);
                        s.ang_vel = Vec3::new(av.x as f32, av.y as f32, av.z as f32);

                        let sample = weather.sample_at(s.pos, sea_level);
                        let rel_wind = sample.wind_3d - s.vel;
                        let rel_speed = rel_wind.length();

                        // Wake-up check from stronger gusts or rising storm surge
                        let water_y = regional_water.sample_wet_height(s.pos.x, s.pos.z, sea_level - 8.0);
                        let submerged = water_y > s.pos.y - s.half_extents.y;
                        if s.life == DebrisLife::Sleeping && (rel_speed > 10.5 || submerged) {
                            s.life = DebrisLife::Active;
                            s.sleep_ticks = 0;
                            rb.wake_up(true);
                        }

                        if s.life == DebrisLife::Active {
                            // Quadratic wind drag + turbulent lift
                            let area = (s.half_extents.x * s.half_extents.y * 4.0).clamp(0.5, 16.0);
                            let drag_force = rel_wind * (rel_speed * area * 0.14);
                            let lift_y = if rel_speed > 8.0 { (rel_speed * area * 0.05).min(s.mass * 4.0) } else { 0.0 };
                            let drag_force = drag_force * 0.7;
                            // Extra gravity (+35%) for heavier arcs
                            let extra_g = -9.81 * 0.35 * rb.mass();
                            let fy = if s.vel.y > 6.0 { drag_force.y.min(0.0) } else { drag_force.y + lift_y };
                            rb.add_force(vector![drag_force.x as Real, (fy + extra_g) as Real, drag_force.z as Real], true);

                            // Water buoyancy + surface drift
                            if submerged {
                                let sub_depth = (water_y - (s.pos.y - s.half_extents.y)).clamp(0.0, s.half_extents.y * 2.0);
                                let buoy = (sub_depth / (s.half_extents.y * 2.0)) * s.mass * 12.5;
                                rb.add_force(vector![0.0, buoy as Real, 0.0], true);
                            }

                            // Heightfield ground collision against topSolidY / bed_y
                            let bed_fallback = regional_water.sample_bed_y(s.pos.x, s.pos.z, sea_level - 6.0);
                            let ground_y = self.top_solid.sample(s.pos.x, s.pos.z, bed_fallback);
                            let bottom_y = s.pos.y - s.half_extents.y;
                            if bottom_y < ground_y {
                                let pen = ground_y - bottom_y;
                                rb.set_translation(vector![s.pos.x as Real, (ground_y + s.half_extents.y) as Real, s.pos.z as Real], true);
                                if s.vel.y < 0.0 {
                                    rb.set_linvel(vector![(s.vel.x * 0.65) as Real, (-s.vel.y * 0.12) as Real, (s.vel.z * 0.65) as Real], true);
                                    rb.set_angvel(vector![(s.ang_vel.x * 0.6) as Real, (s.ang_vel.y * 0.6) as Real, (s.ang_vel.z * 0.6) as Real], true);
                                }
                                let _ = pen;
                            }

                            if s.vel.length_squared() < 0.12 && s.ang_vel.length_squared() < 0.12 {
                                s.sleep_ticks += 1;
                                if s.sleep_ticks >= 60 {
                                    s.life = DebrisLife::Sleeping;
                                    s.sleep_ticks = 0;
                                    rb.sleep();
                                }
                            } else {
                                s.sleep_ticks = 0;
                            }
                        } else if s.life == DebrisLife::Sleeping {
                            s.sleep_ticks += 1;
                            if s.sleep_ticks >= 300 || sample.wind_3d.length() < 6.0 && s.sleep_ticks >= 80 {
                                s.life = DebrisLife::Reintegrating;
                                s.reintegrate_ticks = 0;
                                s.target_grid = [s.pos.x.round() as i32, s.pos.y.round() as i32, s.pos.z.round() as i32];
                                s.target_rot = snap_quat_90(s.rot);
                            }
                        } else if s.life == DebrisLife::Reintegrating {
                            s.reintegrate_ticks += 1;
                            if s.reintegrate_ticks >= 8 {
                                self.pending_reintegrates.push(ReintegrateEventFfi {
                                    debris_id: s.id,
                                    target_x: s.target_grid[0],
                                    target_y: s.target_grid[1],
                                    target_z: s.target_grid[2],
                                    rot_quat: [s.target_rot.x, s.target_rot.y, s.target_rot.z, s.target_rot.w],
                                });
                                to_remove.push(idx);
                            }
                        }
                    }
                }
            } else {
                // Medium-distance analytic hinge-topple / ballistic trajectory
                if s.life == DebrisLife::Active {
                    let sample = weather.sample_at(s.pos, sea_level);
                    s.vel.y = (s.vel.y - 9.81 * 1.35 * dt).min(6.0);
                    s.vel.x += (sample.wind_3d.x - s.vel.x) * (1.2 * dt).min(0.5);
                    s.vel.z += (sample.wind_3d.z - s.vel.z) * (1.2 * dt).min(0.5);
                    s.pos += s.vel * dt;
                    if s.kind == 1 {
                        // Hinge-topple tree toward wind direction
                        let axis = Vec3::new(-sample.wind_3d.z, 0.0, sample.wind_3d.x).normalize_or_zero();
                        if axis.length_squared() > 0.1 {
                            s.rot = (Quat::from_axis_angle(axis, 1.4 * dt) * s.rot).normalize();
                        }
                    }
                    let bed_fallback = regional_water.sample_bed_y(s.pos.x, s.pos.z, sea_level - 6.0);
                    let ground_y = self.top_solid.sample(s.pos.x, s.pos.z, bed_fallback);
                    if s.pos.y - s.half_extents.y <= ground_y {
                        s.pos.y = ground_y + s.half_extents.y;
                        s.vel = Vec3::ZERO;
                        s.life = DebrisLife::Reintegrating;
                        s.reintegrate_ticks = 8;
                        s.target_grid = [s.pos.x.round() as i32, s.pos.y.round() as i32, s.pos.z.round() as i32];
                        s.target_rot = snap_quat_90(s.rot);
                    }
                } else if s.life == DebrisLife::Reintegrating {
                    self.pending_reintegrates.push(ReintegrateEventFfi {
                        debris_id: s.id,
                        target_x: s.target_grid[0],
                        target_y: s.target_grid[1],
                        target_z: s.target_grid[2],
                        rot_quat: [s.target_rot.x, s.target_rot.y, s.target_rot.z, s.target_rot.w],
                    });
                    to_remove.push(idx);
                }
            }
        }

        for &idx in to_remove.iter().rev() {
            let old = self.slots.swap_remove(idx);
            if let Some(h) = old.rb_handle {
                rigid_body_set.remove(h, island_manager, collider_set, impulse_joint_set, multibody_joint_set, true);
            }
        }
    }

    pub fn read_poses(&self, out: &mut [DebrisPoseOutFfi]) -> usize {
        let mut count = 0;
        for s in &self.slots {
            if s.mode != DebrisMode::Foreground6Dof || count >= out.len() {
                continue;
            }
            let rt = if s.life == DebrisLife::Reintegrating {
                (s.reintegrate_ticks as f32 / 8.0).clamp(0.0, 1.0)
            } else {
                0.0
            };
            out[count] = DebrisPoseOutFfi {
                debris_id: s.id,
                pos_x: s.pos.x as f64,
                pos_y: s.pos.y as f64,
                pos_z: s.pos.z as f64,
                rot_quat: [s.rot.x, s.rot.y, s.rot.z, s.rot.w],
                reintegrate_t: rt,
                is_sleeping: if s.life == DebrisLife::Sleeping { 1 } else { 0 },
                _pad: [0; 3],
            };
            count += 1;
        }
        count
    }
}

/// Local wind speed (m/s) required to tear a block loose, by candidate kind.
/// 1 log/wood 42, 2 wood 34, 3 supported wood 39, 4 foliage 16, 5 masonry 58.
fn shear_threshold(kind: u8) -> f32 {
    match kind {
        1 => 42.0,
        2 => 34.0,
        3 => 39.0,
        4 => 16.0,
        5 => 58.0,
        _ => 34.0,
    }
}

/// Snaps an arbitrary unit quaternion to the nearest of the 24 orthogonal 90-degree cube orientations.
pub fn snap_quat_90(q: Quat) -> Quat {
    let m = Mat3::from_quat(q.normalize());
    let snap_col = |v: Vec3| -> Vec3 {
        let ax = v.x.abs();
        let ay = v.y.abs();
        let az = v.z.abs();
        if ax >= ay && ax >= az {
            Vec3::new(v.x.signum(), 0.0, 0.0)
        } else if ay >= ax && ay >= az {
            Vec3::new(0.0, v.y.signum(), 0.0)
        } else {
            Vec3::new(0.0, 0.0, v.z.signum())
        }
    };
    let cx = snap_col(m.x_axis);
    let mut cy = snap_col(m.y_axis);
    if cx.cross(cy).length_squared() < 0.5 {
        cy = if cx.x.abs() < 0.5 { Vec3::X } else { Vec3::Y };
    }
    let cz = cx.cross(cy);
    Quat::from_mat3(&Mat3::from_cols(cx, cy, cz)).normalize()
}
