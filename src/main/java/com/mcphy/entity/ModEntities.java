package com.mcphy.entity;

import com.mcphy.McPhyMod;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

public final class ModEntities {
	public static final ResourceKey<EntityType<?>> PHYSICS_VESSEL_KEY =
		ResourceKey.create(Registries.ENTITY_TYPE, McPhyMod.id("physics_vessel"));

	public static final EntityType<PhysicsVesselEntity> PHYSICS_VESSEL = Registry.register(
		BuiltInRegistries.ENTITY_TYPE,
		PHYSICS_VESSEL_KEY,
		EntityType.Builder.<PhysicsVesselEntity>of(PhysicsVesselEntity::new, MobCategory.MISC)
			.sized(1.0f, 1.0f)
			.clientTrackingRange(10)
			.updateInterval(1)
			.build(PHYSICS_VESSEL_KEY)
	);

	private ModEntities() {
	}

	public static void initialize() {
	}
}
