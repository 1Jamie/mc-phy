package com.mcphy.ffi;

import com.mcphy.McPhyMod;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Java 25 FFM (java.lang.foreign) binding to the Rust mc_phy_core cdylib.
 */
public final class PhysicsNative {
	public static final StructLayout VOXEL_INPUT_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_SHORT.withName("local_x"),
		ValueLayout.JAVA_SHORT.withName("local_y"),
		ValueLayout.JAVA_SHORT.withName("local_z"),
		ValueLayout.JAVA_SHORT.withName("block_state_id"),
		ValueLayout.JAVA_FLOAT.withName("density"),
		ValueLayout.JAVA_INT.withName("flags")
	);

	public static final int EXPECTED_ABI_VERSION = 2;

	public static final StructLayout BODY_TRANSFORM_OUT_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("body_id"),
		MemoryLayout.sequenceLayout(3, ValueLayout.JAVA_DOUBLE).withName("pos"),
		MemoryLayout.sequenceLayout(4, ValueLayout.JAVA_FLOAT).withName("rot"),
		MemoryLayout.sequenceLayout(3, ValueLayout.JAVA_FLOAT).withName("lin_vel"),
		MemoryLayout.sequenceLayout(3, ValueLayout.JAVA_FLOAT).withName("ang_vel"),
		ValueLayout.JAVA_INT.withName("hf_origin_x"),
		ValueLayout.JAVA_INT.withName("hf_origin_z"),
		ValueLayout.JAVA_SHORT.withName("hf_size_x"),
		ValueLayout.JAVA_SHORT.withName("hf_size_z"),
		ValueLayout.JAVA_INT.withName("hf_offset"),
		ValueLayout.JAVA_FLOAT.withName("flood_frac"),
		ValueLayout.JAVA_FLOAT.withName("flood_water_y"),
		ValueLayout.JAVA_BYTE.withName("is_wreck"),
		MemoryLayout.paddingLayout(7)
	);

	public static final StructLayout CONTROL_INPUT_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("body_id"),
		ValueLayout.JAVA_FLOAT.withName("throttle"),
		ValueLayout.JAVA_FLOAT.withName("rudder"),
		ValueLayout.JAVA_FLOAT.withName("vertical_lift"),
		MemoryLayout.paddingLayout(4)
	);

	public static final StructLayout WEATHER_CELL_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_INT.withName("id"),
		ValueLayout.JAVA_BYTE.withName("kind"),
		MemoryLayout.paddingLayout(3),
		ValueLayout.JAVA_FLOAT.withName("center_x"),
		ValueLayout.JAVA_FLOAT.withName("center_z"),
		ValueLayout.JAVA_FLOAT.withName("vel_x"),
		ValueLayout.JAVA_FLOAT.withName("vel_z"),
		ValueLayout.JAVA_FLOAT.withName("radius"),
		ValueLayout.JAVA_FLOAT.withName("half_length"),
		ValueLayout.JAVA_FLOAT.withName("intensity"),
		ValueLayout.JAVA_FLOAT.withName("swirl"),
		ValueLayout.JAVA_FLOAT.withName("updraft"),
		ValueLayout.JAVA_FLOAT.withName("age"),
		ValueLayout.JAVA_FLOAT.withName("max_age")
	);

	public static final StructLayout WEATHER_SAMPLE_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_FLOAT.withName("wind_x"),
		ValueLayout.JAVA_FLOAT.withName("wind_y"),
		ValueLayout.JAVA_FLOAT.withName("wind_z"),
		ValueLayout.JAVA_FLOAT.withName("rain"),
		ValueLayout.JAVA_FLOAT.withName("thunder"),
		ValueLayout.JAVA_FLOAT.withName("pressure_hpa")
	);

	public static final StructLayout COLLISION_BREAK_EVENT_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("body_id"),
		ValueLayout.JAVA_SHORT.withName("local_x"),
		ValueLayout.JAVA_SHORT.withName("local_y"),
		ValueLayout.JAVA_SHORT.withName("local_z"),
		ValueLayout.JAVA_SHORT.withName("_pad")
	);

	public static final StructLayout SIM_PERF_TIMINGS_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("weather_ns"),
		ValueLayout.JAVA_LONG.withName("regional_water_ns"),
		ValueLayout.JAVA_LONG.withName("fluid_ns"),
		ValueLayout.JAVA_LONG.withName("tethers_ns"),
		ValueLayout.JAVA_LONG.withName("rapier_ns"),
		ValueLayout.JAVA_LONG.withName("contact_damage_ns"),
		ValueLayout.JAVA_LONG.withName("frames")
	);

	private static final Arena NATIVE_ARENA = Arena.ofShared();
	private static volatile boolean loaded = false;

	private static MethodHandle simCreate;
	private static MethodHandle simAssembleBody;
	private static MethodHandle simApplyControl;
	private static MethodHandle simApplyImpulseAtPoint;
	private static MethodHandle simStep;
	private static MethodHandle simStepWeather;
	private static MethodHandle simStepWeatherWithTime;
	private static MethodHandle simAdvanceWeather;
	private static MethodHandle simAdvanceWeatherWithTime;
	private static MethodHandle simUpdateRegionalBed;
	private static MethodHandle simReadRegionalWaves;
	private static MethodHandle simSyncRegionalClusters;
	private static MethodHandle simUpdateRegionalClusterBed;
	private static MethodHandle simReadRegionalClusterWaves;
	private static MethodHandle simUpdateRegionalClusterMacro;
	private static MethodHandle simReadRegionalClusterMacro;
	private static MethodHandle simSampleRegionalWaveHeight;
	private static MethodHandle simSampleRegionalWetHeight;
	private static MethodHandle simModifyRegionalWater;
	private static MethodHandle simReadBasinDeltas;
	private static MethodHandle simLoadBasinDeltas;
	private static MethodHandle simReadOutputs;
	private static MethodHandle simDisassembleBody;
	private static MethodHandle simUpdateTerrain;
	private static MethodHandle simUpdateTerrainWithTiers;
	private static MethodHandle simReadCollisionBreaks;
	private static MethodHandle simUpdateVoxels;
	private static MethodHandle simSetBodyState;
	private static MethodHandle simReadFloodState;
	private static MethodHandle simReadCompartments;
	private static MethodHandle simReadPortalSpills;

	public static final StructLayout COMPARTMENT_VISUAL_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_SHORT.withName("min_x"),
		ValueLayout.JAVA_SHORT.withName("min_y"),
		ValueLayout.JAVA_SHORT.withName("min_z"),
		ValueLayout.JAVA_SHORT.withName("max_x"),
		ValueLayout.JAVA_SHORT.withName("max_y"),
		ValueLayout.JAVA_SHORT.withName("max_z"),
		ValueLayout.JAVA_FLOAT.withName("fill_frac"),
		ValueLayout.JAVA_FLOAT.withName("plane_y_local"),
		ValueLayout.JAVA_FLOAT.withName("slosh_x"),
		ValueLayout.JAVA_FLOAT.withName("slosh_z")
	);

	public static final StructLayout PORTAL_SPILL_LAYOUT = MemoryLayout.structLayout(
		ValueLayout.JAVA_FLOAT.withName("local_x"),
		ValueLayout.JAVA_FLOAT.withName("local_y"),
		ValueLayout.JAVA_FLOAT.withName("local_z"),
		ValueLayout.JAVA_FLOAT.withName("flow_rate")
	);
	private static MethodHandle simBailWater;
	private static MethodHandle simPourWater;
	private static MethodHandle simGetWeatherCells;
	private static MethodHandle simSampleWeather;
	private static MethodHandle simGetWeatherMeta;
	private static MethodHandle simImportWeather;
	private static MethodHandle simSpawnWeatherCell;
	private static MethodHandle simClearWeatherCells;
	private static MethodHandle simSetBaseWind;
	private static MethodHandle simRemoveWeatherCell;
	private static MethodHandle simEditWeatherCell;
	private static MethodHandle simResetWeather;
	private static MethodHandle simAddTether;
	private static MethodHandle simSetTetherReel;
	private static MethodHandle simSetTetherForceMult;
	private static MethodHandle simRemoveTether;
	private static MethodHandle simRemoveTethersForBody;
	private static MethodHandle simGetTethers;
	private static MethodHandle simGetTetherLengths;
	private static MethodHandle simSetDebrisConfig;
	private static MethodHandle simUpdateTopSolid;
	private static MethodHandle simPushDebrisCandidates;
	private static MethodHandle simStepDebris;
	private static MethodHandle simSpawnDebrisBody;
	private static MethodHandle simReadDebrisDetachEvents;
	private static MethodHandle simReadDebrisReintegrateEvents;
	private static MethodHandle simReadDebrisPoses;
	private static MethodHandle simSetPerfEnabled;
	private static MethodHandle simReadPerfTimings;
	private static MethodHandle simSetWeatherConfig;
	private static MethodHandle simSetFarGeography;
	private static MethodHandle simDestroy;

	private PhysicsNative() {
	}

	public static synchronized void ensureLoaded() {
		if (loaded) {
			return;
		}
		Path libPath = extractNativeLibrary();
		SymbolLookup lookup = SymbolLookup.libraryLookup(libPath, NATIVE_ARENA);
		Linker linker = Linker.nativeLinker();

		simCreate = linker.downcallHandle(
			lookup.find("sim_create").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
		);
		simAssembleBody = linker.downcallHandle(
			lookup.find("sim_assemble_body").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS
			)
		);
		simApplyControl = linker.downcallHandle(
			lookup.find("sim_apply_control").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
		);
		simApplyImpulseAtPoint = linker.downcallHandle(
			lookup.find("sim_apply_impulse_at_point").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simStep = linker.downcallHandle(
			lookup.find("sim_step").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_FLOAT, ValueLayout.ADDRESS)
		);
		simStepWeather = linker.downcallHandle(
			lookup.find("sim_step_weather").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simStepWeatherWithTime = linker.downcallHandle(
			lookup.find("sim_step_weather_with_time").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simAdvanceWeather = linker.downcallHandle(
			lookup.find("sim_advance_weather").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simAdvanceWeatherWithTime = linker.downcallHandle(
			lookup.find("sim_advance_weather_with_time").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simUpdateRegionalBed = linker.downcallHandle(
			lookup.find("sim_update_regional_bed").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simReadRegionalWaves = linker.downcallHandle(
			lookup.find("sim_read_regional_waves").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS
			)
		);
		simSyncRegionalClusters = linker.downcallHandle(
			lookup.find("sim_sync_regional_clusters").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simUpdateRegionalClusterBed = linker.downcallHandle(
			lookup.find("sim_update_regional_cluster_bed").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simReadRegionalClusterWaves = linker.downcallHandle(
			lookup.find("sim_read_regional_cluster_waves").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS
			)
		);
		simUpdateRegionalClusterMacro = linker.downcallHandle(
			lookup.find("sim_update_regional_cluster_macro").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simReadRegionalClusterMacro = linker.downcallHandle(
			lookup.find("sim_read_regional_cluster_macro").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS
			)
		);
		simSampleRegionalWaveHeight = linker.downcallHandle(
			lookup.find("sim_sample_regional_wave_height").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simSampleRegionalWetHeight = linker.downcallHandle(
			lookup.find("sim_sample_regional_wet_height").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simModifyRegionalWater = linker.downcallHandle(
			lookup.find("sim_modify_regional_water").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simReadBasinDeltas = linker.downcallHandle(
			lookup.find("sim_read_basin_deltas").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simLoadBasinDeltas = linker.downcallHandle(
			lookup.find("sim_load_basin_deltas").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simReadOutputs = linker.downcallHandle(
			lookup.find("sim_read_outputs").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS
			)
		);
		simDisassembleBody = linker.downcallHandle(
			lookup.find("sim_disassemble_body").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
		);
		simUpdateTerrain = linker.downcallHandle(
			lookup.find("sim_update_terrain").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simUpdateTerrainWithTiers = linker.downcallHandle(
			lookup.find("sim_update_terrain_with_tiers").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simReadCollisionBreaks = linker.downcallHandle(
			lookup.find("sim_read_collision_breaks").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simUpdateVoxels = linker.downcallHandle(
			lookup.find("sim_update_voxels").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simSetBodyState = linker.downcallHandle(
			lookup.find("sim_set_body_state").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS
			)
		);
		simReadFloodState = linker.downcallHandle(
			lookup.find("sim_read_flood_state").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS
			)
		);
		simReadCompartments = linker.downcallHandle(
			lookup.find("sim_read_compartments").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simReadPortalSpills = linker.downcallHandle(
			lookup.find("sim_read_portal_spills").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simBailWater = linker.downcallHandle(
			lookup.find("sim_bail_water").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.JAVA_FLOAT
			)
		);
		simPourWater = linker.downcallHandle(
			lookup.find("sim_pour_water").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.JAVA_FLOAT
			)
		);
		simGetWeatherCells = linker.downcallHandle(
			lookup.find("sim_get_weather_cells").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simSampleWeather = linker.downcallHandle(
			lookup.find("sim_sample_weather").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS
			)
		);
		simGetWeatherMeta = linker.downcallHandle(
			lookup.find("sim_get_weather_meta").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS
			)
		);
		simImportWeather = linker.downcallHandle(
			lookup.find("sim_import_weather").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simSpawnWeatherCell = linker.downcallHandle(
			lookup.find("sim_spawn_weather_cell").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_BYTE,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simClearWeatherCells = linker.downcallHandle(
			lookup.find("sim_clear_weather_cells").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
		);
		simSetBaseWind = linker.downcallHandle(
			lookup.find("sim_set_base_wind").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simRemoveWeatherCell = linker.downcallHandle(
			lookup.find("sim_remove_weather_cell").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_BYTE,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simEditWeatherCell = linker.downcallHandle(
			lookup.find("sim_edit_weather_cell").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_BYTE,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simResetWeather = linker.downcallHandle(
			lookup.find("sim_reset_weather").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
		);
		simAddTether = linker.downcallHandle(
			lookup.find("sim_add_tether").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_LONG,
				ValueLayout.JAVA_SHORT,
				ValueLayout.JAVA_SHORT,
				ValueLayout.JAVA_SHORT,
				ValueLayout.JAVA_LONG,
				ValueLayout.JAVA_SHORT,
				ValueLayout.JAVA_SHORT,
				ValueLayout.JAVA_SHORT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simSetTetherReel = linker.downcallHandle(
			lookup.find("sim_set_tether_reel").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_BYTE)
		);
		simSetTetherForceMult = linker.downcallHandle(
			lookup.find("sim_set_tether_force_mult").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT)
		);
		simRemoveTether = linker.downcallHandle(
			lookup.find("sim_remove_tether").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simRemoveTethersForBody = linker.downcallHandle(
			lookup.find("sim_remove_tethers_for_body").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
		);
		simGetTethers = linker.downcallHandle(
			lookup.find("sim_get_tethers").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simGetTetherLengths = linker.downcallHandle(
			lookup.find("sim_get_tether_lengths").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT
			)
		);
		simSetDebrisConfig = linker.downcallHandle(
			lookup.find("sim_set_debris_config").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
		);
		simUpdateTopSolid = linker.downcallHandle(
			lookup.find("sim_update_top_solid").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
		);
		simPushDebrisCandidates = linker.downcallHandle(
			lookup.find("sim_push_debris_candidates").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simStepDebris = linker.downcallHandle(
			lookup.find("sim_step_debris").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS
			)
		);
		simSpawnDebrisBody = linker.downcallHandle(
			lookup.find("sim_spawn_debris_body").orElseThrow(),
			FunctionDescriptor.of(
				ValueLayout.JAVA_LONG,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_BYTE,
				ValueLayout.JAVA_BYTE
			)
		);
		simReadDebrisDetachEvents = linker.downcallHandle(
			lookup.find("sim_read_debris_detach_events").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simReadDebrisReintegrateEvents = linker.downcallHandle(
			lookup.find("sim_read_debris_reintegrate_events").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simReadDebrisPoses = linker.downcallHandle(
			lookup.find("sim_read_debris_poses").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		);
		simSetPerfEnabled = linker.downcallHandle(
			lookup.find("sim_set_perf_enabled").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_BYTE)
		);
		simReadPerfTimings = linker.downcallHandle(
			lookup.find("sim_read_perf_timings").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_BYTE, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
		);
		simSetWeatherConfig = linker.downcallHandle(
			lookup.find("sim_set_weather_config").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT,
				ValueLayout.JAVA_FLOAT
			)
		);
		simSetFarGeography = linker.downcallHandle(
			lookup.find("sim_set_far_geography").orElseThrow(),
			FunctionDescriptor.ofVoid(
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS
			)
		);
		simDestroy = linker.downcallHandle(
			lookup.find("sim_destroy").orElseThrow(),
			FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
		);

		MethodHandle simAbiVersion = linker.downcallHandle(
			lookup.find("sim_abi_version").orElseThrow(() -> new IllegalStateException("mc_phy_core is missing sim_abi_version(); rebuild native library")),
			FunctionDescriptor.of(ValueLayout.JAVA_INT)
		);
		MethodHandle simTransformOutSize = linker.downcallHandle(
			lookup.find("sim_transform_out_size").orElseThrow(() -> new IllegalStateException("mc_phy_core is missing sim_transform_out_size(); rebuild native library")),
			FunctionDescriptor.of(ValueLayout.JAVA_INT)
		);
		try {
			int nativeAbi = (int) simAbiVersion.invokeExact();
			if (nativeAbi != EXPECTED_ABI_VERSION) {
				throw new IllegalStateException(
					"mc_phy_core ABI version mismatch: expected " + EXPECTED_ABI_VERSION + ", got " + nativeAbi + ". Rebuild native library."
				);
			}
			int nativeTransformSize = (int) simTransformOutSize.invokeExact();
			long expectedTransformSize = BODY_TRANSFORM_OUT_LAYOUT.byteSize();
			if (nativeTransformSize != expectedTransformSize) {
				throw new IllegalStateException(
					"mc_phy_core BodyTransformOut size mismatch: expected " + expectedTransformSize + ", got " + nativeTransformSize + ". Rebuild native library."
				);
			}
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new RuntimeException("Failed verifying mc_phy_core ABI contract", t);
		}

		loaded = true;
		McPhyMod.LOGGER.info("Loaded native Rust library from {}", libPath);
	}

	private static Path extractNativeLibrary() {
		String osRaw = System.getProperty("os.name", "linux").toLowerCase(java.util.Locale.ROOT);
		String archRaw = System.getProperty("os.arch", "amd64").toLowerCase(java.util.Locale.ROOT);

		String os;
		String libFile;
		String suffix;
		if (osRaw.contains("win")) {
			os = "windows";
			libFile = "mc_phy_core.dll";
			suffix = ".dll";
		} else if (osRaw.contains("mac") || osRaw.contains("darwin")) {
			os = "macos";
			libFile = "libmc_phy_core.dylib";
			suffix = ".dylib";
		} else {
			os = "linux";
			libFile = "libmc_phy_core.so";
			suffix = ".so";
		}

		String arch;
		if (archRaw.equals("amd64") || archRaw.equals("x86_64") || archRaw.equals("x64")) {
			arch = "x86_64";
		} else if (archRaw.equals("aarch64") || archRaw.equals("arm64")) {
			arch = "aarch64";
		} else {
			arch = archRaw;
		}

		String resourcePath = "/natives/" + os + "-" + arch + "/" + libFile;
		try (InputStream in = PhysicsNative.class.getResourceAsStream(resourcePath)) {
			if (in == null) {
				throw new IllegalStateException(
					"Missing native library resource: " + resourcePath + " (os=" + osRaw + ", arch=" + archRaw + ")"
				);
			}
			Path tempLib = Files.createTempFile("mc_phy_core-", suffix);
			tempLib.toFile().deleteOnExit();
			Files.copy(in, tempLib, StandardCopyOption.REPLACE_EXISTING);
			return tempLib;
		} catch (IOException e) {
			throw new RuntimeException("Failed to extract native library " + resourcePath, e);
		}
	}

	public static MemorySegment simCreate(long seed) {
		ensureLoaded();
		try {
			return (MemorySegment) simCreate.invokeExact(seed);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simAssembleBody(
		MemorySegment world,
		MemorySegment origin,
		MemorySegment voxels,
		int count,
		MemorySegment outId,
		MemorySegment outAbortPos
	) {
		ensureLoaded();
		try {
			return (int) simAssembleBody.invokeExact(world, origin, voxels, count, outId, outAbortPos);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simApplyControl(MemorySegment world, MemorySegment input) {
		try {
			simApplyControl.invokeExact(world, input);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simApplyImpulseAtPoint(
		MemorySegment world,
		long bodyId,
		float ix,
		float iy,
		float iz,
		float px,
		float py,
		float pz
	) {
		try {
			simApplyImpulseAtPoint.invokeExact(world, bodyId, ix, iy, iz, px, py, pz);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simStep(MemorySegment world, float dt, MemorySegment boundaryHeights) {
		try {
			simStep.invokeExact(world, dt, boundaryHeights);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simStepWeather(
		MemorySegment world,
		float dt,
		MemorySegment boundaryHeights,
		float rainLevel,
		float thunderLevel
	) {
		try {
			simStepWeather.invokeExact(world, dt, boundaryHeights, rainLevel, thunderLevel);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simStepWeather(
		MemorySegment world,
		float dt,
		MemorySegment boundaryHeights,
		float rainLevel,
		float thunderLevel,
		float dayTimeNorm
	) {
		try {
			simStepWeatherWithTime.invokeExact(world, dt, boundaryHeights, rainLevel, thunderLevel, dayTimeNorm);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simAdvanceWeather(
		MemorySegment world,
		float totalDt,
		float rainLevel,
		float thunderLevel
	) {
		try {
			simAdvanceWeather.invokeExact(world, totalDt, rainLevel, thunderLevel);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simAdvanceWeather(
		MemorySegment world,
		float totalDt,
		float rainLevel,
		float thunderLevel,
		float startDayTimeNorm,
		float endDayTimeNorm
	) {
		try {
			simAdvanceWeatherWithTime.invokeExact(
				world,
				totalDt,
				rainLevel,
				thunderLevel,
				startDayTimeNorm,
				endDayTimeNorm
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simUpdateRegionalBed(
		MemorySegment world,
		int originX,
		int originZ,
		MemorySegment bedY,
		int len,
		float seaLevel
	) {
		try {
			simUpdateRegionalBed.invokeExact(world, originX, originZ, bedY, len, seaLevel);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadRegionalWaves(
		MemorySegment world,
		MemorySegment outH,
		MemorySegment outBed,
		int maxLen,
		MemorySegment outOriginX,
		MemorySegment outOriginZ,
		MemorySegment outSizeX,
		MemorySegment outSizeZ
	) {
		try {
			return (int) simReadRegionalWaves.invokeExact(
				world, outH, outBed, maxLen, outOriginX, outOriginZ, outSizeX, outSizeZ
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simSyncRegionalClusters(
		MemorySegment world,
		MemorySegment anchorsXy,
		int anchorCount,
		MemorySegment outCentersXy,
		int maxClusters
	) {
		try {
			return (int) simSyncRegionalClusters.invokeExact(
				world, anchorsXy, anchorCount, outCentersXy, maxClusters
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simUpdateRegionalClusterBed(
		MemorySegment world,
		int clusterIdx,
		int originX,
		int originZ,
		MemorySegment bedY,
		MemorySegment baseSurfaceY,
		MemorySegment cellRole,
		MemorySegment waterPresent,
		int len,
		int coarseOriginX,
		int coarseOriginZ,
		MemorySegment coarseBedY,
		MemorySegment coarseBaseSurfaceY,
		MemorySegment coarseWaterPresent,
		int coarseLen,
		float seaLevel
	) {
		try {
			simUpdateRegionalClusterBed.invokeExact(
				world, clusterIdx, originX, originZ,
				bedY, baseSurfaceY, cellRole, waterPresent, len,
				coarseOriginX, coarseOriginZ, coarseBedY, coarseBaseSurfaceY, coarseWaterPresent, coarseLen, seaLevel
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadRegionalClusterWaves(
		MemorySegment world,
		int clusterIdx,
		MemorySegment outH,
		MemorySegment outBed,
		MemorySegment outRole,
		int maxLen,
		MemorySegment outCoarseH,
		MemorySegment outCoarseBed,
		int maxCoarseLen,
		MemorySegment outMeta
	) {
		try {
			return (int) simReadRegionalClusterWaves.invokeExact(
				world, clusterIdx, outH, outBed, outRole, maxLen, outCoarseH, outCoarseBed, maxCoarseLen, outMeta
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simUpdateRegionalClusterMacro(
		MemorySegment world,
		int clusterIdx,
		int macroOriginX,
		int macroOriginZ,
		MemorySegment macroBedY,
		MemorySegment macroWater,
		int macroLen,
		float seaLevel
	) {
		try {
			simUpdateRegionalClusterMacro.invokeExact(
				world, clusterIdx, macroOriginX, macroOriginZ, macroBedY, macroWater, macroLen, seaLevel
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadRegionalClusterMacro(
		MemorySegment world,
		int clusterIdx,
		MemorySegment outMacroH,
		MemorySegment outMacroBed,
		int maxLen,
		MemorySegment outMeta
	) {
		try {
			return (int) simReadRegionalClusterMacro.invokeExact(
				world, clusterIdx, outMacroH, outMacroBed, maxLen, outMeta
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static float simSampleRegionalWaveHeight(
		MemorySegment world,
		float worldX,
		float worldZ,
		float fallback
	) {
		try {
			return (float) simSampleRegionalWaveHeight.invokeExact(world, worldX, worldZ, fallback);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static float simSampleRegionalWetHeight(
		MemorySegment world,
		float worldX,
		float worldZ,
		float fallback
	) {
		try {
			return (float) simSampleRegionalWetHeight.invokeExact(world, worldX, worldZ, fallback);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static float simModifyRegionalWater(
		MemorySegment world,
		float worldX,
		float worldZ,
		float deltaVolume
	) {
		try {
			return (float) simModifyRegionalWater.invokeExact(world, worldX, worldZ, deltaVolume);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadBasinDeltas(
		MemorySegment world,
		MemorySegment outXz,
		MemorySegment outDelta,
		int maxCount
	) {
		try {
			return (int) simReadBasinDeltas.invokeExact(world, outXz, outDelta, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simLoadBasinDeltas(
		MemorySegment world,
		MemorySegment inXz,
		MemorySegment inDelta,
		int count
	) {
		try {
			simLoadBasinDeltas.invokeExact(world, inXz, inDelta, count);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadOutputs(
		MemorySegment world,
		MemorySegment outBodies,
		int maxBodies,
		MemorySegment outHfPool
	) {
		try {
			return (int) simReadOutputs.invokeExact(world, outBodies, maxBodies, outHfPool);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simDisassembleBody(MemorySegment world, long bodyId) {
		try {
			simDisassembleBody.invokeExact(world, bodyId);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simUpdateTerrain(MemorySegment world, MemorySegment blocks, int count) {
		try {
			simUpdateTerrain.invokeExact(world, blocks, count);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simUpdateTerrainWithTiers(MemorySegment world, MemorySegment blocks, MemorySegment tiers, int count) {
		try {
			simUpdateTerrainWithTiers.invokeExact(world, blocks, tiers, count);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadCollisionBreaks(MemorySegment world, MemorySegment outEvents, int maxCount) {
		try {
			return (int) simReadCollisionBreaks.invokeExact(world, outEvents, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simUpdateVoxels(MemorySegment world, long bodyId, MemorySegment voxels, int count) {
		try {
			return (int) simUpdateVoxels.invokeExact(world, bodyId, voxels, count);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetBodyState(
		MemorySegment world,
		long bodyId,
		MemorySegment pos,
		MemorySegment rot,
		MemorySegment linVel,
		MemorySegment angVel
	) {
		try {
			simSetBodyState.invokeExact(world, bodyId, pos, rot, linVel, angVel);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadFloodState(
		MemorySegment world,
		long bodyId,
		MemorySegment outFillFraction,
		MemorySegment outWaterWorldY,
		MemorySegment outIsWreck
	) {
		try {
			return (int) simReadFloodState.invokeExact(world, bodyId, outFillFraction, outWaterWorldY, outIsWreck);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadCompartments(MemorySegment world, long bodyId, MemorySegment outPtr, int maxCount) {
		try {
			return (int) simReadCompartments.invokeExact(world, bodyId, outPtr, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadPortalSpills(MemorySegment world, long bodyId, MemorySegment outPtr, int maxCount) {
		try {
			return (int) simReadPortalSpills.invokeExact(world, bodyId, outPtr, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static float simBailWater(MemorySegment world, long bodyId, float amount) {
		try {
			return (float) simBailWater.invokeExact(world, bodyId, amount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static float simPourWater(MemorySegment world, long bodyId, float amount) {
		try {
			return (float) simPourWater.invokeExact(world, bodyId, amount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simGetWeatherCells(MemorySegment world, MemorySegment outCells, int maxCells) {
		try {
			return (int) simGetWeatherCells.invokeExact(world, outCells, maxCells);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSampleWeather(
		MemorySegment world,
		float x,
		float y,
		float z,
		float seaLevel,
		MemorySegment outSample
	) {
		try {
			simSampleWeather.invokeExact(world, x, y, z, seaLevel, outSample);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simGetWeatherMeta(
		MemorySegment world,
		MemorySegment outSimTime,
		MemorySegment outBaseWindAngle
	) {
		try {
			simGetWeatherMeta.invokeExact(world, outSimTime, outBaseWindAngle);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simImportWeather(
		MemorySegment world,
		float simTime,
		float baseWindAngle,
		MemorySegment cells,
		int cellCount
	) {
		try {
			simImportWeather.invokeExact(world, simTime, baseWindAngle, cells, cellCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simSpawnWeatherCell(
		MemorySegment world,
		byte kind,
		float centerX,
		float centerZ,
		float velX,
		float velZ,
		float radius,
		float halfLength,
		float intensity
	) {
		try {
			return (int) simSpawnWeatherCell.invokeExact(
				world, kind, centerX, centerZ, velX, velZ, radius, halfLength, intensity
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simClearWeatherCells(MemorySegment world) {
		try {
			simClearWeatherCells.invokeExact(world);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetBaseWind(MemorySegment world, float angleRad, float breeze) {
		try {
			simSetBaseWind.invokeExact(world, angleRad, breeze);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static boolean simRemoveWeatherCell(MemorySegment world, int cellId) {
		try {
			return ((byte) simRemoveWeatherCell.invokeExact(world, cellId)) != 0;
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static boolean simEditWeatherCell(
		MemorySegment world,
		int cellId,
		float centerX,
		float centerZ,
		float velX,
		float velZ,
		float radius,
		float halfLength,
		float intensity
	) {
		try {
			return ((byte) simEditWeatherCell.invokeExact(
				world, cellId, centerX, centerZ, velX, velZ, radius, halfLength, intensity
			)) != 0;
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simResetWeather(MemorySegment world) {
		try {
			simResetWeather.invokeExact(world);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simAddTether(
		MemorySegment world,
		long bodyA,
		short lxA,
		short lyA,
		short lzA,
		long bodyB,
		short lxB,
		short lyB,
		short lzB,
		float wxB,
		float wyB,
		float wzB,
		float restLen
	) {
		try {
			return (int) simAddTether.invokeExact(
				world, bodyA, lxA, lyA, lzA, bodyB, lxB, lyB, lzB, wxB, wyB, wzB, restLen
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetTetherReel(MemorySegment world, int tetherId, float reelRate, boolean releaseToSlack) {
		try {
			simSetTetherReel.invokeExact(world, tetherId, reelRate, (byte) (releaseToSlack ? 1 : 0));
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetTetherForceMult(MemorySegment world, int tetherId, float forceMult) {
		try {
			simSetTetherForceMult.invokeExact(world, tetherId, forceMult);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simRemoveTether(MemorySegment world, int tetherId) {
		try {
			simRemoveTether.invokeExact(world, tetherId);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simRemoveTethersForBody(MemorySegment world, long bodyId) {
		try {
			simRemoveTethersForBody.invokeExact(world, bodyId);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simGetTethers(MemorySegment world, MemorySegment outIds, int maxCount) {
		try {
			return (int) simGetTethers.invokeExact(world, outIds, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simGetTetherLengths(MemorySegment world, MemorySegment outIds, MemorySegment outRestLens, int maxCount) {
		try {
			return (int) simGetTetherLengths.invokeExact(world, outIds, outRestLens, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetDebrisConfig(MemorySegment world, int maxFg, int maxMed, int maxCand) {
		try {
			simSetDebrisConfig.invokeExact(world, maxFg, maxMed, maxCand);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simUpdateTopSolid(MemorySegment world, int originX, int originZ, int size, MemorySegment yValues) {
		try {
			simUpdateTopSolid.invokeExact(world, originX, originZ, size, yValues);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simPushDebrisCandidates(MemorySegment world, MemorySegment candidates, int count) {
		try {
			simPushDebrisCandidates.invokeExact(world, candidates, count);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simStepDebris(
		MemorySegment world,
		float dt,
		float seaLevel,
		MemorySegment anchors,
		int anchorCount,
		MemorySegment outDetachCount,
		MemorySegment outReintegrateCount
	) {
		try {
			simStepDebris.invokeExact(world, dt, seaLevel, anchors, anchorCount, outDetachCount, outReintegrateCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static long simSpawnDebrisBody(
		MemorySegment world,
		float px, float py, float pz,
		float vx, float vy, float vz,
		float hx, float hy, float hz,
		float mass,
		byte kind,
		byte isForeground
	) {
		try {
			return (long) simSpawnDebrisBody.invokeExact(world, px, py, pz, vx, vy, vz, hx, hy, hz, mass, kind, isForeground);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadDebrisDetachEvents(MemorySegment world, MemorySegment out, int maxCount) {
		try {
			return (int) simReadDebrisDetachEvents.invokeExact(world, out, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadDebrisReintegrateEvents(MemorySegment world, MemorySegment out, int maxCount) {
		try {
			return (int) simReadDebrisReintegrateEvents.invokeExact(world, out, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int simReadDebrisPoses(MemorySegment world, MemorySegment out, int maxCount) {
		try {
			return (int) simReadDebrisPoses.invokeExact(world, out, maxCount);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetPerfEnabled(MemorySegment world, boolean enabled) {
		try {
			simSetPerfEnabled.invokeExact(world, (byte) (enabled ? 1 : 0));
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static boolean simReadPerfTimings(MemorySegment world, MemorySegment out) {
		try {
			return ((byte) simReadPerfTimings.invokeExact(world, out)) != 0;
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetWeatherConfig(
		MemorySegment world,
		int maxCells,
		float spawnCooldownScale,
		float cycloneCooldownSec,
		float storminessBias,
		float intensityScale,
		float windScale
	) {
		try {
			simSetWeatherConfig.invokeExact(
				world, maxCells, spawnCooldownScale, cycloneCooldownSec,
				storminessBias, intensityScale, windScale
			);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simSetFarGeography(
		MemorySegment world,
		int originX,
		int originZ,
		int step,
		int size,
		MemorySegment oceanMask
	) {
		try {
			simSetFarGeography.invokeExact(world, originX, originZ, step, size, oceanMask);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void simDestroy(MemorySegment world) {
		try {
			simDestroy.invokeExact(world);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}
}
