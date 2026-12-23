package com.mcphy.block;

import com.mcphy.McPhyMod;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;

public final class ModBlocks {
	public static final TagKey<Block> WORLD_ANCHOR_TAG =
		TagKey.create(Registries.BLOCK, McPhyMod.id("world_anchor"));

	public static final ResourceKey<Block> PHYSICS_HELM_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("physics_helm"));
	public static final ResourceKey<Block> BALLAST_BLOCK_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("ballast_block"));
	public static final ResourceKey<Block> PONTOON_BLOCK_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("pontoon_block"));
	public static final ResourceKey<Block> LIFT_BALLOON_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("lift_balloon"));
	public static final ResourceKey<Block> TRIM_BALLAST_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("trim_ballast"));
	public static final ResourceKey<Block> AERO_ROD_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("aero_rod"));
	public static final ResourceKey<Block> ANCHOR_BLOCK_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("anchor_block"));
	public static final ResourceKey<Block> WINCH_SWITCH_KEY =
		ResourceKey.create(Registries.BLOCK, McPhyMod.id("winch_switch"));

	public static final Block PHYSICS_HELM = registerBlock(
		PHYSICS_HELM_KEY,
		new PhysicsHelmBlock(
			BlockBehaviour.Properties.of()
				.setId(PHYSICS_HELM_KEY)
				.strength(2.0f, 6.0f)
				.sound(SoundType.WOOD)
		)
	);

	public static final Block BALLAST_BLOCK = registerBlock(
		BALLAST_BLOCK_KEY,
		new Block(
			BlockBehaviour.Properties.of()
				.setId(BALLAST_BLOCK_KEY)
				.strength(3.5f, 8.0f)
				.sound(SoundType.METAL)
		)
	);

	public static final Block PONTOON_BLOCK = registerBlock(
		PONTOON_BLOCK_KEY,
		new Block(
			BlockBehaviour.Properties.of()
				.setId(PONTOON_BLOCK_KEY)
				.strength(1.5f, 4.0f)
				.sound(SoundType.WOOD)
		)
	);

	public static final Block LIFT_BALLOON = registerBlock(
		LIFT_BALLOON_KEY,
		new Block(
			BlockBehaviour.Properties.of()
				.setId(LIFT_BALLOON_KEY)
				.strength(0.8f, 2.0f)
				.sound(SoundType.WOOL)
		)
	);

	public static final Block TRIM_BALLAST = registerBlock(
		TRIM_BALLAST_KEY,
		new Block(
			BlockBehaviour.Properties.of()
				.setId(TRIM_BALLAST_KEY)
				.strength(3.0f, 7.0f)
				.sound(SoundType.METAL)
		)
	);

	public static final Block AERO_ROD = registerBlock(
		AERO_ROD_KEY,
		new LightningRodBlock(
			BlockBehaviour.Properties.of()
				.setId(AERO_ROD_KEY)
				.strength(1.5f, 4.0f)
				.sound(SoundType.COPPER)
				.noOcclusion()
		)
	);

	public static final Block ANCHOR_BLOCK = registerBlock(
		ANCHOR_BLOCK_KEY,
		new Block(
			BlockBehaviour.Properties.of()
				.setId(ANCHOR_BLOCK_KEY)
				.strength(3.5f, 8.0f)
				.sound(SoundType.METAL)
		)
	);

	public static final Block WINCH_SWITCH = registerBlock(
		WINCH_SWITCH_KEY,
		new WinchSwitchBlock(
			BlockBehaviour.Properties.of()
				.setId(WINCH_SWITCH_KEY)
				.strength(1.5f, 4.0f)
				.sound(SoundType.METAL)
				.noOcclusion()
		)
	);

	private ModBlocks() {
	}

	private static Block registerBlock(ResourceKey<Block> key, Block block) {
		Registry.register(BuiltInRegistries.BLOCK, key, block);
		ResourceKey<Item> itemKey = ResourceKey.create(Registries.ITEM, key.identifier());
		Registry.register(
			BuiltInRegistries.ITEM,
			itemKey,
			new BlockItem(block, new Item.Properties().setId(itemKey).useBlockDescriptionPrefix())
		);
		return block;
	}

	public static void initialize() {
		CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.FUNCTIONAL_BLOCKS)
			.register(entries -> {
				entries.accept(PHYSICS_HELM);
				entries.accept(BALLAST_BLOCK);
				entries.accept(PONTOON_BLOCK);
				entries.accept(LIFT_BALLOON);
				entries.accept(TRIM_BALLAST);
				entries.accept(AERO_ROD);
				entries.accept(ANCHOR_BLOCK);
				entries.accept(WINCH_SWITCH);
				entries.accept(com.mcphy.item.MarinerHandbook.createStack());
				entries.accept(com.mcphy.item.SkywrightManual.createStack());
			});
	}
}
