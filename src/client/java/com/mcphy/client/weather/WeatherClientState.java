package com.mcphy.client.weather;

import com.mcphy.network.ModPayloads;

import java.util.List;

/**
 * Client-side smoothed cache of spatial weather state and active storm cells.
 */
public final class WeatherClientState {
	private static volatile ModPayloads.WeatherSyncPayload latest;

	private static float smoothWindX = 0.0f;
	private static float smoothWindY = 0.0f;
	private static float smoothWindZ = 0.0f;
	private static float smoothRain = 0.0f;
	private static float smoothThunder = 0.0f;
	private static float smoothPressure = 1013.25f;
	private static float smoothPressureTrend = 0.0f;
	private static float smoothLocalTemp = 0.7f;
	private static float smoothFogDensity = 0.0f;
	private static float smoothAridFactor = 0.0f;
	private static float skyFlash = 0.0f;

	private WeatherClientState() {
	}

	public static void update(ModPayloads.WeatherSyncPayload payload) {
		boolean firstOrJump = (latest == null)
			|| (Math.abs(payload.pressureHpa() - smoothPressure) > 12.0f
				&& Math.abs(payload.pressureTrend()) < 0.5f);
		latest = payload;
		if (firstOrJump) {
			smoothWindX = payload.windX();
			smoothWindY = payload.windY();
			smoothWindZ = payload.windZ();
			smoothRain = payload.rain();
			smoothThunder = payload.thunder();
			smoothPressure = payload.pressureHpa();
			smoothPressureTrend = 0.0f;
			smoothLocalTemp = payload.localTemp();
			smoothFogDensity = payload.fogDensity();
		}
	}

	public static void tick() {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null) {
			return;
		}
		final float alpha = 0.15f;
		boolean clearing = p.rain() <= 0.001f && p.thunder() <= 0.001f && p.cells().isEmpty();
		float precipAlpha = clearing ? 0.55f : alpha;
		smoothWindX += (p.windX() - smoothWindX) * alpha;
		smoothWindY += (p.windY() - smoothWindY) * alpha;
		smoothWindZ += (p.windZ() - smoothWindZ) * alpha;
		smoothRain += (p.rain() - smoothRain) * precipAlpha;
		smoothThunder += (p.thunder() - smoothThunder) * precipAlpha;
		if (clearing) {
			if (smoothRain < 0.05f) {
				smoothRain = 0.0f;
			}
			if (smoothThunder < 0.05f) {
				smoothThunder = 0.0f;
			}
			skyFlash = 0.0f;
		}
		smoothPressure += (p.pressureHpa() - smoothPressure) * alpha;
		// Low-pass filter and clamp pressureTrend deltas across uninterpolated cell spawns/despawns
		float clampedTargetTrend = Math.max(
			smoothPressureTrend - 0.12f,
			Math.min(smoothPressureTrend + 0.12f, p.pressureTrend())
		);
		smoothPressureTrend += (clampedTargetTrend - smoothPressureTrend) * 0.06f;
		smoothLocalTemp += (p.localTemp() - smoothLocalTemp) * 0.10f;
		smoothFogDensity += (p.fogDensity() - smoothFogDensity) * 0.10f;
		skyFlash = Math.max(0.0f, skyFlash - 0.14f);
	}

	public static void triggerFlash(float strength) {
		skyFlash = Math.max(skyFlash, Math.min(1.0f, strength));
	}

	public static float getSkyFlash() {
		return skyFlash;
	}

	public static boolean hasData() {
		return latest != null;
	}

	public static float getWindX() {
		return smoothWindX;
	}

	public static float getWindY() {
		return smoothWindY;
	}

	public static float getWindZ() {
		return smoothWindZ;
	}

	public static float getWindSpeedHoriz() {
		return (float) Math.hypot(smoothWindX, smoothWindZ);
	}

	public static float getLocalRain() {
		return Math.max(0.0f, Math.min(1.0f, smoothRain));
	}

	/**
	 * Normalized [0.0, 1.0] precipitation intensity across the full sim range [0.04, 1.45],
	 * so light showers, moderate fronts, cyclones, and super-cyclones map distinctly without clamping at 1.0.
	 */
	public static float getNormalizedRain() {
		if (smoothRain <= 0.04f) {
			return 0.0f;
		}
		return Math.max(0.0f, Math.min(1.0f, (smoothRain - 0.04f) / 1.41f));
	}

	public static float getLocalThunder() {
		return Math.max(0.0f, Math.min(1.0f, smoothThunder));
	}

	/**
	 * Normalized [0.0, 1.0] thunder intensity across the full sim range [0.15, 1.35].
	 */
	public static float getNormalizedThunder() {
		if (smoothThunder <= 0.15f) {
			return 0.0f;
		}
		return Math.max(0.0f, Math.min(1.0f, (smoothThunder - 0.15f) / 1.20f));
	}

	public static float getPressureHpa() {
		return smoothPressure;
	}

	public static float getPressureTrend() {
		return smoothPressureTrend;
	}

	public static float getLocalTemp() {
		return smoothLocalTemp;
	}

	public static float getFogDensity() {
		return Math.max(0.0f, Math.min(1.0f, smoothFogDensity));
	}

	/**
	 * Updates cached 5-tap (+-12 block) arid-biome fraction once per client tick
	 * so fog, dust particles, and HUD tags crossfade smoothly across coastlines.
	 */
	public static void updateAridFactor(net.minecraft.client.multiplayer.ClientLevel level, net.minecraft.core.BlockPos center) {
		if (level == null || center == null) {
			return;
		}
		final int[] tapOx = { 0, -12, 12, 0, 0 };
		final int[] tapOz = { 0, 0, 0, -12, 12 };
		final float[] tapW = { 2.0f, 1.0f, 1.0f, 1.0f, 1.0f };
		float sum = 0.0f;
		float wSum = 0.0f;
		net.minecraft.core.BlockPos.MutableBlockPos cursor = new net.minecraft.core.BlockPos.MutableBlockPos();
		for (int i = 0; i < 5; i++) {
			cursor.set(center.getX() + tapOx[i], center.getY(), center.getZ() + tapOz[i]);
			var b = level.getBiome(cursor);
			boolean arid = !b.value().hasPrecipitation() && !b.is(net.minecraft.tags.BiomeTags.IS_SAVANNA);
			sum += (arid ? 1.0f : 0.0f) * tapW[i];
			wSum += tapW[i];
		}
		float target = wSum > 0.0f ? (sum / wSum) : 0.0f;
		smoothAridFactor += (target - smoothAridFactor) * 0.15f;
	}

	public static float getAridFactor() {
		return Math.max(0.0f, Math.min(1.0f, smoothAridFactor));
	}

	public static List<ModPayloads.StormCellInfo> getCells() {
		ModPayloads.WeatherSyncPayload p = latest;
		return p != null ? p.cells() : List.of();
	}

	/**
	 * Returns 0..1 indicating how strongly the camera is looking toward a nearby high-intensity
	 * storm wall (Cyclone or SquallLine) within 380 blocks, for horizon fog darkening.
	 */
	public static float getHorizonStormFactor(float camX, float camZ, float lookX, float lookZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return 0.0f;
		}
		float lookLen = (float) Math.hypot(lookX, lookZ);
		if (lookLen < 1e-4f) {
			return 0.0f;
		}
		float lx = lookX / lookLen;
		float lz = lookZ / lookLen;
		float best = 0.0f;

		for (ModPayloads.StormCellInfo c : p.cells()) {
			if (c.kind() == 0 || c.kind() == 3) { // skip HighPressure / FairCumulus
				continue;
			}
			float dx = c.centerX() - camX;
			float dz = c.centerZ() - camZ;
			float dist = (float) Math.hypot(dx, dz);
			float reach = c.radius() + c.halfLength() + 320.0f;
			if (dist > reach || dist < 1.0f) {
				continue;
			}
			float dot = (dx * lx + dz * lz) / dist;
			if (dot <= 0.1f) {
				continue;
			}
			float distWeight = 1.0f - Math.max(0.0f, (dist - c.radius()) / 320.0f);
			float score = Math.max(0.0f, (dot - 0.1f) / 0.9f) * distWeight * Math.min(1.0f, c.intensity());
			if (score > best) {
				best = score;
			}
		}
		return Math.min(1.0f, best);
	}

	/**
	 * Returns the kind (1=SquallLine, 2=Cyclone, 4=ColdFront, 5=Supercell, 6=SuperCyclone, -1=none)
	 * of the most influential active storm cell actually covering (camX, camZ).
	 * Excludes HighPressure/FairCumulus and uses exact cell radius (plus segment length for fronts)
	 * so HUD tags and hail match real precipitation and barometric pressure drops.
	 */
	public static int getDominantCellKind(float camX, float camZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return -1;
		}
		int bestKind = -1;
		float bestScore = 0.0f;
		for (ModPayloads.StormCellInfo c : p.cells()) {
			int kind = c.kind();
			if (kind == 0 || kind == 3) {
				continue;
			}
			float dist;
			float reach = Math.max(1.0f, c.radius());
			if ((kind == 1 || kind == 4) && c.halfLength() > 0.0f) {
				float vLen = (float) Math.hypot(c.velX(), c.velZ());
				float fwdX = vLen > 1e-4f ? (c.velX() / vLen) : 1.0f;
				float fwdZ = vLen > 1e-4f ? (c.velZ() / vLen) : 0.0f;
				float perpX = -fwdZ;
				float perpZ = fwdX;
				float relX = camX - c.centerX();
				float relZ = camZ - c.centerZ();
				float along = Math.max(-c.halfLength(), Math.min(c.halfLength(), relX * perpX + relZ * perpZ));
				float closestX = c.centerX() + perpX * along;
				float closestZ = c.centerZ() + perpZ * along;
				dist = (float) Math.hypot(camX - closestX, camZ - closestZ);
			} else {
				dist = (float) Math.hypot(camX - c.centerX(), camZ - c.centerZ());
			}
			if (dist >= reach) {
				continue;
			}
			float score = (1.0f - dist / reach) * Math.max(0.3f, c.intensity());
			if (score > bestScore) {
				bestScore = score;
				bestKind = kind;
			}
		}
		return bestKind;
	}

	public static float getMaxNearbyIntensity(float camX, float camZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return 0.0f;
		}
		float best = 0.0f;
		for (ModPayloads.StormCellInfo c : p.cells()) {
			float dx = camX - c.centerX();
			float dz = camZ - c.centerZ();
			float reach = c.radius() + c.halfLength();
			if (dx * dx + dz * dz <= reach * reach) {
				best = Math.max(best, c.intensity());
			}
		}
		return best;
	}

	/**
	 * Returns 0..1 when inside the calm eye of a Cyclone (r < 0.16 * radius).
	 */
	public static float getCycloneEyeFactor(float camX, float camZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return 0.0f;
		}
		float best = 0.0f;
		for (ModPayloads.StormCellInfo c : p.cells()) {
			if ((c.kind() != 2 && c.kind() != 6) || c.radius() < 10.0f) {
				continue;
			}
			float dist = (float) Math.hypot(camX - c.centerX(), camZ - c.centerZ());
			float rNorm = dist / c.radius();
			if (rNorm < 0.16f) {
				best = Math.max(best, 1.0f - (rNorm / 0.16f));
			}
		}
		return best;
	}

	public static float getDoldrumsFactor(float camX, float camZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return 0.0f;
		}
		float best = 0.0f;
		for (ModPayloads.StormCellInfo c : p.cells()) {
			if (c.kind() != 0 || c.radius() < 10.0f) {
				continue;
			}
			float dist = (float) Math.hypot(camX - c.centerX(), camZ - c.centerZ());
			if (dist < c.radius()) {
				best = Math.max(best, 1.0f - dist / c.radius());
			}
		}
		return best;
	}

	/**
	 * Returns 0..0.32 as a Cyclone or SquallLine approaches within 1.45x its radius
	 * so shader packs (Iris/BSL/Complementary) begin dimming the sky before rain hits.
	 */
	public static float getApproachStormFactor(float camX, float camZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return 0.0f;
		}
		float best = 0.0f;
		for (ModPayloads.StormCellInfo c : p.cells()) {
			if ((c.kind() == 0 || c.kind() == 3) || c.radius() < 10.0f) {
				continue;
			}
			float dist = (float) Math.hypot(camX - c.centerX(), camZ - c.centerZ());
			float outer = c.radius() * 1.45f;
			if (dist < outer) {
				float t = 1.0f - Math.max(0.0f, (dist - c.radius() * 0.85f) / (outer - c.radius() * 0.85f));
				best = Math.max(best, Math.min(1.0f, t) * 0.32f * Math.min(1.0f, c.intensity()));
			}
		}
		return best;
	}
}
