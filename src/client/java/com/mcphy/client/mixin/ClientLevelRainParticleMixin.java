package com.mcphy.client.mixin;

import com.mcphy.client.render.RegionalWaveRenderer;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.entity.PhysicsVesselEntity;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Vanilla tickWeatherEffects spawns rain-ripple / splash particles on the world's water surface
 * (the ocean plane we override), which sits inside vessel cabins. Drop any rain/splash particle
 * whose spawn point lies inside a vessel's dry pocket.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelRainParticleMixin {
	@Inject(
		method = "doAddParticle(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDDDD)V",
		at = @At("HEAD"),
		cancellable = true
	)
	private void mcphy$noRainInDryHull(
		ParticleOptions options,
		boolean overrideLimiter,
		boolean alwaysShow,
		double x,
		double y,
		double z,
		double vx,
		double vy,
		double vz,
		CallbackInfo ci
	) {
		if (options.getType() != ParticleTypes.RAIN
			&& options.getType() != ParticleTypes.SPLASH
			&& options.getType() != ParticleTypes.BUBBLE
			&& options.getType() != ParticleTypes.BUBBLE_POP
			&& options.getType() != ParticleTypes.FALLING_WATER
			&& options.getType() != ParticleTypes.DRIPPING_WATER) {
			return;
		}
		if ((options.getType() == ParticleTypes.RAIN || options.getType() == ParticleTypes.SPLASH)
			&& WeatherClientState.hasData()
			&& WeatherClientState.getLocalRain() < 0.04f) {
			ci.cancel();
			return;
		}
		ClientLevel self = (ClientLevel) (Object) this;
		List<PhysicsVesselEntity> vessels = self.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new AABB(x - 4.0, y - 4.0, z - 4.0, x + 4.0, y + 4.0, z + 4.0)
		);
		if (!vessels.isEmpty()
			&& RegionalWaveRenderer.isPointInDryHullList(vessels, (float) x, (float) y, (float) z, new Vector3f(), new Quaternionf())) {
			ci.cancel();
		}
	}
}
