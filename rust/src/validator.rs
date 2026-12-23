use std::collections::HashMap;

use glam::Vec3;
use rapier3d::prelude::*;

use crate::VoxelInput;

#[derive(Debug, Clone, Copy)]
pub struct ColliderBox {
    pub min: [i16; 3],
    pub max: [i16; 3],
    pub tier: u8,
    pub is_helm: bool,
    pub is_bumper: bool,
}

pub const MAX_VOXELS: usize = 4096;
pub const MAX_RADIUS: i32 = 24;

pub const FLAG_SOLID: u32 = 1 << 0;
pub const FLAG_HELM: u32 = 1 << 1;
pub const FLAG_ANCHOR: u32 = 1 << 2;
pub const FLAG_SAIL: u32 = 1 << 3;
pub const FLAG_BALLAST: u32 = 1 << 4;
pub const FLAG_POWER_ACTIVE: u32 = 1 << 5;
pub const FLAG_PROP: u32 = 1 << 6;
pub const FLAG_RUDDER: u32 = 1 << 7;
pub const FLAG_EXHAUST_OPPOSITE: u32 = 1 << 13;
pub const FLAG_AIR_PROP: u32 = 1 << 14;
pub const FLAG_BALLOON: u32 = 1 << 15;
pub const FLAG_TRIM_BALLAST: u32 = 1 << 20;
pub const FLAG_ANCHOR_DEPLOYED: u32 = 1 << 25;
pub const FLAG_SHIP_ANCHOR: u32 = 1 << 26;
/// Doorways and trapdoors always carry FLAG_PORTAL whether open or closed (bits 27..29 are WIRE_ATTACH_SHIFT).
pub const FLAG_PORTAL: u32 = 1 << 31;
/// Non-sealant fixtures (only interpreted when FLAG_TRIM_BALLAST is unset).
pub const FLAG_NON_SEALANT: u32 = 1 << 24;

// Material toughness tiers (2 bits at 21..22 when FLAG_TRIM_BALLAST is unset; 0 = Timber default)
pub const TIER_TIMBER: u8 = 0;
pub const TIER_SOFT: u8 = 1;
pub const TIER_MASONRY: u8 = 2;
pub const TIER_ARMOR: u8 = 3;
pub const FLAG_BUMPER: u32 = 1 << 23;

#[inline]
pub fn decode_material(flags: u32) -> (u8, bool, bool) {
    let is_helm = (flags & FLAG_HELM) != 0;
    if is_helm || (flags & FLAG_BALLAST) != 0 {
        return (TIER_ARMOR, is_helm, false);
    }
    if (flags & FLAG_TRIM_BALLAST) != 0 {
        return (TIER_MASONRY, false, false);
    }
    let tier = ((flags >> 21) & 0x3) as u8;
    let is_bumper = (flags & FLAG_BUMPER) != 0;
    (tier, false, is_bumper)
}

#[inline]
pub fn tier_hardness_rank(tier: u8) -> u8 {
    match tier {
        TIER_SOFT => 0,
        TIER_TIMBER => 1,
        TIER_MASONRY => 2,
        TIER_ARMOR => 3,
        _ => 1,
    }
}

pub fn decode_lift_level(flags: u32) -> f32 {
    ((flags >> 16) & 0xF) as f32
}

pub fn decode_trim_level(flags: u32) -> i32 {
    ((flags >> 21) & 0xF) as i32
}

pub fn decode_rudder_angle(flags: u32) -> f32 {
    match (flags >> 8) & 0x3 {
        1 => -1.0,
        2 => 1.0,
        _ => 0.0,
    }
}

pub fn decode_facing_dir(flags: u32) -> Vec3 {
    match (flags >> 10) & 0x7 {
        1 => Vec3::NEG_X,
        2 => Vec3::NEG_Z,
        3 => Vec3::X,
        4 => Vec3::Y,
        5 => Vec3::NEG_Y,
        _ => Vec3::Z,
    }
}

pub struct ValidatedAssembly {
    pub com_local: Vec3,
    pub total_mass: f32,
    pub inertia_diag: Vec3,
    pub collider: Collider,
    pub min_bounds: [i32; 3],
    pub max_bounds: [i32; 3],
    /// Logical solid voxels: `(lx, ly, lz, tier, is_helm, is_bumper)`.
    pub solid_voxels: Vec<(i16, i16, i16, u8, bool, bool)>,
    /// Fast `(lx, ly, lz) -> index into solid_voxels` lookup.
    pub solid_voxel_index: HashMap<(i16, i16, i16), usize>,
    /// Parallel to `ColliderBuilder::compound` subshape indices.
    pub collider_boxes: Vec<ColliderBox>,
}

pub fn validate_and_build(
    origin: [i32; 3],
    voxels: &[VoxelInput],
) -> Result<ValidatedAssembly, (i32, [i32; 3])> {
    if voxels.is_empty() || voxels.len() > MAX_VOXELS {
        return Err((1, origin));
    }

    let mut min_bounds = [i32::MAX; 3];
    let mut max_bounds = [i32::MIN; 3];
    let mut total_mass = 0.0f32;
    let mut weighted_pos = Vec3::ZERO;
    let mut solid_count = 0usize;

    for v in voxels {
        let lx = v.local_x as i32;
        let ly = v.local_y as i32;
        let lz = v.local_z as i32;

        if lx.abs() > MAX_RADIUS || ly.abs() > MAX_RADIUS || lz.abs() > MAX_RADIUS {
            return Err((1, [origin[0] + lx, origin[1] + ly, origin[2] + lz]));
        }
        if (v.flags & FLAG_ANCHOR) != 0 {
            return Err((2, [origin[0] + lx, origin[1] + ly, origin[2] + lz]));
        }

        min_bounds[0] = min_bounds[0].min(lx);
        min_bounds[1] = min_bounds[1].min(ly);
        min_bounds[2] = min_bounds[2].min(lz);
        max_bounds[0] = max_bounds[0].max(lx);
        max_bounds[1] = max_bounds[1].max(ly);
        max_bounds[2] = max_bounds[2].max(lz);

        if (v.flags & FLAG_SOLID) != 0 {
            let m = v.density.max(0.01);
            total_mass += m;
            weighted_pos += Vec3::new(lx as f32, ly as f32, lz as f32) * m;
            solid_count += 1;
        }
    }

    if solid_count == 0 || total_mass <= 0.0 {
        return Err((1, origin));
    }

    let com_local = weighted_pos / total_mass;

    // Accumulate mass/CoM/inertia from individual voxels (unchanged physics properties),
    // then 3D greedy-mesh contiguous same-material voxels into merged cuboid subshapes for Rapier.
    let mut solid_voxels: Vec<(i16, i16, i16, u8, bool, bool)> = Vec::with_capacity(solid_count);
    let mut solid_voxel_index: HashMap<(i16, i16, i16), usize> = HashMap::with_capacity(solid_count);
    let mut inertia_diag = Vec3::ZERO;
    let unit_cube_inertia = 1.0f32 / 6.0;

    let sx = (max_bounds[0] - min_bounds[0] + 1) as usize;
    let sy = (max_bounds[1] - min_bounds[1] + 1) as usize;
    let sz = (max_bounds[2] - min_bounds[2] + 1) as usize;
    let grid_len = sx * sy * sz;
    let mut occ: Vec<Option<(u8, bool, bool)>> = vec![None; grid_len];
    let gidx = |x: usize, y: usize, z: usize| -> usize { (y * sz + z) * sx + x };

    for v in voxels {
        if (v.flags & FLAG_SOLID) == 0 {
            continue;
        }
        let p = Vec3::new(v.local_x as f32, v.local_y as f32, v.local_z as f32) - com_local;
        let m = v.density.max(0.01);

        let (tier, is_helm, is_bumper) = decode_material(v.flags);
        let vi = solid_voxels.len();
        solid_voxels.push((v.local_x, v.local_y, v.local_z, tier, is_helm, is_bumper));
        solid_voxel_index.insert((v.local_x, v.local_y, v.local_z), vi);

        let gx = (v.local_x as i32 - min_bounds[0]) as usize;
        let gy = (v.local_y as i32 - min_bounds[1]) as usize;
        let gz = (v.local_z as i32 - min_bounds[2]) as usize;
        occ[gidx(gx, gy, gz)] = Some((tier, is_helm, is_bumper));

        inertia_diag.x += m * (unit_cube_inertia + p.y * p.y + p.z * p.z);
        inertia_diag.y += m * (unit_cube_inertia + p.x * p.x + p.z * p.z);
        inertia_diag.z += m * (unit_cube_inertia + p.x * p.x + p.y * p.y);
    }

    let mut visited = vec![false; grid_len];
    let mut shapes: Vec<(Isometry<Real>, SharedShape)> = Vec::new();
    let mut collider_boxes: Vec<ColliderBox> = Vec::new();

    for y in 0..sy {
        for z in 0..sz {
            for x in 0..sx {
                let start = gidx(x, y, z);
                if visited[start] {
                    continue;
                }
                let Some(mat) = occ[start] else {
                    continue;
                };
                // Grow maximal +X run
                let mut x_end = x + 1;
                while x_end < sx {
                    let i = gidx(x_end, y, z);
                    if !visited[i] && occ[i] == Some(mat) {
                        x_end += 1;
                    } else {
                        break;
                    }
                }
                // Grow maximal +Z width
                let mut z_end = z + 1;
                'z_grow: while z_end < sz {
                    for xi in x..x_end {
                        let i = gidx(xi, y, z_end);
                        if visited[i] || occ[i] != Some(mat) {
                            break 'z_grow;
                        }
                    }
                    z_end += 1;
                }
                // Grow maximal +Y height
                let mut y_end = y + 1;
                'y_grow: while y_end < sy {
                    for zi in z..z_end {
                        for xi in x..x_end {
                            let i = gidx(xi, y_end, zi);
                            if visited[i] || occ[i] != Some(mat) {
                                break 'y_grow;
                            }
                        }
                    }
                    y_end += 1;
                }

                for yi in y..y_end {
                    for zi in z..z_end {
                        for xi in x..x_end {
                            visited[gidx(xi, yi, zi)] = true;
                        }
                    }
                }

                let min_x = (min_bounds[0] + x as i32) as i16;
                let min_y = (min_bounds[1] + y as i32) as i16;
                let min_z = (min_bounds[2] + z as i32) as i16;
                let max_x = (min_bounds[0] + x_end as i32 - 1) as i16;
                let max_y = (min_bounds[1] + y_end as i32 - 1) as i16;
                let max_z = (min_bounds[2] + z_end as i32 - 1) as i16;

                let hx = (x_end - x) as f32 * 0.5;
                let hy = (y_end - y) as f32 * 0.5;
                let hz = (z_end - z) as f32 * 0.5;
                let center = Vec3::new(
                    (min_x as f32 + max_x as f32) * 0.5,
                    (min_y as f32 + max_y as f32) * 0.5,
                    (min_z as f32 + max_z as f32) * 0.5,
                ) - com_local;

                shapes.push((
                    Isometry::translation(center.x, center.y, center.z),
                    SharedShape::cuboid(hx, hy, hz),
                ));
                collider_boxes.push(ColliderBox {
                    min: [min_x, min_y, min_z],
                    max: [max_x, max_y, max_z],
                    tier: mat.0,
                    is_helm: mat.1,
                    is_bumper: mat.2,
                });
            }
        }
    }

    // Set collider density to 0.0 so the RigidBody's explicit AdditionalMassProperties controls mass/inertia.
    // Give vessel hulls realistic wood/iron restitution and low-scrape hull friction.
    let collider = ColliderBuilder::compound(shapes)
        .density(0.0)
        .friction(0.22)
        .friction_combine_rule(CoefficientCombineRule::Average)
        .restitution(0.32)
        .restitution_combine_rule(CoefficientCombineRule::Average)
        .build();

    Ok(ValidatedAssembly {
        com_local,
        total_mass,
        inertia_diag: inertia_diag.max(Vec3::splat(0.1)),
        collider,
        min_bounds,
        max_bounds,
        solid_voxels,
        solid_voxel_index,
        collider_boxes,
    })
}
