package com.mcphy;

import com.mcphy.block.ModBlocks;
import com.mcphy.command.McPhyCommands;
import com.mcphy.entity.ModEntities;
import com.mcphy.item.MarinerHandbook;
import com.mcphy.item.SkywrightManual;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.BasinInteractionHandler;
import com.mcphy.physics.MooringHandler;
import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.api.ModInitializer;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McPhyMod implements ModInitializer {
	public static final String MOD_ID = "mc-phy";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		LOGGER.info("Initializing MC-Phy (Rust FFM physics bridge)...");
		ModBlocks.initialize();
		MarinerHandbook.initialize();
		SkywrightManual.initialize();
		ModEntities.initialize();
		ModPayloads.initialize();
		PhysicsWorldManager.initialize();
		BasinInteractionHandler.initialize();
		MooringHandler.initialize();
		McPhyCommands.initialize();
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	/**
	 * Grants a custom advancement criterion to a server player if loaded.
	 */
	public static void awardAdvancement(Player player, String path, String criterion) {
		if (!(player instanceof ServerPlayer serverPlayer)) {
			return;
		}
		var server = serverPlayer.level().getServer();
		if (server == null) {
			return;
		}
		AdvancementHolder holder = server.getAdvancements().get(id(path));
		if (holder != null) {
			serverPlayer.getAdvancements().award(holder, criterion);
		}
	}
}
