package com.mcphy.client.mixin;

import com.mcphy.physics.DeckCollisionHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Extends Better Combat's melee wall-occlusion ray check to include solid PhysicsVesselEntity
 * voxels so players cannot cleave enemies through closed hull bulkheads or cabin walls.
 */
@Pseudo
@Mixin(targets = "net.bettercombat.client.collision.TargetFinder$RadialFilter", remap = false)
public abstract class BetterCombatOcclusionMixin {
	@Inject(method = "rayContainsNoObstacle", at = @At("RETURN"), cancellable = true, remap = false)
	private static void mcphy$occludeByVesselHull(
		Vec3 from,
		Vec3 to,
		CallbackInfoReturnable<Boolean> cir
	) {
		if (!cir.getReturnValue()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null && DeckCollisionHandler.isRayBlockedByVessel(mc.level, from, to)) {
			cir.setReturnValue(false);
		}
	}
}
