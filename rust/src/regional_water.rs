use crate::weather::WeatherSystem;
use glam::{Vec2, Vec3Swizzles};
use ndshape::{RuntimeShape, Shape};
use std::cmp::Reverse;
use std::collections::{BinaryHeap, HashMap};

#[derive(Clone, Copy, PartialEq)]
struct OrdF32(f32);

impl Eq for OrdF32 {}

impl PartialOrd for OrdF32 {
    #[inline]
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

impl Ord for OrdF32 {
    #[inline]
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        self.0.total_cmp(&other.0)
    }
}

#[inline]
fn surge_taper(edge_dist: u32, dead_zone: u32, taper_window: u32) -> f32 {
    let u = ((edge_dist.saturating_sub(dead_zone)) as f32 / taper_window as f32).clamp(0.0, 1.0);
    u * u * (3.0 - 2.0 * u)
}

pub const REGIONAL_SIZE: usize = 128;
pub const COARSE_SIZE: usize = 48;
pub const COARSE_STEP: i32 = 8;
pub const MACRO_SIZE: usize = 64;
pub const MACRO_STEP: i32 = 16;
/// Deep-water phase/group wave speed (m/s) matched identically across all 3 LOD tiers
/// to eliminate impedance-mismatch reflections at Macro->Coarse and Coarse->Fine seams.
pub const DEEP_WAVE_SPEED: f32 = 7.5;
pub const DEEP_C2: f32 = DEEP_WAVE_SPEED * DEEP_WAVE_SPEED;

/// Deterministic world-space ocean wave field shared by every LOD tier.
#[derive(Clone, Copy)]
pub struct AmbientWave {
    pub mean_sea: f32,
    pub swell_amp: f32,
    pub chop_weight: f32,
    pub k_macro: Vec2,
    pub k1: Vec2,
    pub k2: Vec2,
    pub k3: Vec2,
    pub k_macro_hat: Vec2,
    pub k1_hat: Vec2,
    pub k2_hat: Vec2,
    pub k3_hat: Vec2,
    pub phase_anchor: Vec2,
    pub phase_macro: f32,
    pub phase_1: f32,
    pub phase_2: f32,
    pub phase_3: f32,
}

impl AmbientWave {
    #[inline]
    fn rel_p(&self, p: Vec2) -> Vec2 {
        p - self.phase_anchor
    }

    #[inline]
    pub fn macro_offset(&self, p: Vec2) -> f32 {
        let rp = self.rel_p(p);
        self.swell_amp * 0.45 * fast_sin(self.k_macro.dot(rp) - self.phase_macro)
    }

    #[inline]
    pub fn macro_h(&self, p: Vec2) -> f32 {
        self.mean_sea + self.macro_offset(p)
    }

    #[inline]
    pub fn macro_offset_and_flux(&self, p: Vec2, dx: f32) -> (f32, Vec2) {
        let eta = self.macro_offset(p);
        let q = self.k_macro_hat * (eta * DEEP_WAVE_SPEED / dx);
        (eta, q)
    }

    #[inline]
    pub fn mid_offset(&self, p: Vec2) -> f32 {
        let rp = self.rel_p(p);
        mid_wave_offset_phased(rp, self.swell_amp * 0.75, self.k1, self.k2, self.phase_1, self.phase_2)
    }

    #[inline]
    pub fn mid_h(&self, p: Vec2) -> f32 {
        self.macro_h(p) + self.mid_offset(p)
    }

    #[inline]
    pub fn chop_offset(&self, p: Vec2) -> f32 {
        let rp = self.rel_p(p);
        fast_sin(self.k3.dot(rp) - self.phase_3) * self.swell_amp * self.chop_weight * 0.45
    }

    #[inline]
    pub fn fine_h(&self, p: Vec2) -> f32 {
        self.mid_h(p) + self.chop_offset(p)
    }

    /// Linear shallow-water characteristic flux `q = ((h - mean_sea) * c / dx) * k_hat`
    /// for a waveband so boundary/sponge forcing injects both elevation and momentum.
    #[inline]
    pub fn macro_flux(&self, p: Vec2, dx: f32) -> Vec2 {
        let eta = self.macro_offset(p);
        self.k_macro_hat * (eta * DEEP_WAVE_SPEED / dx)
    }

    #[inline]
    pub fn mid_flux(&self, p: Vec2, dx: f32) -> Vec2 {
        let rp = self.rel_p(p);
        let w1 = fast_sin(self.k1.dot(rp) - self.phase_1);
        let w2 = fast_sin(self.k2.dot(rp) - self.phase_2);
        let amp = self.swell_amp * 0.75;
        let q1 = self.k1_hat * (amp * 0.68 * w1 * DEEP_WAVE_SPEED / dx);
        let q2 = self.k2_hat * (amp * 0.32 * w2 * DEEP_WAVE_SPEED / dx);
        self.macro_flux(p, dx) + q1 + q2
    }

    #[inline]
    pub fn mid_offset_and_flux(&self, p: Vec2, dx: f32) -> (f32, Vec2) {
        let rp = self.rel_p(p);
        let wm = fast_sin(self.k_macro.dot(rp) - self.phase_macro);
        let w1 = fast_sin(self.k1.dot(rp) - self.phase_1);
        let w2 = fast_sin(self.k2.dot(rp) - self.phase_2);
        let eta_m = self.swell_amp * 0.45 * wm;
        let amp = self.swell_amp * 0.75;
        let eta_1 = amp * 0.68 * w1;
        let eta_2 = amp * 0.32 * w2;
        let c_inv_dx = DEEP_WAVE_SPEED / dx;
        let q = self.k_macro_hat * (eta_m * c_inv_dx)
            + self.k1_hat * (eta_1 * c_inv_dx)
            + self.k2_hat * (eta_2 * c_inv_dx);
        (eta_1 + eta_2, q)
    }

    #[inline]
    pub fn fine_flux(&self, p: Vec2, dx: f32) -> Vec2 {
        let rp = self.rel_p(p);
        let w3 = fast_sin(self.k3.dot(rp) - self.phase_3);
        let q3 = self.k3_hat * (w3 * self.swell_amp * self.chop_weight * 0.45 * DEEP_WAVE_SPEED / dx);
        self.mid_flux(p, dx) + q3
    }

    #[inline]
    pub fn fine_h_and_flux(&self, p: Vec2, dx: f32) -> (f32, Vec2) {
        let rp = self.rel_p(p);
        let wm = fast_sin(self.k_macro.dot(rp) - self.phase_macro);
        let w1 = fast_sin(self.k1.dot(rp) - self.phase_1);
        let w2 = fast_sin(self.k2.dot(rp) - self.phase_2);
        let w3 = fast_sin(self.k3.dot(rp) - self.phase_3);
        let eta_m = self.swell_amp * 0.45 * wm;
        let amp = self.swell_amp * 0.75;
        let eta_1 = amp * 0.68 * w1;
        let eta_2 = amp * 0.32 * w2;
        let eta_3 = self.swell_amp * self.chop_weight * 0.45 * w3;
        let c_inv_dx = DEEP_WAVE_SPEED / dx;
        let q = self.k_macro_hat * (eta_m * c_inv_dx)
            + self.k1_hat * (eta_1 * c_inv_dx)
            + self.k2_hat * (eta_2 * c_inv_dx)
            + self.k3_hat * (eta_3 * c_inv_dx);
        (self.mean_sea + eta_m + eta_1 + eta_2 + eta_3, q)
    }

    #[inline]
    pub fn chop_and_fine_flux(&self, p: Vec2, dx: f32) -> (f32, Vec2) {
        let rp = self.rel_p(p);
        let wm = fast_sin(self.k_macro.dot(rp) - self.phase_macro);
        let w1 = fast_sin(self.k1.dot(rp) - self.phase_1);
        let w2 = fast_sin(self.k2.dot(rp) - self.phase_2);
        let w3 = fast_sin(self.k3.dot(rp) - self.phase_3);
        let eta_m = self.swell_amp * 0.45 * wm;
        let amp = self.swell_amp * 0.75;
        let eta_1 = amp * 0.68 * w1;
        let eta_2 = amp * 0.32 * w2;
        let eta_3 = self.swell_amp * self.chop_weight * 0.45 * w3;
        let c_inv_dx = DEEP_WAVE_SPEED / dx;
        let q = self.k_macro_hat * (eta_m * c_inv_dx)
            + self.k1_hat * (eta_1 * c_inv_dx)
            + self.k2_hat * (eta_2 * c_inv_dx)
            + self.k3_hat * (eta_3 * c_inv_dx);
        (eta_3, q)
    }
}

pub struct RegionalWaveGrid {
    pub origin_x: i32,
    pub origin_z: i32,
    pub size_x: u16,
    pub size_z: u16,
    pub shape: RuntimeShape<u32, 2>,
    pub h: Vec<f32>,
    pub qx: Vec<f32>,
    pub qz: Vec<f32>,
    pub scratch_h: Vec<f32>,
    pub scratch_qx: Vec<f32>,
    pub scratch_qz: Vec<f32>,
    pub bed_y: Vec<f32>,
    /// Per-cell resting surface elevation (supports mountain lakes, rivers, and sea level).
    pub base_surface_y: Vec<f32>,
    /// 0 = outside basin / untouched vanilla, 1 = shore_mask (transient wash/pools),
    /// 2 = enclosed lake/pond, 3 = open ocean, 4 = river
    pub cell_role: Vec<u8>,
    pub water_present: Vec<u8>,
    pub spill_y: Vec<f32>,
    pub trapped_y: Vec<f32>,
    pub cup_fill_vol: Vec<f32>,
    pub is_coastal_apron: Vec<bool>,
    pub is_spout_edge: Vec<bool>,
    pub basin_spill_y: Vec<f32>,
    pub has_open_spout: Vec<bool>,
    pub external_inflow_vol: f32,
    pub external_outflow_vol: f32,
    pub land_dist: Vec<u8>,
    pub lake_fetch: Vec<f32>,
    pub river_flow_x: Vec<f32>,
    pub river_flow_z: Vec<f32>,
    pub persisted_cell_deltas: HashMap<(i32, i32), f32>,
    pub coarse_origin_x: i32,
    pub coarse_origin_z: i32,
    pub coarse_shape: RuntimeShape<u32, 2>,
    pub coarse_h: Vec<f32>,
    pub coarse_qx: Vec<f32>,
    pub coarse_qz: Vec<f32>,
    pub coarse_bed_y: Vec<f32>,
    pub coarse_base_surface_y: Vec<f32>,
    pub coarse_body_mask: Vec<u8>,
    /// Tier-0 map-scale macro ocean grid (64x64 cells @ 16x16 blocks = 1024x1024 blocks / 64x64 chunks)
    pub macro_origin_x: i32,
    pub macro_origin_z: i32,
    pub macro_shape: RuntimeShape<u32, 2>,
    pub macro_h: Vec<f32>,
    pub macro_qx: Vec<f32>,
    pub macro_qz: Vec<f32>,
    pub macro_bed_y: Vec<f32>,
    pub macro_body_mask: Vec<u8>,
    pub initialized: bool,
    pub seeded: bool,
    pub has_macro_water: bool,
    pub has_coarse_water: bool,
    pub has_fine_water: bool,
    pub phase_initialized: bool,
    pub phase_anchor: Vec2,
    pub phase_macro: f32,
    pub phase_1: f32,
    pub phase_2: f32,
    pub phase_3: f32,
    pub ambient: Option<AmbientWave>,
}

impl Default for RegionalWaveGrid {
    fn default() -> Self {
        Self::new()
    }
}

impl RegionalWaveGrid {
    pub fn new() -> Self {
        let size = REGIONAL_SIZE as u16;
        let shape = RuntimeShape::<u32, 2>::new([size as u32, size as u32]);
        let len = shape.usize();
        let cshape = RuntimeShape::<u32, 2>::new([COARSE_SIZE as u32, COARSE_SIZE as u32]);
        let clen = cshape.usize();
        let mshape = RuntimeShape::<u32, 2>::new([MACRO_SIZE as u32, MACRO_SIZE as u32]);
        let mlen = mshape.usize();
        Self {
            origin_x: -(REGIONAL_SIZE as i32 / 2),
            origin_z: -(REGIONAL_SIZE as i32 / 2),
            size_x: size,
            size_z: size,
            shape,
            h: vec![62.8889; len],
            qx: vec![0.0; len],
            qz: vec![0.0; len],
            scratch_h: vec![62.8889; len],
            scratch_qx: vec![0.0; len],
            scratch_qz: vec![0.0; len],
            bed_y: vec![54.0; len],
            base_surface_y: vec![62.8889; len],
            cell_role: vec![3; len],
            water_present: vec![0; len],
            spill_y: vec![54.0; len],
            trapped_y: vec![54.0; len],
            cup_fill_vol: vec![0.0; len],
            is_coastal_apron: vec![false; len],
            is_spout_edge: vec![false; len],
            basin_spill_y: vec![64.0; len],
            has_open_spout: vec![false; len],
            external_inflow_vol: 0.0,
            external_outflow_vol: 0.0,
            land_dist: vec![14; len],
            lake_fetch: vec![0.08; len],
            river_flow_x: vec![0.0; len],
            river_flow_z: vec![0.0; len],
            persisted_cell_deltas: HashMap::new(),
            coarse_origin_x: -((COARSE_SIZE as i32 * COARSE_STEP) / 2),
            coarse_origin_z: -((COARSE_SIZE as i32 * COARSE_STEP) / 2),
            coarse_shape: cshape,
            coarse_h: vec![62.8889; clen],
            coarse_qx: vec![0.0; clen],
            coarse_qz: vec![0.0; clen],
            coarse_bed_y: vec![54.0; clen],
            coarse_base_surface_y: vec![62.8889; clen],
            coarse_body_mask: vec![2; clen],
            macro_origin_x: -((MACRO_SIZE as i32 * MACRO_STEP) / 2),
            macro_origin_z: -((MACRO_SIZE as i32 * MACRO_STEP) / 2),
            macro_shape: mshape,
            macro_h: vec![62.8889; mlen],
            macro_qx: vec![0.0; mlen],
            macro_qz: vec![0.0; mlen],
            macro_bed_y: vec![54.0; mlen],
            macro_body_mask: vec![2; mlen],
            initialized: false,
            seeded: false,
            has_macro_water: true,
            has_coarse_water: true,
            has_fine_water: true,
            phase_initialized: false,
            phase_anchor: Vec2::ZERO,
            phase_macro: 0.0,
            phase_1: 0.0,
            phase_2: 0.0,
            phase_3: 0.0,
            ambient: None,
        }
    }

    pub fn update_bed(
        &mut self,
        new_ox: i32,
        new_oz: i32,
        new_bed: &[f32],
        new_coarse_bed: Option<&[f32]>,
        sea_level: f32,
    ) {
        self.update_bed_with_water(
            new_ox,
            new_oz,
            new_bed,
            None,
            new_coarse_bed,
            None,
            sea_level,
        );
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_bed_with_water(
        &mut self,
        new_ox: i32,
        new_oz: i32,
        new_bed: &[f32],
        water_present: Option<&[u8]>,
        new_coarse_bed: Option<&[f32]>,
        coarse_water_present: Option<&[u8]>,
        sea_level: f32,
    ) {
        self.update_basin_fields(
            new_ox,
            new_oz,
            new_bed,
            None,
            None,
            water_present,
            new_coarse_bed,
            coarse_water_present,
            sea_level,
        );
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_basin_fields(
        &mut self,
        new_ox: i32,
        new_oz: i32,
        new_bed: &[f32],
        new_base_surface: Option<&[f32]>,
        new_cell_role: Option<&[u8]>,
        water_present: Option<&[u8]>,
        new_coarse_bed: Option<&[f32]>,
        coarse_water_present: Option<&[u8]>,
        sea_level: f32,
    ) {
        self.update_basin_fields_with_coarse(
            new_ox,
            new_oz,
            new_bed,
            new_base_surface,
            new_cell_role,
            water_present,
            None,
            new_coarse_bed,
            None,
            coarse_water_present,
            sea_level,
        );
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_basin_fields_with_coarse(
        &mut self,
        new_ox: i32,
        new_oz: i32,
        new_bed: &[f32],
        new_base_surface: Option<&[f32]>,
        new_cell_role: Option<&[u8]>,
        water_present: Option<&[u8]>,
        new_coarse_origin: Option<(i32, i32)>,
        new_coarse_bed: Option<&[f32]>,
        new_coarse_base_surface: Option<&[f32]>,
        coarse_water_present: Option<&[u8]>,
        sea_level: f32,
    ) {
        let len = self.shape.usize();
        if new_bed.len() != len {
            return;
        }
        let clen = self.coarse_shape.usize();
        let center_x = new_ox + (REGIONAL_SIZE as i32 / 2);
        let center_z = new_oz + (REGIONAL_SIZE as i32 / 2);
        let (new_cox, new_coz) = new_coarse_origin.unwrap_or_else(|| {
            (
                (center_x - (COARSE_SIZE as i32 * COARSE_STEP) / 2).div_euclid(16) * 16,
                (center_z - (COARSE_SIZE as i32 * COARSE_STEP) / 2).div_euclid(16) * 16,
            )
        });

        let new_anchor = Vec2::new(center_x as f32, center_z as f32);
        if !self.phase_initialized {
            self.phase_anchor = new_anchor;
            self.phase_initialized = true;
        } else if (new_anchor - self.phase_anchor).length_squared() > 0.0 {
            let delta = new_anchor - self.phase_anchor;
            if let Some(mut a) = self.ambient {
                let tau = std::f32::consts::TAU;
                self.phase_macro = (self.phase_macro - a.k_macro.dot(delta)).rem_euclid(tau);
                self.phase_1 = (self.phase_1 - a.k1.dot(delta)).rem_euclid(tau);
                self.phase_2 = (self.phase_2 - a.k2.dot(delta)).rem_euclid(tau);
                self.phase_3 = (self.phase_3 - a.k3.dot(delta)).rem_euclid(tau);
                a.phase_anchor = new_anchor;
                a.phase_macro = self.phase_macro;
                a.phase_1 = self.phase_1;
                a.phase_2 = self.phase_2;
                a.phase_3 = self.phase_3;
                self.ambient = Some(a);
            }
            self.phase_anchor = new_anchor;
        }

        if !self.initialized {
            self.origin_x = new_ox;
            self.origin_z = new_oz;
            self.bed_y.copy_from_slice(new_bed);
            if let Some(bs) = new_base_surface {
                if bs.len() == len {
                    self.base_surface_y.copy_from_slice(bs);
                }
            } else {
                self.base_surface_y.fill(sea_level);
            }
            if let Some(cr) = new_cell_role {
                if cr.len() == len {
                    self.cell_role.copy_from_slice(cr);
                }
            } else {
                self.classify_bodies(water_present, sea_level);
            }
            if let Some(wp) = water_present {
                if wp.len() == len {
                    self.water_present.copy_from_slice(wp);
                }
            } else {
                self.water_present.fill(0);
            }
            for i in 0..len {
                self.h[i] = if self.cell_role[i] >= 2 {
                    self.base_surface_y[i].max(self.bed_y[i])
                } else {
                    self.bed_y[i]
                };
                self.trapped_y[i] = self.bed_y[i];
                self.cup_fill_vol[i] = 0.0;
            }
            self.coarse_origin_x = new_cox;
            self.coarse_origin_z = new_coz;
            if let Some(cbed) = new_coarse_bed {
                if cbed.len() == clen {
                    self.coarse_bed_y.copy_from_slice(cbed);
                }
            } else {
                self.coarse_bed_y.fill(sea_level - 4.0);
            }
            if let Some(cbs) = new_coarse_base_surface {
                if cbs.len() == clen {
                    self.coarse_base_surface_y.copy_from_slice(cbs);
                } else {
                    self.coarse_base_surface_y.fill(sea_level);
                }
            } else {
                self.coarse_base_surface_y.fill(sea_level);
            }
            for i in 0..clen {
                let chas_w = coarse_water_present.is_some_and(|w| w[i] != 0)
                    || (coarse_water_present.is_none() && self.coarse_bed_y[i] < sea_level - 0.1);
                let cis_ocean = coarse_water_present.is_some_and(|w| w[i] == 2)
                    || (coarse_water_present.is_none() && chas_w);
                self.coarse_body_mask[i] = if cis_ocean {
                    2
                } else if chas_w {
                    1
                } else {
                    0
                };
                let cbase = if cis_ocean {
                    sea_level
                } else {
                    self.coarse_base_surface_y[i]
                };
                self.coarse_h[i] = if chas_w {
                    cbase.max(self.coarse_bed_y[i])
                } else {
                    self.coarse_bed_y[i]
                };
            }
            self.recompute_basin_derived_fields();
            self.has_coarse_water = self.coarse_body_mask.iter().any(|&m| m != 0);
            self.has_fine_water = self.cell_role.iter().any(|&r| r != 0);
            self.initialized = true;
            return;
        }

        let dx = new_ox - self.origin_x;
        let dz = new_oz - self.origin_z;
        if dx != 0 || dz != 0 {
            let sx = self.size_x as i32;
            let sz = self.size_z as i32;
            // Default newly scrolled-in cells to new_bed (dry) so inland ground never floods on scroll
            let mut next_h = new_bed.to_vec();
            let mut next_bed = new_bed.to_vec();
            let mut next_qx = vec![0.0f32; len];
            let mut next_qz = vec![0.0f32; len];
            let mut next_trapped_y = new_bed.to_vec();
            let mut next_cup_fill_vol = vec![0.0f32; len];

            for i in 0..len {
                if self.cell_role[i] == 2 {
                    let wx = self.origin_x + (i / sz as usize) as i32;
                    let wz = self.origin_z + (i % sz as usize) as i32;
                    let d = self.h[i] - self.base_surface_y[i];
                    if d.abs() >= 0.01 {
                        self.persisted_cell_deltas.insert((wx, wz), d);
                    } else {
                        self.persisted_cell_deltas.remove(&(wx, wz));
                    }
                }
            }
            let mut next_role = vec![0u8; len];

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
                    let nidx = self.fine_idx((nx as u32) as usize, (nz as u32) as usize);
                    let oidx = self.fine_idx((ox as u32) as usize, (oz as u32) as usize);
                    next_h[nidx] = self.h[oidx];
                    next_bed[nidx] = self.bed_y[oidx];
                    next_qx[nidx] = self.qx[oidx];
                    next_qz[nidx] = self.qz[oidx];
                    next_trapped_y[nidx] = self.trapped_y[oidx];
                    next_cup_fill_vol[nidx] = self.cup_fill_vol[oidx];
                    next_role[nidx] = self.cell_role[oidx];
                }
            }
            self.h = next_h;
            self.bed_y = next_bed;
            self.qx = next_qx;
            self.qz = next_qz;
            self.trapped_y = next_trapped_y;
            self.cup_fill_vol = next_cup_fill_vol;
            self.cell_role = next_role;
            self.origin_x = new_ox;
            self.origin_z = new_oz;
        }

        let prev_bed = self.bed_y.clone();
        self.bed_y.copy_from_slice(new_bed);
        if let Some(bs) = new_base_surface {
            if bs.len() == len {
                self.base_surface_y.copy_from_slice(bs);
            }
        } else {
            self.base_surface_y.fill(sea_level);
        }
        let prev_role = self.cell_role.clone();
        let prev_h = self.h.clone();
        if let Some(cr) = new_cell_role {
            if cr.len() == len {
                self.cell_role.copy_from_slice(cr);
            }
        } else {
            self.classify_bodies(water_present, sea_level);
        }
        if let Some(wp) = water_present {
            if wp.len() == len {
                self.water_present.copy_from_slice(wp);
            }
        } else {
            self.water_present.fill(0);
        }
        let mut fine_needs_sync = vec![false; len];
        let sz_u = self.size_z as usize;
        for i in 0..len {
            let role = self.cell_role[i];
            let wx = self.origin_x + (i / sz_u) as i32;
            let wz = self.origin_z + (i % sz_u) as i32;
            if role == 0 {
                self.h[i] = self.bed_y[i];
                self.qx[i] = 0.0;
                self.qz[i] = 0.0;
                self.trapped_y[i] = self.bed_y[i];
                self.cup_fill_vol[i] = 0.0;
                self.persisted_cell_deltas.remove(&(wx, wz));
            } else if role == 1 {
                if self.is_coastal_apron[i] {
                    if prev_role[i] == 0 {
                        self.h[i] = self.bed_y[i] - 0.08;
                        self.trapped_y[i] = self.bed_y[i];
                        self.cup_fill_vol[i] = 0.0;
                    } else {
                        self.h[i] = self.h[i].max(self.bed_y[i] - 0.08);
                    }
                } else {
                    self.h[i] = self.h[i].max(self.bed_y[i]);
                    self.trapped_y[i] = self.bed_y[i];
                    self.cup_fill_vol[i] = 0.0;
                }
            } else if role >= 2 && prev_role[i] <= 1 {
                let delta = if role == 2 {
                    self.persisted_cell_deltas.get(&(wx, wz)).copied().unwrap_or(0.0)
                } else {
                    0.0
                };
                self.h[i] = (self.base_surface_y[i] + delta).max(self.bed_y[i]);
                self.qx[i] = 0.0;
                self.qz[i] = 0.0;
                self.trapped_y[i] = self.bed_y[i];
                self.cup_fill_vol[i] = 0.0;
                if role == 3 {
                    fine_needs_sync[i] = true;
                }
            } else if role == 2 && self.bed_y[i] < prev_bed[i] - 0.05 {
                // Dug deeper inside active pond: preserve column depth so water rushes in naturally
                let d = (self.h[i] - prev_bed[i]).max(0.0);
                self.h[i] = self.bed_y[i] + d;
                self.trapped_y[i] = self.bed_y[i];
                self.cup_fill_vol[i] = 0.0;
            } else {
                self.h[i] = self.h[i].max(self.bed_y[i]);
                self.trapped_y[i] = self.bed_y[i];
                self.cup_fill_vol[i] = 0.0;
            }
        }
        self.soften_beach_ramp();
        self.recompute_basin_derived_fields();
        for i in 0..len {
            if self.cell_role[i] == 1 && self.is_coastal_apron[i] {
                let dug_dry_apron = prev_role[i] == 1
                    && self.bed_y[i] < prev_bed[i] - 0.05
                    && prev_h[i] <= prev_bed[i] + 0.02;
                if prev_role[i] == 0 || prev_role[i] >= 2 || dug_dry_apron {
                    self.h[i] = self.bed_y[i] - 0.08;
                    self.qx[i] = 0.0;
                    self.qz[i] = 0.0;
                    self.trapped_y[i] = self.bed_y[i];
                    self.cup_fill_vol[i] = 0.0;
                }
            }
        }

        // Update Tier 2 coarse grid first so newly woken/scrolled-in fine cells inherit fresh coarse heights.
        let cdx = (new_cox - self.coarse_origin_x) / COARSE_STEP;
        let cdz = (new_coz - self.coarse_origin_z) / COARSE_STEP;
        if cdx != 0 || cdz != 0 {
            let cs = COARSE_SIZE as i32;
            let mut next_ch = if let Some(cbed) = new_coarse_bed {
                cbed.to_vec()
            } else {
                vec![sea_level - 4.0; clen]
            };
            let mut next_cqx = vec![0.0f32; clen];
            let mut next_cqz = vec![0.0f32; clen];
            let mut next_cmask = vec![0u8; clen];
            for nx in 0..cs {
                let ox = nx + cdx;
                if ox < 0 || ox >= cs {
                    continue;
                }
                for nz in 0..cs {
                    let oz = nz + cdz;
                    if oz < 0 || oz >= cs {
                        continue;
                    }
                    let nidx = Self::coarse_idx((nx as u32) as usize, (nz as u32) as usize);
                    let oidx = Self::coarse_idx((ox as u32) as usize, (oz as u32) as usize);
                    next_ch[nidx] = self.coarse_h[oidx];
                    next_cqx[nidx] = self.coarse_qx[oidx];
                    next_cqz[nidx] = self.coarse_qz[oidx];
                    next_cmask[nidx] = self.coarse_body_mask[oidx];
                }
            }
            self.coarse_h = next_ch;
            self.coarse_qx = next_cqx;
            self.coarse_qz = next_cqz;
            self.coarse_body_mask = next_cmask;
            self.coarse_origin_x = new_cox;
            self.coarse_origin_z = new_coz;
        }
        if let Some(cbed) = new_coarse_bed {
            if cbed.len() == clen {
                self.coarse_bed_y.copy_from_slice(cbed);
            }
        }
        if let Some(cbs) = new_coarse_base_surface {
            if cbs.len() == clen {
                self.coarse_base_surface_y.copy_from_slice(cbs);
            }
        } else {
            self.coarse_base_surface_y.fill(sea_level);
        }
        let half_cstep = (COARSE_STEP as f32) * 0.5;
        for i in 0..clen {
            let was_ocean = self.coarse_body_mask[i] == 2;
            let chas_w = coarse_water_present.is_some_and(|w| w[i] != 0)
                || (coarse_water_present.is_none() && self.coarse_bed_y[i] < sea_level - 0.1);
            let cis_ocean = coarse_water_present.is_some_and(|w| w[i] == 2)
                || (coarse_water_present.is_none() && chas_w);
            self.coarse_body_mask[i] = if cis_ocean {
                2
            } else if chas_w {
                1
            } else {
                0
            };
            let cbase = if cis_ocean {
                sea_level
            } else {
                self.coarse_base_surface_y[i]
            };
            if cis_ocean && (!was_ocean || self.coarse_h[i] <= self.coarse_bed_y[i] + 0.005) {
                if let Some(a) = self.ambient {
                    if self.coarse_bed_y[i] < a.mean_sea {
                        let nx = (i / COARSE_SIZE) as i32;
                        let nz = (i % COARSE_SIZE) as i32;
                        let p = Vec2::new(
                            (self.coarse_origin_x + nx * COARSE_STEP) as f32 + half_cstep,
                            (self.coarse_origin_z + nz * COARSE_STEP) as f32 + half_cstep,
                        );
                        self.coarse_h[i] = a.mid_h(p).max(self.coarse_bed_y[i]);
                        let q = a.mid_flux(p, COARSE_STEP as f32);
                        self.coarse_qx[i] = q.x;
                        self.coarse_qz[i] = q.y;
                    } else {
                        self.coarse_h[i] = cbase.max(self.coarse_bed_y[i]);
                    }
                } else {
                    self.coarse_h[i] = cbase.max(self.coarse_bed_y[i]);
                }
            } else if chas_w && self.coarse_h[i] <= self.coarse_bed_y[i] + 0.005 {
                self.coarse_h[i] = cbase.max(self.coarse_bed_y[i]);
            } else if !chas_w {
                self.coarse_h[i] = self.coarse_bed_y[i];
                self.coarse_qx[i] = 0.0;
                self.coarse_qz[i] = 0.0;
            }
        }

        // Newly scrolled-in or newly woken fine ocean cells inherit bilinearly interpolated Tier 2 (h, qx, qz)
        // + ambient fine chop so waves cross tier boundaries and chunks wake up without plops/scattering.
        {
            let fsx = self.size_x as i32;
            let fsz = self.size_z as i32;
            let cs = COARSE_SIZE as i32;
            let step = COARSE_STEP as f32;
            let scrolled = dx != 0 || dz != 0;
            for nx in 0..fsx {
                for nz in 0..fsz {
                    let ox = nx + dx;
                    let oz = nz + dz;
                    let is_scrolled_in = scrolled && (ox < 0 || ox >= fsx || oz < 0 || oz >= fsz);
                    let idx = self.fine_idx((nx as u32) as usize, (nz as u32) as usize);
                    if !is_scrolled_in && !fine_needs_sync[idx] {
                        continue;
                    }
                    let role = self.cell_role[idx];
                    if role == 3 && self.bed_y[idx] < self.base_surface_y[idx] {
                        let wx = (self.origin_x + nx) as f32;
                        let wz = (self.origin_z + nz) as f32;
                        let static_depth = (self.base_surface_y[idx] - self.bed_y[idx]).clamp(0.0, 1.0);
                        let harbor_w = ((self.land_dist[idx] as f32 - 4.0) / 10.0).clamp(0.0, 1.0);
                        let wake_amp_scale = static_depth * harbor_w;
                        let fx = ((wx - self.coarse_origin_x as f32) / step) - 0.5;
                        let fz = ((wz - self.coarse_origin_z as f32) / step) - 0.5;
                        let x0 = (fx.floor() as i32).clamp(0, cs - 2);
                        let z0 = (fz.floor() as i32).clamp(0, cs - 2);
                        let tx = (fx - x0 as f32).clamp(0.0, 1.0);
                        let tz = (fz - z0 as f32).clamp(0.0, 1.0);
                        let c00 = Self::coarse_idx(x0 as usize, z0 as usize);
                        let c10 = Self::coarse_idx((x0 + 1) as usize, z0 as usize);
                        let c01 = Self::coarse_idx(x0 as usize, (z0 + 1) as usize);
                        let c11 = Self::coarse_idx((x0 + 1) as usize, (z0 + 1) as usize);
                        if self.coarse_body_mask[c00] != 0
                            && self.coarse_body_mask[c10] != 0
                            && self.coarse_body_mask[c01] != 0
                            && self.coarse_body_mask[c11] != 0
                        {
                            let h0 = self.coarse_h[c00] + (self.coarse_h[c10] - self.coarse_h[c00]) * tx;
                            let h1 = self.coarse_h[c01] + (self.coarse_h[c11] - self.coarse_h[c01]) * tx;
                            let mut h_init = h0 + (h1 - h0) * tz;
                            if let Some(a) = self.ambient {
                                let p = Vec2::new(wx, wz);
                                let (chop, fine_q) = a.chop_and_fine_flux(p, 1.0);
                                h_init += chop;
                                self.qx[idx] = fine_q.x * wake_amp_scale;
                                self.qz[idx] = fine_q.y * wake_amp_scale;
                            }
                            let base_y = self.base_surface_y[idx];
                            if wake_amp_scale < 1.0 {
                                h_init = base_y + (h_init - base_y) * wake_amp_scale;
                            }
                            self.h[idx] = h_init.max(self.bed_y[idx]);
                        } else if let Some(a) = self.ambient {
                            let p = Vec2::new(wx, wz);
                            let (mut h_init, fine_q) = a.fine_h_and_flux(p, 1.0);
                            let base_y = self.base_surface_y[idx];
                            if wake_amp_scale < 1.0 {
                                h_init = base_y + (h_init - base_y) * wake_amp_scale;
                            }
                            self.h[idx] = h_init.max(self.bed_y[idx]);
                            self.qx[idx] = fine_q.x * wake_amp_scale;
                            self.qz[idx] = fine_q.y * wake_amp_scale;
                        }
                    }
                }
            }
        }
        self.has_coarse_water = self.coarse_body_mask.iter().any(|&m| m != 0);
        self.has_fine_water = self.cell_role.iter().any(|&r| r != 0);
    }

    /// Classifies connected water bodies via 4-neighbor BFS when Java does not pass `cell_role`:
    /// - `3`: open ocean (touches edge or >=180 cells or `water_present == 2`)
    /// - `2`: enclosed pond/lake (`24..179` cells)
    /// - `1`: `shore_mask` (dry cells within 20 blocks of `2`/`3` and `bed_y <= base + 3.0`)
    /// - `0`: outside basin / tiny puddle
    fn classify_bodies(&mut self, water_present: Option<&[u8]>, sea_level: f32) {
        let sx = self.size_x as usize;
        let sz = self.size_z as usize;
        let len = sx * sz;
        self.cell_role.fill(0);
        let mut visited = vec![false; len];
        let mut queue = Vec::with_capacity(256);

        let is_water = |i: usize| -> bool {
            if let Some(wp) = water_present {
                wp[i] != 0
            } else {
                self.bed_y[i] < sea_level - 0.1
            }
        };

        for start in 0..len {
            if visited[start] || !is_water(start) {
                continue;
            }
            visited[start] = true;
            queue.clear();
            queue.push(start);
            let mut touches_edge = false;
            let mut has_ocean_biome = false;
            let mut head = 0;

            while head < queue.len() {
                let u = queue[head];
                head += 1;
                if let Some(wp) = water_present {
                    if wp[u] == 2 {
                        has_ocean_biome = true;
                    }
                }
                let ux = u / sz;
                let uz = u % sz;
                if ux == 0 || ux + 1 == sx || uz == 0 || uz + 1 == sz {
                    touches_edge = true;
                }
                let neighbors = [
                    if ux > 0 {
                        Some((ux - 1) * sz + uz)
                    } else {
                        None
                    },
                    if ux + 1 < sx {
                        Some((ux + 1) * sz + uz)
                    } else {
                        None
                    },
                    if uz > 0 {
                        Some(ux * sz + (uz - 1))
                    } else {
                        None
                    },
                    if uz + 1 < sz {
                        Some(ux * sz + (uz + 1))
                    } else {
                        None
                    },
                ];
                for v in neighbors.into_iter().flatten() {
                    if !visited[v] && is_water(v) {
                        visited[v] = true;
                        queue.push(v);
                    }
                }
            }

            let cls = if water_present.is_some() {
                if has_ocean_biome {
                    3
                } else if queue.len() >= 24 {
                    2
                } else {
                    0
                }
            } else if touches_edge || queue.len() >= 180 {
                3
            } else if queue.len() >= 24 {
                2
            } else {
                0
            };
            for &cell in &queue {
                self.cell_role[cell] = cls;
            }
        }

        // Expand shore_mask (role = 1) onto dry land up to 20 blocks from active water
        let mut shore_q: Vec<(usize, u8)> = Vec::new();
        for i in 0..len {
            if self.cell_role[i] >= 2 {
                shore_q.push((i, 0));
            }
        }
        let mut sh_head = 0;
        while sh_head < shore_q.len() {
            let (u, dist) = shore_q[sh_head];
            sh_head += 1;
            if dist >= 20 {
                continue;
            }
            let ux = u / sz;
            let uz = u % sz;
            let base = self.base_surface_y[u];
            let neighbors = [
                if ux > 0 {
                    Some((ux - 1) * sz + uz)
                } else {
                    None
                },
                if ux + 1 < sx {
                    Some((ux + 1) * sz + uz)
                } else {
                    None
                },
                if uz > 0 {
                    Some(ux * sz + (uz - 1))
                } else {
                    None
                },
                if uz + 1 < sz {
                    Some(ux * sz + (uz + 1))
                } else {
                    None
                },
            ];
            for v in neighbors.into_iter().flatten() {
                if self.cell_role[v] == 0 && !is_water(v) && self.bed_y[v] <= base + 3.0 {
                    self.cell_role[v] = 1;
                    self.base_surface_y[v] = base;
                    shore_q.push((v, dist + 1));
                }
            }
        }
    }

    /// Smooths submerged shallow `role == 3` shelf steps (`base - 1.5 <= bed < base`)
    /// so waves shoal smoothly without sinking dry `role == 1` sand below solid block tops.
    fn soften_beach_ramp(&mut self) {
        let sx = self.size_x as u32;
        let sz = self.size_z as u32;
        let orig_bed = self.bed_y.clone();
        for x in 1..(sx - 1) {
            for z in 1..(sz - 1) {
                let idx = self.fine_idx((x) as usize, (z) as usize);
                if self.cell_role[idx] != 3 {
                    continue;
                }
                let base = self.base_surface_y[idx];
                let b = orig_bed[idx];
                if b >= base || b < base - 1.5 {
                    continue;
                }
                let mut sum = b * 2.0;
                let mut wsum = 2.0f32;
                let nbrs = [
                    self.fine_idx((x - 1) as usize, (z) as usize),
                    self.fine_idx((x + 1) as usize, (z) as usize),
                    self.fine_idx((x) as usize, (z - 1) as usize),
                    self.fine_idx((x) as usize, (z + 1) as usize),
                ];
                for nidx in nbrs {
                    if self.cell_role[nidx] == 3 && orig_bed[nidx] < base {
                        sum += orig_bed[nidx];
                        wsum += 1.0;
                    }
                }
                self.bed_y[idx] = (sum / wsum).min(base - 0.05);
            }
        }
    }

    /// Computes derived basin fields on the 96x96 Fine grid:
    /// - `land_dist`: distance (0..=14) from `role <= 1` land/shore for harbor wave shadows
    /// - `lake_fetch`: fetch scale (0.03..=0.35) for `role == 2`, clamped to 0.35 if touching grid edge
    /// - `river_flow_x/z`: downstream unit vector on `role == 4` toward ocean (`role == 3`) or channel tangent
    fn recompute_basin_derived_fields(&mut self) {
        let sx = self.size_x as u32;
        let sz = self.size_z as u32;
        let len = self.shape.usize();

        // 1. land_dist BFS
        self.land_dist.fill(14);
        let mut q: Vec<u32> = Vec::with_capacity(512);
        for x in 0..sx {
            for z in 0..sz {
                let idx = self.fine_idx((x) as usize, (z) as usize);
                if self.cell_role[idx] <= 1 {
                    self.land_dist[idx] = 0;
                    q.push(x * sz + z);
                }
            }
        }
        let mut head = 0;
        while head < q.len() {
            let packed = q[head];
            head += 1;
            let ux = packed / sz;
            let uz = packed % sz;
            let uidx = self.fine_idx((ux) as usize, (uz) as usize);
            let d = self.land_dist[uidx];
            if d >= 14 {
                continue;
            }
            let nbrs = [
                if ux > 0 { Some((ux - 1, uz)) } else { None },
                if ux + 1 < sx { Some((ux + 1, uz)) } else { None },
                if uz > 0 { Some((ux, uz - 1)) } else { None },
                if uz + 1 < sz { Some((ux, uz + 1)) } else { None },
            ];
            for (nx, nz) in nbrs.into_iter().flatten() {
                let nidx = self.fine_idx((nx) as usize, (nz) as usize);
                if self.land_dist[nidx] > d + 1 {
                    self.land_dist[nidx] = d + 1;
                    q.push(nx * sz + nz);
                }
            }
        }

        // 2. lake_fetch BFS over role == 2
        self.lake_fetch.fill(0.08);
        let mut visited = vec![false; len];
        let mut comp: Vec<usize> = Vec::with_capacity(256);
        for x in 0..sx {
            for z in 0..sz {
                let start_idx = self.fine_idx((x) as usize, (z) as usize);
                if visited[start_idx] || self.cell_role[start_idx] != 2 {
                    continue;
                }
                visited[start_idx] = true;
                q.clear();
                comp.clear();
                q.push(x * sz + z);
                comp.push(start_idx);
                let mut touches_edge = false;
                let mut qhead = 0;
                while qhead < q.len() {
                    let packed = q[qhead];
                    qhead += 1;
                    let ux = packed / sz;
                    let uz = packed % sz;
                    if ux == 0 || ux + 1 == sx || uz == 0 || uz + 1 == sz {
                        touches_edge = true;
                    }
                    let nbrs = [
                        if ux > 0 { Some((ux - 1, uz)) } else { None },
                        if ux + 1 < sx { Some((ux + 1, uz)) } else { None },
                        if uz > 0 { Some((ux, uz - 1)) } else { None },
                        if uz + 1 < sz { Some((ux, uz + 1)) } else { None },
                    ];
                    for (nx, nz) in nbrs.into_iter().flatten() {
                        let nidx = self.fine_idx((nx) as usize, (nz) as usize);
                        if !visited[nidx] && self.cell_role[nidx] == 2 {
                            visited[nidx] = true;
                            q.push(nx * sz + nz);
                            comp.push(nidx);
                        }
                    }
                }
                let fetch = if touches_edge {
                    0.35
                } else {
                    0.03 + 0.32 * ((comp.len() as f32 - 24.0) / 376.0).clamp(0.0, 1.0)
                };
                for &cidx in &comp {
                    self.lake_fetch[cidx] = fetch;
                }
            }
        }

        // 3. river_flow_x/z via BFS distance-to-ocean on role == 4
        self.river_flow_x.fill(0.0);
        self.river_flow_z.fill(0.0);
        let mut ocean_dist = vec![u16::MAX; len];
        q.clear();
        for x in 0..sx {
            for z in 0..sz {
                let idx = self.fine_idx((x) as usize, (z) as usize);
                if self.cell_role[idx] == 3 {
                    ocean_dist[idx] = 0;
                    q.push(x * sz + z);
                }
            }
        }
        let mut rhead = 0;
        while rhead < q.len() {
            let packed = q[rhead];
            rhead += 1;
            let ux = packed / sz;
            let uz = packed % sz;
            let uidx = self.fine_idx((ux) as usize, (uz) as usize);
            let d = ocean_dist[uidx];
            let nbrs = [
                if ux > 0 { Some((ux - 1, uz)) } else { None },
                if ux + 1 < sx { Some((ux + 1, uz)) } else { None },
                if uz > 0 { Some((ux, uz - 1)) } else { None },
                if uz + 1 < sz { Some((ux, uz + 1)) } else { None },
            ];
            for (nx, nz) in nbrs.into_iter().flatten() {
                let nidx = self.fine_idx((nx) as usize, (nz) as usize);
                if self.cell_role[nidx] == 4 && ocean_dist[nidx] > d.saturating_add(1) {
                    ocean_dist[nidx] = d + 1;
                    q.push(nx * sz + nz);
                }
            }
        }
        for x in 1..(sx - 1) {
            for z in 1..(sz - 1) {
                let idx = self.fine_idx((x) as usize, (z) as usize);
                if self.cell_role[idx] != 4 {
                    continue;
                }
                let imx = self.fine_idx((x - 1) as usize, (z) as usize);
                let ipx = self.fine_idx((x + 1) as usize, (z) as usize);
                let imz = self.fine_idx((x) as usize, (z - 1) as usize);
                let ipz = self.fine_idx((x) as usize, (z + 1) as usize);
                let mut fx = 0.0f32;
                let mut fz = 0.0f32;
                if ocean_dist[idx] < u16::MAX {
                    let cur = ocean_dist[idx] as f32;
                    let dmx = if ocean_dist[imx] < u16::MAX { ocean_dist[imx] as f32 } else { cur };
                    let dpx = if ocean_dist[ipx] < u16::MAX { ocean_dist[ipx] as f32 } else { cur };
                    let dmz = if ocean_dist[imz] < u16::MAX { ocean_dist[imz] as f32 } else { cur };
                    let dpz = if ocean_dist[ipz] < u16::MAX { ocean_dist[ipz] as f32 } else { cur };
                    fx = dmx - dpx;
                    fz = dmz - dpz;
                }
                if fx * fx + fz * fz < 1e-4 {
                    // No ocean mouth in view: flow tangent to channel banks (perpendicular to land_dist grad)
                    let lx = (self.land_dist[ipx] as f32) - (self.land_dist[imx] as f32);
                    let lz = (self.land_dist[ipz] as f32) - (self.land_dist[imz] as f32);
                    fx = -lz;
                    fz = lx;
                    if fx + fz * 0.3 < 0.0 {
                        fx = -fx;
                        fz = -fz;
                    }
                }
                let v = Vec2::new(fx, fz).normalize_or_zero();
                self.river_flow_x[idx] = v.x;
                self.river_flow_z[idx] = v.y;
            }
        }

        // 4. Priority-Flood 5-sided cup spill_y computation (only on terrain/origin updates)
        const MIN_CUP_RIM: f32 = 0.25;
        let mut flood_vis = vec![false; len];
        let mut heap: BinaryHeap<Reverse<(OrdF32, usize)>> = BinaryHeap::with_capacity(512);
        for x in 0..sx {
            for z in 0..sz {
                let idx = self.fine_idx(x as usize, z as usize);
                if x == 0 || x == sx - 1 || z == 0 || z == sz - 1 || self.cell_role[idx] >= 2 {
                    flood_vis[idx] = true;
                    let b = self.bed_y[idx];
                    self.spill_y[idx] = b;
                    heap.push(Reverse((OrdF32(b), idx)));
                }
            }
        }
        let sz_u = sz as usize;
        while let Some(Reverse((OrdF32(elev), u))) = heap.pop() {
            let ux = u / sz_u;
            let uz = u % sz_u;
            let nbrs = [
                if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
            ];
            for v in nbrs.into_iter().flatten() {
                if !flood_vis[v] {
                    flood_vis[v] = true;
                    let sy = elev.max(self.bed_y[v]);
                    self.spill_y[v] = sy;
                    heap.push(Reverse((OrdF32(sy), v)));
                }
            }
        }
        // Attenuate near-shore cup spill_y within 2 blocks of role >= 2 water so raised trapped_y
        // depressions cannot pull the mesh above the damped shoreline plane and clip through sand.
        let mut water_dist = vec![u8::MAX; len];
        let mut wq: Vec<usize> = Vec::with_capacity(256);
        for (i, &r) in self.cell_role.iter().enumerate() {
            if r >= 2 {
                water_dist[i] = 0;
                wq.push(i);
            }
        }
        let mut whead = 0;
        while whead < wq.len() {
            let u = wq[whead];
            whead += 1;
            let d = water_dist[u];
            if d >= 2 {
                continue;
            }
            let ux = u / sz_u;
            let uz = u % sz_u;
            let nbrs = [
                if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
            ];
            for v in nbrs.into_iter().flatten() {
                if self.cell_role[v] == 1 && water_dist[v] > d + 1 {
                    water_dist[v] = d + 1;
                    wq.push(v);
                }
            }
        }
        for i in 0..len {
            let b = self.bed_y[i];
            if self.cell_role[i] == 1 && water_dist[i] <= 2 {
                let base_cap = self.base_surface_y[i].max(b);
                let cap_y = if water_dist[i] <= 1 {
                    base_cap
                } else {
                    base_cap + 0.35 * (self.spill_y[i] - base_cap).max(0.0)
                };
                self.spill_y[i] = self.spill_y[i].min(cap_y);
            }
            if self.cell_role[i] != 1 || self.spill_y[i] < b + MIN_CUP_RIM {
                self.spill_y[i] = b;
                self.trapped_y[i] = b;
                self.cup_fill_vol[i] = 0.0;
            } else {
                self.trapped_y[i] = self.trapped_y[i].clamp(b, self.spill_y[i]);
            }
        }

        // 5. Separate coastal storm aprons from basin spout/channel aprons
        //    is_coastal_apron = role == 1 && ocean_reachable && !basin_apron
        let mut ocean_reach = vec![false; len];
        let mut basin_apron = vec![false; len];
        let mut oq: Vec<usize> = Vec::with_capacity(256);
        let mut bq: Vec<usize> = Vec::with_capacity(256);
        for (i, &r) in self.cell_role.iter().enumerate() {
            if r == 3 {
                ocean_reach[i] = true;
                oq.push(i);
            } else if r == 2 {
                basin_apron[i] = true;
                bq.push(i);
            }
        }
        let mut ohead = 0;
        while ohead < oq.len() {
            let u = oq[ohead];
            ohead += 1;
            let ux = u / sz_u;
            let uz = u % sz_u;
            let nbrs = [
                if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
            ];
            for v in nbrs.into_iter().flatten() {
                if self.cell_role[v] == 1 && !ocean_reach[v] {
                    ocean_reach[v] = true;
                    oq.push(v);
                }
            }
        }
        let mut bhead = 0;
        while bhead < bq.len() {
            let u = bq[bhead];
            bhead += 1;
            let ux = u / sz_u;
            let uz = u % sz_u;
            let nbrs = [
                if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
            ];
            for v in nbrs.into_iter().flatten() {
                if self.cell_role[v] == 1 && !basin_apron[v] {
                    basin_apron[v] = true;
                    bq.push(v);
                }
            }
        }
        for i in 0..len {
            self.is_coastal_apron[i] = self.cell_role[i] == 1 && ocean_reach[i] && !basin_apron[i];
            let mut spout_edge = false;
            if self.cell_role[i] == 1 && basin_apron[i] && !ocean_reach[i] {
                let ux = i / sz_u;
                let uz = i % sz_u;
                let nbrs = [
                    if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                    if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                    if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                    if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
                ];
                for v in nbrs.into_iter().flatten() {
                    if self.cell_role[v] == 0
                        && self.water_present[v] == 0
                        && self.bed_y[v] <= self.bed_y[i] + 0.05
                    {
                        spout_edge = true;
                        break;
                    }
                }
            }
            self.is_spout_edge[i] = spout_edge;
        }

        // 6. Minimax H_spill (basin_spill_y) per role == 2 component via outward Priority-Flood
        //    Wet role == 0 cells are treated as impassable (+INF); grid edges are never automatic sinks.
        self.basin_spill_y.fill(64.0);
        self.has_open_spout.fill(false);
        let mut comp_id = vec![-1i32; len];
        let mut comp_cells: Vec<usize> = Vec::with_capacity(256);
        let mut next_comp = 0i32;
        let mut dijkstra_vis = vec![0i32; len];
        let mut stamp = 0i32;

        for start in 0..len {
            if self.cell_role[start] != 2 || comp_id[start] >= 0 {
                continue;
            }
            let cid = next_comp;
            next_comp += 1;
            comp_id[start] = cid;
            comp_cells.clear();
            comp_cells.push(start);
            let mut chead = 0;
            while chead < comp_cells.len() {
                let u = comp_cells[chead];
                chead += 1;
                let ux = u / sz_u;
                let uz = u % sz_u;
                let nbrs = [
                    if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                    if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                    if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                    if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
                ];
                for v in nbrs.into_iter().flatten() {
                    if self.cell_role[v] == 2 && comp_id[v] < 0 {
                        comp_id[v] = cid;
                        comp_cells.push(v);
                    }
                }
            }

            let mut min_dry_rim = f32::INFINITY;
            let mut comp_max_h = -f32::INFINITY;
            stamp += 1;
            heap.clear();

            for &u in &comp_cells {
                comp_max_h = comp_max_h.max(self.h[u]);
                let ux = u / sz_u;
                let uz = u % sz_u;
                let nbrs = [
                    if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                    if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                    if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                    if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
                ];
                for v in nbrs.into_iter().flatten() {
                    if self.cell_role[v] == 0 && self.water_present[v] == 0 {
                        min_dry_rim = min_dry_rim.min(self.bed_y[v]);
                    } else if self.cell_role[v] == 1 && dijkstra_vis[v] != stamp {
                        dijkstra_vis[v] = stamp;
                        heap.push(Reverse((OrdF32(self.bed_y[v]), v)));
                    }
                }
            }

            let mut escape_minimax = f32::INFINITY;
            let mut min_apron_dry_rim = f32::INFINITY;
            while let Some(Reverse((OrdF32(elev), u))) = heap.pop() {
                if elev >= min_dry_rim {
                    break;
                }
                let ux = u / sz_u;
                let uz = u % sz_u;
                let nbrs = [
                    if ux > 0 { Some((ux - 1) * sz_u + uz) } else { None },
                    if ux + 1 < sx as usize { Some((ux + 1) * sz_u + uz) } else { None },
                    if uz > 0 { Some(ux * sz_u + (uz - 1)) } else { None },
                    if uz + 1 < sz_u { Some(ux * sz_u + (uz + 1)) } else { None },
                ];
                let mut escaped = false;
                for v in nbrs.into_iter().flatten() {
                    let vr = self.cell_role[v];
                    if vr >= 2 && comp_id[v] != cid {
                        escape_minimax = elev.max(self.bed_y[v]);
                        escaped = true;
                        break;
                    } else if vr == 0 && self.water_present[v] == 0 {
                        if self.bed_y[v] <= self.bed_y[u] + 0.05 {
                            escape_minimax = elev;
                            escaped = true;
                            break;
                        } else {
                            min_apron_dry_rim = min_apron_dry_rim.min(self.bed_y[v]);
                        }
                    } else if vr == 1 && dijkstra_vis[v] != stamp {
                        dijkstra_vis[v] = stamp;
                        heap.push(Reverse((OrdF32(elev.max(self.bed_y[v])), v)));
                    }
                }
                if escaped {
                    break;
                }
            }

            let effective_dry_rim = min_dry_rim.min(min_apron_dry_rim);
            let (spill, open_spout) = if escape_minimax < effective_dry_rim - 0.01 {
                (escape_minimax, true)
            } else if effective_dry_rim < f32::INFINITY {
                (effective_dry_rim, false)
            } else {
                (comp_max_h, false)
            };

            for &u in &comp_cells {
                self.basin_spill_y[u] = spill;
                self.has_open_spout[u] = open_spout;
            }
        }
    }

    pub fn modify_water(&mut self, world_x: f32, world_z: f32, delta_volume: f32) -> f32 {
        if !self.initialized {
            return 0.0;
        }
        let gx = (world_x.floor() as i32) - self.origin_x;
        let gz = (world_z.floor() as i32) - self.origin_z;
        if gx < 0 || gz < 0 || gx >= self.size_x as i32 || gz >= self.size_z as i32 {
            return 0.0;
        }
        let idx = self.fine_idx((gx as u32) as usize, (gz as u32) as usize);
        if self.cell_role[idx] == 0 {
            return 0.0;
        }
        let sx = self.size_x as usize;
        let sz = self.size_z as usize;
        if self.cell_role[idx] == 2 {
            let bed = self.bed_y[idx];
            if delta_volume > 0.0 {
                let rim_y = self.basin_spill_y[idx] + if self.has_open_spout[idx] { 0.12 } else { 0.0 };
                let mut pool: Vec<usize> = Vec::with_capacity(64);
                let mut headroom = 0.0f32;
                let mut head = 0usize;
                pool.push(idx);
                while head < pool.len() && pool.len() < 64 {
                    let u = pool[head];
                    head += 1;
                    let u_cap = self.basin_spill_y[u] + if self.has_open_spout[u] { 0.12 } else { 0.0 };
                    headroom += (u_cap - self.h[u].max(self.bed_y[u])).max(0.0);
                    let ux = u / sz;
                    let uz = u % sz;
                    let nbrs = [
                        if ux > 0 { Some((ux - 1) * sz + uz) } else { None },
                        if ux + 1 < sx { Some((ux + 1) * sz + uz) } else { None },
                        if uz > 0 { Some(ux * sz + (uz - 1)) } else { None },
                        if uz + 1 < sz { Some(ux * sz + (uz + 1)) } else { None },
                    ];
                    for v in nbrs.into_iter().flatten() {
                        if self.cell_role[v] == 2 && !pool.contains(&v) && pool.len() < 64 {
                            pool.push(v);
                        }
                    }
                }
                while head < pool.len() {
                    let u = pool[head];
                    head += 1;
                    let u_cap = self.basin_spill_y[u] + if self.has_open_spout[u] { 0.12 } else { 0.0 };
                    headroom += (u_cap - self.h[u].max(self.bed_y[u])).max(0.0);
                }
                if !self.has_open_spout[idx] && headroom < 0.05 {
                    return 0.0;
                }
                let mut rem = if self.has_open_spout[idx] {
                    delta_volume
                } else {
                    delta_volume.min(headroom)
                };
                let mut added = 0.0f32;
                for &c in &pool {
                    if rem <= 1e-5 {
                        break;
                    }
                    let c_bed = self.bed_y[c];
                    let c_cap = self.basin_spill_y[c] + if self.has_open_spout[c] { 0.12 } else { 0.0 };
                    let old_ch = self.h[c].max(c_bed);
                    let room = (c_cap - old_ch).max(0.0);
                    let give = if self.has_open_spout[c] && c == idx {
                        rem.min((rim_y - old_ch).max(0.0).max(0.05))
                    } else {
                        rem.min(room)
                    };
                    if give > 0.0 {
                        self.h[c] = old_ch + give;
                        rem -= give;
                        added += give;
                        let wx = self.origin_x + (c / sz) as i32;
                        let wz = self.origin_z + (c % sz) as i32;
                        let d = self.h[c] - self.base_surface_y[c];
                        if d.abs() >= 0.01 {
                            self.persisted_cell_deltas.insert((wx, wz), d);
                        } else {
                            self.persisted_cell_deltas.remove(&(wx, wz));
                        }
                    }
                }
                if added < 0.05 {
                    return 0.0;
                }
                return added;
            } else if delta_volume < 0.0 {
                // Bounded BFS over up to 32 connected wet role == 2 cells to verify enough water exists
                let req = -delta_volume;
                let mut pool: Vec<usize> = Vec::with_capacity(32);
                let mut avail_sum = 0.0f32;
                let mut head = 0usize;
                pool.push(idx);
                while head < pool.len() && pool.len() < 32 {
                    let u = pool[head];
                    head += 1;
                    let d = (self.h[u] - self.bed_y[u]).max(0.0);
                    avail_sum += d;
                    let ux = u / sz;
                    let uz = u % sz;
                    let nbrs = [
                        if ux > 0 { Some((ux - 1) * sz + uz) } else { None },
                        if ux + 1 < sx { Some((ux + 1) * sz + uz) } else { None },
                        if uz > 0 { Some(ux * sz + (uz - 1)) } else { None },
                        if uz + 1 < sz { Some(ux * sz + (uz + 1)) } else { None },
                    ];
                    for v in nbrs.into_iter().flatten() {
                        if self.cell_role[v] == 2
                            && self.h[v] > self.bed_y[v] + 0.005
                            && !pool.contains(&v)
                            && pool.len() < 32
                        {
                            pool.push(v);
                        }
                    }
                }
                while head < pool.len() {
                    let u = pool[head];
                    head += 1;
                    avail_sum += (self.h[u] - self.bed_y[u]).max(0.0);
                }
                if avail_sum < (req * 0.5).max(0.05) {
                    return 0.0;
                }
                let mut rem = req.min(avail_sum);
                let mut removed = 0.0f32;
                for &c in &pool {
                    if rem <= 1e-5 {
                        break;
                    }
                    let d = (self.h[c] - self.bed_y[c]).max(0.0);
                    if d > 0.0 {
                        let take = d.min(rem);
                        self.h[c] -= take;
                        rem -= take;
                        removed += take;
                        let wx = self.origin_x + (c / sz) as i32;
                        let wz = self.origin_z + (c % sz) as i32;
                        let delta = self.h[c] - self.base_surface_y[c];
                        if delta.abs() >= 0.01 {
                            self.persisted_cell_deltas.insert((wx, wz), delta);
                        } else {
                            self.persisted_cell_deltas.remove(&(wx, wz));
                        }
                    }
                }
                return -removed;
            }
            return 0.0;
        }
        let bed = self.bed_y[idx];
        let old_h = self.h[idx].max(bed);
        let new_h = (old_h + delta_volume).max(bed);
        self.h[idx] = new_h;
        new_h - old_h
    }

    pub fn sample_height(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        if !self.initialized {
            return fallback;
        }
        let gx = (world_x.floor() as i32) - self.origin_x;
        let gz = (world_z.floor() as i32) - self.origin_z;
        if gx >= 0 && gz >= 0 && gx < self.size_x as i32 && gz < self.size_z as i32 {
            let idx = self.fine_idx((gx as u32) as usize, (gz as u32) as usize);
            return self.h[idx].max(self.bed_y[idx]);
        }
        let cx = (world_x.floor() as i32 - self.coarse_origin_x).div_euclid(COARSE_STEP);
        let cz = (world_z.floor() as i32 - self.coarse_origin_z).div_euclid(COARSE_STEP);
        if cx >= 0 && cz >= 0 && cx < COARSE_SIZE as i32 && cz < COARSE_SIZE as i32 {
            let cidx = Self::coarse_idx((cx as u32) as usize, (cz as u32) as usize);
            return self.coarse_h[cidx].max(self.coarse_bed_y[cidx]);
        }
        fallback
    }

    /// Samples only actively wet water surface height (returns `fallback` on dry land/beaches/roofs).
    pub fn sample_wet_height(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        if !self.initialized {
            return fallback;
        }
        let gx = (world_x.floor() as i32) - self.origin_x;
        let gz = (world_z.floor() as i32) - self.origin_z;
        if gx >= 0 && gz >= 0 && gx < self.size_x as i32 && gz < self.size_z as i32 {
            let idx = self.fine_idx((gx as u32) as usize, (gz as u32) as usize);
            let surf_y = self.h[idx].max(self.trapped_y[idx]);
            if self.cell_role[idx] != 0 && surf_y > self.bed_y[idx] + 0.015 {
                return surf_y;
            }
            return fallback;
        }
        let cx = (world_x.floor() as i32 - self.coarse_origin_x).div_euclid(COARSE_STEP);
        let cz = (world_z.floor() as i32 - self.coarse_origin_z).div_euclid(COARSE_STEP);
        if cx >= 0 && cz >= 0 && cx < COARSE_SIZE as i32 && cz < COARSE_SIZE as i32 {
            let cidx = Self::coarse_idx((cx as u32) as usize, (cz as u32) as usize);
            if self.coarse_h[cidx] > self.coarse_bed_y[cidx] + 0.015 {
                return self.coarse_h[cidx];
            }
            return fallback;
        }
        fallback
    }

    pub fn update_macro_bed(
        &mut self,
        new_mox: i32,
        new_moz: i32,
        new_macro_bed: &[f32],
        macro_water: &[u8],
        sea_level: f32,
    ) {
        let mlen = self.macro_shape.usize();
        if new_macro_bed.len() != mlen || macro_water.len() != mlen {
            return;
        }
        let mdx = (new_mox - self.macro_origin_x) / MACRO_STEP;
        let mdz = (new_moz - self.macro_origin_z) / MACRO_STEP;
        if mdx != 0 || mdz != 0 {
            let ms = MACRO_SIZE as i32;
            let mut next_mh = new_macro_bed.to_vec();
            let mut next_mqx = vec![0.0f32; mlen];
            let mut next_mqz = vec![0.0f32; mlen];
            for nx in 0..ms {
                let ox = nx + mdx;
                if ox < 0 || ox >= ms {
                    continue;
                }
                for nz in 0..ms {
                    let oz = nz + mdz;
                    if oz < 0 || oz >= ms {
                        continue;
                    }
                    let nidx = Self::macro_idx((nx as u32) as usize, (nz as u32) as usize);
                    let oidx = Self::macro_idx((ox as u32) as usize, (oz as u32) as usize);
                    next_mh[nidx] = self.macro_h[oidx];
                    next_mqx[nidx] = self.macro_qx[oidx];
                    next_mqz[nidx] = self.macro_qz[oidx];
                }
            }
            self.macro_h = next_mh;
            self.macro_qx = next_mqx;
            self.macro_qz = next_mqz;
            self.macro_origin_x = new_mox;
            self.macro_origin_z = new_moz;
        }
        self.macro_bed_y.copy_from_slice(new_macro_bed);
        let mut any_macro = false;
        let half_mstep = (MACRO_STEP as f32) * 0.5;
        for (i, &mw) in macro_water.iter().enumerate().take(mlen) {
            let was_ocean = self.macro_body_mask[i] == 2;
            let is_ocean = mw == 2;
            self.macro_body_mask[i] = if is_ocean { 2 } else { 0 };
            if is_ocean {
                any_macro = true;
            }
            if is_ocean && (!was_ocean || self.macro_h[i] <= self.macro_bed_y[i] + 0.005) {
                if let Some(a) = self.ambient {
                    let nx = (i / MACRO_SIZE) as i32;
                    let nz = (i % MACRO_SIZE) as i32;
                    let p = Vec2::new(
                        (self.macro_origin_x + nx * MACRO_STEP) as f32 + half_mstep,
                        (self.macro_origin_z + nz * MACRO_STEP) as f32 + half_mstep,
                    );
                    self.macro_h[i] = a.macro_h(p).max(self.macro_bed_y[i]);
                    let q = a.macro_flux(p, MACRO_STEP as f32);
                    self.macro_qx[i] = q.x;
                    self.macro_qz[i] = q.y;
                } else {
                    self.macro_h[i] = sea_level.max(self.macro_bed_y[i]);
                }
            } else if !is_ocean {
                self.macro_h[i] = self.macro_bed_y[i];
                self.macro_qx[i] = 0.0;
                self.macro_qz[i] = 0.0;
            }
        }
        self.has_macro_water = any_macro;
    }

    pub fn sample_macro_bilinear(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        if !self.initialized || !self.has_macro_water {
            return fallback;
        }
        let step = MACRO_STEP as f32;
        let fx = (world_x - self.macro_origin_x as f32 - step * 0.5) / step;
        let fz = (world_z - self.macro_origin_z as f32 - step * 0.5) / step;
        let ms = MACRO_SIZE as i32;
        let x0 = (fx.floor() as i32).clamp(0, ms - 2);
        let z0 = (fz.floor() as i32).clamp(0, ms - 2);
        let tx = (fx - x0 as f32).clamp(0.0, 1.0);
        let tz = (fz - z0 as f32).clamp(0.0, 1.0);

        let i00 = Self::macro_idx((x0 as u32) as usize, (z0 as u32) as usize);
        let i10 = Self::macro_idx(((x0 + 1) as u32) as usize, (z0 as u32) as usize);
        let i01 = Self::macro_idx((x0 as u32) as usize, ((z0 + 1) as u32) as usize);
        let i11 = Self::macro_idx((x0 + 1) as usize, (z0 + 1) as usize);

        let sample = |i: usize| -> f32 {
            if self.macro_body_mask[i] != 0 {
                self.macro_h[i].max(self.macro_bed_y[i])
            } else {
                fallback
            }
        };
        let h00 = sample(i00);
        let h10 = sample(i10);
        let h01 = sample(i01);
        let h11 = sample(i11);

        let hx0 = h00 + (h10 - h00) * tx;
        let hx1 = h01 + (h11 - h01) * tx;
        hx0 + (hx1 - hx0) * tz
    }

    pub fn sample_coarse_bilinear(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        if !self.initialized || !self.has_coarse_water {
            return fallback;
        }
        let step = COARSE_STEP as f32;
        let fx = (world_x - self.coarse_origin_x as f32 - step * 0.5) / step;
        let fz = (world_z - self.coarse_origin_z as f32 - step * 0.5) / step;
        let cs = COARSE_SIZE as i32;
        let x0 = (fx.floor() as i32).clamp(0, cs - 2);
        let z0 = (fz.floor() as i32).clamp(0, cs - 2);
        let tx = (fx - x0 as f32).clamp(0.0, 1.0);
        let tz = (fz - z0 as f32).clamp(0.0, 1.0);

        let i00 = Self::coarse_idx((x0 as u32) as usize, (z0 as u32) as usize);
        let i10 = Self::coarse_idx(((x0 + 1) as u32) as usize, (z0 as u32) as usize);
        let i01 = Self::coarse_idx((x0 as u32) as usize, ((z0 + 1) as u32) as usize);
        let i11 = Self::coarse_idx((x0 + 1) as usize, (z0 + 1) as usize);

        let sample = |i: usize| -> f32 {
            if self.coarse_body_mask[i] != 0 {
                self.coarse_h[i].max(self.coarse_bed_y[i])
            } else {
                fallback
            }
        };
        let h00 = sample(i00);
        let h10 = sample(i10);
        let h01 = sample(i01);
        let h11 = sample(i11);

        let hx0 = h00 + (h10 - h00) * tx;
        let hx1 = h01 + (h11 - h01) * tx;
        hx0 + (hx1 - hx0) * tz
    }

    #[inline]
    pub fn fine_idx(&self, x: usize, z: usize) -> usize {
        x * (self.size_z as usize) + z
    }

    #[inline]
    pub fn coarse_idx(x: usize, z: usize) -> usize {
        x * COARSE_SIZE + z
    }

    #[inline]
    pub fn macro_idx(x: usize, z: usize) -> usize {
        x * MACRO_SIZE + z
    }

    pub fn contains_fine(&self, world_x: i32, world_z: i32) -> bool {
        let gx = world_x - self.origin_x;
        let gz = world_z - self.origin_z;
        gx >= 0 && gz >= 0 && gx < self.size_x as i32 && gz < self.size_z as i32
    }

    pub fn substep(
        &mut self,
        sub_dt: f32,
        sea_level: f32,
        weather: &WeatherSystem,
        sim_time: f32,
    ) {
        self.substep_with_parallel(sub_dt, sea_level, weather, sim_time, true);
    }

    pub fn substep_with_parallel(
        &mut self,
        sub_dt: f32,
        sea_level: f32,
        weather: &WeatherSystem,
        _sim_time: f32,
        allow_row_parallel: bool,
    ) {
        if !self.initialized {
            self.h.fill(sea_level);
            self.initialized = true;
        }

        let center_x = self.origin_x + (REGIONAL_SIZE as i32 / 2);
        let center_z = self.origin_z + (REGIONAL_SIZE as i32 / 2);
        let center_sample = weather.sample_regional_forcing(Vec2::new(center_x as f32, center_z as f32), sea_level);
        let rain_level = center_sample.rain;
        let thunder_level = center_sample.thunder;
        let raw_wind = center_sample.wind_3d.xz();
        let wind_dir = if raw_wind.length_squared() > 1e-4 {
            raw_wind.normalize()
        } else {
            Vec2::new(weather.base_wind_angle.cos(), weather.base_wind_angle.sin())
        };

        // Storm surge raises mean sea level (including inverse-barometer low pressure lift);
        // storm swell drives larger multi-frequency waves.
        let pressure_surge = ((1013.25 - center_sample.pressure_hpa).max(0.0)) * 0.012;
        let wind_speed = raw_wind.length();
        let wind_energy = ((wind_speed - 6.0).max(0.0) * 0.045).min(0.85);
        let wind_chop = ((wind_speed - 6.0).max(0.0) * 0.018).min(0.30);
        let surge = rain_level * 0.14 + thunder_level * 0.35 + pressure_surge;
        let swell_amp = 0.08 + rain_level * 0.35 + thunder_level * 0.85 + wind_energy;
        let chop_weight = 0.12 + thunder_level * 0.24 + wind_chop;
        let mean_sea = sea_level + surge;

        let sx = self.size_x as u32;
        let sz = self.size_z as u32;
        let base_damping = 0.99997f32;
        let perp = Vec2::new(wind_dir.y, -wind_dir.x);
        // Spectral LOD wavebands matched to each tier's Nyquist limit, with dispersion
        // omega = DEEP_WAVE_SPEED * |k| so analytical wave speed matches the PDE exactly.
        let k_macro = wind_dir * 0.06;
        let k1 = wind_dir * 0.22;
        let k2 = perp * 0.14 + wind_dir * 0.30;
        let k3 = -perp * 0.24 + wind_dir * 0.48;
        if !self.phase_initialized {
            self.phase_anchor = Vec2::new(center_x as f32, center_z as f32);
            self.phase_initialized = true;
        }
        let tau = std::f32::consts::TAU;
        self.phase_macro = (self.phase_macro + DEEP_WAVE_SPEED * k_macro.length() * sub_dt).rem_euclid(tau);
        self.phase_1 = (self.phase_1 + DEEP_WAVE_SPEED * k1.length() * sub_dt).rem_euclid(tau);
        self.phase_2 = (self.phase_2 + DEEP_WAVE_SPEED * k2.length() * sub_dt).rem_euclid(tau);
        self.phase_3 = (self.phase_3 + DEEP_WAVE_SPEED * k3.length() * sub_dt).rem_euclid(tau);

        // Single continuous world-space wave field shared by all three tiers. New / re-created /
        // scrolled grid cells are seeded from it so flying around never "spawns" fresh waves.
        let ambient = AmbientWave {
            mean_sea,
            swell_amp,
            chop_weight,
            k_macro,
            k1,
            k2,
            k3,
            k_macro_hat: k_macro.normalize_or_zero(),
            k1_hat: k1.normalize_or_zero(),
            k2_hat: k2.normalize_or_zero(),
            k3_hat: k3.normalize_or_zero(),
            phase_anchor: self.phase_anchor,
            phase_macro: self.phase_macro,
            phase_1: self.phase_1,
            phase_2: self.phase_2,
            phase_3: self.phase_3,
        };
        self.ambient = Some(ambient);
        if !self.seeded {
            self.seeded = true;
            let mhalf = (MACRO_STEP as f32) * 0.5;
            for x in 0..MACRO_SIZE as i32 {
                for z in 0..MACRO_SIZE as i32 {
                    let idx = Self::macro_idx((x as u32) as usize, (z as u32) as usize);
                    if self.macro_body_mask[idx] == 2 {
                        let p = Vec2::new(
                            (self.macro_origin_x + x * MACRO_STEP) as f32 + mhalf,
                            (self.macro_origin_z + z * MACRO_STEP) as f32 + mhalf,
                        );
                        self.macro_h[idx] = ambient.macro_h(p).max(self.macro_bed_y[idx]);
                        let q = ambient.macro_flux(p, MACRO_STEP as f32);
                        self.macro_qx[idx] = q.x;
                        self.macro_qz[idx] = q.y;
                    }
                }
            }
            let chalf = (COARSE_STEP as f32) * 0.5;
            for x in 0..COARSE_SIZE as i32 {
                for z in 0..COARSE_SIZE as i32 {
                    let idx = Self::coarse_idx((x as u32) as usize, (z as u32) as usize);
                    if self.coarse_body_mask[idx] == 2 && self.coarse_bed_y[idx] < mean_sea {
                        let p = Vec2::new(
                            (self.coarse_origin_x + x * COARSE_STEP) as f32 + chalf,
                            (self.coarse_origin_z + z * COARSE_STEP) as f32 + chalf,
                        );
                        self.coarse_h[idx] = ambient.mid_h(p).max(self.coarse_bed_y[idx]);
                        let q = ambient.mid_flux(p, COARSE_STEP as f32);
                        self.coarse_qx[idx] = q.x;
                        self.coarse_qz[idx] = q.y;
                    }
                }
            }
            for x in 0..sx {
                for z in 0..sz {
                    let idx = self.fine_idx((x) as usize, (z) as usize);
                    if self.cell_role[idx] == 3 && self.bed_y[idx] < mean_sea {
                        let p = Vec2::new(
                            (self.origin_x + x as i32) as f32,
                            (self.origin_z + z as i32) as f32,
                        );
                        self.h[idx] = ambient.fine_h(p).max(self.bed_y[idx]);
                        let q = ambient.fine_flux(p, 1.0);
                        self.qx[idx] = q.x;
                        self.qz[idx] = q.y;
                    }
                }
            }
        }

        // 0A. Step 64x64 Tier-0 map-scale macro ocean (16x16m cells = 1024x1024 blocks / 64x64 chunks)
        let ms = MACRO_SIZE as u32;
        if self.has_macro_water {
        let macro_c2 = DEEP_C2 / ((MACRO_STEP * MACRO_STEP) as f32);
        for x in 0..(ms - 1) {
            for z in 0..(ms - 1) {
                let idx = Self::macro_idx((x) as usize, (z) as usize);
                let idx_px = Self::macro_idx((x + 1) as usize, (z) as usize);
                let idx_pz = Self::macro_idx((x) as usize, (z + 1) as usize);

                if self.macro_body_mask[idx] == 0 || self.macro_body_mask[idx_px] == 0 {
                    self.macro_qx[idx] = 0.0;
                } else {
                    let dh_dx = self.macro_h[idx_px] - self.macro_h[idx];
                    self.macro_qx[idx] =
                        (self.macro_qx[idx] - sub_dt * macro_c2 * dh_dx) * base_damping;
                }

                if self.macro_body_mask[idx] == 0 || self.macro_body_mask[idx_pz] == 0 {
                    self.macro_qz[idx] = 0.0;
                } else {
                    let dh_dz = self.macro_h[idx_pz] - self.macro_h[idx];
                    self.macro_qz[idx] =
                        (self.macro_qz[idx] - sub_dt * macro_c2 * dh_dz) * base_damping;
                }
            }
        }

        let half_mstep = (MACRO_STEP as f32) * 0.5;
        // Sample weather forcing on a 17x17 coarse grid (stride 4 = 64m) instead of 64x64 per substep
        const WG_N: usize = 17;
        let mut wg_surge = [0.0f32; WG_N * WG_N];
        let mut wg_amp = [1.0f32; WG_N * WG_N];
        let swell_den = swell_amp.max(0.08);
        for gx in 0..WG_N {
            let mx = (gx * 4).min(MACRO_SIZE - 1);
            let wx = (self.macro_origin_x + mx as i32 * MACRO_STEP) as f32 + half_mstep;
            for gz in 0..WG_N {
                let mz = (gz * 4).min(MACRO_SIZE - 1);
                let wz = (self.macro_origin_z + mz as i32 * MACRO_STEP) as f32 + half_mstep;
                let cell_w = weather.sample_regional_forcing(Vec2::new(wx, wz), sea_level);
                let gi = gx * WG_N + gz;
                wg_surge[gi] = ((1013.25 - cell_w.pressure_hpa).max(0.0)) * 0.012
                    + (cell_w.rain - rain_level) * 0.12
                    + (cell_w.thunder - thunder_level) * 0.30;
                wg_amp[gi] = ((0.08 + cell_w.rain * 0.35 + cell_w.thunder * 0.85) / swell_den)
                    .clamp(0.4, 2.2);
            }
        }
        let sample_wg = |x: u32, z: u32| -> (f32, f32) {
            let fx = (x as f32) * 0.25;
            let fz = (z as f32) * 0.25;
            let gx0 = (fx as usize).min(WG_N - 2);
            let gz0 = (fz as usize).min(WG_N - 2);
            let tx = (fx - gx0 as f32).clamp(0.0, 1.0);
            let tz = (fz - gz0 as f32).clamp(0.0, 1.0);
            let i00 = gx0 * WG_N + gz0;
            let i10 = (gx0 + 1) * WG_N + gz0;
            let i01 = gx0 * WG_N + (gz0 + 1);
            let i11 = (gx0 + 1) * WG_N + (gz0 + 1);
            let s0 = wg_surge[i00] + (wg_surge[i10] - wg_surge[i00]) * tx;
            let s1 = wg_surge[i01] + (wg_surge[i11] - wg_surge[i01]) * tx;
            let a0 = wg_amp[i00] + (wg_amp[i10] - wg_amp[i00]) * tx;
            let a1 = wg_amp[i01] + (wg_amp[i11] - wg_amp[i01]) * tx;
            (s0 + (s1 - s0) * tz, a0 + (a1 - a0) * tz)
        };
        for x in 0..ms {
            for z in 0..ms {
                let idx = Self::macro_idx((x) as usize, (z) as usize);
                let edge_dist = x.min(ms - 1 - x).min(z).min(ms - 1 - z);
                let wx = (self.macro_origin_x + x as i32 * MACRO_STEP) as f32 + half_mstep;
                let wz = (self.macro_origin_z + z as i32 * MACRO_STEP) as f32 + half_mstep;
                let p = Vec2::new(wx, wz);

                if self.macro_body_mask[idx] == 0 {
                    self.macro_h[idx] = self.macro_bed_y[idx];
                    self.macro_qx[idx] = 0.0;
                    self.macro_qz[idx] = 0.0;
                } else if edge_dist <= 1 {
                    let taper = surge_taper(edge_dist, 1, 6);
                    let (cell_surge, _) = sample_wg(x, z);
                    let (eta_m, target_q) = ambient.macro_offset_and_flux(p, MACRO_STEP as f32);
                    let target = sea_level + (surge + cell_surge) * taper + eta_m;
                    self.macro_h[idx] = target.max(self.macro_bed_y[idx]);
                    self.macro_qx[idx] = target_q.x;
                    self.macro_qz[idx] = target_q.y;
                } else {
                    let idx_mx = Self::macro_idx((x - 1) as usize, (z) as usize);
                    let idx_mz = Self::macro_idx((x) as usize, (z - 1) as usize);
                    let div_q = (self.macro_qx[idx] - self.macro_qx[idx_mx])
                        + (self.macro_qz[idx] - self.macro_qz[idx_mz]);
                    let mut h_new = self.macro_h[idx] - sub_dt * div_q;
                    let mut total_surge = surge;
                    if self.macro_body_mask[idx] == 2 {
                        let taper = surge_taper(edge_dist, 1, 6);
                        let (cell_surge, local_amp_scale) = sample_wg(x, z);
                        total_surge = (surge + cell_surge) * taper;
                        let (eta_m, base_q) = ambient.macro_offset_and_flux(p, MACRO_STEP as f32);
                        let target = sea_level + total_surge + eta_m * local_amp_scale;
                        let target_q = base_q * local_amp_scale;
                        let rate = if edge_dist <= 4 {
                            (0.16 * (5 - edge_dist) as f32 * sub_dt * 8.0).min(0.55)
                        } else {
                            (0.35 * sub_dt).min(0.12)
                        };
                        h_new += (target - h_new) * rate;
                        self.macro_qx[idx] += (target_q.x - self.macro_qx[idx]) * rate;
                        self.macro_qz[idx] += (target_q.y - self.macro_qz[idx]) * rate;
                    }
                    let bed = self.macro_bed_y[idx];
                    let cap = (sea_level + total_surge + 3.2).max(bed);
                    self.macro_h[idx] = h_new.max(bed).min(cap);
                }
            }
        }
        }

        // 0B. Step 64x64 Tier-1 mid-range coastal grid (4x4m cells = 256x256 blocks / 16x16 chunks),
        // nested directly into the 1024x1024 macro ocean at its outer boundary.
        let cs = COARSE_SIZE as u32;
        if self.has_coarse_water {
        let coarse_inv_dx2 = 1.0 / ((COARSE_STEP * COARSE_STEP) as f32);
        for x in 0..(cs - 1) {
            for z in 0..(cs - 1) {
                let idx = Self::coarse_idx((x) as usize, (z) as usize);
                let idx_px = Self::coarse_idx((x + 1) as usize, (z) as usize);
                let idx_pz = Self::coarse_idx((x) as usize, (z + 1) as usize);

                if self.coarse_body_mask[idx] == 0 || self.coarse_body_mask[idx_px] == 0 {
                    self.coarse_qx[idx] = 0.0;
                } else {
                    let bar_x = self.coarse_bed_y[idx].max(self.coarse_bed_y[idx_px]);
                    let depth_x = (self.coarse_h[idx].max(self.coarse_h[idx_px]) - bar_x).max(0.0);
                    if depth_x <= 0.01 {
                        self.coarse_qx[idx] = 0.0;
                    } else {
                        let dh_dx = self.coarse_h[idx_px] - self.coarse_h[idx];
                        let c2_phys = 4.0 + (DEEP_C2 - 4.0) * ((depth_x - 0.05) / 3.95).clamp(0.0, 1.0);
                        let coarse_c2 = c2_phys * coarse_inv_dx2;
                        let damp = if depth_x < 1.5 { 0.990 + 0.010 * (depth_x / (depth_x + 0.45)).clamp(0.0, 1.0) } else { 1.0 };
                        self.coarse_qx[idx] = (self.coarse_qx[idx] - sub_dt * coarse_c2 * dh_dx)
                            * base_damping
                            * damp;
                    }
                }

                if self.coarse_body_mask[idx] == 0 || self.coarse_body_mask[idx_pz] == 0 {
                    self.coarse_qz[idx] = 0.0;
                } else {
                    let bar_z = self.coarse_bed_y[idx].max(self.coarse_bed_y[idx_pz]);
                    let depth_z = (self.coarse_h[idx].max(self.coarse_h[idx_pz]) - bar_z).max(0.0);
                    if depth_z <= 0.01 {
                        self.coarse_qz[idx] = 0.0;
                    } else {
                        let dh_dz = self.coarse_h[idx_pz] - self.coarse_h[idx];
                        let c2_phys = 4.0 + (DEEP_C2 - 4.0) * ((depth_z - 0.05) / 3.95).clamp(0.0, 1.0);
                        let coarse_c2 = c2_phys * coarse_inv_dx2;
                        let damp = if depth_z < 1.5 { 0.990 + 0.010 * (depth_z / (depth_z + 0.45)).clamp(0.0, 1.0) } else { 1.0 };
                        self.coarse_qz[idx] = (self.coarse_qz[idx] - sub_dt * coarse_c2 * dh_dz)
                            * base_damping
                            * damp;
                    }
                }
            }
        }

        let half_step = (COARSE_STEP as f32) * 0.5;
        for x in 0..cs {
            for z in 0..cs {
                let idx = Self::coarse_idx((x) as usize, (z) as usize);
                let edge_dist = x.min(cs - 1 - x).min(z).min(cs - 1 - z);
                let wx = (self.coarse_origin_x + x as i32 * COARSE_STEP) as f32 + half_step;
                let wz = (self.coarse_origin_z + z as i32 * COARSE_STEP) as f32 + half_step;
                let p = Vec2::new(wx, wz);

                if self.coarse_body_mask[idx] == 0 {
                    self.coarse_h[idx] = self.coarse_bed_y[idx];
                    self.coarse_qx[idx] = 0.0;
                    self.coarse_qz[idx] = 0.0;
                } else if edge_dist <= 1 {
                    if self.coarse_body_mask[idx] == 2 && self.coarse_bed_y[idx] < mean_sea {
                        let macro_h = self.sample_macro_bilinear(wx, wz, sea_level);
                        let (mid_wave, target_q) = ambient.mid_offset_and_flux(p, COARSE_STEP as f32);
                        self.coarse_h[idx] = (macro_h + mid_wave).max(self.coarse_bed_y[idx]);
                        self.coarse_qx[idx] = target_q.x;
                        self.coarse_qz[idx] = target_q.y;
                    } else {
                        let cbase = self.coarse_base_surface_y[idx];
                        self.coarse_h[idx] = cbase.max(self.coarse_bed_y[idx]);
                        self.coarse_qx[idx] = 0.0;
                        self.coarse_qz[idx] = 0.0;
                    }
                } else {
                    let idx_mx = Self::coarse_idx((x - 1) as usize, (z) as usize);
                    let idx_mz = Self::coarse_idx((x) as usize, (z - 1) as usize);
                    let div_q = (self.coarse_qx[idx] - self.coarse_qx[idx_mx])
                        + (self.coarse_qz[idx] - self.coarse_qz[idx_mz]);
                    let mut h_new = self.coarse_h[idx] - sub_dt * div_q;
                    if edge_dist <= 4
                        && self.coarse_body_mask[idx] == 2
                        && self.coarse_bed_y[idx] < mean_sea
                    {
                        let macro_h = self.sample_macro_bilinear(wx, wz, sea_level);
                        let (mid_wave, target_q) = ambient.mid_offset_and_flux(p, COARSE_STEP as f32);
                        let sponge = 0.16 * (5 - edge_dist) as f32;
                        let rate = (sponge * sub_dt * 8.0).min(0.55);
                        h_new += ((macro_h + mid_wave) - h_new) * rate;
                        self.coarse_qx[idx] += (target_q.x - self.coarse_qx[idx]) * rate;
                        self.coarse_qz[idx] += (target_q.y - self.coarse_qz[idx]) * rate;
                    } else if self.coarse_body_mask[idx] == 2
                        && self.coarse_bed_y[idx] < mean_sea - 2.0
                    {
                        // Deep mid-tier gently maintains the ~28m & ~19m rolling wave trains
                        // with coupled (h, q) while shallow shelves (< 2m) stay purely PDE-driven.
                        let macro_h = self.sample_macro_bilinear(wx, wz, sea_level);
                        let (mid_wave, target_q) = ambient.mid_offset_and_flux(p, COARSE_STEP as f32);
                        let rate = (0.35 * sub_dt).min(0.12);
                        h_new += ((macro_h + mid_wave) - h_new) * rate;
                        self.coarse_qx[idx] += (target_q.x - self.coarse_qx[idx]) * rate;
                        self.coarse_qz[idx] += (target_q.y - self.coarse_qz[idx]) * rate;
                    } else if self.coarse_body_mask[idx] == 1 {
                        // Enclosed lakes/rivers in coarse tier: restore toward own base_surface_y, zero surge
                        let cbase = self.coarse_base_surface_y[idx];
                        h_new += (cbase - h_new) * (0.45 * sub_dt).min(0.15);
                    }
                    let bed = self.coarse_bed_y[idx];
                    let cap_base = if self.coarse_body_mask[idx] == 2 {
                        mean_sea
                    } else {
                        self.coarse_base_surface_y[idx]
                    };
                    let cap = (cap_base + 3.2).max(bed);
                    self.coarse_h[idx] = h_new.max(bed).min(cap);
                }
            }
        }
        }

        if self.has_fine_water {
            let sx = sx as usize;
            let sz = sz as usize;
            let len = sx * sz;
            if self.scratch_h.len() != len {
                self.scratch_h.resize(len, 62.8889);
            }
            if self.scratch_qx.len() != len {
                self.scratch_qx.resize(len, 0.0);
            }
            if self.scratch_qz.len() != len {
                self.scratch_qz.resize(len, 0.0);
            }

            let num_threads = crate::worker_pool().current_num_threads();
            let _ = allow_row_parallel;
            // On a 128x128 fine grid with the separable wave table + deep-ocean fast path,
            // per-substep work is ~0.7 ms — serial beats Rayon fork-join barriers while
            // multi-cluster fleets still scale cleanly via cluster-level parallelism.
            let use_parallel_fine = false;
            let chunk_rows = if use_parallel_fine {
                ((sx + num_threads - 1) / num_threads).clamp(8, 16)
            } else {
                sx
            };
            let chunk_elems = chunk_rows * sz;

            let sub_dt_safe = sub_dt.max(1e-4);
            let sub_dt_deep_c2 = sub_dt * DEEP_C2;
            let deep_max_q_4m = (0.40 * 4.0) / sub_dt_safe;

            // Precompute separable sin/cos tables for the 4 ambient wave modes once per substep.
            // Cuts ~65,536 fast_sin calls down to ~1,024 sin_cos calls (zero heap alloc for sx,sz <= 256).
            struct FineWaveTable {
                mean_sea: f32,
                amp_m: f32,
                amp_1: f32,
                amp_2: f32,
                amp_3: f32,
                c_inv_dx: f32,
                k_macro_hat: Vec2,
                k1_hat: Vec2,
                k2_hat: Vec2,
                k3_hat: Vec2,
                sx_sc: Vec<[[f32; 2]; 4]>,
                sz_sc: Vec<[[f32; 2]; 4]>,
            }
            impl FineWaveTable {
                #[inline]
                fn waves(&self, x: usize, z: usize) -> (f32, f32, f32, f32) {
                    let ax = &self.sx_sc[x];
                    let bz = &self.sz_sc[z];
                    (
                        ax[0][0] * bz[0][1] + ax[0][1] * bz[0][0],
                        ax[1][0] * bz[1][1] + ax[1][1] * bz[1][0],
                        ax[2][0] * bz[2][1] + ax[2][1] * bz[2][0],
                        ax[3][0] * bz[3][1] + ax[3][1] * bz[3][0],
                    )
                }
                #[inline]
                fn fine_h_and_flux(&self, x: usize, z: usize) -> (f32, Vec2) {
                    let (wm, w1, w2, w3) = self.waves(x, z);
                    let eta_m = self.amp_m * wm;
                    let eta_1 = self.amp_1 * w1;
                    let eta_2 = self.amp_2 * w2;
                    let eta_3 = self.amp_3 * w3;
                    let q = self.k_macro_hat * (eta_m * self.c_inv_dx)
                        + self.k1_hat * (eta_1 * self.c_inv_dx)
                        + self.k2_hat * (eta_2 * self.c_inv_dx)
                        + self.k3_hat * (eta_3 * self.c_inv_dx);
                    (self.mean_sea + eta_m + eta_1 + eta_2 + eta_3, q)
                }
                #[inline]
                fn chop_and_fine_flux(&self, x: usize, z: usize) -> (f32, Vec2) {
                    let (wm, w1, w2, w3) = self.waves(x, z);
                    let eta_m = self.amp_m * wm;
                    let eta_1 = self.amp_1 * w1;
                    let eta_2 = self.amp_2 * w2;
                    let eta_3 = self.amp_3 * w3;
                    let q = self.k_macro_hat * (eta_m * self.c_inv_dx)
                        + self.k1_hat * (eta_1 * self.c_inv_dx)
                        + self.k2_hat * (eta_2 * self.c_inv_dx)
                        + self.k3_hat * (eta_3 * self.c_inv_dx);
                    (eta_3, q)
                }
            }
            let wave_table = {
                let mut sx_sc = Vec::with_capacity(sx);
                let mut sz_sc = Vec::with_capacity(sz);
                let dx0 = self.origin_x as f32 - ambient.phase_anchor.x;
                let dz0 = self.origin_z as f32 - ambient.phase_anchor.y;
                for x in 0..sx {
                    let rx = dx0 + x as f32;
                    let (s0, c0) = (ambient.k_macro.x * rx - ambient.phase_macro).sin_cos();
                    let (s1, c1) = (ambient.k1.x * rx - ambient.phase_1).sin_cos();
                    let (s2, c2) = (ambient.k2.x * rx - ambient.phase_2).sin_cos();
                    let (s3, c3) = (ambient.k3.x * rx - ambient.phase_3).sin_cos();
                    sx_sc.push([[s0, c0], [s1, c1], [s2, c2], [s3, c3]]);
                }
                for z in 0..sz {
                    let rz = dz0 + z as f32;
                    let (s0, c0) = (ambient.k_macro.y * rz).sin_cos();
                    let (s1, c1) = (ambient.k1.y * rz).sin_cos();
                    let (s2, c2) = (ambient.k2.y * rz).sin_cos();
                    let (s3, c3) = (ambient.k3.y * rz).sin_cos();
                    sz_sc.push([[s0, c0], [s1, c1], [s2, c2], [s3, c3]]);
                }
                let amp = ambient.swell_amp * 0.75;
                FineWaveTable {
                    mean_sea: ambient.mean_sea,
                    amp_m: ambient.swell_amp * 0.45,
                    amp_1: amp * 0.68,
                    amp_2: amp * 0.32,
                    amp_3: ambient.swell_amp * ambient.chop_weight * 0.45,
                    c_inv_dx: DEEP_WAVE_SPEED,
                    k_macro_hat: ambient.k_macro_hat,
                    k1_hat: ambient.k1_hat,
                    k2_hat: ambient.k2_hat,
                    k3_hat: ambient.k3_hat,
                    sx_sc,
                    sz_sc,
                }
            };

            let run_fine_passes = |this: &mut Self| {
                // 1. Update fine horizontal fluxes with depth-dependent shoaling wave speed + wet-upwind check
                {
                    let h = &this.h;
                    let bed_y = &this.bed_y;
                    let cell_role = &this.cell_role;
                    let land_dist = &this.land_dist;
                    let active_elems = (sx - 1) * sz;

                    let update_flux_row = |x: usize, qx_row: &mut [f32], qz_row: &mut [f32]| {
                        let row_base = x * sz;
                        for z in 0..(sz - 1) {
                            let idx = row_base + z;
                            let idx_px = idx + sz;
                            let idx_pz = idx + 1;
                            let r0 = cell_role[idx];
                            let h0 = h[idx];
                            let b0 = bed_y[idx];
                            let ld0 = land_dist[idx];

                            // X flux: zero-flux wall at role == 0; depth-clamped outflow on wet/dry shore transitions
                            let rx = cell_role[idx_px];
                            let hx = h[idx_px];
                            let bx = bed_y[idx_px];
                            if r0 == 3 && rx == 3 && ld0 > 3 && land_dist[idx_px] > 3
                                && h0 > b0 + 4.0 && hx > bx + 4.0
                            {
                                let mut q = (qx_row[z] - sub_dt_deep_c2 * (hx - h0)) * base_damping;
                                if q.abs() > deep_max_q_4m {
                                    let avail = if q >= 0.0 { h0 - b0 } else { hx - bx };
                                    let max_q = (0.40 * avail) / sub_dt_safe;
                                    q = q.clamp(-max_q, max_q);
                                }
                                qx_row[z] = q;
                            } else if r0 == 0 || rx == 0 {
                                qx_row[z] = 0.0;
                            } else {
                                let bar_x = b0.max(bx);
                                let top_x = h0.max(hx);
                                let depth_x = (top_x - bar_x).max(0.0);
                                let wet_a_x = h0 > b0 + 0.002;
                                let wet_b_x = hx > bx + 0.002;
                                if depth_x <= 0.004 || (!wet_a_x && !wet_b_x) {
                                    qx_row[z] = 0.0;
                                } else {
                                    let dh_dx = hx - h0;
                                    let upwind_wet = if dh_dx < 0.0 { wet_a_x } else { wet_b_x };
                                    if !upwind_wet {
                                        qx_row[z] = 0.0;
                                    } else {
                                        let c2 = 4.0 + (DEEP_C2 - 4.0) * ((depth_x - 0.05) / 3.95).clamp(0.0, 1.0);
                                        let shoal_damp = if depth_x < 1.5 {
                                            0.990 + 0.010 * (depth_x / (depth_x + 0.45)).clamp(0.0, 1.0)
                                        } else {
                                            1.0
                                        };
                                        let apron_damp = if r0 == 1 || rx == 1 {
                                            let s = apron_smoothstep(depth_x);
                                            0.94 + (1.0 - 0.94) * s
                                        } else {
                                            1.0
                                        };
                                        let role_damp_x = if r0 == 2 || rx == 2 || r0 == 1 || rx == 1 {
                                            if depth_x < 0.25 {
                                                0.88
                                            } else if depth_x < 1.0 {
                                                0.94
                                            } else {
                                                0.985
                                            }
                                        } else if ld0 <= 3 || land_dist[idx_px] <= 3 {
                                            0.975
                                        } else {
                                            1.0
                                        };
                                        let mut q = (qx_row[z] - sub_dt * c2 * dh_dx)
                                            * base_damping
                                            * shoal_damp
                                            * apron_damp
                                            * role_damp_x;
                                        let avail = if q >= 0.0 {
                                            (h0 - b0).max(0.0)
                                        } else {
                                            (hx - bx).max(0.0)
                                        };
                                        let max_q = (0.40 * avail) / sub_dt_safe;
                                        q = q.clamp(-max_q, max_q);
                                        qx_row[z] = q;
                                    }
                                }
                            }

                            // Z flux
                            let rz = cell_role[idx_pz];
                            let hz = h[idx_pz];
                            let bz = bed_y[idx_pz];
                            if r0 == 3 && rz == 3 && ld0 > 3 && land_dist[idx_pz] > 3
                                && h0 > b0 + 4.0 && hz > bz + 4.0
                            {
                                let mut q = (qz_row[z] - sub_dt_deep_c2 * (hz - h0)) * base_damping;
                                if q.abs() > deep_max_q_4m {
                                    let avail = if q >= 0.0 { h0 - b0 } else { hz - bz };
                                    let max_q = (0.40 * avail) / sub_dt_safe;
                                    q = q.clamp(-max_q, max_q);
                                }
                                qz_row[z] = q;
                            } else if r0 == 0 || rz == 0 {
                                qz_row[z] = 0.0;
                            } else {
                                let bar_z = b0.max(bz);
                                let top_z = h0.max(hz);
                                let depth_z = (top_z - bar_z).max(0.0);
                                let wet_a_z = h0 > b0 + 0.002;
                                let wet_b_z = hz > bz + 0.002;
                                if depth_z <= 0.004 || (!wet_a_z && !wet_b_z) {
                                    qz_row[z] = 0.0;
                                } else {
                                    let dh_dz = hz - h0;
                                    let upwind_wet = if dh_dz < 0.0 { wet_a_z } else { wet_b_z };
                                    if !upwind_wet {
                                        qz_row[z] = 0.0;
                                    } else {
                                        let c2 = 4.0 + (DEEP_C2 - 4.0) * ((depth_z - 0.05) / 3.95).clamp(0.0, 1.0);
                                        let shoal_damp = if depth_z < 1.5 {
                                            0.990 + 0.010 * (depth_z / (depth_z + 0.45)).clamp(0.0, 1.0)
                                        } else {
                                            1.0
                                        };
                                        let apron_damp = if r0 == 1 || rz == 1 {
                                            let s = apron_smoothstep(depth_z);
                                            0.94 + (1.0 - 0.94) * s
                                        } else {
                                            1.0
                                        };
                                        let role_damp_z = if r0 == 2 || rz == 2 || r0 == 1 || rz == 1 {
                                            if depth_z < 0.25 {
                                                0.88
                                            } else if depth_z < 1.0 {
                                                0.94
                                            } else {
                                                0.985
                                            }
                                        } else if ld0 <= 3 || land_dist[idx_pz] <= 3 {
                                            0.975
                                        } else {
                                            1.0
                                        };
                                        let mut q = (qz_row[z] - sub_dt * c2 * dh_dz)
                                            * base_damping
                                            * shoal_damp
                                            * apron_damp
                                            * role_damp_z;
                                        let avail = if q >= 0.0 {
                                            (h0 - b0).max(0.0)
                                        } else {
                                            (hz - bz).max(0.0)
                                        };
                                        let max_q = (0.40 * avail) / sub_dt_safe;
                                        q = q.clamp(-max_q, max_q);
                                        qz_row[z] = q;
                                    }
                                }
                            }
                        }
                    };

                    if use_parallel_fine {
                        use rayon::prelude::*;
                        this.qx[..active_elems]
                            .par_chunks_mut(chunk_elems)
                            .zip(this.qz[..active_elems].par_chunks_mut(chunk_elems))
                            .enumerate()
                            .for_each(|(chunk_idx, (qx_chunk, qz_chunk))| {
                                let x_start = chunk_idx * chunk_rows;
                                let rows = qx_chunk.len() / sz;
                                for local_x in 0..rows {
                                    let off = local_x * sz;
                                    update_flux_row(
                                        x_start + local_x,
                                        &mut qx_chunk[off..off + sz],
                                        &mut qz_chunk[off..off + sz],
                                    );
                                }
                            });
                    } else {
                        for x in 0..(sx - 1) {
                            let off = x * sz;
                            update_flux_row(
                                x,
                                &mut this.qx[off..off + sz],
                                &mut this.qz[off..off + sz],
                            );
                        }
                    }
                }

                // 2. Continuity update on fine grid using double-buffered outputs (scratch_h/qx/qz)
                // so Pass 2 is completely data-race-free and bit-exact deterministic across thread counts.
                let (inflow_sum, outflow_sum) = {
                    let h_prev = &this.h;
                    let qx_prev = &this.qx;
                    let qz_prev = &this.qz;
                    let bed_y = &this.bed_y;
                    let base_surface_y = &this.base_surface_y;
                    let cell_role = &this.cell_role;
                    let water_present = &this.water_present;
                    let spill_y = &this.spill_y;
                    let is_coastal_apron = &this.is_coastal_apron;
                    let is_spout_edge = &this.is_spout_edge;
                    let basin_spill_y = &this.basin_spill_y;
                    let has_open_spout = &this.has_open_spout;
                    let land_dist = &this.land_dist;
                    let river_flow_x = &this.river_flow_x;
                    let river_flow_z = &this.river_flow_z;
                    let origin_x = this.origin_x;
                    let origin_z = this.origin_z;
                    let phase_anchor = this.phase_anchor;
                    let phase_1 = this.phase_1;
                    let initialized = this.initialized;
                    let has_coarse_water = this.has_coarse_water;
                    let coarse_origin_x = this.coarse_origin_x;
                    let coarse_origin_z = this.coarse_origin_z;
                    let coarse_h = &this.coarse_h;
                    let coarse_bed_y = &this.coarse_bed_y;
                    let coarse_body_mask = &this.coarse_body_mask;

                    let sample_coarse = |world_x: f32, world_z: f32, fallback: f32| -> f32 {
                        if !initialized || !has_coarse_water {
                            return fallback;
                        }
                        let step = COARSE_STEP as f32;
                        let fx = (world_x - coarse_origin_x as f32 - step * 0.5) / step;
                        let fz = (world_z - coarse_origin_z as f32 - step * 0.5) / step;
                        let cs = COARSE_SIZE as i32;
                        let x0 = (fx.floor() as i32).clamp(0, cs - 2);
                        let z0 = (fz.floor() as i32).clamp(0, cs - 2);
                        let tx = (fx - x0 as f32).clamp(0.0, 1.0);
                        let tz = (fz - z0 as f32).clamp(0.0, 1.0);

                        let i00 = Self::coarse_idx(x0 as usize, z0 as usize);
                        let i10 = Self::coarse_idx((x0 + 1) as usize, z0 as usize);
                        let i01 = Self::coarse_idx(x0 as usize, (z0 + 1) as usize);
                        let i11 = Self::coarse_idx((x0 + 1) as usize, (z0 + 1) as usize);

                        let sample = |i: usize| -> f32 {
                            if coarse_body_mask[i] != 0 {
                                coarse_h[i].max(coarse_bed_y[i])
                            } else {
                                fallback
                            }
                        };
                        let h00 = sample(i00);
                        let h10 = sample(i10);
                        let h01 = sample(i01);
                        let h11 = sample(i11);
                        let hx0 = h00 + (h10 - h00) * tx;
                        let hx1 = h01 + (h11 - h01) * tx;
                        hx0 + (hx1 - hx0) * tz
                    };

                    let update_continuity_row = |x: usize,
                                                 h_out: &mut [f32],
                                                 qx_out: &mut [f32],
                                                 qz_out: &mut [f32],
                                                 trapped_out: &mut [f32],
                                                 cup_out: &mut [f32]|
                     -> (f32, f32) {
                        let mut row_inflow = 0.0f32;
                        let mut row_outflow = 0.0f32;
                        let row_base = x * sz;
                        let wx = (origin_x + x as i32) as f32;
                        let edge_x = x.min(sx - 1 - x);

                        for z in 0..sz {
                            let idx = row_base + z;
                            let edge_dist = edge_x.min(z).min(sz - 1 - z);

                            let wz = (origin_z + z as i32) as f32;
                            let p = Vec2::new(wx, wz);

                            let role = cell_role[idx];
                            let base_y = base_surface_y[idx];
                            let local_mean = base_y + surge;

                            if role == 0 {
                                h_out[z] = bed_y[idx];
                                qx_out[z] = 0.0;
                                qz_out[z] = 0.0;
                            } else if (role == 3 && edge_dist <= 1)
                                || ((role == 2 || role == 4) && edge_dist == 0)
                                || (role != 2 && role != 3 && role != 4 && edge_dist <= 1)
                            {
                                if role == 3 && bed_y[idx] < local_mean {
                                    let (chop, target_q) = wave_table.chop_and_fine_flux(x, z);
                                    let macro_h = sample_coarse(wx, wz, base_y) + chop;
                                    h_out[z] = macro_h.max(bed_y[idx]);
                                    qx_out[z] = target_q.x;
                                    qz_out[z] = target_q.y;
                                } else if role == 2 || role == 4 {
                                    h_out[z] = base_y.max(bed_y[idx]);
                                    qx_out[z] = 0.0;
                                    qz_out[z] = 0.0;
                                } else {
                                    h_out[z] = bed_y[idx] - 0.08;
                                    qx_out[z] = 0.0;
                                    qz_out[z] = 0.0;
                                }
                            } else {
                                let idx_mx = idx - sz;
                                let idx_mz = idx - 1;
                                let mut qx_val = qx_prev[idx];
                                let mut qz_val = qz_prev[idx];
                                let div_q = (qx_val - qx_prev[idx_mx]) + (qz_val - qz_prev[idx_mz]);
                                let mut h_new = h_prev[idx] - sub_dt * div_q;

                                // One-way macro->fine nesting sponge
                                if edge_dist <= 5 && role == 3 && bed_y[idx] < local_mean {
                                    let (chop, target_q) = wave_table.chop_and_fine_flux(x, z);
                                    let macro_h = sample_coarse(wx, wz, base_y) + chop;
                                    let sponge = 0.16 * (6 - edge_dist) as f32;
                                    let rate = (sponge * sub_dt * 8.0).min(0.55);
                                    h_new += (macro_h - h_new) * rate;
                                    qx_val += (target_q.x - qx_val) * rate;
                                    qz_val += (target_q.y - qz_val) * rate;
                                } else if edge_dist <= 5 && (role == 2 || role == 4) {
                                    let sponge = 0.16 * (6 - edge_dist) as f32;
                                    let rate = (sponge * sub_dt * 8.0).min(0.55);
                                    let target_h = base_y.max(bed_y[idx]);
                                    h_new += (target_h - h_new) * rate;
                                    qx_val *= 1.0 - rate;
                                    qz_val *= 1.0 - rate;
                                } else if role == 3 && bed_y[idx] < base_y - 2.0 {
                                    let harbor_w = ((land_dist[idx] as f32 - 4.0) / 10.0).clamp(0.0, 1.0);
                                    if harbor_w > 0.001 {
                                        let depth_w = ((base_y - bed_y[idx]) - 2.0).max(0.0);
                                        let w = (depth_w / 2.5).clamp(0.0, 1.0) * harbor_w;
                                        let (target, target_q) = wave_table.fine_h_and_flux(x, z);
                                        let rate = (w * 0.65 * sub_dt).min(0.12);
                                        h_new += (target - h_new) * rate;
                                        qx_val += (target_q.x - qx_val) * rate;
                                        qz_val += (target_q.y - qz_val) * rate;
                                    }
                                } else if role == 4 {
                                    let rp = p - phase_anchor;
                                    let flow = Vec2::new(river_flow_x[idx], river_flow_z[idx]);
                                    let k_river = if flow.length_squared() > 0.1 {
                                        flow * 0.65
                                    } else {
                                        k1 * 2.2
                                    };
                                    let ripple_amp = 0.02 + rain_level * 0.03 + thunder_level * 0.03;
                                    let target = base_y + ripple_amp * (k_river.dot(rp) - phase_1 * 1.5).sin();
                                    h_new += (target - h_new) * (0.60 * sub_dt).min(0.18);
                                }

                                let bed = bed_y[idx];
                                if role == 2 {
                                    let idx_px = idx + sz;
                                    let idx_pz = idx + 1;
                                    for v in [idx_mx, idx_px, idx_mz, idx_pz] {
                                        let wp = water_present[v];
                                        if cell_role[v] == 0
                                            && (wp == 1 || wp == 2)
                                            && base_surface_y[v] > h_new + 0.35
                                        {
                                            let weir_head = if has_open_spout[idx] { 0.12 } else { 0.0 };
                                            let cap_y = (basin_spill_y[idx] + weir_head).min(base_surface_y[v]);
                                            let band = if has_open_spout[idx] { 0.12 } else { 0.04 };
                                            let taper = ((cap_y - h_new) / band).clamp(0.0, 1.0);
                                            if taper > 0.0 {
                                                let inflow = (0.5 * sub_dt * taper).min((cap_y - h_new).max(0.0));
                                                h_new += inflow;
                                                row_inflow += inflow;
                                            }
                                            break;
                                        }
                                    }
                                }
                                let depth = (h_new - bed).max(0.0);
                                if role == 3 && depth > 0.05 && depth < 1.8 {
                                    let crest = (h_new - local_mean).max(0.0);
                                    let break_limit = 0.55 * depth;
                                    if crest > break_limit {
                                        h_new -= (crest - break_limit) * (1.8 * sub_dt).min(0.25);
                                    }
                                }
                                let static_depth = (base_y - bed).max(0.0);
                                if (role == 3 || role == 4) && static_depth < 1.0 {
                                    h_new = base_y + (h_new - base_y) * static_depth;
                                }

                                let cap = (local_mean + 3.2).max(bed);
                                if role == 1 {
                                    let apron_rest = bed - 0.08;
                                    if is_coastal_apron[idx] {
                                        let spill = spill_y[idx];
                                        let is_cup = spill >= bed + 0.25;
                                        if is_cup {
                                            let margin = 0.03;
                                            if h_new > spill + margin {
                                                let over = h_new - (spill + margin);
                                                cup_out[z] =
                                                    (cup_out[z] + over * sub_dt * 1.5).min(spill - bed);
                                                if cup_out[z] > 0.02 {
                                                    trapped_out[z] = trapped_out[z]
                                                        .max((bed + cup_out[z]).min(spill));
                                                }
                                            }
                                            trapped_out[z] = trapped_out[z].clamp(bed, spill);
                                            let trap = trapped_out[z];
                                            if trap > bed + 0.005 {
                                                h_out[z] = h_new.max(trap).min(cap);
                                            } else {
                                                let s = apron_smoothstep((h_new - bed).max(0.0));
                                                let damp_rate = (2.8 * sub_dt).min(0.25) * (1.0 - s);
                                                h_new += (apron_rest - h_new) * damp_rate;
                                                h_out[z] = h_new.max(apron_rest).min(cap);
                                            }
                                        } else {
                                            trapped_out[z] = bed;
                                            cup_out[z] = 0.0;
                                            let s = apron_smoothstep((h_new - bed).max(0.0));
                                            let damp_rate = (2.8 * sub_dt).min(0.25) * (1.0 - s);
                                            h_new += (apron_rest - h_new) * damp_rate;
                                            h_out[z] = h_new.max(apron_rest).min(cap);
                                        }
                                    } else {
                                        trapped_out[z] = bed;
                                        cup_out[z] = 0.0;
                                        if is_spout_edge[idx] && h_new > bed + 0.05 {
                                            let drain = (h_new - (bed + 0.05)) * (2.0 * sub_dt).min(0.5);
                                            h_new -= drain;
                                            row_outflow += drain;
                                        }
                                        let film = h_new - bed;
                                        if film < 0.02 && div_q >= -1e-4 {
                                            let idx_px = idx + sz;
                                            let idx_pz = idx + 1;
                                            let has_wet_nbr = [idx_mx, idx_px, idx_mz, idx_pz]
                                                .into_iter()
                                                .any(|n| cell_role[n] >= 1 && h_prev[n] > bed_y[n] + 0.02);
                                            if !has_wet_nbr {
                                                let s = apron_smoothstep(film.max(0.0));
                                                let damp_rate = (2.8 * sub_dt).min(0.25) * (1.0 - s);
                                                h_new += (bed - h_new) * damp_rate;
                                            }
                                        }
                                        h_out[z] = h_new.max(bed).min(cap);
                                    }
                                } else {
                                    h_out[z] = h_new.max(bed).min(cap);
                                }
                                qx_out[z] = qx_val;
                                qz_out[z] = qz_val;
                            }
                        }
                        (row_inflow, row_outflow)
                    };

                    if use_parallel_fine {
                        use rayon::prelude::*;
                        let partial_vols: Vec<(f32, f32)> = this
                            .scratch_h
                            .par_chunks_mut(chunk_elems)
                            .zip(this.scratch_qx.par_chunks_mut(chunk_elems))
                            .zip(this.scratch_qz.par_chunks_mut(chunk_elems))
                            .zip(this.trapped_y.par_chunks_mut(chunk_elems))
                            .zip(this.cup_fill_vol.par_chunks_mut(chunk_elems))
                            .enumerate()
                            .map(|(chunk_idx, ((((h_chunk, qx_chunk), qz_chunk), tr_chunk), cu_chunk))| {
                                let x_start = chunk_idx * chunk_rows;
                                let rows = h_chunk.len() / sz;
                                let mut c_in = 0.0f32;
                                let mut c_out = 0.0f32;
                                for local_x in 0..rows {
                                    let off = local_x * sz;
                                    let (ri, ro) = update_continuity_row(
                                        x_start + local_x,
                                        &mut h_chunk[off..off + sz],
                                        &mut qx_chunk[off..off + sz],
                                        &mut qz_chunk[off..off + sz],
                                        &mut tr_chunk[off..off + sz],
                                        &mut cu_chunk[off..off + sz],
                                    );
                                    c_in += ri;
                                    c_out += ro;
                                }
                                (c_in, c_out)
                            })
                            .collect();
                        let mut tot_in = 0.0f32;
                        let mut tot_out = 0.0f32;
                        for (ci, co) in partial_vols {
                            tot_in += ci;
                            tot_out += co;
                        }
                        (tot_in, tot_out)
                    } else {
                        let mut tot_in = 0.0f32;
                        let mut tot_out = 0.0f32;
                        for x in 0..sx {
                            let off = x * sz;
                            let (ri, ro) = update_continuity_row(
                                x,
                                &mut this.scratch_h[off..off + sz],
                                &mut this.scratch_qx[off..off + sz],
                                &mut this.scratch_qz[off..off + sz],
                                &mut this.trapped_y[off..off + sz],
                                &mut this.cup_fill_vol[off..off + sz],
                            );
                            tot_in += ri;
                            tot_out += ro;
                        }
                        (tot_in, tot_out)
                    }
                };

                this.external_inflow_vol += inflow_sum;
                this.external_outflow_vol += outflow_sum;
                std::mem::swap(&mut this.h, &mut this.scratch_h);
                std::mem::swap(&mut this.qx, &mut this.scratch_qx);
                std::mem::swap(&mut this.qz, &mut this.scratch_qz);
            };

            if use_parallel_fine && rayon::current_thread_index().is_none() {
                crate::worker_pool().install(|| run_fine_passes(self));
            } else {
                run_fine_passes(self);
            }
        }
    }
}

#[inline]
fn apron_smoothstep(depth: f32) -> f32 {
    let t = (depth / 0.15).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

#[inline]
fn fast_sin(x: f32) -> f32 {
    const INV_TAU: f32 = std::f32::consts::FRAC_1_PI * 0.5;
    const TAU: f32 = std::f32::consts::TAU;
    const PI: f32 = std::f32::consts::PI;
    let wrapped = x - (x * INV_TAU + 0.5).floor() * TAU;
    let p = wrapped * (4.0 / PI) - wrapped * wrapped.abs() * (4.0 / (PI * PI));
    0.225 * (p * p.abs() - p) + p
}

#[inline]
fn mid_wave_offset_phased(
    rp: Vec2,
    amp: f32,
    k1: Vec2,
    k2: Vec2,
    phase_1: f32,
    phase_2: f32,
) -> f32 {
    let w1 = fast_sin(k1.dot(rp) - phase_1);
    let w2 = fast_sin(k2.dot(rp) - phase_2);
    let raw = 0.68 * w1 + 0.32 * w2;
    let norm = (0.5 + 0.5 * raw).clamp(0.0, 1.0);
    let skewed = norm * norm.sqrt() * 2.0 - 0.88;
    amp * skewed
}

#[inline]
#[allow(clippy::too_many_arguments)]
fn swell_target_phased(
    rp: Vec2,
    mean_sea: f32,
    swell_amp: f32,
    chop_weight: f32,
    k1: Vec2,
    k2: Vec2,
    k3: Vec2,
    phase_1: f32,
    phase_2: f32,
    phase_3: f32,
) -> f32 {
    let w1 = fast_sin(k1.dot(rp) - phase_1);
    let w2 = fast_sin(k2.dot(rp) - phase_2);
    let w3 = fast_sin(k3.dot(rp) - phase_3);
    let raw = 0.62 * w1 + (0.38 - chop_weight) * w2 + chop_weight * w3;
    // Gerstner-style crest sharpening: steeper wave crests, flatter troughs (x * sqrt(x) avoids libm::powf)
    let norm = (0.5 + 0.5 * raw).clamp(0.0, 1.0);
    let skewed = norm * norm.sqrt() * 2.0 - 0.88;
    mean_sea + swell_amp * skewed
}

/// Manages one or more regional wave grids, merging nearby players/vessels into
/// connected cluster blobs (with hysteresis) so overlapping regions are never double-simmed.
pub struct RegionalWaterManager {
    pub clusters: Vec<RegionalWaveGrid>,
    pub cluster_centers: Vec<(i32, i32)>,
}

impl Default for RegionalWaterManager {
    fn default() -> Self {
        Self::new()
    }
}

impl RegionalWaterManager {
    pub fn new() -> Self {
        Self {
            clusters: vec![RegionalWaveGrid::new()],
            cluster_centers: vec![(0, 0)],
        }
    }

    pub fn primary_mut(&mut self) -> &mut RegionalWaveGrid {
        if self.clusters.is_empty() {
            self.clusters.push(RegionalWaveGrid::new());
            self.cluster_centers.push((0, 0));
        }
        &mut self.clusters[0]
    }

    /// Groups world anchors (players/vessels) into connected blobs:
    /// merges anchors within 96 blocks, splits only once > 120 blocks apart.
    pub fn sync_clusters(&mut self, anchors: &[(i32, i32)]) -> usize {
        if anchors.is_empty() {
            return self.clusters.len();
        }
        let n = anchors.len();
        let mut visited = vec![false; n];
        let mut groups: Vec<(i32, i32)> = Vec::new();
        let merge_sq: i64 = 96 * 96;
        let split_sq: i64 = 120 * 120;

        for i in 0..n {
            if visited[i] {
                continue;
            }
            visited[i] = true;
            let mut queue = vec![i];
            let mut sum_x: i64 = 0;
            let mut sum_z: i64 = 0;
            let mut count: i64 = 0;
            let mut head = 0;
            while head < queue.len() {
                let u = queue[head];
                head += 1;
                sum_x += anchors[u].0 as i64;
                sum_z += anchors[u].1 as i64;
                count += 1;

                // Hysteresis: if both anchors currently share a cluster, keep merged up to split_sq
                let u_cluster = self.find_cluster_for(anchors[u].0, anchors[u].1);
                for v in 0..n {
                    if visited[v] {
                        continue;
                    }
                    let dx = (anchors[u].0 - anchors[v].0) as i64;
                    let dz = (anchors[u].1 - anchors[v].1) as i64;
                    let d2 = dx * dx + dz * dz;
                    let thresh = if u_cluster.is_some()
                        && u_cluster == self.find_cluster_for(anchors[v].0, anchors[v].1)
                    {
                        split_sq
                    } else {
                        merge_sq
                    };
                    if d2 <= thresh {
                        visited[v] = true;
                        queue.push(v);
                    }
                }
            }
            groups.push(((sum_x / count) as i32, (sum_z / count) as i32));
        }

        // Preserve existing initialized grids closest to each new group centroid
        let mut next_clusters = Vec::with_capacity(groups.len());
        let mut old_grids = std::mem::take(&mut self.clusters);
        for &(gx, gz) in &groups {
            let mut best_idx = None;
            let mut best_d2 = i64::MAX;
            for (idx, grid) in old_grids.iter().enumerate() {
                let cx = grid.origin_x + (REGIONAL_SIZE as i32 / 2);
                let cz = grid.origin_z + (REGIONAL_SIZE as i32 / 2);
                let dx = (cx - gx) as i64;
                let dz = (cz - gz) as i64;
                let d2 = dx * dx + dz * dz;
                if d2 < best_d2 {
                    best_d2 = d2;
                    best_idx = Some(idx);
                }
            }
            let grid = if let Some(idx) = best_idx {
                if best_d2 <= (160 * 160) {
                    old_grids.swap_remove(idx)
                } else {
                    RegionalWaveGrid::new()
                }
            } else {
                RegionalWaveGrid::new()
            };
            next_clusters.push(grid);
        }

        self.clusters = next_clusters;
        self.cluster_centers = groups;
        self.clusters.len()
    }

    pub fn find_cluster_for(&self, world_x: i32, world_z: i32) -> Option<usize> {
        let mut best_idx = None;
        let mut best_d2 = i64::MAX;
        for (idx, grid) in self.clusters.iter().enumerate() {
            if grid.contains_fine(world_x, world_z) {
                return Some(idx);
            }
            let cx = grid.origin_x + (REGIONAL_SIZE as i32 / 2);
            let cz = grid.origin_z + (REGIONAL_SIZE as i32 / 2);
            let dx = (cx - world_x) as i64;
            let dz = (cz - world_z) as i64;
            let d2 = dx * dx + dz * dz;
            if d2 <= (128 * 128) && d2 < best_d2 {
                best_d2 = d2;
                best_idx = Some(idx);
            }
        }
        best_idx
    }

    pub fn sample_height(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        let ix = world_x.floor() as i32;
        let iz = world_z.floor() as i32;
        for grid in &self.clusters {
            if grid.contains_fine(ix, iz) {
                return grid.sample_height(world_x, world_z, fallback);
            }
        }
        for grid in &self.clusters {
            let h = grid.sample_height(world_x, world_z, f32::NAN);
            if h.is_finite() {
                return h;
            }
        }
        fallback
    }

    pub fn sample_wet_height(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        let ix = world_x.floor() as i32;
        let iz = world_z.floor() as i32;
        for grid in &self.clusters {
            if grid.contains_fine(ix, iz) {
                return grid.sample_wet_height(world_x, world_z, fallback);
            }
        }
        for grid in &self.clusters {
            let h = grid.sample_wet_height(world_x, world_z, f32::NAN);
            if h.is_finite() {
                return h;
            }
        }
        fallback
    }

    pub fn sample_bed_y(&self, world_x: f32, world_z: f32, fallback: f32) -> f32 {
        let ix = world_x.floor() as i32;
        let iz = world_z.floor() as i32;
        for grid in &self.clusters {
            if grid.contains_fine(ix, iz) {
                let gx = (ix - grid.origin_x) as usize;
                let gz = (iz - grid.origin_z) as usize;
                return grid.bed_y[grid.fine_idx(gx, gz)];
            }
        }
        fallback
    }

    /// Returns `Some(true/false)` if `(world_x, world_z)` is covered by a scanned cluster's Macro grid,
    /// or `None` when outside all scanned clusters.
    pub fn is_open_ocean_opt(&self, world_x: f32, world_z: f32) -> Option<bool> {
        let ix = world_x.floor() as i32;
        let iz = world_z.floor() as i32;
        for grid in &self.clusters {
            let mx = (ix - grid.macro_origin_x).div_euclid(MACRO_STEP);
            let mz = (iz - grid.macro_origin_z).div_euclid(MACRO_STEP);
            if mx >= 0 && mz >= 0 && (mx as usize) < MACRO_SIZE && (mz as usize) < MACRO_SIZE {
                let idx = RegionalWaveGrid::macro_idx(mx as usize, mz as usize);
                return Some(grid.macro_body_mask[idx] == 2);
            }
        }
        None
    }

    /// Returns true if `(world_x, world_z)` is over open ocean on the Macro grid
    /// (or outside any scanned cluster, defaulting to open ocean).
    pub fn is_open_ocean(&self, world_x: f32, world_z: f32) -> bool {
        self.is_open_ocean_opt(world_x, world_z).unwrap_or(true)
    }

    pub fn substep(
        &mut self,
        sub_dt: f32,
        sea_level: f32,
        weather: &WeatherSystem,
        sim_time: f32,
    ) {
        let num_threads = crate::worker_pool().current_num_threads();
        if self.clusters.len() >= 2 && num_threads > 1 {
            use rayon::prelude::*;
            let allow_row_parallel = self.clusters.len() < num_threads;
            if rayon::current_thread_index().is_some() {
                self.clusters.par_iter_mut().for_each(|grid| {
                    grid.substep_with_parallel(sub_dt, sea_level, weather, sim_time, allow_row_parallel);
                });
            } else {
                crate::worker_pool().install(|| {
                    self.clusters.par_iter_mut().for_each(|grid| {
                        grid.substep_with_parallel(sub_dt, sea_level, weather, sim_time, allow_row_parallel);
                    });
                });
            }
        } else {
            for grid in &mut self.clusters {
                grid.substep_with_parallel(sub_dt, sea_level, weather, sim_time, true);
            }
        }
    }

    pub fn modify_water(&mut self, world_x: f32, world_z: f32, delta_volume: f32) -> f32 {
        let ix = world_x.floor() as i32;
        let iz = world_z.floor() as i32;
        for grid in &mut self.clusters {
            if grid.contains_fine(ix, iz) {
                return grid.modify_water(world_x, world_z, delta_volume);
            }
        }
        0.0
    }

    pub fn get_basin_deltas(&self) -> Vec<(i32, i32, f32)> {
        let mut merged: HashMap<(i32, i32), f32> = HashMap::new();
        for grid in &self.clusters {
            for (&k, &v) in &grid.persisted_cell_deltas {
                if v.abs() >= 0.01 {
                    merged.insert(k, v);
                }
            }
            if grid.initialized {
                let sz = grid.size_z as usize;
                for (i, &r) in grid.cell_role.iter().enumerate() {
                    if r == 2 {
                        let wx = grid.origin_x + (i / sz) as i32;
                        let wz = grid.origin_z + (i % sz) as i32;
                        let d = grid.h[i] - grid.base_surface_y[i];
                        if d.abs() >= 0.01 {
                            merged.insert((wx, wz), d);
                        } else {
                            merged.remove(&(wx, wz));
                        }
                    }
                }
            }
        }
        merged.into_iter().map(|((x, z), d)| (x, z, d)).collect()
    }

    pub fn set_basin_deltas(&mut self, entries: &[(i32, i32, f32)]) {
        for grid in &mut self.clusters {
            grid.persisted_cell_deltas.clear();
            for &(x, z, d) in entries {
                if d.abs() >= 0.01 {
                    grid.persisted_cell_deltas.insert((x, z), d);
                }
            }
        }
    }
}
