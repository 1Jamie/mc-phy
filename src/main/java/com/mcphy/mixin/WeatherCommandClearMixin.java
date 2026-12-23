package com.mcphy.mixin;

import com.mcphy.sim.PhysicsWorldManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.WeatherCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Links vanilla `/weather clear` to DAF's atmospheric simulation so clearing
 * weather actually removes active storm cells instead of being overridden next tick.
 */
@Mixin(WeatherCommand.class)
public abstract class WeatherCommandClearMixin {
	@Inject(method = "setClear", at = @At("RETURN"))
	private static void mcphy$clearDafWeatherOnVanillaClear(
		CommandSourceStack source,
		int duration,
		CallbackInfoReturnable<Integer> cir
	) {
		if (source == null || source.getServer() == null) {
			return;
		}
		PhysicsWorldManager mgr = PhysicsWorldManager.get(source.getServer());
		if (mgr != null) {
			mgr.clearWeatherCells(source.getServer().overworld());
		}
	}
}
