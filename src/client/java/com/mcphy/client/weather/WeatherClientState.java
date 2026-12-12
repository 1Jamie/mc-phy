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
	private static float skyFlash = 0.0f;

	private WeatherClientState() {
	}

	public static void update(ModPayloads.WeatherSyncPayload payload) {
		latest = payload;
	}

	public static void tick() {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null) {
			return;
		}
		final float alpha = 0.15f;
		smoothWindX += (p.windX() - smoothWindX) * alpha;
		smoothWindY += (p.windY() - smoothWindY) * alpha;
		smoothWindZ += (p.windZ() - smoothWindZ) * alpha;
		smoothRain += (p.rain() - smoothRain) * alpha;
		smoothThunder += (p.thunder() - smoothThunder) * alpha;
		smoothPressure += (p.pressureHpa() - smoothPressure) * alpha;
		smoothPressureTrend += (p.pressureTrend() - smoothPressureTrend) * alpha;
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

	public static float getLocalThunder() {
		return Math.max(0.0f, Math.min(1.0f, smoothThunder));
	}

	public static float getPressureHpa() {
		return smoothPressure;
	}

	public static float getPressureTrend() {
		return smoothPressureTrend;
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
	 * Returns the kind (0=Doldrums, 1=SquallLine, 2=Cyclone, -1=none) of the most influential
	 * storm cell near (camX, camZ), along with its intensity (0..1.5) and normalized distance.
	 */
	public static int getDominantCellKind(float camX, float camZ) {
		ModPayloads.WeatherSyncPayload p = latest;
		if (p == null || p.cells().isEmpty()) {
			return -1;
		}
		int bestKind = -1;
		float bestScore = 0.0f;
		for (ModPayloads.StormCellInfo c : p.cells()) {
			float dx = camX - c.centerX();
			float dz = camZ - c.centerZ();
			float reach = c.radius() + c.halfLength() + 120.0f;
			float dist = (float) Math.hypot(dx, dz);
			if (dist > reach) {
				continue;
			}
			float score = (1.0f - dist / reach) * Math.max(0.3f, c.intensity());
			if (score > bestScore) {
				bestScore = score;
				bestKind = c.kind();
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
