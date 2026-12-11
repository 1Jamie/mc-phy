package com.mcphy.client.mixin;

import com.mcphy.client.weather.WeatherClientState;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Feeds MC-Phy storm lightning flashes into ClientLevel.getSkyFlashTime() so
 * Iris shader packs (BSL, Complementary, Photon) illuminate the world during flashes.
 */
@Mixin(ClientLevel.class)
public abstract class WeatherClientLevelMixin {
	@Inject(method = "getSkyFlashTime", at = @At("RETURN"), cancellable = true)
	private void mcphy$localStormSkyFlash(CallbackInfoReturnable<Integer> cir) {
		if (!WeatherClientState.hasData()) {
			return;
		}
		float flash = WeatherClientState.getSkyFlash();
		if (flash > 0.15f) {
			int ticks = flash > 0.55f ? 2 : 1;
			if (ticks > cir.getReturnValueI()) {
				cir.setReturnValue(ticks);
			}
		}
	}
}
