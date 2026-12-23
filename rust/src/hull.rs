use std::collections::{HashMap, VecDeque};

use glam::{Vec2, Vec3};
use ndshape::{RuntimeShape, Shape};

use crate::validator::{FLAG_NON_SEALANT, FLAG_PORTAL, FLAG_SOLID, FLAG_TRIM_BALLAST};
use crate::VoxelInput;

#[derive(Clone, Debug)]
pub struct Compartment {
    pub cells: Vec<[i32; 3]>,
    pub breach_cells: Vec<[i32; 3]>,
    pub min_x: i32,
    pub max_x: i32,
    pub min_y: i32,
    pub max_y: i32,
    pub min_z: i32,
    pub max_z: i32,
    pub centroid_local: Vec3,
    pub capacity: f32,
    pub span_x: f32,
    pub span_z: f32,
    pub has_bottom_opening: bool,
}

#[derive(Clone, Debug)]
pub struct Portal {
    pub comp_a: usize,
    /// `usize::MAX` for exterior sea.
    pub comp_b: usize,
    pub local_pos: Vec3,
    pub normal: Vec3,
    pub sill_y: f32,
    pub top_y: f32,
    pub width: f32,
    pub is_open: bool,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct RemapReport {
    pub lost_to_exterior_flood: f32,
    pub lost_to_exterior_ballast: f32,
    pub overflow_to_exterior_flood: f32,
    pub overflow_to_exterior_ballast: f32,
}

pub struct HullGrid {
    pub origin: [i32; 3],
    pub shape: RuntimeShape<u32, 3>,
    pub is_solid: Vec<bool>,
    pub is_portal: Vec<bool>,
    pub is_exterior: Vec<bool>,
    pub compartments: Vec<Compartment>,
    pub portals: Vec<Portal>,
    /// Precomputed 6-face bluntness multipliers (0.62 = tapered wedge, 1.0 = chine, 2.1 = flat wall)
    /// indexed by the same 3D grid as `is_solid`.
    pub face_bluntness: Vec<[f32; 6]>,
    /// Hull length-to-beam tracking multipliers for X-lateral and Z-lateral motion.
    pub lateral_track_x: f32,
    pub lateral_track_z: f32,
}

impl HullGrid {
    pub fn classify(min_bounds: [i32; 3], max_bounds: [i32; 3], voxels: &[VoxelInput]) -> Self {
        let origin = [min_bounds[0] - 1, min_bounds[1] - 1, min_bounds[2] - 1];
        let sx = (max_bounds[0] - min_bounds[0] + 3).max(3) as u32;
        let sy = (max_bounds[1] - min_bounds[1] + 3).max(3) as u32;
        let sz = (max_bounds[2] - min_bounds[2] + 3).max(3) as u32;

        let shape = RuntimeShape::<u32, 3>::new([sx, sy, sz]);
        let len = shape.usize();
        let mut is_solid = vec![false; len];
        let mut is_portal = vec![false; len];
        let mut portal_open = vec![false; len];
        let mut is_exterior = vec![false; len];

        for v in voxels {
            let is_non_sealant =
                (v.flags & FLAG_TRIM_BALLAST) == 0 && (v.flags & FLAG_NON_SEALANT) != 0;
            let gx = (v.local_x as i32 - origin[0]) as u32;
            let gy = (v.local_y as i32 - origin[1]) as u32;
            let gz = (v.local_z as i32 - origin[2]) as u32;
            let idx = shape.linearize([gx, gy, gz]) as usize;
            if (v.flags & FLAG_PORTAL) != 0 {
                // Topology invariant: portals always separate compartments whether open or closed.
                is_portal[idx] = true;
                portal_open[idx] = (v.flags & FLAG_SOLID) == 0;
                continue;
            }
            if (v.flags & FLAG_SOLID) == 0 || is_non_sealant {
                continue;
            }
            is_solid[idx] = true;
        }
        let is_barrier = |idx: usize| -> bool { is_solid[idx] || is_portal[idx] };

        // 3D BFS from [0, 0, 0] to mark true exterior cells.
        let mut queue = VecDeque::new();
        let start_idx = shape.linearize([0, 0, 0]) as usize;
        is_exterior[start_idx] = true;
        queue.push_back([0u32, 0u32, 0u32]);

        while let Some([x, y, z]) = queue.pop_front() {
            let neighbors = [
                (x.checked_sub(1), Some(y), Some(z)),
                (
                    if x + 1 < sx { Some(x + 1) } else { None },
                    Some(y),
                    Some(z),
                ),
                (Some(x), y.checked_sub(1), Some(z)),
                (
                    Some(x),
                    if y + 1 < sy { Some(y + 1) } else { None },
                    Some(z),
                ),
                (Some(x), Some(y), z.checked_sub(1)),
                (
                    Some(x),
                    Some(y),
                    if z + 1 < sz { Some(z + 1) } else { None },
                ),
            ];

            for (nx, ny, nz) in neighbors {
                if let (Some(nx), Some(ny), Some(nz)) = (nx, ny, nz) {
                    let nidx = shape.linearize([nx, ny, nz]) as usize;
                    if !is_barrier(nidx) && !is_exterior[nidx] {
                        is_exterior[nidx] = true;
                        queue.push_back([nx, ny, nz]);
                    }
                }
            }
        }

        // Diving-bell BFS from top exterior [0, sy - 1, 0] moving only DOWN (-Y) and HORIZONTALLY (+-X, +-Z):
        // any non-solid cell not reached has no upward or sideways escape path, so it traps air
        // even with an open bottom (diving bell / moon-pool cabin).
        let mut is_bell_exterior = vec![false; len];
        let bell_start_idx = shape.linearize([0, sy - 1, 0]) as usize;
        is_bell_exterior[bell_start_idx] = true;
        queue.push_back([0u32, sy - 1, 0u32]);

        while let Some([x, y, z]) = queue.pop_front() {
            let neighbors = [
                (x.checked_sub(1), Some(y), Some(z)),
                (if x + 1 < sx { Some(x + 1) } else { None }, Some(y), Some(z)),
                (Some(x), y.checked_sub(1), Some(z)),
                (Some(x), Some(y), z.checked_sub(1)),
                (Some(x), Some(y), if z + 1 < sz { Some(z + 1) } else { None }),
            ];
            for (nx, ny, nz) in neighbors {
                if let (Some(nx), Some(ny), Some(nz)) = (nx, ny, nz) {
                    let nidx = shape.linearize([nx, ny, nz]) as usize;
                    if !is_barrier(nidx) && !is_bell_exterior[nidx] {
                        is_bell_exterior[nidx] = true;
                        queue.push_back([nx, ny, nz]);
                    }
                }
            }
        }

        // 2D horizontal XZ flood-fill per Y-slice to detect open-top hull pockets.
        let mut is_pocket = vec![false; len];
        for gy in 1..(sy - 1) {
            let mut ext_xz = vec![false; (sx * sz) as usize];
            let mut q2 = VecDeque::new();
            ext_xz[0] = true;
            q2.push_back([0u32, 0u32]);

            while let Some([x, z]) = q2.pop_front() {
                let nbs = [
                    (x.checked_sub(1), Some(z)),
                    (if x + 1 < sx { Some(x + 1) } else { None }, Some(z)),
                    (Some(x), z.checked_sub(1)),
                    (Some(x), if z + 1 < sz { Some(z + 1) } else { None }),
                ];
                for (nx, nz) in nbs {
                    if let (Some(nx), Some(nz)) = (nx, nz) {
                        let k = (nx * sz + nz) as usize;
                        let idx3 = shape.linearize([nx, gy, nz]) as usize;
                        if !ext_xz[k] && !is_barrier(idx3) {
                            ext_xz[k] = true;
                            q2.push_back([nx, nz]);
                        }
                    }
                }
            }

            for gx in 1..(sx - 1) {
                for gz in 1..(sz - 1) {
                    let idx3 = shape.linearize([gx, gy, gz]) as usize;
                    if is_barrier(idx3) {
                        continue;
                    }
                    let enclosed_3d = !is_exterior[idx3];
                    let enclosed_bell = !is_bell_exterior[idx3];
                    let enclosed_xz = !ext_xz[(gx * sz + gz) as usize];
                    let has_floor =
                        (1..gy).any(|yy| is_barrier(shape.linearize([gx, yy, gz]) as usize));

                    if enclosed_3d || enclosed_bell || (enclosed_xz && has_floor) {
                        is_pocket[idx3] = true;
                    }
                }
            }
        }

        // Propagate pocket membership downward inside columns that are enclosed above
        // AND upward inside columns capped by a solid ceiling, so breaking an upper wall plank
        // keeps the full cabin compartment capacity intact instead of shrinking and snapping on patch.
        for gx in 1..(sx - 1) {
            for gz in 1..(sz - 1) {
                let mut enclosed_above = false;
                for gy in (1..(sy - 1)).rev() {
                    let idx3 = shape.linearize([gx, gy, gz]) as usize;
                    if is_barrier(idx3) {
                        enclosed_above = false;
                    } else if is_pocket[idx3] {
                        enclosed_above = true;
                    } else if enclosed_above {
                        let has_floor = (1..gy)
                            .any(|yy| is_barrier(shape.linearize([gx, yy, gz]) as usize));
                        if has_floor {
                            is_pocket[idx3] = true;
                        }
                    }
                }
                let ceiling_gy = (1..(sy - 1))
                    .rev()
                    .find(|&gy| is_barrier(shape.linearize([gx, gy, gz]) as usize));
                if let Some(ceil_y) = ceiling_gy {
                    let mut pocket_below = false;
                    for gy in 1..ceil_y {
                        let idx3 = shape.linearize([gx, gy, gz]) as usize;
                        if is_barrier(idx3) {
                            // Keep pocket_below active across interior furniture (furnace/bed/chest/shelf)
                            // so the air directly above raised cabin blocks stays inside the room pocket
                            // instead of becoming a fake exterior breach_cell.
                            continue;
                        } else if is_pocket[idx3] {
                            pocket_below = true;
                        } else if pocket_below {
                            is_pocket[idx3] = true;
                        }
                    }
                }
            }
        }

        // Partition pocket cells into 3D 6-connected compartments so multi-deck or
        // bulkheaded hulls flood independently.
        let mut visited_pocket = vec![false; len];
        let mut compartments = Vec::new();
        const DIRS: [[i32; 3]; 6] = [
            [-1, 0, 0],
            [1, 0, 0],
            [0, -1, 0],
            [0, 1, 0],
            [0, 0, -1],
            [0, 0, 1],
        ];

        for gx in 1..(sx - 1) {
            for gy in 1..(sy - 1) {
                for gz in 1..(sz - 1) {
                    let start = shape.linearize([gx, gy, gz]) as usize;
                    if !is_pocket[start] || visited_pocket[start] {
                        continue;
                    }

                    visited_pocket[start] = true;
                    let mut q = VecDeque::new();
                    q.push_back([gx, gy, gz]);

                    let mut cells = Vec::new();
                    let mut breach_map: HashMap<usize, [i32; 3]> = HashMap::new();
                    let mut min_x = i32::MAX;
                    let mut max_x = i32::MIN;
                    let mut min_y = i32::MAX;
                    let mut max_y = i32::MIN;
                    let mut min_z = i32::MAX;
                    let mut max_z = i32::MIN;
                    let mut sum_pos = Vec3::ZERO;

                    let mut has_bottom_opening = false;
                    while let Some([cx, cy, cz]) = q.pop_front() {
                        let lx = origin[0] + cx as i32;
                        let ly = origin[1] + cy as i32;
                        let lz = origin[2] + cz as i32;
                        cells.push([lx, ly, lz]);
                        min_x = min_x.min(lx);
                        max_x = max_x.max(lx);
                        min_y = min_y.min(ly);
                        max_y = max_y.max(ly);
                        min_z = min_z.min(lz);
                        max_z = max_z.max(lz);
                        sum_pos += Vec3::new(lx as f32, ly as f32, lz as f32);

                        for d in DIRS {
                            let nx_i = cx as i32 + d[0];
                            let ny_i = cy as i32 + d[1];
                            let nz_i = cz as i32 + d[2];
                            if nx_i < 0
                                || ny_i < 0
                                || nz_i < 0
                                || nx_i >= sx as i32
                                || ny_i >= sy as i32
                                || nz_i >= sz as i32
                            {
                                continue;
                            }
                            let nx = nx_i as u32;
                            let ny = ny_i as u32;
                            let nz = nz_i as u32;
                            let nidx = shape.linearize([nx, ny, nz]) as usize;

                            if is_pocket[nidx] {
                                if !visited_pocket[nidx] {
                                    visited_pocket[nidx] = true;
                                    q.push_back([nx, ny, nz]);
                                }
                            } else if !is_solid[nidx] && !is_portal[nidx] && is_exterior[nidx] {
                                if d == [0, -1, 0] {
                                    // Bottom-only opening traps air while upright (diving bell); only vents on capsize
                                    has_bottom_opening = true;
                                } else {
                                    breach_map
                                        .entry(nidx)
                                        .or_insert([lx + d[0], ly + d[1], lz + d[2]]);
                                }
                            }
                        }
                    }

                    cells.sort_unstable();
                    // Keep only breach cells that actually touch open ocean outside the hull floor
                    // (a neighbor cell with NO solid hull floor beneath it, or off the grid edge).
                    // Interior air above beds, furnaces, chests, crafting tables, and shelves ALWAYS
                    // has a solid hull bottom below it, so it can never become a false breach — and
                    // deck overhangs above real wall breaches still flood accurately.
                    let has_floor = |lx_i: i32, ly_i: i32, lz_i: i32| -> bool {
                        let gx_i = lx_i - origin[0];
                        let gz_i = lz_i - origin[2];
                        if gx_i < 0 || gz_i < 0 || gx_i >= sx as i32 || gz_i >= sz as i32 {
                            return false;
                        }
                        let end_gy = (ly_i - origin[1]).clamp(0, sy as i32) as u32;
                        (0..end_gy).any(|yy| is_barrier(shape.linearize([gx_i as u32, yy, gz_i as u32]) as usize))
                    };
                    let mut breach_cells: Vec<[i32; 3]> = breach_map
                        .into_values()
                        .filter(|&[bx, by, bz]| {
                            !has_floor(bx, by, bz)
                                || [[1, 0], [-1, 0], [0, 1], [0, -1]].iter().any(|&[dx, dz]| {
                                    let nx = bx + dx - origin[0];
                                    let ny = by - origin[1];
                                    let nz = bz + dz - origin[2];
                                    if nx < 0 || ny < 0 || nz < 0 || nx >= sx as i32 || ny >= sy as i32 || nz >= sz as i32 {
                                        return true;
                                    }
                                    let nidx = shape.linearize([nx as u32, ny as u32, nz as u32]) as usize;
                                    !is_barrier(nidx) && is_exterior[nidx] && !has_floor(bx + dx, by, bz + dz)
                                })
                        })
                        .collect();
                    breach_cells.sort_unstable();
                    // A sealed cabin/diving bell whose only exterior openings lie at or below its
                    // lowest interior level (e.g. a floor moon-pool breach with roof & trapdoor closed)
                    // traps its air bubble while upright and only vents on capsize.
                    if max_y > min_y
                        && !breach_cells.is_empty()
                        && breach_cells.iter().all(|b| b[1] <= min_y)
                    {
                        has_bottom_opening = true;
                        breach_cells.clear();
                    }
                    let capacity = cells.len() as f32;
                    let centroid_local = if capacity > 0.0 {
                        sum_pos / capacity
                    } else {
                        Vec3::ZERO
                    };
                    let span_x = (max_x - min_x + 1).max(1) as f32;
                    let span_z = (max_z - min_z + 1).max(1) as f32;

                    compartments.push(Compartment {
                        cells,
                        breach_cells,
                        min_x,
                        max_x,
                        min_y,
                        max_y,
                        min_z,
                        max_z,
                        centroid_local,
                        capacity,
                        span_x,
                        span_z,
                        has_bottom_opening,
                    });
                }
            }
        }

        // Deterministic compartment ordering by (min_y, min_x, min_z)
        compartments.sort_by_key(|c| (c.min_y, c.min_x, c.min_z));

        // Build cell -> compartment index map for portal discovery
        let mut cell_to_comp: HashMap<[i32; 3], usize> = HashMap::new();
        for (ci, comp) in compartments.iter().enumerate() {
            for &c in &comp.cells {
                cell_to_comp.insert(c, ci);
            }
        }

        // Discover doorway/trapdoor portals connecting compartments (or compartment <-> exterior)
        // along cardinal axes, merging vertically stacked door halves into one opening.
        let mut portal_groups: HashMap<(usize, usize, i32, i32, [i32; 3]), (i32, i32, bool)> =
            HashMap::new();
        for gx in 1..(sx - 1) {
            for gy in 1..(sy - 1) {
                for gz in 1..(sz - 1) {
                    let pidx = shape.linearize([gx, gy, gz]) as usize;
                    if !is_portal[pidx] {
                        continue;
                    }
                    let lx = origin[0] + gx as i32;
                    let ly = origin[1] + gy as i32;
                    let lz = origin[2] + gz as i32;
                    let open = portal_open[pidx];
                    // Check the 3 axis pairs: X, Y (trapdoors), Z
                    for axis in [[1, 0, 0], [0, 1, 0], [0, 0, 1]] {
                        let a_pos = [lx - axis[0], ly - axis[1], lz - axis[2]];
                        let b_pos = [lx + axis[0], ly + axis[1], lz + axis[2]];
                        let a_gx = (a_pos[0] - origin[0]) as u32;
                        let a_gy = (a_pos[1] - origin[1]) as u32;
                        let a_gz = (a_pos[2] - origin[2]) as u32;
                        let b_gx = (b_pos[0] - origin[0]) as u32;
                        let b_gy = (b_pos[1] - origin[1]) as u32;
                        let b_gz = (b_pos[2] - origin[2]) as u32;
                        let a_idx = shape.linearize([a_gx, a_gy, a_gz]) as usize;
                        let b_idx = shape.linearize([b_gx, b_gy, b_gz]) as usize;
                        let side_a = cell_to_comp.get(&a_pos).copied().or_else(|| {
                            if is_exterior[a_idx] {
                                Some(usize::MAX)
                            } else {
                                None
                            }
                        });
                        let side_b = cell_to_comp.get(&b_pos).copied().or_else(|| {
                            if is_exterior[b_idx] {
                                Some(usize::MAX)
                            } else {
                                None
                            }
                        });
                        if let (Some(ca), Some(cb)) = (side_a, side_b) {
                            if ca == cb || (ca == usize::MAX && cb == usize::MAX) {
                                continue;
                            }
                            let (c0, c1, norm) = if ca < cb {
                                (ca, cb, axis)
                            } else {
                                (cb, ca, [-axis[0], -axis[1], -axis[2]])
                            };
                            let key = if axis[1] != 0 {
                                // Trapdoor: keep distinct per Y level
                                (c0, c1, lx, lz, [norm[0], ly, norm[2]])
                            } else {
                                // Horizontal doorway: merge stacked door blocks sharing (x, z, normal)
                                (c0, c1, lx, lz, norm)
                            };
                            let entry = portal_groups.entry(key).or_insert((ly, ly, open));
                            entry.0 = entry.0.min(ly);
                            entry.1 = entry.1.max(ly);
                            entry.2 = entry.2 || open;
                        }
                    }
                }
            }
        }
        let mut portals: Vec<Portal> = portal_groups
            .into_iter()
            .map(|((ca, cb, lx, lz, nkey), (y_min, y_max, is_open))| {
                let is_trapdoor = nkey[0] == 0 && nkey[2] == 0;
                let (normal, sill_y, top_y, local_y) = if is_trapdoor {
                    let y = nkey[1];
                    (Vec3::Y, y as f32 - 0.5, y as f32 + 0.5, y as f32)
                } else {
                    (
                        Vec3::new(nkey[0] as f32, nkey[1] as f32, nkey[2] as f32),
                        y_min as f32 - 0.5,
                        y_max as f32 + 0.5,
                        (y_min + y_max) as f32 * 0.5,
                    )
                };
                Portal {
                    comp_a: ca,
                    comp_b: cb,
                    local_pos: Vec3::new(lx as f32, local_y, lz as f32),
                    normal,
                    sill_y,
                    top_y,
                    width: 1.0,
                    is_open,
                }
            })
            .collect();
        portals.sort_by(|a, b| {
            (a.comp_a, a.comp_b, a.local_pos.y.to_bits(), a.local_pos.x.to_bits(), a.local_pos.z.to_bits())
                .cmp(&(b.comp_a, b.comp_b, b.local_pos.y.to_bits(), b.local_pos.x.to_bits(), b.local_pos.z.to_bits()))
        });

        let bbox_x = (max_bounds[0] - min_bounds[0] + 1).max(1) as f32;
        let bbox_z = (max_bounds[2] - min_bounds[2] + 1).max(1) as f32;
        // Measure effective hull beam/length from contiguous hull runs (solid or enclosed interior)
        // in the lower hull slices so split-hull catamarans/trimarans keep individual pontoon L/B
        // while hollow monohulls keep their full width. Exclude thin 1-block horizontal foil blades
        // on multi-level craft so hydrofoil wings are not mistaken for transverse pontoons.
        let hull_height = (max_bounds[1] - min_bounds[1] + 1).max(1) as u32;
        let max_hull_gy = (hull_height / 2).clamp(1, 3).min(sy - 2);
        let is_hull_cell = |gx: u32, gy: u32, gz: u32| -> bool {
            let idx = shape.linearize([gx, gy, gz]) as usize;
            if !is_solid[idx] {
                return !is_exterior[idx];
            }
            if hull_height == 1 {
                return true;
            }
            let up_idx = shape.linearize([gx, gy + 1, gz]) as usize;
            let down_idx = shape.linearize([gx, gy - 1, gz]) as usize;
            is_solid[up_idx] || is_solid[down_idx] || is_pocket[up_idx]
        };
        let mut x_weighted = 0.0f32;
        let mut x_total = 0.0f32;
        for gy in 1..=max_hull_gy {
            for gz in 1..(sz - 1) {
                let mut run = 0u32;
                for gx in 1..(sx - 1) {
                    if is_hull_cell(gx, gy, gz) {
                        run += 1;
                    } else if run > 0 {
                        let r = run as f32;
                        x_weighted += r * r;
                        x_total += r;
                        run = 0;
                    }
                }
                if run > 0 {
                    let r = run as f32;
                    x_weighted += r * r;
                    x_total += r;
                }
            }
        }
        let mut z_weighted = 0.0f32;
        let mut z_total = 0.0f32;
        for gy in 1..=max_hull_gy {
            for gx in 1..(sx - 1) {
                let mut run = 0u32;
                for gz in 1..(sz - 1) {
                    if is_hull_cell(gx, gy, gz) {
                        run += 1;
                    } else if run > 0 {
                        let r = run as f32;
                        z_weighted += r * r;
                        z_total += r;
                        run = 0;
                    }
                }
                if run > 0 {
                    let r = run as f32;
                    z_weighted += r * r;
                    z_total += r;
                }
            }
        }
        let len_x = if x_total > 0.0 {
            x_weighted / x_total
        } else {
            bbox_x
        };
        let len_z = if z_total > 0.0 {
            z_weighted / z_total
        } else {
            bbox_z
        };
        // Long narrow hulls (L/B > 2) track straight; square tubs (L/B ~ 1) skid sideways
        let aspect_z_over_x = (len_z / len_x).clamp(0.5, 4.0);
        let aspect_x_over_z = (len_x / len_z).clamp(0.5, 4.0);
        let lateral_track_x = (0.65 + 0.40 * (aspect_z_over_x - 1.0).max(0.0)).clamp(0.65, 1.85);
        let lateral_track_z = (0.65 + 0.40 * (aspect_x_over_z - 1.0).max(0.0)).clamp(0.65, 1.85);

        let mut grid = Self {
            origin,
            shape,
            is_solid,
            is_portal,
            is_exterior,
            compartments,
            portals,
            face_bluntness: vec![[1.0; 6]; len],
            lateral_track_x,
            lateral_track_z,
        };
        grid.precompute_face_bluntness();
        grid
    }

    fn precompute_face_bluntness(&mut self) {
        const DIRS: [[i32; 3]; 6] = [
            [1, 0, 0],
            [-1, 0, 0],
            [0, 1, 0],
            [0, -1, 0],
            [0, 0, 1],
            [0, 0, -1],
        ];
        const COPLANAR: [[[i32; 3]; 4]; 6] = [
            [[0, 1, 0], [0, -1, 0], [0, 0, 1], [0, 0, -1]],   // +X
            [[0, 1, 0], [0, -1, 0], [0, 0, 1], [0, 0, -1]],   // -X
            [[1, 0, 0], [-1, 0, 0], [0, 0, 1], [0, 0, -1]],   // +Y
            [[1, 0, 0], [-1, 0, 0], [0, 0, 1], [0, 0, -1]],   // -Y
            [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, -1, 0]],   // +Z
            [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, -1, 0]],   // -Z
        ];

        let [sx, sy, sz] = self.shape.as_array();
        for gx in 1..(sx - 1) {
            for gy in 1..(sy - 1) {
                for gz in 1..(sz - 1) {
                    let idx = self.shape.linearize([gx, gy, gz]) as usize;
                    if !self.is_solid[idx] {
                        continue;
                    }
                    let lx = gx as i32 + self.origin[0];
                    let ly = gy as i32 + self.origin[1];
                    let lz = gz as i32 + self.origin[2];

                    let mut blunt = [1.0f32; 6];
                    for f in 0..6 {
                        let d = DIRS[f];
                        if !self.is_cell_exterior(lx + d[0], ly + d[1], lz + d[2]) {
                            blunt[f] = 0.0;
                            continue;
                        }
                        let mut flat_nbrs = 0u8;
                        for n in COPLANAR[f] {
                            let nx = lx + n[0];
                            let ny = ly + n[1];
                            let nz = lz + n[2];
                            if self.is_cell_solid(nx, ny, nz)
                                && self.is_cell_exterior(nx + d[0], ny + d[1], nz + d[2])
                            {
                                flat_nbrs += 1;
                            }
                        }
                        blunt[f] = match flat_nbrs {
                            0 => 0.62,       // stepped wedge / tapered prow
                            1 => 0.85,       // angled chine
                            2 => 1.15,       // moderate curve / edge
                            3 => 1.65,       // flat bulkhead edge
                            _ => 2.15,       // flat bluff wall
                        };
                    }
                    self.face_bluntness[idx] = blunt;
                }
            }
        }
    }

    pub fn is_cell_solid(&self, local_x: i32, local_y: i32, local_z: i32) -> bool {
        let [sx, sy, sz] = self.shape.as_array();
        let gx = local_x - self.origin[0];
        let gy = local_y - self.origin[1];
        let gz = local_z - self.origin[2];
        if gx < 0 || gy < 0 || gz < 0 || gx >= sx as i32 || gy >= sy as i32 || gz >= sz as i32 {
            return false;
        }
        let idx = self.shape.linearize([gx as u32, gy as u32, gz as u32]) as usize;
        self.is_solid[idx]
    }

    pub fn face_bluntness_at(&self, local_x: i32, local_y: i32, local_z: i32) -> [f32; 6] {
        let [sx, sy, sz] = self.shape.as_array();
        let gx = local_x - self.origin[0];
        let gy = local_y - self.origin[1];
        let gz = local_z - self.origin[2];
        if gx < 0 || gy < 0 || gz < 0 || gx >= sx as i32 || gy >= sy as i32 || gz >= sz as i32 {
            return [1.0; 6];
        }
        let idx = self.shape.linearize([gx as u32, gy as u32, gz as u32]) as usize;
        self.face_bluntness[idx]
    }

    pub fn total_interior_volume(&self) -> usize {
        self.compartments.iter().map(|c| c.cells.len()).sum()
    }

    pub fn is_cell_exterior(&self, local_x: i32, local_y: i32, local_z: i32) -> bool {
        let [sx, sy, sz] = self.shape.as_array();
        let gx = local_x - self.origin[0];
        let gy = local_y - self.origin[1];
        let gz = local_z - self.origin[2];
        if gx < 0 || gy < 0 || gz < 0 || gx >= sx as i32 || gy >= sy as i32 || gz >= sz as i32 {
            return true;
        }
        let idx = self.shape.linearize([gx as u32, gy as u32, gz as u32]) as usize;
        self.is_exterior[idx]
    }

    /// Returns a 6-bit mask of faces adjacent to exterior space:
    /// bit 0: +X, bit 1: -X, bit 2: +Y, bit 3: -Y, bit 4: +Z, bit 5: -Z.
    pub fn exposed_exterior_faces_mask(&self, local_x: i32, local_y: i32, local_z: i32) -> u8 {
        let mut mask = 0u8;
        if self.is_cell_exterior(local_x + 1, local_y, local_z) { mask |= 1 << 0; }
        if self.is_cell_exterior(local_x - 1, local_y, local_z) { mask |= 1 << 1; }
        if self.is_cell_exterior(local_x, local_y + 1, local_z) { mask |= 1 << 2; }
        if self.is_cell_exterior(local_x, local_y - 1, local_z) { mask |= 1 << 3; }
        if self.is_cell_exterior(local_x, local_y, local_z + 1) { mask |= 1 << 4; }
        if self.is_cell_exterior(local_x, local_y, local_z - 1) { mask |= 1 << 5; }
        mask
    }

    /// Returns true if a solid voxel has at least one 6-neighbor that is exterior.
    pub fn is_solid_exposed_to_exterior(&self, local_x: i32, local_y: i32, local_z: i32) -> bool {
        self.exposed_exterior_faces_mask(local_x, local_y, local_z) != 0
    }
}

/// Conservatively remaps per-compartment `(flood_vol, ballast_vol, slosh)` across a hull topology rebuild.
/// Each old cell contributes an equal fractional share of its old compartment's volume:
/// - Surviving cell in `C_j`: adds share to `C_j`.
/// - Displaced (now-solid) cell: routes share to nearest new compartment deterministically, else exterior.
/// - Cell now exterior: recorded in `RemapReport.lost_to_exterior_*`.
/// - Overflow beyond `C_j.capacity`: routed deterministically to connected compartments via portals with headroom,
///   else recorded in `RemapReport.overflow_to_exterior_*`.
pub fn rebuild_remap_volumes(
    old_hull: &HullGrid,
    old_states: &[crate::fluid::CompartmentState],
    new_hull: &HullGrid,
) -> (Vec<crate::fluid::CompartmentState>, RemapReport) {
    let mut out = vec![crate::fluid::CompartmentState::default(); new_hull.compartments.len()];
    let mut report = RemapReport::default();
    if new_hull.compartments.is_empty() {
        for (oi, oc) in old_hull.compartments.iter().enumerate() {
            if let Some(st) = old_states.get(oi) {
                report.lost_to_exterior_flood += st.flood_vol.max(0.0);
                report.lost_to_exterior_ballast += st.ballast_vol.max(0.0);
                let _ = oc;
            }
        }
        return (out, report);
    }

    let mut new_cell_map: HashMap<[i32; 3], usize> = HashMap::new();
    for (ni, nc) in new_hull.compartments.iter().enumerate() {
        for &c in &nc.cells {
            new_cell_map.insert(c, ni);
        }
    }

    let mut weight_sum = vec![0.0f32; new_hull.compartments.len()];

    for (oi, oc) in old_hull.compartments.iter().enumerate() {
        let Some(st) = old_states.get(oi) else {
            continue;
        };
        let f_tot = st.flood_vol.max(0.0);
        let b_tot = st.ballast_vol.max(0.0);
        if oc.capacity <= 0.0 || (f_tot <= 1e-6 && b_tot <= 1e-6) {
            continue;
        }
        let inv_cap = 1.0 / oc.capacity;
        let f_share = f_tot * inv_cap;
        let b_share = b_tot * inv_cap;
        for &cell in &oc.cells {
            if let Some(&ni) = new_cell_map.get(&cell) {
                out[ni].flood_vol += f_share;
                out[ni].ballast_vol += b_share;
                out[ni].slosh_tilt += st.slosh_tilt * f_share;
                out[ni].slosh_vel += st.slosh_vel * f_share;
                weight_sum[ni] += f_share;
            } else if new_hull.is_cell_solid(cell[0], cell[1], cell[2]) {
                // Displaced by a newly placed block: find nearest new compartment deterministically.
                let cv = Vec3::new(cell[0] as f32, cell[1] as f32, cell[2] as f32);
                let mut best: Option<(f32, usize)> = None;
                for (ni, nc) in new_hull.compartments.iter().enumerate() {
                    let d2 = (nc.centroid_local - cv).length_squared();
                    let cand = (d2, ni);
                    if best.map_or(true, |(bd2, bni)| {
                        cand.0 < bd2 - 1e-6 || ((cand.0 - bd2).abs() <= 1e-6 && cand.1 < bni)
                    }) {
                        best = Some(cand);
                    }
                }
                if let Some((_, ni)) = best {
                    out[ni].flood_vol += f_share;
                    out[ni].ballast_vol += b_share;
                } else {
                    report.lost_to_exterior_flood += f_share;
                    report.lost_to_exterior_ballast += b_share;
                }
            } else {
                report.lost_to_exterior_flood += f_share;
                report.lost_to_exterior_ballast += b_share;
            }
        }
    }

    for (ni, st) in out.iter_mut().enumerate() {
        let w = weight_sum[ni];
        if w > 1e-6 {
            st.slosh_tilt /= w;
            st.slosh_vel /= w;
        } else {
            st.slosh_tilt = Vec2::ZERO;
            st.slosh_vel = Vec2::ZERO;
        }
    }

    // Deterministic overflow pass across portals when V_j > C_j.capacity
    for ni in 0..new_hull.compartments.len() {
        let cap = new_hull.compartments[ni].capacity;
        let total = out[ni].flood_vol + out[ni].ballast_vol;
        if total <= cap {
            continue;
        }
        let mut excess_f = (total - cap).min(out[ni].flood_vol);
        let mut excess_b = (total - cap - excess_f).max(0.0).min(out[ni].ballast_vol);
        out[ni].flood_vol -= excess_f;
        out[ni].ballast_vol -= excess_b;
        for p in &new_hull.portals {
            if excess_f <= 1e-6 && excess_b <= 1e-6 {
                break;
            }
            let nbr = if p.comp_a == ni {
                p.comp_b
            } else if p.comp_b == ni {
                p.comp_a
            } else {
                continue;
            };
            if nbr == usize::MAX {
                continue;
            }
            let ncap = new_hull.compartments[nbr].capacity;
            let headroom = (ncap - (out[nbr].flood_vol + out[nbr].ballast_vol)).max(0.0);
            if headroom <= 1e-6 {
                continue;
            }
            let move_f = excess_f.min(headroom);
            out[nbr].flood_vol += move_f;
            excess_f -= move_f;
            let rem_head = (headroom - move_f).max(0.0);
            let move_b = excess_b.min(rem_head);
            out[nbr].ballast_vol += move_b;
            excess_b -= move_b;
        }
        report.overflow_to_exterior_flood += excess_f;
        report.overflow_to_exterior_ballast += excess_b;
    }

    (out, report)
}
