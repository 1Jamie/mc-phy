package com.mcphy.client.mixin;

import com.mcphy.entity.PhysicsVesselEntity;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Excludes PhysicsVesselEntity bounding boxes from Better Combat melee target sweeps
 * so swinging on deck or inside a cabin does not waste hits on the ship entity itself.
 */
@Pseudo
@Mixin(targets = "net.bettercombat.client.collision.TargetFinder", remap = false)
public abstract class BetterCombatTargetFinderMixin {
	@Inject(method = "getInitialTargets", at = @At("RETURN"), remap = false)
	private static void mcphy$excludeVesselEntities(
		Player player,
		Entity cursorTarget,
		double attackRange,
		CallbackInfoReturnable<List<Entity>> cir
	) {
		List<Entity> targets = cir.getReturnValue();
		if (targets != null && !targets.isEmpty()) {
			targets.removeIf(e -> e instanceof PhysicsVesselEntity);
		}
	}
}
