use glam::{Vec2, Vec3};

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StormKind {
    Doldrums = 0,
    SquallLine = 1,
    Cyclone = 2,
}

impl StormKind {
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => StormKind::SquallLine,
            2 => StormKind::Cyclone,
            _ => StormKind::Doldrums,
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct StormCell {
    pub id: u32,
    pub kind: StormKind,
    pub center: Vec2,
    pub velocity: Vec2,
    pub radius: f32,
    /// Half-length of a SquallLine front perpendicular to `velocity` (0.0 for circular cells).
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
            cells: Vec::with_capacity(8),
            spawn_cooldown: 2.0,
            rng_state: splitmix64(seed ^ 0xBF58_476D_1CE4_E5B9),
        }
    }

    #[inline]
    fn next_rand_f32(&mut self) -> f32 {
        self.rng_state = splitmix64(self.rng_state.wrapping_add(0x9E37_79B9_7F4A_7C15));
        ((self.rng_state >> 40) as f32) / 16_777_216.0
    }

    pub fn step<F>(
        &mut self,
        dt: f32,
        anchors: &[(i32, i32)],
        vanilla_rain_raw: f32,
        vanilla_thunder_raw: f32,
        is_open_ocean: F,
    ) where
        F: Fn(f32, f32) -> bool,
    {
        let dt_pos = dt.max(0.0);
        self.sim_time += dt_pos;

        let rain_clamped = vanilla_rain_raw.clamp(0.0, 1.0);
        let thunder_clamped = vanilla_thunder_raw.clamp(0.0, 1.0);
        let rain_tau = if rain_clamped >= self.vanilla_rain { 35.0 } else { 120.0 };
        let thunder_tau = if thunder_clamped >= self.vanilla_thunder { 35.0 } else { 120.0 };
        self.vanilla_rain += (rain_clamped - self.vanilla_rain) * (dt_pos / rain_tau).min(1.0);
        self.vanilla_thunder +=
            (thunder_clamped - self.vanilla_thunder) * (dt_pos / thunder_tau).min(1.0);

        // Slowly meander synoptic base wind direction
        let target_delta = 0.25 * (self.sim_time * 0.004).sin() + 0.12 * (self.sim_time * 0.011).cos();
        let desired_angle = (self.target_wind_angle + target_delta).rem_euclid(std::f32::consts::TAU);
        let mut diff = (desired_angle - self.base_wind_angle).rem_euclid(std::f32::consts::TAU);
        if diff > std::f32::consts::PI {
            diff -= std::f32::consts::TAU;
        }
        self.base_wind_angle = (self.base_wind_angle + diff.clamp(-0.02 * dt_pos, 0.02 * dt_pos))
            .rem_euclid(std::f32::consts::TAU);

        // Advance active storm cells & apply ocean/land cyclone lifecycle
        for cell in &mut self.cells {
            cell.center += cell.velocity * dt_pos;
            if cell.kind == StormKind::Cyclone {
                if is_open_ocean(cell.center.x, cell.center.y) {
                    cell.intensity = (cell.intensity + 0.006 * dt_pos).min(1.45);
                    cell.age += dt_pos * 0.75;
                } else {
                    cell.intensity = (cell.intensity - 0.014 * dt_pos).max(0.15);
                    cell.age += dt_pos * 1.65;
                }
            } else {
                cell.age += dt_pos;
            }
        }

        // Cull expired or far-away cells (> 1800 blocks from every anchor)
        self.cells.retain(|c| {
            if c.age >= c.max_age || c.intensity <= 0.05 {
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

        // Target storm cell count: 3 independent cells at baseline, up to 7 when vanilla storms rage
        let target_count = (3.0 + self.vanilla_rain * 2.5 + self.vanilla_thunder * 1.5).round() as usize;
        let target_count = target_count.clamp(2, 8);

        self.spawn_cooldown = (self.spawn_cooldown - dt_pos).max(0.0);
        if !anchors.is_empty() && self.cells.len() < target_count && self.spawn_cooldown <= 0.0 {
            let anchor_idx = (self.next_rand_f32() * anchors.len() as f32) as usize % anchors.len();
            let (ax, az) = anchors[anchor_idx];
            self.spawn_cell_near(Vec2::new(ax as f32, az as f32));
            self.spawn_cooldown = 75.0;
        }
    }

    fn spawn_cell_near(&mut self, anchor: Vec2) {
        let base_dir = Vec2::new(self.base_wind_angle.cos(), self.base_wind_angle.sin());
        let perp = Vec2::new(-base_dir.y, base_dir.x);

        let roll = self.next_rand_f32();
        let storm_bias = self.vanilla_rain * 0.25 + self.vanilla_thunder * 0.35;
        let kind = if roll < (0.22 - storm_bias * 0.15).max(0.08) {
            StormKind::Doldrums
        } else if roll < 0.62 {
            StormKind::SquallLine
        } else {
            StormKind::Cyclone
        };

        // Spawn 420..920 blocks upwind with lateral scatter so large systems drift naturally into view
        let upwind_dist = 420.0 + self.next_rand_f32() * 500.0;
        let lateral = (self.next_rand_f32() - 0.5) * 760.0;
        let center = anchor - base_dir * upwind_dist + perp * lateral;

        let speed = match kind {
            StormKind::Doldrums => 0.4 + self.next_rand_f32() * 0.5,
            StormKind::SquallLine => 1.2 + self.next_rand_f32() * 1.0,
            StormKind::Cyclone => 0.7 + self.next_rand_f32() * 0.8,
        };
        let angle_jitter = (self.next_rand_f32() - 0.5) * 0.45;
        let move_angle = self.base_wind_angle + angle_jitter;
        let velocity = Vec2::new(move_angle.cos(), move_angle.sin()) * speed;

        // Wide size/duration variation: from compact local squalls to sprawling 1,100m hurricanes
        let scale_roll = self.next_rand_f32();
        let (radius, half_length, intensity, swirl, updraft, max_age) = match kind {
            StormKind::Doldrums => (
                220.0 + scale_roll * 220.0,
                0.0,
                0.7 + self.next_rand_f32() * 0.3,
                0.0,
                0.0,
                600.0 + self.next_rand_f32() * 500.0,
            ),
            StormKind::SquallLine => (
                85.0 + scale_roll * 90.0,
                220.0 + scale_roll * 260.0,
                0.65 + self.next_rand_f32() * 0.45 + self.vanilla_rain * 0.25,
                0.0,
                2.8 + self.next_rand_f32() * 2.0,
                720.0 + self.next_rand_f32() * 480.0,
            ),
            StormKind::Cyclone => (
                240.0 + scale_roll * 340.0,
                0.0,
                0.75 + self.next_rand_f32() * 0.50 + self.vanilla_thunder * 0.25,
                8.5 + self.next_rand_f32() * 5.5,
                3.4 + self.next_rand_f32() * 2.4,
                900.0 + self.next_rand_f32() * 600.0,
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

        // 1. Synoptic base wind + altitude wind shear
        let alt = (pos.y - sea_level).max(0.0);
        let shear_t = ((alt - 25.0) / 110.0).clamp(0.0, 1.0);
        let shear_angle = self.base_wind_angle + shear_t * 0.48; // veers up to ~27.5 deg at altitude
        let base_speed =
            (3.5 + self.base_breeze * 3.0 + self.vanilla_rain * 2.5) * (1.0 + 0.65 * shear_t);
        let mut wind_horiz = Vec2::new(shear_angle.cos(), shear_angle.sin()) * base_speed;
        let mut wind_vert = 0.0f32;
        let mut rain = self.vanilla_rain * 0.85;
        let mut thunder = self.vanilla_thunder * 0.85;
        let mut pressure_hpa = 1013.25f32;
        let mut calm_suppress = 0.0f32;
        let mut max_cell_intensity = 0.0f32;

        // 2. Accumulate active storm cells
        for cell in &self.cells {
            let env = cell.lifecycle_envelope();
            if env <= 0.001 {
                continue;
            }
            let eff = cell.intensity * env;

            match cell.kind {
                StormKind::Doldrums => {
                    let dist = (pos_xz - cell.center).length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        calm_suppress = calm_suppress.max(w * env * 0.85);
                        pressure_hpa += 4.5 * w * env;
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
                    let to_p = pos_xz - closest;
                    let dist = to_p.length();
                    if dist < cell.radius {
                        let t = 1.0 - (dist / cell.radius);
                        let w = t * t * (3.0 - 2.0 * t);
                        let signed_fwd = rel.dot(fwd);
                        // Strong gust along squall propagation + slight lateral spread
                        wind_horiz += fwd * (8.5 * eff * w);
                        // Leading edge produces updraft; trailing edge produces downdraft
                        let edge_sign = (signed_fwd / (cell.radius * 0.5)).clamp(-1.0, 1.0);
                        wind_vert += cell.updraft * eff * w * edge_sign;
                        rain += 0.85 * eff * w;
                        thunder += 0.65 * eff * w;
                        pressure_hpa -= 15.0 * eff * w;
                        max_cell_intensity = max_cell_intensity.max(eff * w);
                    }
                }
                StormKind::Cyclone => {
                    let rel = pos_xz - cell.center;
                    let dist = rel.length();
                    if dist < cell.radius {
                        let r_norm = (dist / cell.radius).clamp(0.0, 1.0);
                        let outer_fade = 1.0 - r_norm;
                        let outer_smooth = outer_fade * outer_fade * (3.0 - 2.0 * outer_fade);
                        // Eye calm for r_norm < 0.16, eyewall peak around r_norm ~ 0.30
                        let eyewall = (r_norm / 0.24).clamp(0.0, 1.0);
                        let eyewall_smooth = eyewall * eyewall * (3.0 - 2.0 * eyewall);
                        let wind_profile = eyewall_smooth * outer_smooth;

                        if dist > 1e-3 {
                            let r_hat = rel / dist;
                            let tangent = Vec2::new(-r_hat.y, r_hat.x); // counter-clockwise swirl
                            let swirl_vec = tangent * cell.swirl - r_hat * (cell.swirl * 0.30);
                            wind_horiz += swirl_vec * eff * wind_profile;
                        }
                        if r_norm < 0.16 {
                            let eye_t = 1.0 - (r_norm / 0.16);
                            calm_suppress = calm_suppress.max(eye_t * env * 0.75);
                        }
                        // Eyewall updrafts, outer-band mild downdrafts
                        let vert_profile = if r_norm < 0.45 {
                            eyewall_smooth * outer_smooth
                        } else {
                            -0.35 * outer_smooth
                        };
                        wind_vert += cell.updraft * eff * vert_profile;
                        rain += 0.95 * eff * wind_profile;
                        thunder += 0.85 * eff * wind_profile;
                        pressure_hpa -= 46.0 * eff * outer_smooth;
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

        let storminess = (rain * 0.7 + thunder * 0.5 + max_cell_intensity * 0.6).clamp(0.0, 1.3);
        let sample = WeatherSample {
            wind_3d: Vec3::new(wind_horiz.x, wind_vert, wind_horiz.y),
            rain: rain.clamp(0.0, 1.35),
            thunder: thunder.clamp(0.0, 1.25),
            pressure_hpa: pressure_hpa.clamp(945.0, 1030.0),
        };
        (sample, storminess)
    }

    /// Evaluates 3D wind (with altitude shear & gusts), local rain/thunder, and barometric pressure.
    pub fn sample_at(&self, pos: Vec3, sea_level: f32) -> WeatherSample {
        let (mut sample, storminess) = self.sample_mean_at(pos, sea_level);

        // 3. Deterministic high-frequency gusts & turbulence (5..12s periods) in active weather
        if storminess > 0.05 {
            let phase_a = self.sim_time * 0.85 + pos.x * 0.035 - pos.z * 0.025;
            let phase_b = self.sim_time * 0.52 + pos.x * 0.018 + pos.z * 0.041;
            let gust_wave = 0.6 * phase_a.sin() + 0.4 * phase_b.cos();
            let speed_mult = 1.0 + gust_wave * 0.30 * storminess.min(1.0);
            let angle_jitter = (0.55 * (phase_a * 1.17).cos() + 0.45 * (phase_b * 0.73).sin())
                * 0.26
                * storminess.min(1.0); // up to ~15 deg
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
    use glam::Vec3Swizzles;

    #[test]
    fn cyclone_has_swirl_calm_eye_and_low_pressure() {
        let mut ws = WeatherSystem::new(42);
        ws.cells.push(StormCell {
            id: 1,
            kind: StormKind::Cyclone,
            center: Vec2::new(0.0, 0.0),
            velocity: Vec2::new(2.0, 0.0),
            radius: 200.0,
            half_length: 0.0,
            intensity: 1.0,
            swirl: 10.0,
            updraft: 4.0,
            age: 60.0,
            max_age: 400.0,
        });

        let eye = ws.sample_at(Vec3::new(0.0, 63.0, 0.0), 63.0);
        let eyewall = ws.sample_at(Vec3::new(56.0, 63.0, 0.0), 63.0);
        let outside = ws.sample_at(Vec3::new(400.0, 63.0, 0.0), 63.0);

        assert!(eye.pressure_hpa < 980.0, "expected deep low in eye, got {}", eye.pressure_hpa);
        assert!(eyewall.wind_3d.xz().length() > eye.wind_3d.xz().length() + 4.0);
        assert!(eyewall.wind_3d.y > 1.0, "expected eyewall updraft, got {}", eyewall.wind_3d.y);
        assert!(outside.pressure_hpa > 1010.0);
    }

    #[test]
    fn squall_line_forms_elongated_front() {
        let mut ws = WeatherSystem::new(7);
        ws.cells.push(StormCell {
            id: 1,
            kind: StormKind::SquallLine,
            center: Vec2::new(0.0, 0.0),
            velocity: Vec2::new(4.0, 0.0),
            radius: 50.0,
            half_length: 180.0,
            intensity: 1.0,
            swirl: 0.0,
            updraft: 3.0,
            age: 60.0,
            max_age: 300.0,
        });

        let along_front = ws.sample_at(Vec3::new(0.0, 63.0, 140.0), 63.0);
        let behind_front = ws.sample_at(Vec3::new(-90.0, 63.0, 0.0), 63.0);
        assert!(along_front.rain > 0.5, "expected rain along 360m squall front");
        assert!(behind_front.rain < 0.1, "expected clear air behind narrow front");
    }

    #[test]
    fn altitude_shear_increases_wind_speed() {
        let ws = WeatherSystem::new(123);
        let surface = ws.sample_at(Vec3::new(0.0, 63.0, 0.0), 63.0);
        let high = ws.sample_at(Vec3::new(0.0, 180.0, 0.0), 63.0);
        assert!(high.wind_3d.length() > surface.wind_3d.length() * 1.25);
    }
}
