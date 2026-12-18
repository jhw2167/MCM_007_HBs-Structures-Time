package com.holybuckets.structures.core;

import com.holybuckets.foundation.HBUtil;
import com.holybuckets.foundation.model.ManagedChunk;
import com.holybuckets.foundation.model.ManagedChunkUtility;
import com.holybuckets.structures.LoggerProject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.Clearable;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.ProtoChunkTicks;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Regenerates pristine terrain for a chunk by replaying the worldgen pipeline
 * (BIOMES → NOISE → SURFACE → CARVERS) on a scratch ProtoChunk, then copying
 * the resulting block sections back into the live LevelChunk. Structures and
 * biome features (trees, ores) are intentionally omitted.
 */
public class ChunkRegenerator {

    private static final String CLASS_ID = "012";

    private static final int DECORATION_PADDING_CHUNKS = 3;

    public static boolean resetTerrain(ProtoChunk protoChunk, ServerLevel level, Map<Structure, StructureStart> starts) {
        if (protoChunk == null) return false;

        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();

        applyStarts(protoChunk, starts);
        WorldGenRegion region = new WorldGenRegion(level, List.of(protoChunk), ChunkStatus.NOISE, 0);
        StructureManager structureManager = level.structureManager().forWorldGenRegion(region);

        protoChunk.setStatus(ChunkStatus.STRUCTURE_REFERENCES);

        CompletableFuture<ChunkAccess> biomesFuture = generator.createBiomes(
            level.getServer(), randomState, Blender.empty(), structureManager, protoChunk);
        level.getServer().managedBlock(biomesFuture::isDone);
        biomesFuture.join();
        protoChunk.setStatus(ChunkStatus.BIOMES);

        CompletableFuture<ChunkAccess> noiseFuture = generator.fillFromNoise(
            level.getServer(), Blender.empty(), randomState, structureManager, protoChunk);
        level.getServer().managedBlock(noiseFuture::isDone);
        noiseFuture.join();
        protoChunk.setStatus(ChunkStatus.NOISE);

        generator.buildSurface(region, structureManager, randomState, protoChunk);
        protoChunk.setStatus(ChunkStatus.CARVERS);

        return true;
    }

    private static void applyStarts(ProtoChunk proto, Map<Structure, StructureStart> starts) {
        proto.setAllStarts(starts);
        long self = proto.getPos().toLong();
        starts.keySet().forEach(s -> proto.addReferenceForStructure(s, self));
    }

    public static boolean applyDecorationBatch(ServerLevel level, List<ChunkPos> chunksToDecorate,
                                               Map<Structure, StructureStart> starts) {
        if (chunksToDecorate.isEmpty() || CHUNK_CACHE.isEmpty()) return false;

        ChunkGenerator generator = level.getChunkSource().getGenerator();
        Set<ChunkPos> decorateSet = new HashSet<>(chunksToDecorate);

        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (ChunkPos cp : chunksToDecorate) {
            minX = Math.min(minX, cp.x);
            maxX = Math.max(maxX, cp.x);
            minZ = Math.min(minZ, cp.z);
            maxZ = Math.max(maxZ, cp.z);
        }

        int side = Math.max(maxX - minX, maxZ - minZ) + 1 + 2 * DECORATION_PADDING_CHUNKS;
        if (side % 2 == 0) side++;
        int half = side / 2;
        int centerX = Math.floorDiv(minX + maxX, 2);
        int centerZ = Math.floorDiv(minZ + maxZ, 2);

        List<ChunkAccess> regionChunks = new ArrayList<>(side * side);
        for (int z = centerZ - half; z <= centerZ + half; z++) {
            for (int x = centerX - half; x <= centerX + half; x++) {
                ChunkPos cp = new ChunkPos(x, z);
                ProtoChunk proto = decorateSet.contains(cp) ? CHUNK_CACHE.get(cp) : null;
                regionChunks.add(proto != null ? proto : createPaddingChunk(level, cp));
            }
        }

        WorldGenRegion region = new WorldGenRegion(level, regionChunks, ChunkStatus.FEATURES, half);
        StructureManager structureManager = level.structureManager().forWorldGenRegion(region);

        List<ProtoChunk> decorating = new ArrayList<>(chunksToDecorate.size());
        for (ChunkPos cp : chunksToDecorate) {
            ProtoChunk proto = CHUNK_CACHE.get(cp);
            if (proto == null) continue;
            applyStarts(proto, starts);
            proto.setStatus(ChunkStatus.FEATURES);
            decorating.add(proto);
        }

        for (ProtoChunk proto : decorating) {
            generator.applyBiomeDecoration(region, proto, structureManager);
        }

        return true;
    }

    private static ProtoChunk createPaddingChunk(ServerLevel level, ChunkPos pos) {
        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        LevelChunk live = level.getChunkSource().getChunkNow(pos.x, pos.z);

        ProtoChunk padding;
        if (live == null) {
            padding = new ProtoChunk(pos, UpgradeData.EMPTY, level, biomeRegistry, null);
        } else {
            LevelChunkSection[] source = live.getSections();
            LevelChunkSection[] copy = new LevelChunkSection[source.length];
            for (int i = 0; i < source.length; i++) {
                copy[i] = new LevelChunkSection(source[i].getStates().copy(), source[i].getBiomes());
            }
            padding = new ProtoChunk(pos, UpgradeData.EMPTY, copy, new ProtoChunkTicks<>(), new ProtoChunkTicks<>(),
                level, biomeRegistry, null);
        }

        Heightmap.primeHeightmaps(padding, EnumSet.allOf(Heightmap.Types.class));
        padding.setStatus(ChunkStatus.FEATURES);
        return padding;
    }

    public static boolean regenerateChunk(ProtoChunk chunk, ServerLevel level, ChunkPos pos) {
        ManagedChunkUtility util = ManagedChunkUtility.getInstance(level);
        if (util == null) return false;
        if (!util.isChunkFullyLoaded(pos)) return false;
        return resetTerrain(chunk, level, Collections.emptyMap());
    }

    private static Map<ChunkPos, ProtoChunk> CHUNK_CACHE = new ConcurrentHashMap<>();

    public static ProtoChunk createProtoChunk(Level level, ChunkPos pos) {
        if (CHUNK_CACHE.containsKey(pos)) return CHUNK_CACHE.get(pos);
        try {
            Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
            ProtoChunk pc = new ProtoChunk(pos, UpgradeData.EMPTY, level, biomeRegistry, null);
            CHUNK_CACHE.put(pos, pc);
            return pc;  // <-- return the newly created chunk
        } catch (Exception e) {
            LoggerProject.logError(CLASS_ID + "002", "Failed to create scratch chunk: " + e.getMessage());
            return null;
        }
    }

    public static void clearCache(Set<ChunkPos> toClear) {
        CHUNK_CACHE.keySet().removeAll(toClear);
    }

    public static void copyChunk(ServerLevel level, ChunkPos pos, BoundingBox area,
    List<BlockPos> lootPos, List<BlockPos> liquidPos) {
        ProtoChunk proto = CHUNK_CACHE.get(pos);
        if (proto == null) return;

        LevelChunk live = level.getChunk(pos.x, pos.z);
        removeNonLivingEntities(level, area);
        copySections(proto, live, area, liquidPos);
        live.setUnsaved(true);
        notifyClients(level, live, area);

        //save all the lootable entities for players to loot
        lootPos.addAll(proto.getBlockEntitiesPos().stream()
            .filter(area::isInside)
            .collect(Collectors.toList()));
    }


    /**
     * Discards every non-living entity inside the area about to be overwritten.
     * Item frames, paintings, armor stands and minecarts break when the blocks they
     * are attached to are replaced underneath them. Living entities are left alone,
     * they are handled by the stage's removeEntitiesAfterStage toggle.
     */
    private static void removeNonLivingEntities(ServerLevel level, BoundingBox area) {
        if (level == null || area == null || level.isClientSide()) return;

        List<Entity> doomed = level.getEntitiesOfClass(Entity.class, AABB.of(area),
            e -> !(e instanceof LivingEntity));
        if (doomed.isEmpty()) return;

        for (Entity e : doomed) e.discard();
        LoggerProject.logDebug(CLASS_ID + "030", "Discarded " + doomed.size()
            + " non-living entities before overwriting " + area);
    }

    // Copies block state data from the scratch ProtoChunk into the live LevelChunk, bounded by region.
    private static void copySections(ProtoChunk source, LevelChunk target, BoundingBox region, List<BlockPos> liquidPos) {
        int minSection = target.getMinSection();
        int maxSection = target.getMaxSection();
        Level level = target.getLevel();
        Set<BlockPos> deferred = new HashSet<>();

        for (int sectionY = minSection; sectionY < maxSection; sectionY++) {
            int blockMinY = SectionPos.sectionToBlockCoord(sectionY);
            int blockMaxY = blockMinY + 15;

            if (blockMaxY < region.minY() || blockMinY > region.maxY()) continue;

            int index = target.getSectionIndexFromSectionY(sectionY);
            LevelChunkSection sourceSection = source.getSection(index);
            LevelChunkSection targetSection = target.getSection(index);

            if (sourceSection.hasOnlyAir() && targetSection.hasOnlyAir()) continue;
            copyBlockStates(sourceSection, targetSection, target.getPos(), sectionY, region, target.getLevel(), deferred);

            // Mark affected sections dirty in the light engine so it recomputes
            SectionPos sectionPos = SectionPos.of(target.getPos(), sectionY);
            level.getLightEngine().updateSectionStatus(sectionPos, false);

        }

        //get all block entities in protochunk and copy them to the live chunk
        for (BlockPos bePos : source.getBlockEntitiesPos()) {
            if (!region.isInside(bePos)) continue;
            if (deferred.contains(bePos)) continue;
            BlockEntity protoBe = source.getBlockEntity(bePos);
            if (protoBe == null) continue;
            level.setBlockEntity(protoBe);
        }


        // Also flag sky + block light as needing a full re-check for this chunk
        level.getChunkSource().getLightEngine().propagateLightSources(target.getPos());
        liquidPos.addAll(deferred);
    }

    // Per-block copy within a section, respecting the bounding box.
    private static void copyBlockStates(LevelChunkSection source, LevelChunkSection target,
                                        ChunkPos chunkPos, int sectionY, BoundingBox region,
                                        Level realWorld, Set<BlockPos> deferred) {
        int baseX = chunkPos.getMinBlockX();
        int baseY = SectionPos.sectionToBlockCoord(sectionY);
        int baseZ = chunkPos.getMinBlockZ();

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int worldX = baseX + x;
                    int worldY = baseY + y;
                    int worldZ = baseZ + z;

                    if(!region.isInside(worldX, worldY, worldZ)) continue;
                    BlockState state = source.getBlockState(x, y, z);
                    if(state.equals(target.getBlockState(x, y, z))) continue;

                    BlockPos bp = new BlockPos(worldX, worldY, worldZ);
                    if(!state.getFluidState().isEmpty()) {
                        deferred.add(bp);
                        continue;
                    }
                    if( realWorld.getBlockEntity(bp) != null ) {
                       realWorld.removeBlockEntity(bp);
                    }

                    realWorld.setBlock(bp, state, Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_CLIENTS);
                    //target.setBlockState(x, y, z, state);
                }
            }
        }
    }

    /**
     * Copies chest loot for structures for any block entity in the passed position.
     * Attempts to copy using NBT save and load
     * @param level
     * @param pos
     */
    public static void copyLoot(ServerLevel level, BlockPos pos) {
        ProtoChunk proto = CHUNK_CACHE.get(new ChunkPos(pos));
        if (proto == null) return;
        BlockEntity oldBe = proto.getBlockEntity(pos);
        BlockEntity newBe = level.getBlockEntity(pos);
        if (oldBe == null || newBe==null) return;
        CompoundTag itemData = oldBe.saveWithFullMetadata();
        newBe.load(itemData);
    }

    public static void copyLiquid(ServerLevel level, BlockPos pos) {
        ProtoChunk proto = CHUNK_CACHE.get(new ChunkPos(pos));
        if (proto == null) return;
        BlockState state = proto.getBlockState(pos);
        if (state.getFluidState().isEmpty()) return;

        if (level.getBlockEntity(pos) != null) level.removeBlockEntity(pos);
        level.setBlock(pos, state, Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_CLIENTS);

        BlockEntity protoBe = proto.getBlockEntity(pos);
        if (protoBe != null) level.setBlockEntity(protoBe);
    }

    /**
     * Copy Mobs - copy the entities and all their properties from the protochunk to the live chunk.
     * @param level
     * @param chunk
     * @param region
     */


    private static void notifyClients(ServerLevel level, LevelChunk chunk, BoundingBox region) {
        level.getChunkSource().getLightEngine().propagateLightSources(chunk.getPos());

        ClientboundForgetLevelChunkPacket forget =
            new ClientboundForgetLevelChunkPacket(chunk.getPos().x, chunk.getPos().z);

        HBUtil.PlayerUtil.getAllPlayers().forEach(player -> {
            player.connection.send(forget);
            player.connection.send(new ClientboundLevelChunkWithLightPacket(
                chunk, level.getLightEngine(), null, null
            ));
        });
    }


}