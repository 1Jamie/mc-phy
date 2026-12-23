use std::collections::{HashMap, VecDeque};

use ndshape::{RuntimeShape, Shape};

use crate::validator::FLAG_SOLID;
use crate::VoxelInput;

pub struct Compartment {
    pub cells: Vec<[i32; 3]>,
    pub breach_cells: Vec<[i32; 3]>,
    pub min_y: i32,
    pub max_y: i32,
    pub has_bottom_opening: bool,
}

pub struct HullGrid {
    pub origin: [i32; 3],
    pub shape: RuntimeShape<u32, 3>,
    pub is_solid: Vec<bool>,
    pub is_exterior: Vec<bool>,
    pub compartments: Vec<Compartment>,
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
        let mut is_exterior = vec![false; len];

        for v in voxels {
            if (v.flags & FLAG_SOLID) == 0 {
                continue;
            }
            let gx = (v.local_x as i32 - origin[0]) as u32;
            let gy = (v.local_y as i32 - origin[1]) as u32;
            let gz = (v.local_z as i32 - origin[2]) as u32;
            let idx = shape.linearize([gx, gy, gz]) as usize;
            is_solid[idx] = true;
        }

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
                    if !is_solid[nidx] && !is_exterior[nidx] {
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
                    if !is_solid[nidx] && !is_bell_exterior[nidx] {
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
                        if !ext_xz[k] && !is_solid[idx3] {
                            ext_xz[k] = true;
                            q2.push_back([nx, nz]);
                        }
                    }
                }
            }

            for gx in 1..(sx - 1) {
                for gz in 1..(sz - 1) {
                    let idx3 = shape.linearize([gx, gy, gz]) as usize;
                    if is_solid[idx3] {
                        continue;
                    }
                    let enclosed_3d = !is_exterior[idx3];
                    let enclosed_bell = !is_bell_exterior[idx3];
                    let enclosed_xz = !ext_xz[(gx * sz + gz) as usize];
                    let has_floor =
                        (1..gy).any(|yy| is_solid[shape.linearize([gx, yy, gz]) as usize]);

                    if enclosed_3d || enclosed_bell || (enclosed_xz && has_floor) {
                        is_pocket[idx3] = true;
                    }
                }
            }
        }

        // Propagate pocket membership downward inside columns that are enclosed above
        // (e.g. a side-wall breach at gy=1 under an intact rim at gy=2) so breaking a
        // side block creates a gradual breach instead of snapping the entire slice away.
        for gx in 1..(sx - 1) {
            for gz in 1..(sz - 1) {
                let mut enclosed_above = false;
                for gy in (1..(sy - 1)).rev() {
                    let idx3 = shape.linearize([gx, gy, gz]) as usize;
                    if is_solid[idx3] {
                        enclosed_above = false;
                    } else if is_pocket[idx3] {
                        enclosed_above = true;
                    } else if enclosed_above {
                        let has_floor = (1..gy)
                            .any(|yy| is_solid[shape.linearize([gx, yy, gz]) as usize]);
                        if has_floor {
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
                    let mut min_y = i32::MAX;
                    let mut max_y = i32::MIN;

                    let mut has_bottom_opening = false;
                    while let Some([cx, cy, cz]) = q.pop_front() {
                        let lx = origin[0] + cx as i32;
                        let ly = origin[1] + cy as i32;
                        let lz = origin[2] + cz as i32;
                        cells.push([lx, ly, lz]);
                        min_y = min_y.min(ly);
                        max_y = max_y.max(ly);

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
                            } else if !is_solid[nidx] {
                                if d == [0, -1, 0] && is_exterior[nidx] {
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

                    let mut breach_cells: Vec<[i32; 3]> = breach_map.into_values().collect();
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

                    compartments.push(Compartment {
                        cells,
                        breach_cells,
                        min_y,
                        max_y,
                        has_bottom_opening,
                    });
                }
            }
        }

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
            is_exterior,
            compartments,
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
