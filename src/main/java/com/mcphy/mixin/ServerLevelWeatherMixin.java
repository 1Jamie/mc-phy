package com.mcphy.mixin;

import com.mcphy.sim.PhysicsWorldManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents vanilla's independent random rain/thunder cycle from starting global
 * downpours while DAF's atmospheric simulation owns Overworld weather.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelWeatherMixin {
	@Inject(method = "advanceWeatherCycle", at = @At("HEAD"), cancellable = true)
	private void mcphy$disableVanillaRandomWeatherCycle(CallbackInfo ci) {
		ServerLevel self = (ServerLevel) (Object) this;
		if (self.dimension() == Level.OVERWORLD && PhysicsWorldManager.get(self.getServer()) != null) {
			ci.cancel();
		}
	}
}
