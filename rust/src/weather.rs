use glam::{Vec2, Vec3};

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StormKind {
    HighPressure = 0,
    SquallLine = 1,
    Cyclone = 2,
    FairCumulus = 3,
    ColdFront = 4,
    Supercell = 5,
    SuperCyclone = 6,
}

impl StormKind {
    pub fn from_u8(v: u8) -> Self {
        match v {
            0 => StormKind::HighPressure,
            1 => StormKind::SquallLine,
            2 => StormKind::Cyclone,
            3 => StormKind::FairCumulus,
            4 => StormKind::ColdFront,
            5 => StormKind::Supercell,
            6 => StormKind::SuperCyclone,
            _ => StormKind::FairCumulus,
        }
    }

    #[inline]
    pub fn is_cyclonic(self) -> bool {
        matches!(self, StormKind::Cyclone | StormKind::SuperCyclone)
    }
}

#[derive(Clone, Copy, Debug)]
pub struct StormCell {
    pub id: u32,
    pub kind: StormKind,
    pub center: Vec2,
    pub velocity: Vec2,
    pub radius: f32,
    /// Half-length of a linear front (SquallLine / ColdFront) perpendicular to `velocity`.
    pub half_length: f32,
    pub intensity: f32,
    pub swirl: f32,
    pub updraft: f32,
    pub age: f32,
    pub max_age: f32,
}

impl StormCell {
    /// Smooth fade-in and fade-out envelope over the cell's lifetime.
    #[inline]
    pub fn lifecycle_envelope(&self) -> f32 {
        let fade_in = (self.age / 40.0).clamp(0.0, 1.0);
        let fade_out = ((self.max_age - self.age) / 45.0).clamp(0.0, 1.0);
        fade_in * fade_out
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub struct WeatherSample {
    pub wind_3d: Vec3,
    pub rain: f32,
    pub thunder: f32,
    pub pressure_hpa: f32,
}

pub struct WeatherSystem {
    pub seed: u64,
    pub sim_time: f32,
    pub next_cell_id: u32,
    pub base_wind_angle: f32,
    pub target_wind_angle: f32,
    pub base_breeze: f32,
    pub vanilla_rain: f32,
    pub vanilla_thunder: f32,
    pub cells: Vec<StormCell>,
    spawn_cooldown: f32,
    cyclone_cooldown: f32,
    coupling_cooldown: f32,
    rng_state: u64,
}

impl WeatherSystem {
    pub fn new(seed: u64) -> Self {
        let h = seed.wrapping_mul(0x9E37_79B9_7F4A_7C15);
        let init_angle = ((h >> 40) as f32 / 16_777_216.0) * std::f32::consts::TAU;
        let init_breeze = (((h ^ (h >> 17)) >> 40) as f32 / 16_777_216.0) * 0.40;
        Self {
            seed,
            sim_time: 0.0,
            next_cell_id: 1,
            base_wind_angle: init_angle,
            target_wind_angle: init_angle,
            base_breeze: init_breeze,
            vanilla_rain: 0.0,
            vanilla_thunder: 0.0,
            cells: Vec::with_capacity(12),
            spawn_cooldown: 2.0,
            cyclone_cooldown: 0.0,
            coupling_cooldown: 25.0,
            rng_state: splitmix64(seed ^ 0xBF58_476D_1CE4_E5B9),
        }
    }

    #[inline]
    fn next_rand_f32(&mut self) -> f32 {
        self.rng_state = splitmix64(self.rng_state.wrapping_add(0x9E37_79B9_7F4A_7C15));
        ((self.rng_state >> 40) as f32) / 16_777_216.0
    }

    #[inline]
    fn count_kind(&self, kind: StormKind) -> usize {
        self.cells.iter().filter(|c| c.kind == kind).count()
    }

    pub fn step<F>(
        &mut self,
        dt: f32,
        anchors: &[(i32, i32)],
        vanilla_rain_raw: f32,
        vanilla_thunder_raw: f32,
        sample_wet_ratio: F,
    ) where
        F: Fn(f32, f32, f32) -> f32,
    {
        let dt_pos = dt.max(0.0);
        self.sim_time += dt_pos;
        self.cyclone_cooldown = (self.cyclone_cooldown - dt_pos).max(0.0);
        self.coupling_cooldown = (self.coupling_cooldown - dt_pos).max(0.0);

        let rain_clamped = vanilla_rain_raw.clamp(0.0, 1.0);
        let thunder_clamped = vanilla_thunder_raw.clamp(0.0, 1.0);
        let rain_tau = if rain_clamped >= self.vanilla_rain { 35.0 } else { 120.0 };
        let thunder_tau = if thunder_clamped >= self.vanilla_thunder { 35.0 } else { 120.0 };
        self.vanilla_rain += (rain_clamped - self.vanilla_rain) * (dt_pos / rain_tau).min(1.0);
        self.vanilla_thunder +=
            (thunder_clamped - self.vanilla_thunder) * (dt_pos / thunder_tau).min(1.0);

        // Slowly meander synoptic base wind direction
        let target_delta =
            0.25 * (self.sim_time * 0.004).sin() + 0.12 * (self.sim_time * 0.011).cos();
        let desired_angle = (self.target_wind_angle + target_delta).rem_euclid(std::f32::consts::TAU);
        let mut diff = (desired_angle - self.base_wind_angle).rem_euclid(std::f32::consts::TAU);
        if diff > std::f32::consts::PI {
            diff -= std::f32::consts::TAU;
        }
        self.base_wind_angle = (self.base_wind_angle + diff.clamp(-0.02 * dt_pos, 0.02 * dt_pos))
            .rem_euclid(std::f32::consts::TAU);

        // 1. Storm-to-storm steering interactions:
        //    - HighPressure steering barrier deflects approaching cyclones/squalls
        //    - Fujiwhara orbital steering between nearby cyclones
        //    - Cyclone-Squall tangential advection along forward-right quadrant
        let n = self.cells.len();
        let mut vel_deltas = vec![Vec2::ZERO; n];
        for i in 0..n {
            let ci = self.cells[i];
            if ci.kind.is_cyclonic() || ci.kind == StormKind::SquallLine {
                for j in 0..n {
                    if i == j {
                        continue;
                    }
                    let cj = self.cells[j];
                    let rel = ci.center - cj.center;
                    let dist = rel.length();
                    if dist < 1.0 {
                        continue;
                    }
                    if cj.kind == StormKind::HighPressure {
                        let barrier = cj.radius * 1.65;
                        if dist < barrier {
                            let w = 1.0 - (dist / barrier);
                            let r_hat = rel / dist;
                            // Clockwise anticyclonic deflection + outward push
                            let tangent = Vec2::new(r_hat.y, -r_hat.x);
                            vel_deltas[i] += (r_hat * 0.45 + tangent * 0.85) * (0.55 * w * cj.intensity * dt_pos);
                        }
                    } else if ci.kind.is_cyclonic() && cj.kind.is_cyclonic() {
                        let interact_r = (ci.radius + cj.radius) * 1.15;
                        if dist < interact_r {
                            let w = 1.0 - (dist / interact_r);
                            let r_hat = rel / dist;
                            // Mutual counter-clockwise Fujiwhara orbit + gentle inward attraction
                            let tangent = Vec2::new(-r_hat.y, r_hat.x);
                            vel_deltas[i] += (tangent * 0.85 - r_hat * 0.25) * (0.45 * w * cj.intensity * dt_pos);
                        }
                    } else if ci.kind == StormKind::SquallLine && cj.kind.is_cyclonic() {
                        let wrap_r = cj.radius * 1.35;
                        if dist < wrap_r {
                            let w = 1.0 - (dist / wrap_r);
                            let r_hat = rel / dist;
                            let tangent = Vec2::new(-r_hat.y, r_hat.x);
                            vel_deltas[i] += tangent * (0.65 * w * cj.intensity * dt_pos);
                        }
                    }
                }
            }
        }
        for i in 0..n {
            self.cells[i].velocity = (self.cells[i].velocity + vel_deltas[i]).clamp_length_max(3.6);
        }

        // 2. Fujiwhara Merger: coalesce close cyclone pairs into a cap-bypassing SUPER_CYCLONE
        let mut merged_remove = vec![false; self.cells.len()];
        let mut new_mergers: Vec<StormCell> = Vec::new();
        for i in 0..self.cells.len() {
            if merged_remove[i] || !self.cells[i].kind.is_cyclonic() {
                continue;
            }
            for j in (i + 1)..self.cells.len() {
                if merged_remove[j] || !self.cells[j].kind.is_cyclonic() {
                    continue;
                }
                let a = self.cells[i];
                let b = self.cells[j];
                let merge_dist = (a.radius + b.radius) * 0.32;
                if (a.center - b.center).length() <= merge_dist {
                    merged_remove[i] = true;
                    merged_remove[j] = true;
                    let w_sum = (a.intensity + b.intensity).max(0.1);
                    let center = (a.center * a.intensity + b.center * b.intensity) / w_sum;
                    let velocity = (a.velocity * a.intensity + b.velocity * b.intensity) / w_sum;
                    let combined_intensity = ((a.intensity + b.intensity) * 0.80).clamp(1.30, 2.15);
                    let combined_swirl = ((a.swirl + b.swirl) * 0.80).clamp(13.5, 19.5);
                    let combined_radius = (a.radius.max(b.radius) * 1.18).clamp(360.0, 680.0);
                    let id = self.next_cell_id;
                    self.next_cell_id = self.next_cell_id.wrapping_add(1).max(1);
                    new_mergers.push(StormCell {
                        id,
                        kind: StormKind::SuperCyclone,
                        center,
                        velocity,
                        radius: combined_radius,
                        half_length: 0.0,
                        intensity: combined_intensity,
                        swirl: combined_swirl,
                        updraft: (a.updraft.max(b.updraft) * 1.15).min(7.5),
                        age: 45.0, // Already spun up
                        max_age: 1450.0,
                    });
                    break;
                }
            }
        }
        if !new_mergers.is_empty() {
            let mut idx = 0;
            self.cells.retain(|_| {
                let keep = !merged_remove[idx];
                idx += 1;
                keep
            });
            self.cells.extend(new_mergers);
        }

        // 3. Advance cells & apply cyclone ocean sustain vs. landfall spin-down
        let mut had_cyclone_dissipate = false;
        for cell in &mut self.cells {
            cell.center += cell.velocity * dt_pos;
            if cell.kind.is_cyclonic() {
                let wet_ratio = sample_wet_ratio(cell.center.x, cell.center.y, cell.radius * 0.45);
                if wet_ratio >= 0.50 {
                    let cap = if cell.kind == StormKind::SuperCyclone { 2.05 } else { 1.25 };
                    cell.intensity = (cell.intensity + 0.006 * dt_pos).min(cap);
                    cell.age += dt_pos * 0.75;
                } else if wet_ratio < 0.35 {
                    // Landfall spin-down: fill central pressure and shrink radius
                    cell.intensity = (cell.intensity - 0.022 * dt_pos).max(0.0);
                    cell.radius = (cell.radius - 1.8 * dt_pos).max(120.0);
                    cell.age += dt_pos * 1.85;
                    if cell.kind == StormKind::SuperCyclone && cell.intensity < 1.15 {
                        cell.kind = StormKind::Cyclone;
                    }
                    if cell.intensity <= 0.10 {
                        had_cyclone_dissipate = true;
                    }
                } else {
                    cell.age += dt_pos;
                }
            } else {
                cell.age += dt_pos;
            }
        }
        if had_cyclone_dissipate {
            self.cyclone_cooldown = 240.0;
        }

        // 4. Cyclone-Squall & Cold-Front convective triggering
        if self.coupling_cooldown <= 0.0 {
            let mut spawned_child: Option<StormCell> = None;
            let squall_count = self.count_kind(StormKind::SquallLine);
            let supercell_count = self.count_kind(StormKind::Supercell);
            for c in &self.cells {
                if c.kind.is_cyclonic() && c.intensity >= 1.05 && squall_count < 2 {
                    let fwd = c.velocity.normalize_or_zero();
                    let fwd = if fwd.length_squared() > 1e-4 { fwd } else { Vec2::X };
                    let right = Vec2::new(-fwd.y, fwd.x);
                    let spawn_pos = c.center + fwd * (c.radius * 0.72) + right * (c.radius * 0.25);
                    let id = self.next_cell_id;
                    self.next_cell_id = self.next_cell_id.wrapping_add(1).max(1);
                    spawned_child = Some(StormCell {
                        id,
                        kind: StormKind::SquallLine,
                        center: spawn_pos,
                        velocity: fwd * 2.1,
                        radius: 110.0,
                        half_length: 260.0,
                        intensity: (c.intensity * 0.75).clamp(0.7, 1.15),
                        swirl: 0.0,
                        updraft: 3.6,
                        age: 0.0,
                        max_age: 480.0,
                    });
                    break;
                } else if c.kind == StormKind::ColdFront && supercell_count < 3 {
                    let fwd = c.velocity.normalize_or_zero();
                    let fwd = if fwd.length_squared() > 1e-4 { fwd } else { Vec2::X };
                    let spawn_pos = c.center + fwd * (c.radius * 0.55);
                    let id = self.next_cell_id;
                    self.next_cell_id = self.next_cell_id.wrapping_add(1).max(1);
                    spawned_child = Some(StormCell {
                        id,
                        kind: StormKind::Supercell,
                        center: spawn_pos,
                        velocity: c.velocity * 1.15,
                        radius: 125.0,
                        half_length: 0.0,
                        intensity: 0.95,
                        swirl: 3.2,
                        updraft: 4.5,
                        age: 0.0,
                        max_age: 420.0,
                    });
                    break;
                }
            }
            if let Some(child) = spawned_child {
                self.cells.push(child);
                self.coupling_cooldown = 95.0;
            }
        }

        // 5. Cull expired or far-away cells (> 1800 blocks from every anchor)
        let mut cyc_expired = false;
        self.cells.retain(|c| {
            if c.age >= c.max_age || c.intensity <= 0.05 {
                if c.kind.is_cyclonic() {
                    cyc_expired = true;
                }
                return false;
            }
            if anchors.is_empty() {
                return true;
            }
            anchors.iter().any(|&(ax, az)| {
                let dx = c.center.x - ax as f32;
                let dz = c.center.y - az as f32;
                dx * dx + dz * dz <= 1800.0 * 1800.0
            })
        });
        if cyc_expired {
            self.cyclone_cooldown = self.cyclone_cooldown.max(240.0);
        }

        // 6. Synoptic spawn budget (3..9 cells depending on vanilla storminess)
        let target_count = (4.0 + self.vanilla_rain * 3.0 + self.vanilla_thunder * 2.0).round() as usize;
        let target_count = target_count.clamp(3, 9);

        self.spawn_cooldown = (self.spawn_cooldown - dt_pos).max(0.0);
        if !anchors.is_empty() && self.cells.len() < target_count && self.spawn_cooldown <= 0.0 {
            let anchor_idx = (self.next_rand_f32() * anchors.len() as f32) as usize % anchors.len();
            let (ax, az) = anchors[anchor_idx];
            self.spawn_cell_near(Vec2::new(ax as f32, az as f32), &sample_wet_ratio);
            self.spawn_cooldown = 55.0;
        }
    }

    fn spawn_cell_near<F>(&mut self, anchor: Vec2, sample_wet_ratio: &F)
    where
        F: Fn(f32, f32, f32) -> f32,
    {
        let base_dir = Vec2::new(self.base_wind_angle.cos(), self.base_wind_angle.sin());
        let perp = Vec2::new(-base_dir.y, base_dir.x);

        let upwind_dist = 420.0 + self.next_rand_f32() * 520.0;
        let lateral = (self.next_rand_f32() - 0.5) * 780.0;
        let center = anchor - base_dir * upwind_dist + perp * lateral;

        // Check if inside HighPressure subsidence suppression zone
        let suppressed_by_hp = self.cells.iter().any(|c| {
            c.kind == StormKind::HighPressure
                && (c.center - center).length() < c.radius * 1.35
        });

        let hp_count = self.count_kind(StormKind::HighPressure);
        let front_count = self.count_kind(StormKind::ColdFront);
        let supercell_count = self.count_kind(StormKind::Supercell);
        let squall_count = self.count_kind(StormKind::SquallLine);
        let cyc_count = self.count_kind(StormKind::Cyclone) + self.count_kind(StormKind::SuperCyclone);

        let roll = self.next_rand_f32();
        let storm_bias = self.vanilla_rain * 0.25 + self.vanilla_thunder * 0.35;
        let kind = if suppressed_by_hp {
            if hp_count < 3 && roll < 0.30 {
                StormKind::HighPressure
            } else {
                StormKind::FairCumulus
            }
        } else if roll < (0.18 - storm_bias * 0.12).max(0.06) && hp_count < 3 {
            StormKind::HighPressure
        } else if roll < 0.36 {
            StormKind::FairCumulus
        } else if roll < 0.52 && front_count < 2 {
            StormKind::ColdFront
        } else if roll < 0.70 && supercell_count < 3 {
            StormKind::Supercell
        } else if roll < 0.85 && squall_count < 2 {
            StormKind::SquallLine
        } else if cyc_count < 2
            && self.cyclone_cooldown <= 0.0
            && sample_wet_ratio(center.x, center.y, 180.0) >= 0.65
        {
            StormKind::Cyclone
        } else if supercell_count < 3 {
            StormKind::Supercell
        } else {
            StormKind::FairCumulus
        };

        let speed = match kind {
            StormKind::HighPressure => 0.35 + self.next_rand_f32() * 0.4,
            StormKind::FairCumulus => 0.8 + self.next_rand_f32() * 0.6,
            StormKind::ColdFront => 0.9 + self.next_rand_f32() * 0.7,
            StormKind::Supercell => 1.1 + self.next_rand_f32() * 0.8,
            StormKind::SquallLine => 1.4 + self.next_rand_f32() * 1.0,
            StormKind::Cyclone | StormKind::SuperCyclone => 0.7 + self.next_rand_f32() * 0.8,
        };
        let angle_jitter = (self.next_rand_f32() - 0.5) * 0.45;
        let move_angle = self.base_wind_angle + angle_jitter;
        let velocity = Vec2::new(move_angle.cos(), move_angle.sin()) * speed;

        let scale_roll = self.next_rand_f32();
        let (radius, half_length, intensity, swirl, updraft, max_age) = match kind {
            StormKind::HighPressure => (
                260.0 + scale_roll * 220.0,
                0.0,
                0.75 + self.next_rand_f32() * 0.3,
                0.0,
                -0.6,
                650.0 + self.next_rand_f32() * 450.0,
            ),
            StormKind::FairCumulus => (
                180.0 + scale_roll * 160.0,
                0.0,
                0.55 + self.next_rand_f32() * 0.25,
                0.0,
                0.4,
                500.0 + self.next_rand_f32() * 400.0,
            ),
            StormKind::ColdFront => (
                110.0 + scale_roll * 60.0,
                380.0 + scale_roll * 240.0,
                0.70 + self.next_rand_f32() * 0.35 + self.vanilla_rain * 0.2,
                0.0,
                1.8 + self.next_rand_f32() * 1.2,
                800.0 + self.next_rand_f32() * 450.0,
            ),
            StormKind::Supercell => (
                95.0 + scale_roll * 70.0,
                0.0,
                0.85 + self.next_rand_f32() * 0.45 + self.vanilla_thunder * 0.25,
                3.0 + self.next_rand_f32() * 2.5,
                4.2 + self.next_rand_f32() * 2.2,
                540.0 + self.next_rand_f32() * 360.0,
            ),
            StormKind::SquallLine => (
                85.0 + scale_roll * 75.0,
                220.0 + scale_roll * 220.0,
                0.65 + self.next_rand_f32() * 0.45 + self.vanilla_rain * 0.25,
                0.0,
                2.8 + self.next_rand_f32() * 2.0,
                720.0 + self.next_rand_f32() * 480.0,
            ),
            StormKind::Cyclone => (
                240.0 + scale_roll * 240.0, // standard cap <= 480
                0.0,
                (0.75 + self.next_rand_f32() * 0.40 + self.vanilla_thunder * 0.20).min(1.25),
                8.5 + self.next_rand_f32() * 5.0,
                3.4 + self.next_rand_f32() * 2.2,
                900.0 + self.next_rand_f32() * 600.0,
            ),
            StormKind::SuperCyclone => (
                480.0,
                0.0,
                1.55,
                16.0,
                5.5,
                1200.0,
            ),
        };

        let id = self.next_cell_id;
        self.next_cell_id = self.next_cell_id.wrapping_add(1).max(1);
        self.cells.push(StormCell {
            id,
            kind,
            center,
            velocity,
            radius,
            half_length,
            intensity,
            swirl,
            updraft,
            age: 0.0,
            max_age,
        });
    }

    /// Evaluates mean 3D wind (with altitude shear, without high-frequency gusts),
    /// local rain/thunder, and barometric pressure.
    pub fn sample_mean_at(&self, pos: Vec3, sea_level: f32) -> (WeatherSample, f32) {
        let pos_xz = Vec2::new(pos.x, pos.z);

        let alt = (pos.y - sea_level).max(0.0);
        let shear_t = ((alt - 25.0) / 110.0).clamp(0.0, 1.0);
        let shear_angle = self.base_wind_angle + shear_t * 0.48;
        let base_speed =
            (3.5 + self.base_breeze * 3.0 + self.vanilla_rain * 2.5) * (1.0 + 0.65 * shear_t);
        let mut wind_horiz = Vec2::new(shear_angle.cos(), shear_angle.sin()) * base_speed;
        let mut wind_vert = 0.0f32;
        let mut rain = self.vanilla_rain * 0.85;
        let mut thunder = self.vanilla_thunder * 0.85;
        let mut pressure_hpa = 1013.25f32;
        let mut calm_suppress = 0.0f32;
        let mut max_cell_intensity = 0.0f32;

        for cell in &self.cells {
            let env = cell.lifecycle_envelope();
            if env <= 0.001 {
                continue;
            }
            let eff = cell.intensity * env;

            match cell.kind {
                StormKind::HighPressure => {
                    let rel = pos_xz - cell.center;
                    let dist = rel.length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        calm_suppress = calm_suppress.max(w * env * 0.85);
                        pressure_hpa += 6.5 * w * env;
                        if dist > 1.0 {
                            let r_hat = rel / dist;
                            let tangent = Vec2::new(r_hat.y, -r_hat.x); // clockwise anticyclonic outflow
                            wind_horiz += (r_hat * 1.4 + tangent * 1.8) * w * env;
                        }
                        wind_vert += cell.updraft * w * env;
                    }
                }
                StormKind::FairCumulus => {
                    let dist = (pos_xz - cell.center).length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        pressure_hpa += 0.8 * w * env;
                        wind_vert += cell.updraft * w * env;
                    }
                }
                StormKind::ColdFront => {
                    let fwd = cell.velocity.normalize_or_zero();
                    let fwd = if fwd.length_squared() > 1e-6 { fwd } else { Vec2::X };
                    let perp = Vec2::new(-fwd.y, fwd.x);
                    let rel = pos_xz - cell.center;
                    let along = rel.dot(perp);
                    let clamped_along = along.clamp(-cell.half_length, cell.half_length);
                    let closest = cell.center + perp * clamped_along;
                    let dist = (pos_xz - closest).length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        wind_horiz += (fwd * 5.2 + perp * 2.4) * (eff * w);
                        wind_vert += cell.updraft * eff * w;
                        rain += 0.65 * eff * w;
                        thunder += 0.35 * eff * w;
                        pressure_hpa -= 10.5 * eff * w;
                        max_cell_intensity = max_cell_intensity.max(eff * w * 0.85);
                    }
                }
                StormKind::Supercell => {
                    let rel = pos_xz - cell.center;
                    let dist = rel.length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        let fwd = cell.velocity.normalize_or_zero();
                        let fwd = if fwd.length_squared() > 1e-6 { fwd } else { Vec2::X };
                        if dist > 1e-3 {
                            let r_hat = rel / dist;
                            let tangent = Vec2::new(-r_hat.y, r_hat.x);
                            // Rotating mesocyclone + strong surface outflow gusts
                            wind_horiz += (tangent * cell.swirl + r_hat * 3.5 + fwd * 4.0) * (eff * w);
                        }
                        wind_vert += cell.updraft * eff * w;
                        rain += 1.05 * eff * w;
                        thunder += 1.10 * eff * w;
                        pressure_hpa -= 18.0 * eff * w;
                        max_cell_intensity = max_cell_intensity.max(eff * w * 1.1);
                    }
                }
                StormKind::SquallLine => {
                    let fwd = cell.velocity.normalize_or_zero();
                    let fwd = if fwd.length_squared() > 1e-6 { fwd } else { Vec2::X };
                    let perp = Vec2::new(-fwd.y, fwd.x);
                    let rel = pos_xz - cell.center;
                    let along = rel.dot(perp);
                    let clamped_along = along.clamp(-cell.half_length, cell.half_length);
                    let closest = cell.center + perp * clamped_along;
                    let dist = (pos_xz - closest).length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        let signed_fwd = rel.dot(fwd);
                        wind_horiz += fwd * (8.5 * eff * w);
                        let edge_sign = (signed_fwd / (cell.radius * 0.5)).clamp(-1.0, 1.0);
                        wind_vert += cell.updraft * eff * w * edge_sign;
                        rain += 0.85 * eff * w;
                        thunder += 0.65 * eff * w;
                        pressure_hpa -= 15.0 * eff * w;
                        max_cell_intensity = max_cell_intensity.max(eff * w);
                    }
                }
                StormKind::Cyclone | StormKind::SuperCyclone => {
                    let rel = pos_xz - cell.center;
                    let dist = rel.length();
                    if dist < cell.radius {
                        let r_norm = (dist / cell.radius).clamp(0.0, 1.0);
                        let outer_fade = 1.0 - r_norm;
                        let outer_smooth = outer_fade * outer_fade * (3.0 - 2.0 * outer_fade);
                        let eyewall = (r_norm / 0.24).clamp(0.0, 1.0);
                        let eyewall_smooth = eyewall * eyewall * (3.0 - 2.0 * eyewall);
                        let wind_profile = eyewall_smooth * outer_smooth;

                        if dist > 1e-3 {
                            let r_hat = rel / dist;
                            let tangent = Vec2::new(-r_hat.y, r_hat.x);
                            let swirl_vec = tangent * cell.swirl - r_hat * (cell.swirl * 0.30);
                            wind_horiz += swirl_vec * eff * wind_profile;
                        }
                        if r_norm < 0.16 {
                            let eye_t = 1.0 - (r_norm / 0.16);
                            calm_suppress = calm_suppress.max(eye_t * env * 0.75);
                        }
                        let vert_profile = if r_norm < 0.45 {
                            eyewall_smooth * outer_smooth
                        } else {
                            -0.35 * outer_smooth
                        };
                        wind_vert += cell.updraft * eff * vert_profile;
                        rain += 0.95 * eff * wind_profile;
                        thunder += 0.85 * eff * wind_profile;
                        let p_drop = if cell.kind == StormKind::SuperCyclone { 56.0 } else { 44.0 };
                        pressure_hpa -= p_drop * eff * outer_smooth;
                        max_cell_intensity = max_cell_intensity.max(eff * wind_profile);
                    }
                }
            }
        }

        if calm_suppress > 0.0 {
            let target_len = wind_horiz.length().min(1.2);
            let cur_len = wind_horiz.length();
            if cur_len > 1e-4 {
                let new_len = cur_len + (target_len - cur_len) * calm_suppress;
                wind_horiz = (wind_horiz / cur_len) * new_len;
            }
        }

        let storminess = (rain * 0.7 + thunder * 0.5 + max_cell_intensity * 0.6).clamp(0.0, 1.4);
        let sample = WeatherSample {
            wind_3d: Vec3::new(wind_horiz.x, wind_vert, wind_horiz.y),
            rain: rain.clamp(0.0, 1.45),
            thunder: thunder.clamp(0.0, 1.35),
            pressure_hpa: pressure_hpa.clamp(920.0, 1032.0),
        };
        (sample, storminess)
    }

    /// Evaluates 3D wind (with altitude shear & gusts), local rain/thunder, and barometric pressure.
    pub fn sample_at(&self, pos: Vec3, sea_level: f32) -> WeatherSample {
        let (mut sample, storminess) = self.sample_mean_at(pos, sea_level);

        if storminess > 0.05 {
            let phase_a = self.sim_time * 0.85 + pos.x * 0.035 - pos.z * 0.025;
            let phase_b = self.sim_time * 0.52 + pos.x * 0.018 + pos.z * 0.041;
            let gust_wave = 0.6 * phase_a.sin() + 0.4 * phase_b.cos();
            let speed_mult = 1.0 + gust_wave * 0.30 * storminess.min(1.0);
            let angle_jitter = (0.55 * (phase_a * 1.17).cos() + 0.45 * (phase_b * 0.73).sin())
                * 0.26
                * storminess.min(1.0);
            let (s, c) = angle_jitter.sin_cos();
            let wx = sample.wind_3d.x;
            let wz = sample.wind_3d.z;
            sample.wind_3d.x = (wx * c - wz * s) * speed_mult;
            sample.wind_3d.z = (wx * s + wz * c) * speed_mult;
            sample.wind_3d.y += gust_wave * 1.15 * storminess;
        }

        sample
    }

    /// Mean regional sample without high-frequency gusts, suitable for wave PDE forcing.
    pub fn sample_regional_forcing(&self, pos_xz: Vec2, sea_level: f32) -> WeatherSample {
        let (mut s, _) = self.sample_mean_at(Vec3::new(pos_xz.x, sea_level, pos_xz.y), sea_level);
        s.wind_3d.y = 0.0;
        s
    }
}

#[inline]
fn splitmix64(mut x: u64) -> u64 {
    x = x.wrapping_add(0x9E37_79B9_7F4A_7C15);
    x = (x ^ (x >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    x = (x ^ (x >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    x ^ (x >> 31)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cyclone_has_swirl_calm_eye_and_low_pressure() {
        let mut ws = WeatherSystem::new(42);
        ws.cells.push(StormCell {
            id: 1,
            kind: StormKind::Cyclone,
            center: Vec2::new(0.0, 0.0),
            velocity: Vec2::new(1.0, 0.0),
            radius: 400.0,
            half_length: 0.0,
            intensity: 1.0,
            swirl: 12.0,
            updraft: 4.0,
            age: 100.0,
            max_age: 1000.0,
        });

        let eye = ws.sample_at(Vec3::new(0.0, 64.0, 0.0), 63.0);
        let wall = ws.sample_at(Vec3::new(110.0, 64.0, 0.0), 63.0);
        assert!(eye.pressure_hpa < 980.0);
        assert!(wall.wind_3d.length() > eye.wind_3d.length() + 4.0);
    }

    #[test]
    fn fujiwhara_merger_creates_super_cyclone() {
        let mut ws = WeatherSystem::new(7);
        for id in 1..=2 {
            ws.cells.push(StormCell {
                id,
                kind: StormKind::Cyclone,
                center: Vec2::new(if id == 1 { -20.0 } else { 20.0 }, 0.0),
                velocity: Vec2::ZERO,
                radius: 300.0,
                half_length: 0.0,
                intensity: 1.0,
                swirl: 11.0,
                updraft: 4.0,
                age: 100.0,
                max_age: 1000.0,
            });
        }
        ws.step(0.05, &[], 0.0, 0.0, |_, _, _| 1.0);
        assert_eq!(ws.cells.len(), 1);
        assert_eq!(ws.cells[0].kind, StormKind::SuperCyclone);
        assert!(ws.cells[0].intensity > 1.25);
    }

    #[test]
    fn landfall_spindown_weakens_cyclone() {
        let mut ws = WeatherSystem::new(9);
        ws.cells.push(StormCell {
            id: 1,
            kind: StormKind::Cyclone,
            center: Vec2::ZERO,
            velocity: Vec2::ZERO,
            radius: 300.0,
            half_length: 0.0,
            intensity: 1.0,
            swirl: 11.0,
            updraft: 4.0,
            age: 100.0,
            max_age: 1000.0,
        });
        ws.step(10.0, &[], 0.0, 0.0, |_, _, _| 0.1);
        assert!(ws.cells[0].intensity < 0.85);
        assert!(ws.cells[0].radius < 290.0);
    }
}
