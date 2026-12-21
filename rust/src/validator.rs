use glam::Vec3;
use rapier3d::prelude::*;

use crate::VoxelInput;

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
    /// Parallel to `ColliderBuilder::compound` subshape indices: `(lx, ly, lz, tier, is_helm, is_bumper)`.
    pub solid_voxels: Vec<(i16, i16, i16, u8, bool, bool)>,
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

    // Build compound collider centered at CoM and accumulate diagonal inertia tensor
    // I = sum(m_i * (1/6 + ||r_i||^2 - r_i_axis^2)) for 1x1x1 unit cubes.
    let mut shapes: Vec<(Isometry<Real>, SharedShape)> = Vec::with_capacity(solid_count);
    let mut solid_voxels: Vec<(i16, i16, i16, u8, bool, bool)> = Vec::with_capacity(solid_count);
    let mut inertia_diag = Vec3::ZERO;
    let unit_cube_inertia = 1.0f32 / 6.0;

    for v in voxels {
        if (v.flags & FLAG_SOLID) == 0 {
            continue;
        }
        let p = Vec3::new(v.local_x as f32, v.local_y as f32, v.local_z as f32) - com_local;
        let m = v.density.max(0.01);

        shapes.push((
            Isometry::translation(p.x, p.y, p.z),
            SharedShape::cuboid(0.5, 0.5, 0.5),
        ));
        let (tier, is_helm, is_bumper) = decode_material(v.flags);
        solid_voxels.push((v.local_x, v.local_y, v.local_z, tier, is_helm, is_bumper));

        inertia_diag.x += m * (unit_cube_inertia + p.y * p.y + p.z * p.z);
        inertia_diag.y += m * (unit_cube_inertia + p.x * p.x + p.z * p.z);
        inertia_diag.z += m * (unit_cube_inertia + p.x * p.x + p.y * p.y);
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
    })
}
