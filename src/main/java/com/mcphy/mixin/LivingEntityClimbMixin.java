package com.mcphy.mixin;

import com.mcphy.physics.DeckCollisionHandler;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LivingEntity.class)
public abstract class LivingEntityClimbMixin {
	@Inject(method = "onClimbable", at = @At("RETURN"), cancellable = true)
	private void mcphy$onVesselLadder(CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue()) {
			return;
		}
		LivingEntity self = (LivingEntity) (Object) this;
		if (DeckCollisionHandler.isOnVesselLadder(self)) {
			cir.setReturnValue(true);
		}
	}
}
