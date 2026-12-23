package com.mcphy.network;

import com.mcphy.McPhyMod;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.List;

public final class ModPayloads {
	private ModPayloads() {
	}

	public record VoxelEntry(short lx, short ly, short lz, int blockStateId, int flags) {
	}

	public record CompartmentVisual(
		short minX, short minY, short minZ,
		short maxX, short maxY, short maxZ,
		float fillFrac, float planeYLocal,
		float sloshX, float sloshZ
	) {
	}

	public record PortalSpill(float localX, float localY, float localZ, float flowRate) {
	}

	public record VesselSyncPayload(
		int entityId,
		long bodyId,
		double x, double y, double z,
		float qx, float qy, float qz, float qw,
		float vx, float vy, float vz,
		float wx, float wy, float wz,
		float comX, float comY, float comZ,
		int hfOriginX, int hfOriginZ, int hfSizeX, int hfSizeZ,
		float[] heightfield,
		float floodFraction,
		float interiorWaterY,
		float seaLevel,
		boolean isWreck,
		List<VoxelEntry> voxels,
		List<CompartmentVisual> compartments,
		List<PortalSpill> portalSpills
	) implements CustomPacketPayload {
		public static final Type<VesselSyncPayload> TYPE = new Type<>(McPhyMod.id("vessel_sync"));

		public static final StreamCodec<RegistryFriendlyByteBuf, VesselSyncPayload> CODEC =
			StreamCodec.of(VesselSyncPayload::write, VesselSyncPayload::read);

		private static void write(RegistryFriendlyByteBuf buf, VesselSyncPayload p) {
			buf.writeVarInt(p.entityId);
			buf.writeVarLong(p.bodyId);
			buf.writeDouble(p.x);
			buf.writeDouble(p.y);
			buf.writeDouble(p.z);
			buf.writeFloat(p.qx);
			buf.writeFloat(p.qy);
			buf.writeFloat(p.qz);
			buf.writeFloat(p.qw);
			buf.writeFloat(p.vx);
			buf.writeFloat(p.vy);
			buf.writeFloat(p.vz);
			buf.writeFloat(p.wx);
			buf.writeFloat(p.wy);
			buf.writeFloat(p.wz);
			buf.writeFloat(p.comX);
			buf.writeFloat(p.comY);
			buf.writeFloat(p.comZ);
			buf.writeInt(p.hfOriginX);
			buf.writeInt(p.hfOriginZ);
			buf.writeVarInt(p.hfSizeX);
			buf.writeVarInt(p.hfSizeZ);
			buf.writeVarInt(p.heightfield.length);
			for (float h : p.heightfield) {
				buf.writeFloat(h);
			}
			buf.writeFloat(p.floodFraction);
			buf.writeFloat(p.interiorWaterY);
			buf.writeFloat(p.seaLevel);
			buf.writeBoolean(p.isWreck);
			buf.writeVarInt(p.voxels.size());
			for (VoxelEntry v : p.voxels) {
				buf.writeShort(v.lx);
				buf.writeShort(v.ly);
				buf.writeShort(v.lz);
				buf.writeVarInt(v.blockStateId);
				buf.writeVarInt(v.flags);
			}
			buf.writeVarInt(p.compartments.size());
			for (CompartmentVisual cv : p.compartments) {
				buf.writeShort(cv.minX);
				buf.writeShort(cv.minY);
				buf.writeShort(cv.minZ);
				buf.writeShort(cv.maxX);
				buf.writeShort(cv.maxY);
				buf.writeShort(cv.maxZ);
				buf.writeFloat(cv.fillFrac);
				buf.writeFloat(cv.planeYLocal);
				buf.writeFloat(cv.sloshX);
				buf.writeFloat(cv.sloshZ);
			}
			buf.writeVarInt(p.portalSpills.size());
			for (PortalSpill ps : p.portalSpills) {
				buf.writeFloat(ps.localX);
				buf.writeFloat(ps.localY);
				buf.writeFloat(ps.localZ);
				buf.writeFloat(ps.flowRate);
			}
		}

		private static VesselSyncPayload read(RegistryFriendlyByteBuf buf) {
			int entityId = buf.readVarInt();
			long bodyId = buf.readVarLong();
			double x = buf.readDouble();
			double y = buf.readDouble();
			double z = buf.readDouble();
			float qx = buf.readFloat();
			float qy = buf.readFloat();
			float qz = buf.readFloat();
			float qw = buf.readFloat();
			float vx = buf.readFloat();
			float vy = buf.readFloat();
			float vz = buf.readFloat();
			float wx = buf.readFloat();
			float wy = buf.readFloat();
			float wz = buf.readFloat();
			float comX = buf.readFloat();
			float comY = buf.readFloat();
			float comZ = buf.readFloat();
			int hfOriginX = buf.readInt();
			int hfOriginZ = buf.readInt();
			int hfSizeX = buf.readVarInt();
			int hfSizeZ = buf.readVarInt();
			int hfLen = buf.readVarInt();
			float[] hf = new float[hfLen];
			for (int i = 0; i < hfLen; i++) {
				hf[i] = buf.readFloat();
			}
			float floodFraction = buf.readFloat();
			float interiorWaterY = buf.readFloat();
			float seaLevel = buf.readFloat();
			boolean isWreck = buf.readBoolean();
			int voxelCount = buf.readVarInt();
			List<VoxelEntry> voxels = new ArrayList<>(voxelCount);
			for (int i = 0; i < voxelCount; i++) {
				voxels.add(new VoxelEntry(
					buf.readShort(),
					buf.readShort(),
					buf.readShort(),
					buf.readVarInt(),
					buf.readVarInt()
				));
			}
			int compCount = buf.readVarInt();
			List<CompartmentVisual> compartments = compCount > 0 ? new ArrayList<>(compCount) : List.of();
			for (int i = 0; i < compCount; i++) {
				compartments.add(new CompartmentVisual(
					buf.readShort(), buf.readShort(), buf.readShort(),
					buf.readShort(), buf.readShort(), buf.readShort(),
					buf.readFloat(), buf.readFloat(),
					buf.readFloat(), buf.readFloat()
				));
			}
			int spillCount = buf.readVarInt();
			List<PortalSpill> portalSpills = spillCount > 0 ? new ArrayList<>(spillCount) : List.of();
			for (int i = 0; i < spillCount; i++) {
				portalSpills.add(new PortalSpill(
					buf.readFloat(), buf.readFloat(), buf.readFloat(), buf.readFloat()
				));
			}
			return new VesselSyncPayload(
				entityId, bodyId,
				x, y, z, qx, qy, qz, qw,
				vx, vy, vz, wx, wy, wz,
				comX, comY, comZ,
				hfOriginX, hfOriginZ, hfSizeX, hfSizeZ,
				hf, floodFraction, interiorWaterY, seaLevel, isWreck, voxels,
				compartments, portalSpills
			);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record VesselControlPayload(
		long bodyId,
		float throttle,
		float rudder,
		float verticalLift
	) implements CustomPacketPayload {
		public static final Type<VesselControlPayload> TYPE = new Type<>(McPhyMod.id("vessel_control"));

		public static final StreamCodec<RegistryFriendlyByteBuf, VesselControlPayload> CODEC =
			StreamCodec.of(
				(buf, p) -> {
					buf.writeVarLong(p.bodyId);
					buf.writeFloat(p.throttle);
					buf.writeFloat(p.rudder);
					buf.writeFloat(p.verticalLift);
				},
				buf -> new VesselControlPayload(
					buf.readVarLong(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat()
				)
			);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record RegionalWavePayload(
		int originX,
		int originZ,
		int sizeX,
		int sizeZ,
		int coarseOriginX,
		int coarseOriginZ,
		int coarseSize,
		int macroOriginX,
		int macroOriginZ,
		int macroSize,
		float seaLevel,
		float[] heights,
		byte[] wetMask,
		byte[] claimedMask,
		float[] coarseHeights,
		byte[] coarseWetMask,
		float[] macroHeights,
		byte[] macroWetMask
	) implements CustomPacketPayload {
		public static final Type<RegionalWavePayload> TYPE = new Type<>(McPhyMod.id("regional_waves"));

		public static final StreamCodec<RegistryFriendlyByteBuf, RegionalWavePayload> CODEC =
			StreamCodec.of(RegionalWavePayload::write, RegionalWavePayload::read);

		public boolean isWet(int idx) {
			return (wetMask[idx >> 3] & (1 << (idx & 7))) != 0;
		}

		public boolean isClaimed(int idx) {
			return (claimedMask[idx >> 3] & (1 << (idx & 7))) != 0;
		}

		public boolean isCoarseWet(int idx) {
			return (coarseWetMask[idx >> 3] & (1 << (idx & 7))) != 0;
		}

		public boolean isMacroWet(int idx) {
			return (macroWetMask[idx >> 3] & (1 << (idx & 7))) != 0;
		}

		private static void write(RegistryFriendlyByteBuf buf, RegionalWavePayload p) {
			buf.writeInt(p.originX);
			buf.writeInt(p.originZ);
			buf.writeVarInt(p.sizeX);
			buf.writeVarInt(p.sizeZ);
			buf.writeInt(p.coarseOriginX);
			buf.writeInt(p.coarseOriginZ);
			buf.writeVarInt(p.coarseSize);
			buf.writeInt(p.macroOriginX);
			buf.writeInt(p.macroOriginZ);
			buf.writeVarInt(p.macroSize);
			buf.writeFloat(p.seaLevel);

			buf.writeVarInt(p.heights.length);
			for (float h : p.heights) {
				float q = Math.max(-32767.0f, Math.min(32767.0f, (h - p.seaLevel) * 1024.0f));
				buf.writeShort((short) Math.round(q));
			}
			buf.writeVarInt(p.wetMask.length);
			buf.writeBytes(p.wetMask);
			buf.writeVarInt(p.claimedMask.length);
			buf.writeBytes(p.claimedMask);

			buf.writeVarInt(p.coarseHeights.length);
			for (float ch : p.coarseHeights) {
				float q = Math.max(-32767.0f, Math.min(32767.0f, (ch - p.seaLevel) * 1024.0f));
				buf.writeShort((short) Math.round(q));
			}
			buf.writeVarInt(p.coarseWetMask.length);
			buf.writeBytes(p.coarseWetMask);

			buf.writeVarInt(p.macroHeights.length);
			for (float mh : p.macroHeights) {
				float q = Math.max(-32767.0f, Math.min(32767.0f, (mh - p.seaLevel) * 1024.0f));
				buf.writeShort((short) Math.round(q));
			}
			buf.writeVarInt(p.macroWetMask.length);
			buf.writeBytes(p.macroWetMask);
		}

		private static RegionalWavePayload read(RegistryFriendlyByteBuf buf) {
			int originX = buf.readInt();
			int originZ = buf.readInt();
			int sizeX = buf.readVarInt();
			int sizeZ = buf.readVarInt();
			int coarseOriginX = buf.readInt();
			int coarseOriginZ = buf.readInt();
			int coarseSize = buf.readVarInt();
			int macroOriginX = buf.readInt();
			int macroOriginZ = buf.readInt();
			int macroSize = buf.readVarInt();
			float seaLevel = buf.readFloat();

			int len = buf.readVarInt();
			float[] heights = new float[len];
			for (int i = 0; i < len; i++) {
				heights[i] = seaLevel + (buf.readShort() / 1024.0f);
			}
			int wmLen = buf.readVarInt();
			byte[] wetMask = new byte[wmLen];
			buf.readBytes(wetMask);
			int cmLen = buf.readVarInt();
			byte[] claimedMask = new byte[cmLen];
			buf.readBytes(claimedMask);

			int clen = buf.readVarInt();
			float[] coarseHeights = new float[clen];
			for (int i = 0; i < clen; i++) {
				coarseHeights[i] = seaLevel + (buf.readShort() / 1024.0f);
			}
			int cwmLen = buf.readVarInt();
			byte[] coarseWetMask = new byte[cwmLen];
			buf.readBytes(coarseWetMask);

			int mlen = buf.readVarInt();
			float[] macroHeights = new float[mlen];
			for (int i = 0; i < mlen; i++) {
				macroHeights[i] = seaLevel + (buf.readShort() / 1024.0f);
			}
			int mwmLen = buf.readVarInt();
			byte[] macroWetMask = new byte[mwmLen];
			buf.readBytes(macroWetMask);

			return new RegionalWavePayload(
				originX, originZ, sizeX, sizeZ,
				coarseOriginX, coarseOriginZ, coarseSize,
				macroOriginX, macroOriginZ, macroSize,
				seaLevel, heights, wetMask, claimedMask,
				coarseHeights, coarseWetMask,
				macroHeights, macroWetMask
			);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record StormCellInfo(
		int id,
		byte kind,
		float centerX,
		float centerZ,
		float velX,
		float velZ,
		float radius,
		float halfLength,
		float intensity
	) {
	}

	public record WeatherSyncPayload(
		float windX,
		float windY,
		float windZ,
		float rain,
		float thunder,
		float pressureHpa,
		float pressureTrend,
		float localTemp,
		float fogDensity,
		List<StormCellInfo> cells
	) implements CustomPacketPayload {
		public static final Type<WeatherSyncPayload> TYPE = new Type<>(McPhyMod.id("weather_sync"));

		public static final StreamCodec<RegistryFriendlyByteBuf, WeatherSyncPayload> CODEC =
			StreamCodec.of(WeatherSyncPayload::write, WeatherSyncPayload::read);

		private static void write(RegistryFriendlyByteBuf buf, WeatherSyncPayload p) {
			buf.writeFloat(p.windX);
			buf.writeFloat(p.windY);
			buf.writeFloat(p.windZ);
			buf.writeFloat(p.rain);
			buf.writeFloat(p.thunder);
			buf.writeFloat(p.pressureHpa);
			buf.writeFloat(p.pressureTrend);
			buf.writeFloat(p.localTemp);
			buf.writeFloat(p.fogDensity);
			buf.writeVarInt(p.cells.size());
			for (StormCellInfo c : p.cells) {
				buf.writeVarInt(c.id());
				buf.writeByte(c.kind());
				buf.writeFloat(c.centerX());
				buf.writeFloat(c.centerZ());
				buf.writeFloat(c.velX());
				buf.writeFloat(c.velZ());
				buf.writeFloat(c.radius());
				buf.writeFloat(c.halfLength());
				buf.writeFloat(c.intensity());
			}
		}

		private static WeatherSyncPayload read(RegistryFriendlyByteBuf buf) {
			float windX = buf.readFloat();
			float windY = buf.readFloat();
			float windZ = buf.readFloat();
			float rain = buf.readFloat();
			float thunder = buf.readFloat();
			float pressureHpa = buf.readFloat();
			float pressureTrend = buf.readFloat();
			float localTemp = buf.readFloat();
			float fogDensity = buf.readFloat();
			int count = buf.readVarInt();
			List<StormCellInfo> cells = new ArrayList<>(Math.min(count, 32));
			for (int i = 0; i < count; i++) {
				cells.add(new StormCellInfo(
					buf.readVarInt(),
					buf.readByte(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat()
				));
			}
			return new WeatherSyncPayload(
				windX, windY, windZ, rain, thunder, pressureHpa, pressureTrend,
				localTemp, fogDensity, cells
			);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record TetherEntry(
		int id,
		int entityIdA,
		short lxA,
		short lyA,
		short lzA,
		int entityIdB,
		short lxB,
		short lyB,
		short lzB,
		float worldBX,
		float worldBY,
		float worldBZ,
		float restLen
	) {
	}

	public record TetherSyncPayload(List<TetherEntry> tethers) implements CustomPacketPayload {
		public static final Type<TetherSyncPayload> TYPE = new Type<>(McPhyMod.id("tether_sync"));

		public static final StreamCodec<RegistryFriendlyByteBuf, TetherSyncPayload> CODEC =
			StreamCodec.of(TetherSyncPayload::write, TetherSyncPayload::read);

		private static void write(RegistryFriendlyByteBuf buf, TetherSyncPayload p) {
			buf.writeVarInt(p.tethers.size());
			for (TetherEntry t : p.tethers) {
				buf.writeVarInt(t.id());
				buf.writeVarInt(t.entityIdA());
				buf.writeShort(t.lxA());
				buf.writeShort(t.lyA());
				buf.writeShort(t.lzA());
				buf.writeVarInt(t.entityIdB());
				buf.writeShort(t.lxB());
				buf.writeShort(t.lyB());
				buf.writeShort(t.lzB());
				buf.writeFloat(t.worldBX());
				buf.writeFloat(t.worldBY());
				buf.writeFloat(t.worldBZ());
				buf.writeFloat(t.restLen());
			}
		}

		private static TetherSyncPayload read(RegistryFriendlyByteBuf buf) {
			int count = buf.readVarInt();
			List<TetherEntry> list = new ArrayList<>(Math.min(count, 128));
			for (int i = 0; i < count; i++) {
				list.add(new TetherEntry(
					buf.readVarInt(),
					buf.readVarInt(),
					buf.readShort(),
					buf.readShort(),
					buf.readShort(),
					buf.readVarInt(),
					buf.readShort(),
					buf.readShort(),
					buf.readShort(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat(),
					buf.readFloat()
				));
			}
			return new TetherSyncPayload(list);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record LifelineEntry(
		java.util.UUID playerUuid,
		int playerEntityId,
		int vesselEntityId,
		long bodyId,
		short lx,
		short ly,
		short lz,
		float slackLen,
		boolean taut,
		boolean reeling,
		boolean hasWrap,
		float wrapX,
		float wrapY,
		float wrapZ
	) {
	}

	public record LifelineSyncPayload(
		long revision,
		net.minecraft.resources.Identifier dimension,
		List<LifelineEntry> lifelines
	) implements CustomPacketPayload {
		public static final Type<LifelineSyncPayload> TYPE = new Type<>(McPhyMod.id("lifeline_sync"));

		public static final StreamCodec<RegistryFriendlyByteBuf, LifelineSyncPayload> CODEC =
			StreamCodec.of(LifelineSyncPayload::write, LifelineSyncPayload::read);

		private static void write(RegistryFriendlyByteBuf buf, LifelineSyncPayload p) {
			buf.writeVarLong(p.revision);
			buf.writeIdentifier(p.dimension);
			buf.writeVarInt(p.lifelines.size());
			for (LifelineEntry l : p.lifelines) {
				buf.writeUUID(l.playerUuid());
				buf.writeVarInt(l.playerEntityId());
				buf.writeVarInt(l.vesselEntityId());
				buf.writeVarLong(l.bodyId());
				buf.writeShort(l.lx());
				buf.writeShort(l.ly());
				buf.writeShort(l.lz());
				buf.writeFloat(l.slackLen());
				buf.writeBoolean(l.taut());
				buf.writeBoolean(l.reeling());
				buf.writeBoolean(l.hasWrap());
				if (l.hasWrap()) {
					buf.writeFloat(l.wrapX());
					buf.writeFloat(l.wrapY());
					buf.writeFloat(l.wrapZ());
				}
			}
		}

		private static LifelineSyncPayload read(RegistryFriendlyByteBuf buf) {
			long revision = buf.readVarLong();
			net.minecraft.resources.Identifier dimension = buf.readIdentifier();
			int count = buf.readVarInt();
			List<LifelineEntry> list = new ArrayList<>(Math.min(count, 128));
			for (int i = 0; i < count; i++) {
				java.util.UUID uuid = buf.readUUID();
				int pEnt = buf.readVarInt();
				int vEnt = buf.readVarInt();
				long bodyId = buf.readVarLong();
				short lx = buf.readShort();
				short ly = buf.readShort();
				short lz = buf.readShort();
				float slack = buf.readFloat();
				boolean taut = buf.readBoolean();
				boolean reeling = buf.readBoolean();
				boolean hasWrap = buf.readBoolean();
				float wx = 0.0f, wy = 0.0f, wz = 0.0f;
				if (hasWrap) {
					wx = buf.readFloat();
					wy = buf.readFloat();
					wz = buf.readFloat();
				}
				list.add(new LifelineEntry(
					uuid, pEnt, vEnt, bodyId, lx, ly, lz, slack, taut, reeling, hasWrap, wx, wy, wz
				));
			}
			return new LifelineSyncPayload(revision, dimension, list);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record VesselRayPayload(
		int entityId,
		float ox, float oy, float oz,
		float dx, float dy, float dz
	) implements CustomPacketPayload {
		public static final Type<VesselRayPayload> TYPE = new Type<>(McPhyMod.id("vessel_ray"));

		public static final StreamCodec<RegistryFriendlyByteBuf, VesselRayPayload> CODEC =
			StreamCodec.of(VesselRayPayload::write, VesselRayPayload::read);

		private static void write(RegistryFriendlyByteBuf buf, VesselRayPayload p) {
			buf.writeVarInt(p.entityId);
			buf.writeFloat(p.ox);
			buf.writeFloat(p.oy);
			buf.writeFloat(p.oz);
			buf.writeFloat(p.dx);
			buf.writeFloat(p.dy);
			buf.writeFloat(p.dz);
		}

		private static VesselRayPayload read(RegistryFriendlyByteBuf buf) {
			return new VesselRayPayload(
				buf.readVarInt(),
				buf.readFloat(),
				buf.readFloat(),
				buf.readFloat(),
				buf.readFloat(),
				buf.readFloat(),
				buf.readFloat()
			);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record DebrisVoxelInfo(byte dx, byte dy, byte dz, int blockStateId) {
	}

	public record DebrisPoseInfo(
		long debrisId,
		double x,
		double y,
		double z,
		float qx,
		float qy,
		float qz,
		float qw,
		float reintegrateT,
		List<DebrisVoxelInfo> voxels
	) {
	}

	public record DebrisSyncPayload(List<DebrisPoseInfo> debris) implements CustomPacketPayload {
		public static final Type<DebrisSyncPayload> TYPE = new Type<>(McPhyMod.id("debris_sync"));
		public static final StreamCodec<RegistryFriendlyByteBuf, DebrisSyncPayload> CODEC =
			StreamCodec.of(DebrisSyncPayload::write, DebrisSyncPayload::read);

		private static void write(RegistryFriendlyByteBuf buf, DebrisSyncPayload p) {
			buf.writeVarInt(p.debris.size());
			for (DebrisPoseInfo d : p.debris) {
				buf.writeVarLong(d.debrisId);
				buf.writeDouble(d.x);
				buf.writeDouble(d.y);
				buf.writeDouble(d.z);
				buf.writeFloat(d.qx);
				buf.writeFloat(d.qy);
				buf.writeFloat(d.qz);
				buf.writeFloat(d.qw);
				buf.writeFloat(d.reintegrateT);
				buf.writeVarInt(d.voxels.size());
				for (DebrisVoxelInfo v : d.voxels) {
					buf.writeByte(v.dx);
					buf.writeByte(v.dy);
					buf.writeByte(v.dz);
					buf.writeVarInt(v.blockStateId);
				}
			}
		}

		private static DebrisSyncPayload read(RegistryFriendlyByteBuf buf) {
			int count = buf.readVarInt();
			List<DebrisPoseInfo> list = new ArrayList<>(count);
			for (int i = 0; i < count; i++) {
				long id = buf.readVarLong();
				double x = buf.readDouble();
				double y = buf.readDouble();
				double z = buf.readDouble();
				float qx = buf.readFloat();
				float qy = buf.readFloat();
				float qz = buf.readFloat();
				float qw = buf.readFloat();
				float rt = buf.readFloat();
				int vc = buf.readVarInt();
				List<DebrisVoxelInfo> voxels = new ArrayList<>(vc);
				for (int j = 0; j < vc; j++) {
					voxels.add(new DebrisVoxelInfo(buf.readByte(), buf.readByte(), buf.readByte(), buf.readVarInt()));
				}
				list.add(new DebrisPoseInfo(id, x, y, z, qx, qy, qz, qw, rt, voxels));
			}
			return new DebrisSyncPayload(list);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record VesselSignEntry(long posKey, String[] lines) {
	}

	public record VesselSignSyncPayload(int entityId, List<VesselSignEntry> signs) implements CustomPacketPayload {
		public static final Type<VesselSignSyncPayload> TYPE = new Type<>(McPhyMod.id("vessel_sign_sync"));
		public static final StreamCodec<RegistryFriendlyByteBuf, VesselSignSyncPayload> CODEC = StreamCodec.of(
			(buf, p) -> {
				buf.writeVarInt(p.entityId);
				buf.writeVarInt(p.signs.size());
				for (VesselSignEntry s : p.signs) {
					buf.writeLong(s.posKey);
					for (int i = 0; i < 4; i++) {
						buf.writeUtf(s.lines[i] != null ? s.lines[i] : "", 64);
					}
				}
			},
			buf -> {
				int entityId = buf.readVarInt();
				int count = Math.min(buf.readVarInt(), 256);
				List<VesselSignEntry> list = new ArrayList<>(count);
				for (int i = 0; i < count; i++) {
					long key = buf.readLong();
					String[] lines = new String[4];
					for (int l = 0; l < 4; l++) {
						lines[l] = buf.readUtf(64);
					}
					list.add(new VesselSignEntry(key, lines));
				}
				return new VesselSignSyncPayload(entityId, list);
			}
		);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record VesselSignOpenPayload(int entityId, long posKey, String[] lines) implements CustomPacketPayload {
		public static final Type<VesselSignOpenPayload> TYPE = new Type<>(McPhyMod.id("vessel_sign_open"));
		public static final StreamCodec<RegistryFriendlyByteBuf, VesselSignOpenPayload> CODEC = StreamCodec.of(
			(buf, p) -> {
				buf.writeVarInt(p.entityId);
				buf.writeLong(p.posKey);
				for (int i = 0; i < 4; i++) {
					buf.writeUtf(p.lines[i] != null ? p.lines[i] : "", 64);
				}
			},
			buf -> {
				int entityId = buf.readVarInt();
				long posKey = buf.readLong();
				String[] lines = new String[4];
				for (int l = 0; l < 4; l++) {
					lines[l] = buf.readUtf(64);
				}
				return new VesselSignOpenPayload(entityId, posKey, lines);
			}
		);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record VesselSignUpdatePayload(int entityId, long posKey, String[] lines) implements CustomPacketPayload {
		public static final Type<VesselSignUpdatePayload> TYPE = new Type<>(McPhyMod.id("vessel_sign_update"));
		public static final StreamCodec<RegistryFriendlyByteBuf, VesselSignUpdatePayload> CODEC = StreamCodec.of(
			(buf, p) -> {
				buf.writeVarInt(p.entityId);
				buf.writeLong(p.posKey);
				for (int i = 0; i < 4; i++) {
					buf.writeUtf(p.lines[i] != null ? p.lines[i] : "", 64);
				}
			},
			buf -> {
				int entityId = buf.readVarInt();
				long posKey = buf.readLong();
				String[] lines = new String[4];
				for (int l = 0; l < 4; l++) {
					lines[l] = buf.readUtf(64);
				}
				return new VesselSignUpdatePayload(entityId, posKey, lines);
			}
		);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record MapCenterSyncPayload(int mapId, int centerX, int centerZ) implements CustomPacketPayload {
		public static final Type<MapCenterSyncPayload> TYPE = new Type<>(McPhyMod.id("map_center_sync"));

		public static final StreamCodec<RegistryFriendlyByteBuf, MapCenterSyncPayload> CODEC =
			StreamCodec.of(
				(buf, p) -> {
					buf.writeVarInt(p.mapId);
					buf.writeInt(p.centerX);
					buf.writeInt(p.centerZ);
				},
				buf -> new MapCenterSyncPayload(buf.readVarInt(), buf.readInt(), buf.readInt())
			);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public record MapCenterRequestPayload(int mapId) implements CustomPacketPayload {
		public static final Type<MapCenterRequestPayload> TYPE = new Type<>(McPhyMod.id("map_center_req"));

		public static final StreamCodec<RegistryFriendlyByteBuf, MapCenterRequestPayload> CODEC =
			StreamCodec.of(
				(buf, p) -> buf.writeVarInt(p.mapId),
				buf -> new MapCenterRequestPayload(buf.readVarInt())
			);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	public static void initialize() {
		PayloadTypeRegistry.clientboundPlay().register(VesselSyncPayload.TYPE, VesselSyncPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(RegionalWavePayload.TYPE, RegionalWavePayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(WeatherSyncPayload.TYPE, WeatherSyncPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(TetherSyncPayload.TYPE, TetherSyncPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(LifelineSyncPayload.TYPE, LifelineSyncPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(DebrisSyncPayload.TYPE, DebrisSyncPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(VesselSignSyncPayload.TYPE, VesselSignSyncPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(VesselSignOpenPayload.TYPE, VesselSignOpenPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(MapCenterSyncPayload.TYPE, MapCenterSyncPayload.CODEC);
		PayloadTypeRegistry.serverboundPlay().register(VesselControlPayload.TYPE, VesselControlPayload.CODEC);
		PayloadTypeRegistry.serverboundPlay().register(VesselRayPayload.TYPE, VesselRayPayload.CODEC);
		PayloadTypeRegistry.serverboundPlay().register(VesselSignUpdatePayload.TYPE, VesselSignUpdatePayload.CODEC);
		PayloadTypeRegistry.serverboundPlay().register(MapCenterRequestPayload.TYPE, MapCenterRequestPayload.CODEC);

		ServerPlayNetworking.registerGlobalReceiver(MapCenterRequestPayload.TYPE, (payload, context) -> {
			context.server().execute(() -> {
				var mapId = new net.minecraft.world.level.saveddata.maps.MapId(payload.mapId());
				var data = context.player().level().getMapData(mapId);
				if (data == null) {
					for (var lvl : context.server().getAllLevels()) {
						data = lvl.getMapData(mapId);
						if (data != null) {
							break;
						}
					}
				}
				if (data != null) {
					ServerPlayNetworking.send(context.player(), new MapCenterSyncPayload(payload.mapId(), data.centerX, data.centerZ));
				}
			});
		});

		ServerPlayNetworking.registerGlobalReceiver(VesselSignUpdatePayload.TYPE, (payload, context) -> {
			context.server().execute(() -> {
				Entity target = context.player().level().getEntity(payload.entityId());
				if (target instanceof PhysicsVesselEntity vessel) {
					vessel.setSignText(payload.posKey(), payload.lines());
				}
			});
		});

		ServerPlayNetworking.registerGlobalReceiver(VesselRayPayload.TYPE, (payload, context) -> {
			context.server().execute(() -> {
				Entity target = context.player().level().getEntity(payload.entityId());
				if (target instanceof PhysicsVesselEntity vessel) {
					vessel.recordClientRay(context.player().getUUID(), payload.ox(), payload.oy(), payload.oz(), payload.dx(), payload.dy(), payload.dz());
				}
			});
		});

		ServerPlayNetworking.registerGlobalReceiver(VesselControlPayload.TYPE, (payload, context) -> {
			context.server().execute(() -> {
				Entity vehicle = context.player().getVehicle();
				if (vehicle instanceof PhysicsVesselEntity vessel && vessel.getBodyId() == payload.bodyId()) {
					PhysicsWorldManager manager = PhysicsWorldManager.get(context.server());
					if (manager != null) {
						manager.applyControl(payload.bodyId(), payload.throttle(), payload.rudder(), payload.verticalLift());
					}
				}
			});
		});
	}
}
