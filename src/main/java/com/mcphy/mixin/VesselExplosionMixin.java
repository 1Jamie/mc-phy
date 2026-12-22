package com.mcphy.mixin;

import com.mcphy.physics.DeckCollisionHandler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Allows solid PhysicsVesselEntity hull walls and cabin roofs to shield entities
 * inside from outside explosions (Creepers, TNT, Ghast fireballs).
 */
@Mixin(ServerExplosion.class)
public abstract class VesselExplosionMixin {
	@Inject(method = "getSeenPercent", at = @At("RETURN"), cancellable = true)
	private static void mcphy$occludeExplosionByVessel(
		Vec3 source,
		Entity target,
		CallbackInfoReturnable<Float> cir
	) {
		float seen = cir.getReturnValueF();
		if (seen <= 0.0f || target == null || target.level() == null) {
			return;
		}
		Vec3 eye = new Vec3(target.getX(), target.getEyeY(), target.getZ());
		Vec3 feet = new Vec3(target.getX(), target.getY() + 0.15, target.getZ());
		boolean eyeBlocked = DeckCollisionHandler.isRayBlockedByVessel(target.level(), source, eye);
		boolean feetBlocked = DeckCollisionHandler.isRayBlockedByVessel(target.level(), source, feet);
		if (eyeBlocked && feetBlocked) {
			cir.setReturnValue(0.0f);
		} else if (eyeBlocked || feetBlocked) {
			cir.setReturnValue(seen * 0.5f);
		}
	}
}
