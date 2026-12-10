package com.mcphy.physics;

import com.mcphy.sim.PhysicsWorldManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/**
 * Bridges regional wave height queries to both server and client entity water checks
 * without introducing a direct main->client source dependency.
 */
public final class WaveHeightBridge {
	@FunctionalInterface
	public interface ClientSampler {
		float sample(double x, double z, float fallback);
	}

	private static volatile ClientSampler clientSampler;

	private WaveHeightBridge() {
	}

	public static void setClientSampler(ClientSampler sampler) {
		clientSampler = sampler;
	}

	public static float sampleWaveHeight(Level level, double x, double z, float fallback) {
		if (level instanceof ServerLevel serverLevel) {
			PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
			return mgr != null ? mgr.sampleWaveHeight(x, z, fallback) : fallback;
		}
		ClientSampler sampler = clientSampler;
		return sampler != null ? sampler.sample(x, z, fallback) : fallback;
	}
}
