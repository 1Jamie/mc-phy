use glam::{Quat, Vec3};
use ndshape::{RuntimeShape, Shape};

use crate::hull::HullGrid;
use crate::regional_water::RegionalWaterManager;
use crate::validator::{
    decode_facing_dir, decode_lift_level, decode_rudder_angle, decode_trim_level, FLAG_AIR_PROP,
    FLAG_ANCHOR_DEPLOYED, FLAG_BALLAST, FLAG_BALLOON, FLAG_EXHAUST_OPPOSITE, FLAG_POWER_ACTIVE,
    FLAG_PROP, FLAG_RUDDER, FLAG_SAIL, FLAG_SHIP_ANCHOR, FLAG_SOLID, FLAG_TRIM_BALLAST,
};
use crate::{ControlInput, VoxelInput};

const WATER_DENSITY: f32 = 1.0;
const GRAVITY: f32 = 9.81;
const CD_FORWARD: f32 = 0.25;
const CD_LATERAL: f32 = 1.45;
const CD_BALLAST_LATERAL: f32 = 2.6;
const CD_VERTICAL: f32 = 2.2;
const DEFAULT_SEA_LEVEL: f32 = 63.0;
const HF_PAD: i32 = 12;

pub struct AnchorPoint {
    pub local_pos: [i16; 3],
    pub world_anchor_xz: glam::Vec2,
    pub scope: f32,
}

pub struct LocalFluid {
    pub origin_x: i32,
    pub origin_z: i32,
    pub size_x: u16,
    pub size_z: u16,
    pub shape: RuntimeShape<u32, 2>,
    pub h: Vec<f32>,
    pub qx: Vec<f32>,
    pub qz: Vec<f32>,
    pub source: Vec<f32>,
    pub hull_mask: Vec<bool>,
    pub initialized_sea: bool,
    /// Per-compartment accumulated flood volume (in m^3 / blocks).
    pub compartment_floods: Vec<f32>,
    pub last_water_world_y: f32,
    pub last_fill_fraction: f32,
    pub last_is_wreck: bool,
    pub anchors: Vec<AnchorPoint>,
}

impl LocalFluid {
    pub fn new(world_origin: [i32; 3], min_bounds: [i32; 3], max_bounds: [i32; 3]) -> Self {
        let origin_x = world_origin[0] + min_bounds[0] - HF_PAD;
        let origin_z = world_origin[2] + min_bounds[2] - HF_PAD;
        let size_x = ((max_bounds[0] - min_bounds[0] + 1) + HF_PAD * 2).max(16) as u16;
        let size_z = ((max_bounds[2] - min_bounds[2] + 1) + HF_PAD * 2).max(16) as u16;

        let shape = RuntimeShape::<u32, 2>::new([size_x as u32, size_z as u32]);
        let len = shape.usize();

        Self {
            origin_x,
            origin_z,
            size_x,
            size_z,
            shape,
            h: vec![DEFAULT_SEA_LEVEL; len],
            qx: vec![0.0; len],
            qz: vec![0.0; len],
            source: vec![0.0; len],
            hull_mask: vec![false; len],
            initialized_sea: false,
            compartment_floods: Vec::new(),
            last_water_world_y: DEFAULT_SEA_LEVEL - 10.0,
            last_fill_fraction: 0.0,
            last_is_wreck: false,
            anchors: Vec::new(),
        }
    }

    pub fn total_flood_volume(&self) -> f32 {
        self.compartment_floods.iter().sum()
    }

    fn recenter_grid(&mut self, body_pos: Vec3, ambient_sea_level: f32) {
        if !self.initialized_sea {
            self.h.fill(ambient_sea_level);
            self.initialized_sea = true;
        }
        let target_ox = body_pos.x.floor() as i32 - (self.size_x as i32 / 2);
        let target_oz = body_pos.z.floor() as i32 - (self.size_z as i32 / 2);
        let dx = target_ox - self.origin_x;
        let dz = target_oz - self.origin_z;
        if dx == 0 && dz == 0 {
            return;
        }

        let sx = self.size_x as i32;
        let sz = self.size_z as i32;
        let len = self.shape.usize();
        let mut new_h = vec![ambient_sea_level; len];
        let mut new_qx = vec![0.0f32; len];
        let mut new_qz = vec![0.0f32; len];

        for nx in 0..sx {
            let ox = nx + dx;
            if ox < 0 || ox >= sx {
                continue;
            }
            for nz in 0..sz {
                let oz = nz + dz;
                if oz < 0 || oz >= sz {
                    continue;
                }
                let nidx = self.shape.linearize([nx as u32, nz as u32]) as usize;
                let oidx = self.shape.linearize([ox as u32, oz as u32]) as usize;
                new_h[nidx] = self.h[oidx];
                new_qx[nidx] = self.qx[oidx];
                new_qz[nidx] = self.qz[oidx];
            }
        }

        self.origin_x = target_ox;
        self.origin_z = target_oz;
        self.h = new_h;
        self.qx = new_qx;
        self.qz = new_qz;
    }

    pub fn sample_height(
        &self,
        world_x: f32,
        world_z: f32,
        regional: &RegionalWaterManager,
        fallback: f32,
    ) -> f32 {
        let reg_h = regional.sample_wet_height(world_x, world_z, fallback);
        let gx = (world_x.floor() as i32) - self.origin_x;
        let gz = (world_z.floor() as i32) - self.origin_z;
        if gx < 0 || gz < 0 || gx >= self.size_x as i32 || gz >= self.size_z as i32 {
            return reg_h;
        }
        let idx = self.shape.linearize([gx as u32, gz as u32]) as usize;
        // Combine the regional ocean wave height with any local bow-wave/wake perturbation
        let local_delta = self.h[idx] - reg_h;
        reg_h + local_delta
    }

    #[allow(clippy::too_many_arguments)]
    pub fn substep(
        &mut self,
        sub_dt: f32,
        body_pos: Vec3,
        body_rot: Quat,
        lin_vel: Vec3,
        ang_vel: Vec3,
        com_local: Vec3,
        voxels: &[VoxelInput],
        hull: &HullGrid,
        control: &ControlInput,
        ambient_sea_level: f32,
        wind_3d: Vec3,
        pressure_hpa: f32,
        regional: &RegionalWaterManager,
    ) -> (Vec3, Vec3) {
        self.recenter_grid(body_pos, ambient_sea_level);
        self.source.fill(0.0);
        self.hull_mask.fill(false);

        let mut net_force = Vec3::ZERO;
        let mut net_torque = Vec3::ZERO;
        let sx = self.size_x as i32;
        let sz = self.size_z as i32;
        let air_density_ratio = (pressure_hpa / 1013.25).clamp(0.85, 1.05);

        let fwd_axis = (body_rot * Vec3::Z).normalize_or_zero();
        let right_axis = (body_rot * Vec3::X).normalize_or_zero();
        let up_axis = (body_rot * Vec3::Y).normalize_or_zero();
        let inv_rot = body_rot.conjugate();
        let wind_dir = Vec3::new(wind_3d.x, 0.0, wind_3d.z).normalize_or_zero();
        let mut submerged_solid_count = 0usize;
        let mut airborne_solid_count = 0usize;

        // 1. Submerged solid voxel buoyancy, anisotropic keel drag, motion displacement,
        //    plus sail wind, powered propellers, and speed-dependent rudders.
        for v in voxels {
            if (v.flags & FLAG_SOLID) == 0 {
                continue;
            }
            let face_mask = hull.exposed_exterior_faces_mask(
                v.local_x as i32,
                v.local_y as i32,
                v.local_z as i32,
            );
            if face_mask == 0 {
                continue;
            }

            let rel = Vec3::new(v.local_x as f32, v.local_y as f32, v.local_z as f32) - com_local;
            let r_world = body_rot * rel;
            let p_world = body_pos + r_world;
            let v_point = lin_vel + ang_vel.cross(r_world);

            let h_water = self.sample_height(p_world.x, p_world.z, regional, ambient_sea_level);
            let voxel_bottom = p_world.y - 0.5;
            let alpha = (h_water - voxel_bottom).clamp(0.0, 1.0);

            // Variable trim ballast (0..8, 4 = neutral): shifts local weight/buoyancy (+/-8.0 mass units) & CoM balance
            // Applies both in water and in air so airships can trim buoyancy/pitch too.
            if (v.flags & FLAG_TRIM_BALLAST) != 0 {
                let trim_steps = (decode_trim_level(v.flags).clamp(0, 8) - 4) as f32;
                let f_trim = Vec3::new(0.0, -trim_steps * 2.0 * GRAVITY, 0.0);
                net_force += f_trim;
                net_torque += r_world.cross(f_trim);
            }

            if alpha > 0.0 {
                submerged_solid_count += 1;
                let buoyancy = Vec3::new(0.0, alpha * WATER_DENSITY * GRAVITY, 0.0);
                let blunt = hull.face_bluntness_at(v.local_x as i32, v.local_y as i32, v.local_z as i32);
                let speed = v_point.length();
                let drag = if speed > 1e-4 {
                    let vf = v_point.dot(fwd_axis);
                    let vr = v_point.dot(right_axis);
                    let vu = v_point.dot(up_axis);
                    let v_loc = inv_rot * v_point;

                    // Directional form drag on leading bow faces + base-suction drag on flat trailing sterns
                    let (lead_z, trail_z) = if v_loc.z >= 0.0 { (blunt[4], blunt[5]) } else { (blunt[5], blunt[4]) };
                    let (lead_x, trail_x) = if v_loc.x >= 0.0 { (blunt[0], blunt[1]) } else { (blunt[1], blunt[0]) };
                    let is_foil_blade = blunt[2] > 0.0 && blunt[3] > 0.0 && (v.flags & FLAG_BALLAST) == 0;
                    let form_z = if is_foil_blade { 0.35 } else { (lead_z * 0.72 + trail_z * 0.22).max(0.22) };
                    let form_x = if is_foil_blade { 0.35 } else { (lead_x * 0.72 + trail_x * 0.22).max(0.22) };

                    let cd_fwd = CD_FORWARD * hull.lateral_track_z * form_z;
                    let cd_lat = if (v.flags & FLAG_BALLAST) != 0 {
                        CD_BALLAST_LATERAL
                    } else {
                        CD_LATERAL
                    } * hull.lateral_track_x * (0.75 + 0.25 * form_x);

                    let weighted_v = fwd_axis * (cd_fwd * vf)
                        + right_axis * (cd_lat * vr)
                        + up_axis * (CD_VERTICAL * vu);
                    -0.5 * WATER_DENSITY * alpha * speed * weighted_v
                } else {
                    Vec3::ZERO
                };

                let f = buoyancy + drag;
                net_force += f;
                net_torque += r_world.cross(f);

                // Hydrofoiling (thin 1-block horizontal wings with both +Y & -Y exposed)
                // and Hydroplaning (flat hull bottoms at high forward speed)
                let v_fwd = v_point.dot(fwd_axis).max(0.0);
                if blunt[2] > 0.0 && blunt[3] > 0.0 && (v.flags & FLAG_BALLAST) == 0 && v_fwd > 2.0 {
                    let speed_excess = (v_fwd - 2.0).min(14.0);
                    let depth_foil = ((alpha - 0.08) / 0.45).clamp(0.0, 1.0);
                    let foil_lift = 0.85 * speed_excess * speed_excess * depth_foil;
                    let f_foil = Vec3::new(0.0, foil_lift, 0.0);
                    net_force += f_foil;
                    net_torque += r_world.cross(f_foil);
                } else if blunt[3] > 0.0 && v_fwd > 3.5 {
                    let plane_excess = (v_fwd - 3.5).min(13.0);
                    let bottom_flatness = (blunt[3] / 2.15).clamp(0.3, 1.0);
                    let plane_lift = 0.14 * plane_excess * plane_excess * bottom_flatness * alpha;
                    let f_plane = Vec3::new(0.0, plane_lift, 0.0);
                    net_force += f_plane;
                    net_torque += r_world.cross(f_plane);
                }

                // Powered propeller thrust (only when this prop's circuit is active; cavitates above water)
                if (v.flags & (FLAG_PROP | FLAG_POWER_ACTIVE)) == (FLAG_PROP | FLAG_POWER_ACTIVE) {
                    let local_dir = if (v.flags & FLAG_EXHAUST_OPPOSITE) != 0 {
                        -decode_facing_dir(v.flags)
                    } else {
                        decode_facing_dir(v.flags)
                    };
                    let thrust_dir = body_rot * local_dir;
                    let power_scale = prop_power_scale(v.flags);
                    let v_along = v_point.dot(thrust_dir);
                    let slip_factor = (1.0 - (v_along / 18.0)).clamp(0.0, 1.0);
                    let eff_alpha = if alpha > 0.05 { alpha.max(0.45) } else { 0.0 };
                    let thrust = thrust_dir * (45.0 * eff_alpha * power_scale * slip_factor);
                    net_force += thrust;
                    net_torque += prop_lever_arm(r_world).cross(thrust);
                }

                // Speed-dependent rudder lift (signed v * |v| handles reverse & caps spikes)
                if (v.flags & FLAG_RUDDER) != 0 {
                    let rudder_angle = decode_rudder_angle(v.flags);
                    if rudder_angle.abs() > 1e-3 {
                        let v_fwd = lin_vel.dot(fwd_axis).clamp(-12.0, 12.0);
                        let lift_mag = rudder_angle * v_fwd * v_fwd.abs() * 1.8 * alpha;
                        let lift = right_axis * lift_mag;
                        net_force += lift;
                        net_torque += r_world.cross(lift);
                    }
                }

                let gx = (p_world.x.floor() as i32) - self.origin_x;
                let gz = (p_world.z.floor() as i32) - self.origin_z;
                if gx >= 1 && gz >= 1 && gx < sx - 1 && gz < sz - 1 {
                    let idx = self.shape.linearize([gx as u32, gz as u32]) as usize;
                    if alpha > 0.10
                        && voxel_bottom < h_water + 0.15
                        && (p_world.y + 0.5) > h_water - 2.0
                        && ((v_point.x * v_point.x + v_point.z * v_point.z) > 1.3225 || (-v_point.y) > 2.8)
                    {
                        self.hull_mask[idx] = true;
                    }
                    // Only inject vertical impact displacement on hard slams (e.g. airship/boat drop from sky),
                    // well above normal storm wave-riding vertical speeds.
                    let impact_v = (-v_point.y - 2.8).max(0.0);
                    if impact_v > 0.0 {
                        self.source[idx] += impact_v * alpha * 0.12;
                    }

                    let horiz_len = (v_point.x * v_point.x + v_point.z * v_point.z).sqrt();
                    let add_src = |src: &mut [f32], cx: i32, cz: i32, val: f32| {
                        if cx >= 1 && cz >= 1 && cx < sx - 1 && cz < sz - 1 {
                            let c_idx = self.shape.linearize([cx as u32, cz as u32]) as usize;
                            src[c_idx] += val;
                        }
                    };
                    if horiz_len > 1.15 {
                        let wake_ramp = ((horiz_len - 1.15) / 1.5).clamp(0.0, 1.0);
                        let vx_n = v_point.x / horiz_len;
                        let vz_n = v_point.z / horiz_len;
                        let fx = vx_n.round() as i32;
                        let fz = vz_n.round() as i32;
                        let px = -fz;
                        let pz = fx;

                        let v_loc = inv_rot * v_point;
                        let v_loc_h = (v_loc.x * v_loc.x + v_loc.z * v_loc.z).sqrt().max(1e-4);
                        let ax = v_loc.x.abs() / v_loc_h;
                        let az = v_loc.z.abs() / v_loc_h;

                        let (lead_z, trail_z) = if v_loc.z >= 0.0 {
                            (blunt[4], blunt[5])
                        } else {
                            (blunt[5], blunt[4])
                        };
                        let (lead_x, trail_x) = if v_loc.x >= 0.0 {
                            (blunt[0], blunt[1])
                        } else {
                            (blunt[1], blunt[0])
                        };
                        let lead_strength = lead_z * az + lead_x * ax;
                        let trail_strength = trail_z * az + trail_x * ax;
                        let foil_scale = if blunt[2] > 0.0 && blunt[3] > 0.0 && (v.flags & FLAG_BALLAST) == 0 {
                            0.35
                        } else {
                            1.0
                        };

                        // Bow wave: quadratic Froude-style speed scaling + exposed bow bluntness.
                        // Tapered bows slice with a sleek crest; flat bulkheads push a broad standing wave.
                        if lead_strength > 0.01 {
                            let u = horiz_len.min(12.0);
                            let bow_factor = (lead_strength / 2.1).clamp(0.22, 1.15);
                            let bow_mag = (0.042 * u * u) * wake_ramp * alpha * bow_factor * foil_scale;
                            add_src(&mut self.source, gx + fx, gz + fz, bow_mag * 0.75);
                            add_src(&mut self.source, gx + px, gz + pz, bow_mag * 0.30);
                            add_src(&mut self.source, gx - px, gz - pz, bow_mag * 0.30);
                        }

                        // Stern wake: exposed trailing transom suction + rooster-tail V-wake behind stern
                        if trail_strength > 0.01 {
                            let u = horiz_len.min(12.0);
                            let stern_factor = (trail_strength / 2.1).clamp(0.25, 1.15);
                            let stern_mag = (0.035 * u * u) * wake_ramp * alpha * stern_factor * foil_scale;
                            add_src(&mut self.source, gx - fx, gz - fz, -stern_mag * 0.85);
                            add_src(&mut self.source, gx - 2 * fx, gz - 2 * fz, stern_mag * 0.40);
                            add_src(&mut self.source, gx - 2 * fx + px, gz - 2 * fz + pz, stern_mag * 0.28);
                            add_src(&mut self.source, gx - 2 * fx - px, gz - 2 * fz - pz, stern_mag * 0.28);
                        }
                    }

                    // Propeller wash scaled by submergence depth & power along the prop's actual exhaust vector,
                    // deposited with a smooth 3x3 kernel so diagonal/side props never make 1-cell spikes.
                    if (v.flags & (FLAG_PROP | FLAG_POWER_ACTIVE)) == (FLAG_PROP | FLAG_POWER_ACTIVE) {
                        let thrust_dir = body_rot * if (v.flags & FLAG_EXHAUST_OPPOSITE) != 0 {
                            -decode_facing_dir(v.flags)
                        } else {
                            decode_facing_dir(v.flags)
                        };
                        let ex_len = (thrust_dir.x * thrust_dir.x + thrust_dir.z * thrust_dir.z).sqrt();
                        if ex_len > 0.15 {
                            let ex = -thrust_dir.x / ex_len;
                            let ez = -thrust_dir.z / ex_len;
                            let power_scale = prop_power_scale(v.flags);
                            let prop_depth = (h_water - p_world.y).max(0.0);
                            let surface_churn = alpha * (-prop_depth * 0.65).exp() * power_scale;
                            let mut splat_src = |wx: f32, wz: f32, total_val: f32| {
                                let cx = (wx.floor() as i32) - self.origin_x;
                                let cz = (wz.floor() as i32) - self.origin_z;
                                for ox in -1..=1 {
                                    for oz in -1..=1 {
                                        let w = match (ox == 0, oz == 0) {
                                            (true, true) => 0.25f32,
                                            (true, false) | (false, true) => 0.125f32,
                                            (false, false) => 0.0625f32,
                                        };
                                        add_src(&mut self.source, cx + ox, cz + oz, total_val * w);
                                    }
                                }
                            };
                            splat_src(p_world.x + ex * 0.9, p_world.z + ez * 0.9, -0.16 * surface_churn);
                            splat_src(p_world.x + ex * 2.1, p_world.z + ez * 2.1, 0.13 * surface_churn);
                        }
                    }
                }
            }

            // Airborne & waterline-aware windage: smooth air_frac = (1.0 - alpha) plus
            // boundary-layer / wave-trough sheltering near the water surface.
            let air_frac = 1.0 - alpha;
            let freeboard = (p_world.y - h_water).max(0.0);
            let wind_exposure = air_frac * (0.20 + 0.80 * (freeboard / 1.5).clamp(0.0, 1.0));

            // Sail wind force (quadratic aerodynamic pressure scaled by above-water exposure)
            if (v.flags & FLAG_SAIL) != 0 && air_frac > 0.05 {
                let apparent_wind = wind_3d - v_point;
                let app_speed = apparent_wind.length().min(30.0);
                if app_speed > 0.1 {
                    let app_dir = apparent_wind / app_speed;
                    let facing_fwd = (body_rot * decode_facing_dir(v.flags)).normalize_or_zero();
                    let in_irons = facing_fwd.dot(wind_dir) < -0.7;
                    let sail_eff = if in_irons { 0.18 } else { 1.0 };
                    let q_press = app_speed * app_speed;
                    let drive_dot = app_dir.dot(facing_fwd).max(0.0);
                    let wind_force = (app_dir * (0.045 * q_press * sail_eff)
                        + facing_fwd * (0.055 * q_press * drive_dot * sail_eff))
                        * wind_exposure;
                    net_force += wind_force;
                    net_torque += r_world.cross(wind_force);
                }
            }

            // Airborne components: air-variant thrusters, variable-lift balloons, air rudders & windage
            if air_frac > 0.01 {
                if alpha < 0.25 {
                    airborne_solid_count += 1;
                }
                if (v.flags & (FLAG_AIR_PROP | FLAG_POWER_ACTIVE))
                    == (FLAG_AIR_PROP | FLAG_POWER_ACTIVE)
                {
                    let local_dir = if (v.flags & FLAG_EXHAUST_OPPOSITE) != 0 {
                        -decode_facing_dir(v.flags)
                    } else {
                        decode_facing_dir(v.flags)
                    };
                    let thrust_dir = body_rot * local_dir;
                    let power_scale = prop_power_scale(v.flags);
                    let v_along = v_point.dot(thrust_dir);
                    let slip_factor = (1.0 - (v_along / 22.0)).clamp(0.0, 1.0);
                    let thrust = thrust_dir * (48.0 * air_frac * power_scale * slip_factor * air_density_ratio);
                    net_force += thrust;
                    net_torque += prop_lever_arm(r_world).cross(thrust);
                }

                if (v.flags & FLAG_BALLOON) != 0 {
                    let lift_level = decode_lift_level(v.flags);
                    let alt_above_sea = (p_world.y - ambient_sea_level).max(0.0);
                    let alt_scale = (-alt_above_sea / 140.0).exp().clamp(0.15, 1.0);
                    let lift_mag = (0.20 + 0.14 * lift_level) * GRAVITY * air_frac * alt_scale * air_density_ratio;

                    // Full apparent wind on exposed balloon envelope faces -> realistic lever-arm heeling
                    let apparent_wind = wind_3d - v_point;
                    let wind_press = projected_wind_force(apparent_wind, inv_rot, face_mask, 0.040) * wind_exposure;
                    let air_drag =
                        airborne_drag(v_point - wind_3d * 0.45, fwd_axis, up_axis, 0.05, 0.25, 0.45) * air_frac;

                    let f_bal = Vec3::new(0.0, lift_mag, 0.0) + wind_press + air_drag;
                    net_force += f_bal;
                    net_torque += r_world.cross(f_bal);
                } else if (v.flags & FLAG_SOLID) != 0 && (v.flags & FLAG_SAIL) == 0 {
                    let apparent_wind = wind_3d - v_point;
                    let wind_press = projected_wind_force(apparent_wind, inv_rot, face_mask, 0.010) * wind_exposure;
                    let air_drag =
                        airborne_drag(v_point - wind_3d * 0.25, fwd_axis, up_axis, 0.02, 0.10, 0.10) * air_frac;
                    let f_aero = wind_press + air_drag;
                    net_force += f_aero;
                    net_torque += r_world.cross(f_aero);
                }

                if (v.flags & FLAG_RUDDER) != 0 && alpha < 0.25 {
                    let rudder_angle = decode_rudder_angle(v.flags);
                    if rudder_angle.abs() > 1e-3 {
                        let v_fwd = lin_vel.dot(fwd_axis).clamp(-16.0, 16.0);
                        let lift_mag = rudder_angle * v_fwd * v_fwd.abs() * 0.85 * air_frac;
                        let lift = right_axis * lift_mag;
                        net_force += lift;
                        net_torque += r_world.cross(lift);
                    }
                }
            }
        }

        // 1b. Per-compartment breach/rim ingress, draining above sea-level breaches,
        // Archimedes buoyancy for dry volume, and unconditional downward water weight.
        if self.compartment_floods.len() != hull.compartments.len() {
            let total_prev = self.total_flood_volume();
            self.compartment_floods = vec![0.0; hull.compartments.len()];
            if !self.compartment_floods.is_empty() && total_prev > 0.0 {
                let cap = hull.compartments[0].cells.len() as f32;
                self.compartment_floods[0] = total_prev.min(cap);
            }
        }

        let mut total_vol = 0.0f32;
        let mut total_flood = 0.0f32;
        let mut max_water_world_y = ambient_sea_level - 10.0;

        for (ci, comp) in hull.compartments.iter().enumerate() {
            let max_vol = comp.cells.len() as f32;
            if max_vol <= 0.0 {
                continue;
            }
            let flood = &mut self.compartment_floods[ci];
            let min_y_local = comp.min_y as f32 - 0.5;
            let max_y_local = comp.max_y as f32 + 0.5;
            let cur_fill = (*flood / max_vol).clamp(0.0, 1.0);
            let cur_water_local_y = min_y_local + cur_fill * (max_y_local - min_y_local);
            let cur_water_world =
                body_pos + body_rot * (Vec3::new(0.0, cur_water_local_y, 0.0) - com_local);

            let mut submerged_breaches = 0usize;
            let mut max_head = 0.0f32;
            let mut drain_breaches = 0usize;
            let mut max_drain_head = 0.0f32;

            for &[bx, by, bz] in &comp.breach_cells {
                let rel = Vec3::new(bx as f32, by as f32, bz as f32) - com_local;
                let p_world = body_pos + body_rot * rel;
                let breach_bottom = p_world.y - 0.5;
                let local_sea = regional.sample_height(p_world.x, p_world.z, ambient_sea_level);
                if local_sea > breach_bottom {
                    submerged_breaches += 1;
                    // Water only flows in while outside wave/sea level is above inside water level
                    let effective_inside = if *flood > 0.01 {
                        cur_water_world.y.max(breach_bottom)
                    } else {
                        breach_bottom
                    };
                    let head = local_sea - effective_inside;
                    if head > 0.0 {
                        max_head = max_head.max(head);
                    }
                }
                if *flood > 0.01 {
                    let drain_head = cur_water_world.y - breach_bottom.max(local_sea);
                    if drain_head > 0.02 {
                        drain_breaches += 1;
                        max_drain_head = max_drain_head.max(drain_head);
                    }
                }
            }

            if submerged_breaches > 0 && max_head > 0.0 && *flood < max_vol {
                let inflow =
                    (submerged_breaches as f32) * 0.22 * max_head.sqrt().max(0.15) * sub_dt;
                *flood = (*flood + inflow).min(max_vol);
            } else if comp.has_bottom_opening && *flood < max_vol {
                // Forgiving diving-bell capsize venting: only begins spilling air past ~68 deg tilt (up.y < 0.37)
                let bell_up_y = (body_rot * Vec3::Y).y;
                if bell_up_y < 0.37 {
                    let bell_center_world =
                        body_pos + body_rot * (Vec3::new(0.0, comp.max_y as f32, 0.0) - com_local);
                    let local_sea =
                        regional.sample_height(bell_center_world.x, bell_center_world.z, ambient_sea_level);
                    if local_sea > bell_center_world.y - 0.5 {
                        let t = ((0.37 - bell_up_y) / 1.37).clamp(0.0, 1.0);
                        let spill_frac = t * t * (3.0 - 2.0 * t);
                        let inflow = max_vol * 0.14 * spill_frac * sub_dt;
                        *flood = (*flood + inflow).min(max_vol);
                    }
                }
            } else if drain_breaches > 0 && *flood > 0.0 {
                let outflow = (drain_breaches as f32) * 0.65 * max_drain_head.sqrt() * sub_dt;
                *flood = (*flood - outflow).max(0.0);
            }

            let fill_frac = (*flood / max_vol).clamp(0.0, 1.0);

            total_vol += max_vol;
            total_flood += *flood;
            if fill_frac > 0.01 {
                let water_local_y = min_y_local + fill_frac * (max_y_local - min_y_local);
                let water_world =
                    body_pos + body_rot * (Vec3::new(0.0, water_local_y, 0.0) - com_local);
                max_water_world_y = max_water_world_y.max(water_world.y);
            }

            for &[lx, ly, lz] in &comp.cells {
                let rel = Vec3::new(lx as f32, ly as f32, lz as f32) - com_local;
                let r_world = body_rot * rel;
                let p_world = body_pos + r_world;

                // Net Archimedes force on a compartment cell:
                // - Submerged exterior displacement (+alpha * rho * g)
                // - Trapped interior water weight (-fill_frac * rho * g)
                // When submerged and 100% full (alpha=1, fill=1), water-in-water is neutrally buoyant (0).
                let h_water = self.sample_height(p_world.x, p_world.z, regional, ambient_sea_level);
                let alpha = (h_water - (p_world.y - 0.5)).clamp(0.0, 1.0);
                let fy = (alpha - fill_frac) * WATER_DENSITY * GRAVITY;

                if fy.abs() > 1e-5 {
                    let f = Vec3::new(0.0, fy, 0.0);
                    net_force += f;
                    net_torque += r_world.cross(f);
                }
            }
        }

        if total_vol > 0.0 {
            let agg_fill = (total_flood / total_vol).clamp(0.0, 1.0);
            self.last_fill_fraction = agg_fill;
            self.last_water_world_y = max_water_world_y;
            // Keep our own interior water sim active until the hull itself is fully submerged
            // below sea level, avoiding jarring handoffs to static vanilla chunk water.
            let any_rim_above_sea = hull.compartments.iter().any(|c| {
                let top_rel = Vec3::new(0.0, c.max_y as f32 + 0.5, 0.0) - com_local;
                let top_world = body_pos + body_rot * top_rel;
                top_world.y > ambient_sea_level + 0.05
            });
            self.last_is_wreck = !any_rim_above_sea && agg_fill >= 0.95;
        } else {
            self.last_fill_fraction = 0.0;
            self.last_water_world_y = ambient_sea_level - 10.0;
            self.last_is_wreck = false;
        }

        // Airborne angular damping + gentle pitch/roll self-righting when actually airborne
        // (watercraft with overhead balloons rely on hull buoyancy + ballast righting moment, not magic stabilization)
        if voxels.iter().any(|v| (v.flags & FLAG_BALLOON) != 0) {
            let total_checked = (submerged_solid_count + airborne_solid_count).max(1) as f32;
            let airborne_ratio = (airborne_solid_count as f32) / total_checked;
            let ang_speed = ang_vel.length().min(5.0);
            net_torque -= ang_vel * (1.8 + 1.1 * ang_speed);
            if submerged_solid_count == 0 || airborne_ratio > 0.85 {
                net_torque += up_axis.cross(Vec3::Y) * 3.5;
            }
        }

        // 2. Optional control forces (zeroed unless explicitly applied)
        if control.throttle.abs() > 1e-3 || control.vertical_lift.abs() > 1e-3 {
            let forward = body_rot * Vec3::new(0.0, 0.0, 1.0);
            net_force += forward * (control.throttle * 40.0)
                + Vec3::new(0.0, control.vertical_lift * 40.0, 0.0);
        }
        if control.rudder.abs() > 1e-3 {
            let up = body_rot * Vec3::Y;
            net_torque += up * (-control.rudder * 25.0);
        }

        // 2b. Independent per-block Horizontal Anchor / Mooring constraints:
        // Each deployed Anchor Block tracks its own drop point and depth-scaled chain scope,
        // applying horizontal restoring force & yaw torque at its attachment point while leaving
        // Y, pitch, and roll free to bob and ride waves.
        let has_deployed_anchor = voxels.iter().any(|v| {
            (v.flags & (FLAG_SHIP_ANCHOR | FLAG_ANCHOR_DEPLOYED))
                == (FLAG_SHIP_ANCHOR | FLAG_ANCHOR_DEPLOYED)
        });
        if !has_deployed_anchor {
            self.anchors.clear();
        }
        if has_deployed_anchor {
            let deployed_coords: Vec<[i16; 3]> = voxels
                .iter()
                .filter(|v| {
                    (v.flags & (FLAG_SHIP_ANCHOR | FLAG_ANCHOR_DEPLOYED))
                        == (FLAG_SHIP_ANCHOR | FLAG_ANCHOR_DEPLOYED)
                })
                .map(|v| [v.local_x, v.local_y, v.local_z])
                .collect();

            self.anchors.retain(|a| deployed_coords.contains(&a.local_pos));
            let mass_est: f32 = voxels.iter().map(|v| v.density).sum::<f32>().max(1.0);
            let anchor_count = deployed_coords.len() as f32;
            let per_anchor_mass = mass_est / anchor_count.sqrt();

            // Continuous multi-point mooring tension: opposing anchors around CoM (e.g. bow+stern
            // or corner-moored platforms) tension against each other and tighten slack, whereas
            // single or clustered anchors keep chain scope slack to weathervane.
            let mut sum_dir = glam::Vec2::ZERO;
            let mut max_span = 0.0f32;
            for &coord in &deployed_coords {
                let rel_xz = glam::Vec2::new(coord[0] as f32 - com_local.x, coord[2] as f32 - com_local.z);
                let len = rel_xz.length();
                max_span = max_span.max(len);
                if len > 0.25 {
                    sum_dir += rel_xz / len;
                }
            }
            let opposition = if deployed_coords.len() >= 2 && max_span >= 1.5 {
                (1.0 - (sum_dir.length() / anchor_count)).clamp(0.0, 1.0)
            } else {
                0.0
            };
            let slack_frac = 0.55 - 0.47 * opposition;

            for &coord in &deployed_coords {
                let rel = Vec3::new(coord[0] as f32, coord[1] as f32, coord[2] as f32) - com_local;
                let r_world = body_rot * rel;
                let p_world = body_pos + r_world;

                let anchor_idx = if let Some(idx) = self.anchors.iter().position(|a| a.local_pos == coord) {
                    idx
                } else {
                    let bed_y = regional.sample_bed_y(p_world.x, p_world.z, ambient_sea_level - 8.0);
                    let surface_y = bed_y.max(ambient_sea_level);
                    if p_world.y - surface_y > 22.0 {
                        continue;
                    }
                    let depth = (ambient_sea_level - bed_y).max(0.0);
                    let scope = if p_world.y > ambient_sea_level + 3.5 && depth < 0.5 {
                        5.0
                    } else {
                        (3.5 + depth * 0.65).clamp(4.0, 22.0)
                    };
                    self.anchors.push(AnchorPoint {
                        local_pos: coord,
                        world_anchor_xz: glam::Vec2::new(p_world.x, p_world.z),
                        scope,
                    });
                    self.anchors.len() - 1
                };

                let anchor = &self.anchors[anchor_idx];
                let v_point = lin_vel + ang_vel.cross(r_world);
                let vel_xz = glam::Vec2::new(v_point.x, v_point.z);
                let mut fx = -vel_xz.x * per_anchor_mass * 0.65;
                let mut fz = -vel_xz.y * per_anchor_mass * 0.65;

                let delta_xz = glam::Vec2::new(p_world.x, p_world.z) - anchor.world_anchor_xz;
                let dist = delta_xz.length();
                let slack_r = anchor.scope * slack_frac;
                if dist > slack_r && dist > 1e-4 {
                    let dir = delta_xz / dist;
                    let stretch = ((dist - slack_r) / (anchor.scope - slack_r).max(1.0)).clamp(0.0, 1.25);
                    let spring_mag = stretch * per_anchor_mass * 7.5;
                    let v_rad = vel_xz.dot(dir);
                    let damp_mag = if v_rad > 0.0 {
                        v_rad * per_anchor_mass * 5.0 * stretch.min(1.0)
                    } else {
                        v_rad * per_anchor_mass * 1.5 * stretch.min(1.0)
                    };
                    let restore = -dir * (spring_mag + damp_mag);
                    fx += restore.x;
                    fz += restore.y;
                }

                net_force.x += fx;
                net_force.z += fz;
                // Yaw-only torque around world Y (r_x * f_z - r_z * f_x)
                net_torque.y += r_world.z * fx - r_world.x * fz;

                // Tension-leg vertical component for opposing multi-point anchors:
                // pulls taut corners gently deeper into buoyancy to damp storm roll/pitch
                if opposition > 0.05 && dist > slack_r {
                    let stretch = ((dist - slack_r) / (anchor.scope - slack_r).max(1.0)).clamp(0.0, 1.25);
                    let fy_tether = -stretch * per_anchor_mass * 2.8 * opposition;
                    net_force.y += fy_tether;
                    net_torque += r_world.cross(Vec3::new(0.0, fy_tether, 0.0));
                }
            }
            // Gentle mooring roll/pitch damping prevents resonant storm-wave + anchor-tug flipping
            net_torque -= ang_vel * (mass_est * 0.30);
        }

        // 3. 2D Shallow-Water step with Dirichlet outer 2-cell ring + 3-cell sponge damping
        let wave_c2 = 6.0f32;
        let damping = 0.994f32;
        let horiz_speed_sq = lin_vel.x * lin_vel.x + lin_vel.z * lin_vel.z;
        let vessel_static = horiz_speed_sq < 1.3225 && (-lin_vel.y) < 2.8;
        let sx_u = self.size_x as u32;
        let sz_u = self.size_z as u32;
        let local_ref_h = regional.sample_wet_height(body_pos.x, body_pos.z, ambient_sea_level);
        let grid_len = self.shape.usize();
        let mut reg_wet_h = vec![f32::NAN; grid_len];
        for x in 0..sx_u {
            for z in 0..sz_u {
                let idx = self.shape.linearize([x, z]) as usize;
                let wx = (self.origin_x + x as i32) as f32 + 0.5;
                let wz = (self.origin_z + z as i32) as f32 + 0.5;
                reg_wet_h[idx] = regional.sample_wet_height(wx, wz, f32::NAN);
            }
        }

        for x in 1..(sx_u - 1) {
            for z in 1..(sz_u - 1) {
                let idx = self.shape.linearize([x, z]) as usize;
                let idx_px = self.shape.linearize([x + 1, z]) as usize;
                let idx_pz = self.shape.linearize([x, z + 1]) as usize;

                let dh_dx = self.h[idx_px] - self.h[idx];
                let dh_dz = self.h[idx_pz] - self.h[idx];
                let dry_c = !reg_wet_h[idx].is_finite();

                self.qx[idx] = if self.hull_mask[idx] || self.hull_mask[idx_px] || dry_c || !reg_wet_h[idx_px].is_finite() {
                    0.0
                } else {
                    (self.qx[idx] - sub_dt * wave_c2 * dh_dx) * damping
                };
                self.qz[idx] = if self.hull_mask[idx] || self.hull_mask[idx_pz] || dry_c || !reg_wet_h[idx_pz].is_finite() {
                    0.0
                } else {
                    (self.qz[idx] - sub_dt * wave_c2 * dh_dz) * damping
                };
            }
        }

        for x in 1..(sx_u - 1) {
            for z in 1..(sz_u - 1) {
                let idx = self.shape.linearize([x, z]) as usize;
                let idx_mx = self.shape.linearize([x - 1, z]) as usize;
                let idx_mz = self.shape.linearize([x, z - 1]) as usize;

                let edge_dist = x.min(sx_u - 1 - x).min(z).min(sz_u - 1 - z);
                let sampled_wet = reg_wet_h[idx];
                let is_dry = !sampled_wet.is_finite();
                let reg_h = if is_dry { local_ref_h } else { sampled_wet };

                if edge_dist <= 1 || self.hull_mask[idx] || is_dry {
                    self.h[idx] = reg_h;
                    self.qx[idx] = 0.0;
                    self.qz[idx] = 0.0;
                } else {
                    let div_q = (self.qx[idx] - self.qx[idx_mx]) + (self.qz[idx] - self.qz[idx_mz]);
                    let mut h_new = self.h[idx] - sub_dt * div_q + sub_dt * self.source[idx];

                    // Couple interior of LocalFluid to the regional wave field so waves
                    // pass directly under the hull and lift/drop/pitch the boat.
                    let coupling = if edge_dist <= 4 {
                        0.15 * (5 - edge_dist) as f32 * sub_dt * 10.0
                    } else if vessel_static {
                        (6.0 * sub_dt).min(0.45)
                    } else {
                        (0.55 * sub_dt).min(0.05)
                    };
                    h_new += (reg_h - h_new) * coupling;

                    self.h[idx] = h_new.clamp(reg_h - 4.0, reg_h + 4.0);
                }
            }
        }

        (net_force, net_torque)
    }
}

/// Keep full horizontal lever arm for clean differential yaw steering while attenuating
/// vertical offset so low-mounted nacelles don't pitch-flip the hull.
fn prop_lever_arm(r_world: Vec3) -> Vec3 {
    Vec3::new(r_world.x, r_world.y * 0.08, r_world.z)
}

/// Map redstone signal strength (1..15) linearly to thrust fraction; unencoded (0) defaults to 1.0.
fn prop_power_scale(flags: u32) -> f32 {
    let pwr = decode_lift_level(flags);
    if pwr > 0.0 {
        pwr / 15.0
    } else {
        1.0
    }
}

/// Anisotropic airborne drag with linear + capped quadratic terms along forward, lateral, and vertical axes.
fn airborne_drag(
    apparent_air: Vec3,
    fwd_axis: Vec3,
    up_axis: Vec3,
    k_fwd: f32,
    k_lat: f32,
    k_vert: f32,
) -> Vec3 {
    let vf = apparent_air.dot(fwd_axis);
    let vu = apparent_air.dot(up_axis);
    let v_lat = apparent_air - fwd_axis * vf - up_axis * vu;
    let lat_speed = v_lat.length().min(20.0);

    let f_fwd = -fwd_axis * (k_fwd * vf * (0.35 + 0.65 * vf.abs().min(20.0)));
    let f_lat = -v_lat * (k_lat * (0.35 + 0.65 * lat_speed));
    let f_vert = -up_axis * (k_vert * vu * (0.45 + 0.55 * vu.abs().min(20.0)));
    f_fwd + f_lat + f_vert
}

/// Computes quadratic wind pressure on exposed exterior voxel faces projected onto the apparent wind.
fn projected_wind_force(apparent_wind: Vec3, inv_rot: Quat, face_mask: u8, coeff: f32) -> Vec3 {
    let app_speed = apparent_wind.length().min(30.0);
    if app_speed <= 0.15 {
        return Vec3::ZERO;
    }
    let app_dir = apparent_wind / app_speed;
    let wind_local = inv_rot * app_dir;
    let mut proj_area = 0.0f32;
    if (face_mask & (1 << 0)) != 0 { proj_area += (-wind_local.x).max(0.0); }
    if (face_mask & (1 << 1)) != 0 { proj_area += wind_local.x.max(0.0); }
    if (face_mask & (1 << 2)) != 0 { proj_area += (-wind_local.y).max(0.0); }
    if (face_mask & (1 << 3)) != 0 { proj_area += wind_local.y.max(0.0); }
    if (face_mask & (1 << 4)) != 0 { proj_area += (-wind_local.z).max(0.0); }
    if (face_mask & (1 << 5)) != 0 { proj_area += wind_local.z.max(0.0); }
    if proj_area <= 1e-4 {
        return Vec3::ZERO;
    }
    app_dir * (coeff * proj_area * app_speed * app_speed)
}
