package com.mcphy.command;

import com.mcphy.PerfProfiler;
import com.mcphy.sim.PhysicsWorldManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * Registers /daf (and /mcphy alias) commands for Displaced Atmosphere and Fluids (DAF)
 * weather placement, parameter control, reset, and profiling.
 */
public final class McPhyCommands {
	private McPhyCommands() {
	}

	public static void initialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> register(dispatcher));
	}

	private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		LiteralCommandNode<CommandSourceStack> dafRoot = dispatcher.register(buildRoot("daf"));
		dispatcher.register(Commands.literal("mcphy").redirect(dafRoot));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> buildRoot(String rootName) {
		return Commands.literal(rootName)
			.then(Commands.literal("weather")
				.then(Commands.literal("status")
					.executes(McPhyCommands::weatherStatus))
				.then(Commands.literal("clear")
					.executes(McPhyCommands::weatherClear))
				.then(Commands.literal("reset")
					.executes(McPhyCommands::weatherReset))
				.then(Commands.literal("wind")
					.then(Commands.argument("angleDeg", FloatArgumentType.floatArg(0.0f, 360.0f))
						.then(Commands.argument("breeze", FloatArgumentType.floatArg(0.0f, 1.0f))
							.executes(McPhyCommands::weatherWind))))
				.then(Commands.literal("spawn")
					.then(spawnSubcommand("high_pressure", (byte) 0, 0.0f, 1.0f))
					.then(spawnSubcommand("doldrums", (byte) 0, 0.0f, 1.0f))
					.then(spawnSubcommand("squall", (byte) 1, 120.0f, 1.0f))
					.then(spawnSubcommand("cyclone", (byte) 2, 120.0f, 1.0f))
					.then(spawnSubcommand("fair_cumulus", (byte) 3, 0.0f, 0.7f))
					.then(spawnSubcommand("cold_front", (byte) 4, 160.0f, 1.0f))
					.then(spawnSubcommand("supercell", (byte) 5, 100.0f, 1.2f))
					.then(spawnSubcommand("super_cyclone", (byte) 6, 180.0f, 1.6f)))
				.then(Commands.literal("place")
					.then(placeSubcommand("high_pressure", (byte) 0, 1.0f))
					.then(placeSubcommand("doldrums", (byte) 0, 1.0f))
					.then(placeSubcommand("squall", (byte) 1, 1.0f))
					.then(placeSubcommand("cyclone", (byte) 2, 1.0f))
					.then(placeSubcommand("fair_cumulus", (byte) 3, 0.7f))
					.then(placeSubcommand("cold_front", (byte) 4, 1.0f))
					.then(placeSubcommand("supercell", (byte) 5, 1.2f))
					.then(placeSubcommand("super_cyclone", (byte) 6, 1.6f)))
				.then(Commands.literal("edit")
					.then(Commands.argument("id", IntegerArgumentType.integer(1))
						.then(Commands.literal("pos")
							.then(Commands.argument("pos", Vec2Argument.vec2())
								.executes(ctx -> editCell(ctx, true, false, false, false, false))))
						.then(Commands.literal("vel")
							.then(Commands.argument("vx", FloatArgumentType.floatArg(-40.0f, 40.0f))
								.then(Commands.argument("vz", FloatArgumentType.floatArg(-40.0f, 40.0f))
									.executes(ctx -> editCell(ctx, false, true, false, false, false)))))
						.then(Commands.literal("radius")
							.then(Commands.argument("radius", FloatArgumentType.floatArg(20.0f, 2000.0f))
								.executes(ctx -> editCell(ctx, false, false, true, false, false))))
						.then(Commands.literal("length")
							.then(Commands.argument("halfLength", FloatArgumentType.floatArg(0.0f, 2000.0f))
								.executes(ctx -> editCell(ctx, false, false, false, true, false))))
						.then(Commands.literal("intensity")
							.then(Commands.argument("intensity", FloatArgumentType.floatArg(0.1f, 2.2f))
								.executes(ctx -> editCell(ctx, false, false, false, false, true))))))
				.then(Commands.literal("remove")
					.then(Commands.argument("id", IntegerArgumentType.integer(1))
						.executes(McPhyCommands::weatherRemove))))
			.then(Commands.literal("perf")
				.then(Commands.literal("on")
					.executes(ctx -> {
						PerfProfiler.setEnabled(true);
						ctx.getSource().sendSuccess(() -> Component.literal("DAF perf logging enabled (logs every 200 ticks / 300 frames)."), false);
						return 1;
					}))
				.then(Commands.literal("off")
					.executes(ctx -> {
						PerfProfiler.setEnabled(false);
						ctx.getSource().sendSuccess(() -> Component.literal("DAF perf logging disabled."), false);
						return 1;
					}))
				.then(Commands.literal("status")
					.executes(ctx -> {
						CommandSourceStack src = ctx.getSource();
						src.sendSuccess(() -> Component.literal("DAF perf logging is " + (PerfProfiler.isEnabled() ? "ON" : "OFF")), false);
						return 1;
					})))
			.then(Commands.literal("outline")
				.then(Commands.literal("on")
					.executes(ctx -> {
						PerfProfiler.setDebugOutlineEnabled(true);
						ctx.getSource().sendSuccess(() -> Component.literal("DAF debug outline enabled."), false);
						return 1;
					}))
				.then(Commands.literal("off")
					.executes(ctx -> {
						PerfProfiler.setDebugOutlineEnabled(false);
						ctx.getSource().sendSuccess(() -> Component.literal("DAF debug outline disabled."), false);
						return 1;
					}))
				.then(Commands.literal("status")
					.executes(ctx -> {
						CommandSourceStack src = ctx.getSource();
						src.sendSuccess(() -> Component.literal("DAF debug outline is " + (PerfProfiler.isDebugOutlineEnabled() ? "ON" : "OFF")), false);
						return 1;
					})))
			.then(Commands.literal("bench")
				.then(Commands.literal("idle")
					.executes(ctx -> benchSpawn(ctx, false, 8))
					.then(Commands.argument("count", IntegerArgumentType.integer(1, 48))
						.executes(ctx -> benchSpawn(ctx, false, IntegerArgumentType.getInteger(ctx, "count")))))
				.then(Commands.literal("functional")
					.executes(ctx -> benchSpawn(ctx, true, 8))
					.then(Commands.argument("count", IntegerArgumentType.integer(1, 48))
						.executes(ctx -> benchSpawn(ctx, true, IntegerArgumentType.getInteger(ctx, "count")))))
				.then(Commands.literal("clear")
					.executes(McPhyCommands::benchClear)));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> spawnSubcommand(
		String name,
		byte kind,
		float defaultDistance,
		float defaultIntensity
	) {
		return Commands.literal(name)
			.executes(ctx -> spawnStorm(ctx, kind, defaultDistance, defaultIntensity, -1.0f, -1.0f, -1.0f))
			.then(Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 1200.0f))
				.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), defaultIntensity, -1.0f, -1.0f, -1.0f))
				.then(Commands.argument("intensity", FloatArgumentType.floatArg(0.1f, 2.2f))
					.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity"), -1.0f, -1.0f, -1.0f))
					.then(Commands.argument("radius", FloatArgumentType.floatArg(20.0f, 2000.0f))
						.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity"), FloatArgumentType.getFloat(ctx, "radius"), -1.0f, -1.0f))
						.then(Commands.argument("halfLength", FloatArgumentType.floatArg(0.0f, 2000.0f))
							.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity"), FloatArgumentType.getFloat(ctx, "radius"), FloatArgumentType.getFloat(ctx, "halfLength"), -1.0f))
							.then(Commands.argument("speed", FloatArgumentType.floatArg(0.0f, 40.0f))
								.executes(ctx -> spawnStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "distance"), FloatArgumentType.getFloat(ctx, "intensity"), FloatArgumentType.getFloat(ctx, "radius"), FloatArgumentType.getFloat(ctx, "halfLength"), FloatArgumentType.getFloat(ctx, "speed"))))))));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> placeSubcommand(
		String name,
		byte kind,
		float defaultIntensity
	) {
		return Commands.literal(name)
			.then(Commands.argument("pos", Vec2Argument.vec2())
				.executes(ctx -> placeStorm(ctx, kind, defaultIntensity, -1.0f, -1.0f, 0.0f, 0.0f))
				.then(Commands.argument("intensity", FloatArgumentType.floatArg(0.1f, 2.2f))
					.executes(ctx -> placeStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "intensity"), -1.0f, -1.0f, 0.0f, 0.0f))
					.then(Commands.argument("radius", FloatArgumentType.floatArg(20.0f, 2000.0f))
						.executes(ctx -> placeStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "intensity"), FloatArgumentType.getFloat(ctx, "radius"), -1.0f, 0.0f, 0.0f))
						.then(Commands.argument("halfLength", FloatArgumentType.floatArg(0.0f, 2000.0f))
							.executes(ctx -> placeStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "intensity"), FloatArgumentType.getFloat(ctx, "radius"), FloatArgumentType.getFloat(ctx, "halfLength"), 0.0f, 0.0f))
							.then(Commands.argument("vx", FloatArgumentType.floatArg(-40.0f, 40.0f))
								.then(Commands.argument("vz", FloatArgumentType.floatArg(-40.0f, 40.0f))
									.executes(ctx -> placeStorm(ctx, kind, FloatArgumentType.getFloat(ctx, "intensity"), FloatArgumentType.getFloat(ctx, "radius"), FloatArgumentType.getFloat(ctx, "halfLength"), FloatArgumentType.getFloat(ctx, "vx"), FloatArgumentType.getFloat(ctx, "vz")))))))));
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
		src.sendSuccess(() -> Component.literal("Cleared all active DAF storm cells (wind & synoptic regime preserved)."), true);
		return 1;
	}

	private static int weatherReset(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		mgr.resetWeather(src.getServer().overworld());
		src.sendSuccess(() -> Component.literal("Reset DAF atmosphere (cells, base wind, synoptic regime, and vanilla weather)."), true);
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

	private static int weatherRemove(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		int id = IntegerArgumentType.getInteger(ctx, "id");
		if (!mgr.removeWeatherCell(src.getServer().overworld(), id)) {
			src.sendFailure(Component.literal("No active storm cell with id #" + id + "."));
			return 0;
		}
		src.sendSuccess(() -> Component.literal("Removed storm cell #" + id + "."), true);
		return 1;
	}

	private static int editCell(
		CommandContext<CommandSourceStack> ctx,
		boolean setPos,
		boolean setVel,
		boolean setRadius,
		boolean setLength,
		boolean setIntensity
	) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		int id = IntegerArgumentType.getInteger(ctx, "id");
		float cx = Float.NaN;
		float cz = Float.NaN;
		float vx = Float.NaN;
		float vz = Float.NaN;
		float radius = Float.NaN;
		float halfLength = Float.NaN;
		float intensity = Float.NaN;
		if (setPos) {
			Vec2 p = Vec2Argument.getVec2(ctx, "pos");
			cx = p.x;
			cz = p.y;
		}
		if (setVel) {
			vx = FloatArgumentType.getFloat(ctx, "vx");
			vz = FloatArgumentType.getFloat(ctx, "vz");
		}
		if (setRadius) {
			radius = FloatArgumentType.getFloat(ctx, "radius");
		}
		if (setLength) {
			halfLength = FloatArgumentType.getFloat(ctx, "halfLength");
		}
		if (setIntensity) {
			intensity = FloatArgumentType.getFloat(ctx, "intensity");
		}
		if (!mgr.editWeatherCell(src.getServer().overworld(), id, cx, cz, vx, vz, radius, halfLength, intensity)) {
			src.sendFailure(Component.literal("No active storm cell with id #" + id + "."));
			return 0;
		}
		src.sendSuccess(() -> Component.literal("Updated storm cell #" + id + "."), true);
		return 1;
	}

	private static int spawnStorm(
		CommandContext<CommandSourceStack> ctx,
		byte kind,
		float distance,
		float intensity,
		float radiusOverride,
		float halfLenOverride,
		float speedOverride
	) {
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
		float velScale = speedOverride >= 0.0f ? speedOverride : switch (kind) {
			case 1 -> 1.8f;
			case 2, 6 -> 1.0f;
			case 4 -> 1.1f;
			case 5 -> 1.3f;
			default -> 0.6f;
		};
		float vx = (float) ((distance > 10.0f ? -dirX : dirX) * velScale);
		float vz = (float) ((distance > 10.0f ? -dirZ : dirZ) * velScale);
		float radius = radiusOverride > 0.0f ? radiusOverride : defaultRadius(kind);
		float halfLength = halfLenOverride >= 0.0f ? halfLenOverride : defaultHalfLength(kind);

		int id = mgr.spawnWeatherCell(overworld, kind, cx, cz, vx, vz, radius, halfLength, intensity);
		String label = kindLabel(kind);
		src.sendSuccess(
			() -> Component.literal(String.format("Spawned %s #%d at (%.0f, %.0f) [vel=(%.1f, %.1f), r=%.0f, hl=%.0f, int=%.2f].",
				label, id, cx, cz, vx, vz, radius, halfLength, intensity)),
			true
		);
		return 1;
	}

	private static int placeStorm(
		CommandContext<CommandSourceStack> ctx,
		byte kind,
		float intensity,
		float radiusOverride,
		float halfLenOverride,
		float vx,
		float vz
	) {
		CommandSourceStack src = ctx.getSource();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		ServerLevel overworld = src.getServer().overworld();
		Vec2 p = Vec2Argument.getVec2(ctx, "pos");
		float radius = radiusOverride > 0.0f ? radiusOverride : defaultRadius(kind);
		float halfLength = halfLenOverride >= 0.0f ? halfLenOverride : defaultHalfLength(kind);

		int id = mgr.spawnWeatherCell(overworld, kind, p.x, p.y, vx, vz, radius, halfLength, intensity);
		String label = kindLabel(kind);
		src.sendSuccess(
			() -> Component.literal(String.format("Placed %s #%d at (%.0f, %.0f) [vel=(%.1f, %.1f), r=%.0f, hl=%.0f, int=%.2f].",
				label, id, p.x, p.y, vx, vz, radius, halfLength, intensity)),
			true
		);
		return 1;
	}

	private static float defaultRadius(byte kind) {
		return switch (kind) {
			case 1, 5 -> 120.0f;
			case 2 -> 320.0f;
			case 4 -> 140.0f;
			case 6 -> 480.0f;
			default -> 280.0f;
		};
	}

	private static float defaultHalfLength(byte kind) {
		return (kind == 1 || kind == 4) ? (kind == 4 ? 480.0f : 320.0f) : 0.0f;
	}

	private static final java.util.List<java.util.UUID> BENCH_VESSELS = new java.util.ArrayList<>();

	private static void addBenchVox(
		java.util.List<com.mcphy.block.PhysicsHelmBlock.CapturedVoxel> list,
		int x, int y, int z,
		net.minecraft.world.level.block.state.BlockState bs,
		float density,
		int flags
	) {
		list.add(new com.mcphy.block.PhysicsHelmBlock.CapturedVoxel(
			(short) x, (short) y, (short) z,
			net.minecraft.world.level.block.Block.getId(bs),
			density, flags,
			net.minecraft.core.BlockPos.ZERO, bs
		));
	}

	private static int benchSpawn(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, boolean functional, int count) {
		CommandSourceStack src = ctx.getSource();
		ServerLevel level = src.getServer().overworld();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		if (mgr == null) {
			return 0;
		}
		net.minecraft.world.phys.Vec3 base = src.getPosition();
		int ox0 = (int) Math.floor(base.x) + 12;
		int oy0 = Math.max(63, (int) Math.floor(base.y));
		int oz0 = (int) Math.floor(base.z);
		net.minecraft.world.level.block.state.BlockState plank = net.minecraft.world.level.block.Blocks.OAK_PLANKS.defaultBlockState();
		int solidFlag = com.mcphy.block.PhysicsHelmBlock.FLAG_SOLID;

		int spawned = 0;
		for (int i = 0; i < count; i++) {
			java.util.List<com.mcphy.block.PhysicsHelmBlock.CapturedVoxel> captured = new java.util.ArrayList<>();
			for (int x = -4; x <= 4; x++) {
				for (int z = -7; z <= 7; z++) {
					addBenchVox(captured, x, 0, z, plank, 0.5f, solidFlag);
					if (x == -4 || x == 4 || z == -7 || z == 7) {
						addBenchVox(captured, x, 1, z, plank, 0.5f, solidFlag);
					}
				}
			}
			// Helm at center
			net.minecraft.world.level.block.state.BlockState helm = com.mcphy.block.ModBlocks.PHYSICS_HELM.defaultBlockState();
			addBenchVox(captured, 0, 1, 0, helm, 0.6f, solidFlag | com.mcphy.block.PhysicsHelmBlock.FLAG_HELM);
			if (functional) {
				net.minecraft.world.level.block.state.BlockState farm = net.minecraft.world.level.block.Blocks.FARMLAND.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState wheat = net.minecraft.world.level.block.Blocks.WHEAT.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState furn = net.minecraft.world.level.block.Blocks.FURNACE.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState brew = net.minecraft.world.level.block.Blocks.BREWING_STAND.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState camp = net.minecraft.world.level.block.Blocks.CAMPFIRE.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState hop = net.minecraft.world.level.block.Blocks.HOPPER.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState plate = net.minecraft.world.level.block.Blocks.OAK_PRESSURE_PLATE.defaultBlockState();
				net.minecraft.world.level.block.state.BlockState day = net.minecraft.world.level.block.Blocks.DAYLIGHT_DETECTOR.defaultBlockState();
				for (int x = -3; x <= 3; x++) {
					for (int z = -5; z <= -2; z++) {
						boolean isWater = (x == 0 && z == -3);
						addBenchVox(captured, x, 1, z, isWater ? water : farm, 0.6f, solidFlag);
						if (!isWater) {
							addBenchVox(captured, x, 2, z, wheat, 0.1f, 0);
						}
					}
				}
				for (int x = -3; x <= 3; x++) {
					addBenchVox(captured, x, 1, 2, furn, 1.0f, solidFlag);
					addBenchVox(captured, x, 1, 3, hop, 0.8f, solidFlag);
					addBenchVox(captured, x, 1, 4, (x % 2 == 0) ? brew : camp, 0.6f, solidFlag);
					addBenchVox(captured, x, 1, 5, plate, 0.1f, 0);
					addBenchVox(captured, x, 1, 6, day, 0.3f, solidFlag);
				}
			} else {
				// Fill the exact same positions with inert planks so idle and functional have identical voxel counts.
				for (int x = -3; x <= 3; x++) {
					for (int z = -5; z <= -2; z++) {
						boolean isWater = (x == 0 && z == -3);
						addBenchVox(captured, x, 1, z, plank, 0.5f, solidFlag);
						if (!isWater) {
							addBenchVox(captured, x, 2, z, plank, 0.5f, solidFlag);
						}
					}
				}
				for (int x = -3; x <= 3; x++) {
					addBenchVox(captured, x, 1, 2, plank, 0.5f, solidFlag);
					addBenchVox(captured, x, 1, 3, plank, 0.5f, solidFlag);
					addBenchVox(captured, x, 1, 4, plank, 0.5f, solidFlag);
					addBenchVox(captured, x, 1, 5, plank, 0.5f, solidFlag);
					addBenchVox(captured, x, 1, 6, plank, 0.5f, solidFlag);
				}
			}
			int col = i % 6;
			int row = i / 6;
			net.minecraft.core.BlockPos origin = new net.minecraft.core.BlockPos(ox0 + col * 16, oy0, oz0 + row * 22);
			com.mcphy.entity.PhysicsVesselEntity entity = com.mcphy.entity.PhysicsVesselEntity.create(level, 0L, origin, captured);
			level.addFreshEntity(entity);
			BENCH_VESSELS.add(entity.getUUID());
			spawned++;
		}
		final int s = spawned;
		src.sendSuccess(() -> Component.literal("Spawned " + s + " bench vessels (" + (functional ? "functional" : "idle") + "; native bodies auto-hydrate on next tick)."), false);
		return s;
	}

	private static int benchClear(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack src = ctx.getSource();
		ServerLevel level = src.getServer().overworld();
		PhysicsWorldManager mgr = PhysicsWorldManager.get(src.getServer());
		int removed = 0;
		for (java.util.UUID id : BENCH_VESSELS) {
			net.minecraft.world.entity.Entity e = level.getEntity(id);
			if (e instanceof com.mcphy.entity.PhysicsVesselEntity v) {
				if (mgr != null && v.getBodyId() != 0L) {
					mgr.removeVessel(v.getBodyId());
				}
				v.discard();
				removed++;
			}
		}
		BENCH_VESSELS.clear();
		final int r = removed;
		src.sendSuccess(() -> Component.literal("Cleared " + r + " bench vessels."), false);
		return r;
	}

	private static String kindLabel(byte kind) {
		return switch (kind) {
			case 0 -> "HighPressure";
			case 1 -> "SquallLine";
			case 2 -> "Cyclone";
			case 3 -> "FairCumulus";
			case 4 -> "ColdFront";
			case 5 -> "Supercell";
			case 6 -> "SuperCyclone";
			default -> "Storm";
		};
	}
}
