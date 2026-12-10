package com.mcphy.command;

import com.mcphy.sim.PhysicsWorldManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/**
 * Registers /mcphy weather commands for inspecting and testing spatial weather systems.
 */
public final class McPhyCommands {
	private McPhyCommands() {
	}

	public static void initialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> register(dispatcher));
	}

	private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(
			Commands.literal("mcphy")
				.then(Commands.literal("weather")
					.then(Commands.literal("status")
						.executes(McPhyCommands::weatherStatus))
					.then(Commands.literal("clear")
						.executes(McPhyCommands::weatherClear))
					.then(Commands.literal("wind")
						.then(Commands.argument("angleDeg", FloatArgumentType.floatArg(0.0f, 360.0f))
							.then(Commands.argument("breeze", FloatArgumentType.floatArg(0.0f, 1.0f))
								.executes(McPhyCommands::weatherWind))))
					.then(Commands.literal("spawn")
						.then(Commands.literal("cyclone")
							.executes(ctx -> spawnStorm(ctx, (byte) 2, 120.0f, 1.0f))
							.then(Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 800.0f))
								.executes(ctx -> spawnStorm(ctx, (byte) 2, FloatArgumentType.getFloat(ctx, "distance"), 1.0f))
								.then(Commands.argument("intensity", FloatArgumentType.floatArg(0.2f, 2.0f))
									.executes(ctx -> spawnStorm(ctx, (byte) 2, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity"))))))
						.then(Commands.literal("squall")
							.executes(ctx -> spawnStorm(ctx, (byte) 1, 120.0f, 1.0f))
							.then(Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 800.0f))
								.executes(ctx -> spawnStorm(ctx, (byte) 1, FloatArgumentType.getFloat(ctx, "distance"), 1.0f))
								.then(Commands.argument("intensity", FloatArgumentType.floatArg(0.2f, 2.0f))
									.executes(ctx -> spawnStorm(ctx, (byte) 1, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity"))))))
						.then(Commands.literal("doldrums")
							.executes(ctx -> spawnStorm(ctx, (byte) 0, 0.0f, 1.0f))
							.then(Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 800.0f))
								.executes(ctx -> spawnStorm(ctx, (byte) 0, FloatArgumentType.getFloat(ctx, "distance"), 1.0f))))))
		);
	}

	private static int weatherStatus(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			src.sendFailure(Component.literal("PhysicsWorldManager is not active."));
			return 0;
		}
		Vec3 pos = src.getPosition();
		String status = mgr.formatWeatherStatus(pos.x, pos.y, pos.z);
		src.sendSuccess(() -> Component.literal(status), false);
		return 1;
	}

	private static int weatherClear(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		mgr.clearWeatherCells(src.getServer().overworld());
		src.sendSuccess(() -> Component.literal("Cleared all active MC-Phy storm cells."), true);
		return 1;
	}

	private static int weatherWind(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		float deg = FloatArgumentType.getFloat(ctx, "angleDeg");
		float breeze = FloatArgumentType.getFloat(ctx, "breeze");
		mgr.setBaseWind(src.getServer().overworld(), (float) Math.toRadians(deg), breeze);
		src.sendSuccess(() -> Component.literal(String.format("Set base wind to %.0f° (breeze=%.2f).", deg, breeze)), true);
		return 1;
	}

	private static int spawnStorm(CommandContext<CommandSourceStack> ctx, byte kind, float distance, float intensity) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		ServerLevel overworld = src.getServer().overworld();
		Vec3 pos = src.getPosition();
		Vec3 fwd = src.getEntity() != null ? src.getEntity().getLookAngle() : new Vec3(0, 0, 1);
		double hLen = Math.hypot(fwd.x, fwd.z);
		double dirX = hLen > 1e-4 ? fwd.x / hLen : 0.0;
		double dirZ = hLen > 1e-4 ? fwd.z / hLen : 1.0;

		float cx = (float) (pos.x + dirX * distance);
		float cz = (float) (pos.z + dirZ * distance);
		// Move storm at a realistic synoptic pace toward the player's position if spawned at a distance
		float velScale = kind == 1 ? 1.6f : (kind == 2 ? 1.0f : 0.6f);
		float vx = (float) ((distance > 10.0f ? -dirX : dirX) * velScale);
		float vz = (float) ((distance > 10.0f ? -dirZ : dirZ) * velScale);
		float radius = kind == 1 ? 120.0f : (kind == 2 ? 320.0f : 280.0f);
		float halfLength = kind == 1 ? 320.0f : 0.0f;

		int id = mgr.spawnWeatherCell(overworld, kind, cx, cz, vx, vz, radius, halfLength, intensity);
		String label = kind == 2 ? "Cyclone" : (kind == 1 ? "SquallLine" : "Doldrums");
		src.sendSuccess(
			() -> Component.literal(String.format("Spawned %s #%d at (%.0f, %.0f) [r=%.0f, int=%.2f].", label, id, cx, cz, radius, intensity)),
			true
		);
		return 1;
	}
}
