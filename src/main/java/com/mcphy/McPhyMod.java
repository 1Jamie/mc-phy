package com.mcphy;

import com.mcphy.block.ModBlocks;
import com.mcphy.command.McPhyCommands;
import com.mcphy.entity.ModEntities;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.BasinInteractionHandler;
import com.mcphy.physics.MooringHandler;
import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.api.ModInitializer;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McPhyMod implements ModInitializer {
	public static final String MOD_ID = "mc-phy";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		LOGGER.info("Initializing MC-Phy (Rust FFM physics bridge)...");
		ModBlocks.initialize();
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
}
