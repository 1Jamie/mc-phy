package com.mcphy.client.mixin;

import com.mcphy.client.weather.WeatherClientState;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.CampfireBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/**
 * Biases dock/world campfire smoke plumes with the local MC-Phy wind vector
 * so smoke bends downwind in strong gales and rises straight up in dead calm.
 */
@Mixin(CampfireBlock.class)
public abstract class CampfireWindMixin {
	@ModifyArgs(
		method = "makeParticles",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/Level;addAlwaysVisibleParticle(Lnet/minecraft/core/particles/ParticleOptions;ZDDDDDD)V"
		)
	)
	private static void mcphy$biasCampfireSmokeWithWind(Args args) {
		if (!WeatherClientState.hasData()) {
			return;
		}
		float wx = WeatherClientState.getWindX();
		float wz = WeatherClientState.getWindZ();
		float speed = WeatherClientState.getWindSpeedHoriz();
		double vx = args.get(5);
		double vy = args.get(6);
		double vz = args.get(7);
		args.set(5, vx + wx * 0.018);
		args.set(6, vy / (1.0 + speed * 0.07));
		args.set(7, vz + wz * 0.018);
	}
}
