package com.mcphy.client.mixin;

import com.mcphy.client.weather.WeatherClientState;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Feeds localized MC-Phy storm cell rain/thunder scalars into client-side Level weather queries
 * so sky color, cloud darkening, and ambient light respond to moving storm systems.
 */
@Mixin(Level.class)
public abstract class WeatherLevelMixin {
	@Shadow
	public abstract boolean isClientSide();

	@Inject(method = "getRainLevel", at = @At("RETURN"), cancellable = true)
	private void mcphy$localStormRainLevel(float partialTick, CallbackInfoReturnable<Float> cir) {
		if (!this.isClientSide() || !WeatherClientState.hasData()) {
			return;
		}
		float local = WeatherClientState.getNormalizedRain();
		// Brighten overhead sky inside a Cyclone's calm eye
		net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
		if (mc.player != null) {
			float px = (float) mc.player.getX();
			float pz = (float) mc.player.getZ();
			float eye = WeatherClientState.getCycloneEyeFactor(px, pz);
			local *= (1.0f - eye * 0.75f);
		}
		if (local > cir.getReturnValueF()) {
			cir.setReturnValue(local);
		}
	}

	@Inject(method = "getThunderLevel", at = @At("RETURN"), cancellable = true)
	private void mcphy$localStormThunderLevel(float partialTick, CallbackInfoReturnable<Float> cir) {
		if (!this.isClientSide() || !WeatherClientState.hasData()) {
			return;
		}
		float local = WeatherClientState.getNormalizedThunder();
		if (local > cir.getReturnValueF()) {
			cir.setReturnValue(local);
		}
	}
}
