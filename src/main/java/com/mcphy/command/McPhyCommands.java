package com.mcphy.command;

import com.mcphy.PerfProfiler;
import com.mcphy.sim.PhysicsWorldManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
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
						.then(stormSubcommand("high_pressure", (byte) 0, 0.0f, 1.0f))
						.then(stormSubcommand("doldrums", (byte) 0, 0.0f, 1.0f))
						.then(stormSubcommand("squall", (byte) 1, 120.0f, 1.0f))
						.then(stormSubcommand("cyclone", (byte) 2, 120.0f, 1.0f))
						.then(stormSubcommand("fair_cumulus", (byte) 3, 0.0f, 0.7f))
						.then(stormSubcommand("cold_front", (byte) 4, 160.0f, 1.0f))
						.then(stormSubcommand("supercell", (byte) 5, 100.0f, 1.2f))
						.then(stormSubcommand("super_cyclone", (byte) 6, 180.0f, 1.6f))))
					.then(Commands.literal("perf")
						.then(Commands.literal("on")
							.executes(ctx -> {
								PerfProfiler.setEnabled(true);
								ctx.getSource().sendSuccess(() -> Component.literal("MC-Phy perf logging enabled (logs every 200 ticks / 300 frames)."), false);
								return 1;
							}))
						.then(Commands.literal("off")
							.executes(ctx -> {
								PerfProfiler.setEnabled(false);
								ctx.getSource().sendSuccess(() -> Component.literal("MC-Phy perf logging disabled."), false);
								return 1;
							}))
						.then(Commands.literal("status")
							.executes(ctx -> {
								CommandSourceStack src = ctx.getSource();
								src.sendSuccess(() -> Component.literal("MC-Phy perf logging is " + (PerfProfiler.isEnabled() ? "ON" : "OFF")), false);
								return 1;
							})))
		);
	}

	private static LiteralArgumentBuilder<CommandSourceStack> stormSubcommand(
		String name,
		byte kind,
		float defaultDistance,
		float defaultIntensity
	) {
		return Commands.literal(name)
			.executes(ctx -> spawnStorm(ctx, kind, defaultDistance, defaultIntensity))
			.then(Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 800.0f))
				.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), defaultIntensity))
				.then(Commands.argument("intensity", FloatArgumentType.floatArg(0.2f, 2.2f))
					.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity")))));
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
		float velScale = switch (kind) {
			case 1 -> 1.8f;
			case 2, 6 -> 1.0f;
			case 4 -> 1.1f;
			case 5 -> 1.3f;
			default -> 0.6f;
		};
		float vx = (float) ((distance > 10.0f ? -dirX : dirX) * velScale);
		float vz = (float) ((distance > 10.0f ? -dirZ : dirZ) * velScale);
		float radius = switch (kind) {
			case 1, 5 -> 120.0f;
			case 2 -> 320.0f;
			case 4 -> 140.0f;
			case 6 -> 480.0f;
			default -> 280.0f;
		};
		float halfLength = (kind == 1 || kind == 4) ? (kind == 4 ? 480.0f : 320.0f) : 0.0f;

		int id = mgr.spawnWeatherCell(overworld, kind, cx, cz, vx, vz, radius, halfLength, intensity);
		String label = switch (kind) {
			case 0 -> "HighPressure";
			case 1 -> "SquallLine";
			case 2 -> "Cyclone";
			case 3 -> "FairCumulus";
			case 4 -> "ColdFront";
			case 5 -> "Supercell";
			case 6 -> "SuperCyclone";
			default -> "Storm";
		};
		src.sendSuccess(
			() -> Component.literal(String.format("Spawned %s #%d at (%.0f, %.0f) [r=%.0f, int=%.2f].", label, id, cx, cz, radius, intensity)),
			true
		);
		return 1;
	}
}
