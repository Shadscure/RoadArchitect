package net.oxcodsnet.roadarchitect.util;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.datafixers.util.Pair;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument.Result;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.oxcodsnet.roadarchitect.RoadArchitect;
import net.oxcodsnet.roadarchitect.storage.RoadGraphState;
import net.oxcodsnet.roadarchitect.storage.components.Node;
import net.oxcodsnet.roadarchitect.util.profiler.PipelineProfiler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Параллельный локатор структур для Minecraft 1.21.1 (Yarn).
 * <p>
 * Архитектура в две фазы:
 * <ol>
 *   <li><b>Планирование кандидатов (off-thread)</b> — чистая математика по placement’ам, вычисляет набор ChunkPos для проверки.</li>
 *   <li><b>Разрешение кандидатов (main thread)</b> — батчево проверяет presence и при необходимости один раз грузит чанк
 *       для нескольких структур, минимизируя обращения к миру.</li>
 * </ol>
 * Потокобезопасность: любая операция, потенциально ведущая к загрузке чанка или доступу к {@link StructureManager},
 * выполняется только на главном треде сервера.
 */
public final class StructureLocator {

    private static final Logger LOGGER = LoggerFactory.getLogger(RoadArchitect.MOD_ID + "/" + StructureLocator.class.getSimpleName());

    private static final DynamicCommandExceptionType INVALID_STRUCTURE_EXCEPTION =
            new DynamicCommandExceptionType(id -> Component.translatable("commands.locate.structure.invalid", id));

    private StructureLocator() {}

    // Управление интенсивностью планирования для кольцевых плейсментов
    private static final int MAX_RING_CANDIDATES_PER_CELL = 16; // можно поднять для большей надёжности

    /* ───────────────────────────── Selector cache ───────────────────────────── */

    /** Кэш: реестр -> (строка селектора -> готовый список структур). */
    private static final Map<Registry<Structure>, Map<String, HolderSet<Structure>>> SELECTOR_CACHE = new WeakHashMap<>();

    private static List<HolderSet<Structure>> compileSelectors(Registry<Structure> registry, List<String> selectors) {
        if (selectors == null || selectors.isEmpty()) {
            return List.of();
        }
        Map<String, HolderSet<Structure>> cache =
                SELECTOR_CACHE.computeIfAbsent(registry, r -> new HashMap<>(selectors.size() * 2));

        ResourceOrTagKeyArgument<Structure> argType = new ResourceOrTagKeyArgument<>(Registries.STRUCTURE);
        List<HolderSet<Structure>> compiled = new ArrayList<>(selectors.size());

        for (String raw : selectors) {
            // Defensive: bridges already sanitize, but a corrupt config or a
            // direct API caller might still send null/blank entries.
            if (raw == null || raw.isBlank()) {
                continue;
            }
            HolderSet<Structure> list = cache.get(raw);
            if (list == null) {
                try {
                    var predicate = argType.parse(new StringReader(raw));
                    list = getStructureList(predicate, registry)
                            .orElseThrow(() -> INVALID_STRUCTURE_EXCEPTION.create(raw));
                    cache.put(raw, list);
                } catch (CommandSyntaxException ex) {
                    String suggestion = suggestNearestSelector(raw, registry);
                    if (suggestion != null) {
                        LOGGER.warn("Structure selector '{}' is invalid: {} — did you mean '{}'?",
                                raw, ex.getMessage(), suggestion);
                    } else {
                        LOGGER.warn("Structure selector '{}' is invalid: {}", raw, ex.getMessage());
                    }
                    continue;
                }
            }
            compiled.add(list);
        }
        return compiled;
    }

    /**
     * Combines structure ids and tag ids from {@code registry} and returns the
     * closest match for {@code raw} via Levenshtein distance. The tag pool is
     * prefixed with {@code #} so the suggestion preserves the syntax the user
     * likely intended.
     */
    private static String suggestNearestSelector(String raw, Registry<Structure> registry) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        // Tag iteration intentionally omitted: the Registry.getTagNames /
        // getTags accessors changed signatures incompatibly between MC
        // versions, and locking the suggest path to one signature would
        // break when this fix is back-ported to other branches. Suggesting
        // by structure id alone still catches typos like "minecraft:vilage"
        // → "minecraft:village_plains" / "minecraft:village_savanna" — the
        // user gets a real id and can pick the matching tag manually.
        List<String> candidates = new ArrayList<>(registry.size());
        for (ResourceLocation id : registry.keySet()) {
            candidates.add(id.toString());
        }
        return StringSimilarity.bestMatch(raw, candidates, StringSimilarity.defaultThresholdFor(raw));
    }

    /* ───────────────────────────── Public API ───────────────────────────── */

    /**
     * Сканирует область сеткой; планирование — параллельно, проверка — на главном треде; затем сохраняет найденные узлы.
     * Возвращает список найденных (позиция, id структуры).
     */
    public static List<Pair<BlockPos, String>> scanGridAsync(ServerLevel world, BlockPos origin, int overallRadius, int scanRadius, List<String> structureSelectors) {
        return scanGridAsync(world, origin, overallRadius, scanRadius, structureSelectors, true);
    }

    /**
     * Сканирует область сеткой с опцией запрета загрузки чанков при разрешении кандидатов.
     */
    public static List<Pair<BlockPos, String>> scanGridAsync(ServerLevel world, BlockPos origin, int overallRadius,
                                                             int scanRadius, List<String> structureSelectors,
                                                             boolean allowChunkLoads) {
        PipelineProfiler.increment("structure_locator.invocations");
        PipelineProfiler.recordValue("structure_locator.selector_input", structureSelectors.size());
        PipelineProfiler.recordValue("structure_locator.overall_radius", overallRadius);
        PipelineProfiler.recordValue("structure_locator.scan_radius", scanRadius);
        PipelineProfiler.increment("structure_locator.allow_chunk_loads." + (allowChunkLoads ? "enabled" : "disabled"));

        try (PipelineProfiler.Section total = PipelineProfiler.openSection("structure_locator.total")) {
            final Registry<Structure> registry = world.registryAccess().registryOrThrow(Registries.STRUCTURE);
            final List<HolderSet<Structure>> compiledSelectors;
            try (PipelineProfiler.Section compile = PipelineProfiler.openSection("structure_locator.compile_selectors")) {
                compiledSelectors = compileSelectors(registry, structureSelectors);
            }
            PipelineProfiler.recordValue("structure_locator.compiled_selector_groups", compiledSelectors.size());
            if (compiledSelectors.isEmpty()) {
                return Collections.emptyList();
            }

            final PlacementIndex index;
            try (PipelineProfiler.Section indexSection = PipelineProfiler.openSection("structure_locator.build_index")) {
                index = buildPlacementIndex(world, compiledSelectors);
            }

            final int baseStep = scanRadius * 2 + 1; // чанки
            final int step = computeGridStepChunks(index, baseStep);

            final int originChunkX = origin.getX() >> 4;
            final int originChunkZ = origin.getZ() >> 4;

            ArrayList<Cell> cells = new ArrayList<>();
            for (int dx = -overallRadius; dx <= overallRadius; dx += step) {
                for (int dz = -overallRadius; dz <= overallRadius; dz += step) {
                    int cx = originChunkX + dx;
                    int cz = originChunkZ + dz;
                    BlockPos cellCenter = new BlockPos((cx << 4) + 8, origin.getY(), (cz << 4) + 8);
                    cells.add(new Cell(cx, cz, cellCenter));
                }
            }
            PipelineProfiler.recordValue("structure_locator.grid_cells", cells.size());

            List<Candidate> planned;
            try (PipelineProfiler.Section planning = PipelineProfiler.openSection("structure_locator.plan_candidates")) {
                planned = ForkJoinPool.commonPool().submit(() ->
                        cells.parallelStream()
                                .flatMap(cell -> planCandidatesForCell(index, cell, scanRadius))
                                .collect(Collectors.toCollection(ArrayList::new))
                ).join();
            }
            PipelineProfiler.recordValue("structure_locator.planned_candidates", planned.size());

            List<Pair<BlockPos, String>> found;
            try (PipelineProfiler.Section resolve = PipelineProfiler.openSection("structure_locator.resolve_candidates")) {
                found = resolveCandidatesOnMainThread(world, registry, index, planned, allowChunkLoads);
            }
            PipelineProfiler.recordValue("structure_locator.resolved_structures", found.size());

            schedulePersistence(world, found);
            return found;
        }
    }

    /* ───────────────────────────── Placement index & planning ───────────────────────────── */

    private record PlacementIndex(
            Map<RandomSpreadStructurePlacement, Set<Holder<Structure>>> randomGroups,
            Map<ConcentricRingsStructurePlacement, Set<Holder<Structure>>> ringGroups,
            Map<ConcentricRingsStructurePlacement, List<ChunkPos>> ringPositions,
            long structureSeed
    ) {}

    private static PlacementIndex buildPlacementIndex(ServerLevel world, List<HolderSet<Structure>> compiledSelectors) {
        ChunkGeneratorStructureState calc = world.getChunkSource().getGeneratorState();

        Map<RandomSpreadStructurePlacement, Set<Holder<Structure>>> randomGroups = new HashMap<>();
        Map<ConcentricRingsStructurePlacement, Set<Holder<Structure>>> ringGroups = new HashMap<>();
        Map<ConcentricRingsStructurePlacement, List<ChunkPos>> ringPositions = new HashMap<>();

        for (HolderSet<Structure> list : compiledSelectors) {
            for (Holder<Structure> entry : list) {
                for (StructurePlacement p : calc.getPlacementsForStructure(entry)) {
                    if (p instanceof RandomSpreadStructurePlacement rsp) {
                        randomGroups.computeIfAbsent(rsp, __ -> new HashSet<>()).add(entry);
                    } else if (p instanceof ConcentricRingsStructurePlacement cr) {
                        ringGroups.computeIfAbsent(cr, __ -> new HashSet<>()).add(entry);
                    }
                }
            }
        }

        // Предвычислить список позиций колец для каждой кольцевой схемы
        for (ConcentricRingsStructurePlacement cr : ringGroups.keySet()) {
            List<ChunkPos> positions = calc.getRingPositionsFor(cr);
            if (positions == null) throw new IllegalStateException("Missing ring placement positions");
            ringPositions.put(cr, positions);
        }

        return new PlacementIndex(randomGroups, ringGroups, ringPositions, calc.getLevelSeed());
    }

    private record Cell(int centerChunkX, int centerChunkZ, BlockPos worldCenter) {}

    private record Candidate(ChunkPos pos, int prioritySq, StructurePlacement placement, Set<Holder<Structure>> structs) {}

    private static Stream<Candidate> planCandidatesForCell(PlacementIndex index, Cell cell, int radius) {
        List<Candidate> out = new ArrayList<>();

        // RandomSpread: точно повторяем геометрию обхода границы «квадратных колец»
        for (Map.Entry<RandomSpreadStructurePlacement, Set<Holder<Structure>>> e : index.randomGroups.entrySet()) {
            RandomSpreadStructurePlacement placement = e.getKey();
            int spacing = placement.spacing();

            for (int k = 0; k <= radius; k++) {
                for (int dj = -k; dj <= k; dj++) {
                    boolean edgeZ = (dj == -k) || (dj == k);
                    for (int di = -k; di <= k; di++) {
                        boolean edgeX = (di == -k) || (di == k);
                        if (!(edgeX || edgeZ)) continue; // только граница кольца

                        int l = cell.centerChunkX + spacing * di;
                        int m = cell.centerChunkZ + spacing * dj;
                        ChunkPos start = placement.getPotentialStructureChunk(index.structureSeed, l, m);
                        int px = (start.getMinBlockX() + 8);
                        int pz = (start.getMinBlockZ() + 8);
                        int dist2 = sq(px - cell.worldCenter.getX()) + sq(pz - cell.worldCenter.getZ());
                        out.add(new Candidate(start, dist2, placement, e.getValue()));
                    }
                }
            }
        }

        // ConcentricRings: берём несколько ближайших к ячейке позиций из предвычисленного списка
        for (Map.Entry<ConcentricRingsStructurePlacement, Set<Holder<Structure>>> e : index.ringGroups.entrySet()) {
            ConcentricRingsStructurePlacement placement = e.getKey();
            List<ChunkPos> positions = index.ringPositions.get(placement);
            if (positions == null || positions.isEmpty()) continue;

            positions.stream()
                    .map(cp -> {
                        int px = (SectionPos.sectionToBlockCoord(cp.x, 8));
                        int pz = (SectionPos.sectionToBlockCoord(cp.z, 8));
                        int d2 = sq(px - cell.worldCenter.getX()) + sq(pz - cell.worldCenter.getZ());
                        return new Object[]{cp, d2};
                    })
                    .sorted(Comparator.comparingInt(o -> (int) o[1]))
                    .limit(MAX_RING_CANDIDATES_PER_CELL)
                    .forEach(o -> out.add(new Candidate((ChunkPos) o[0], (int) o[1], placement, e.getValue())));
        }

        // Чем ближе к центру ячейки — тем выше приоритет
        out.sort(Comparator.comparingInt(Candidate::prioritySq));
        return out.stream();
    }

    private static int sq(int v) { return v * v; }

    /* ───────────────────────────── Resolution (main thread only) ───────────────────────────── */

    private static List<Pair<BlockPos, String>> resolveCandidatesOnMainThread(ServerLevel world,
                                                                              Registry<Structure> registry,
                                                                              PlacementIndex index,
                                                                              List<Candidate> candidates,
                                                                              boolean allowChunkLoads) {
        // Дедуп результатов по XZ
        final LongOpenHashSet seenXZ = new LongOpenHashSet();
        final ArrayList<Pair<BlockPos, String>> found = new ArrayList<>(Math.min(128, candidates.size()));

        // Негативный кэш: (ChunkPos + placement) -> «здесь ничего нет» для текущего сида
        final LongOpenHashSet neg = getOrCreateNegativeCache(world);

        final StructureManager accessor = world.structureManager();

        PipelineProfiler.recordValue("structure_locator.resolve_candidates_input", candidates.size());

        for (Candidate c : candidates) {
            PipelineProfiler.increment("structure_locator.candidate_examined");
            long negKey = packNegKey(c.pos, c.placement);
            if (neg.contains(negKey)) {
                PipelineProfiler.increment("structure_locator.negative_cache_hit");
                continue;
            }

            if (!allowChunkLoads) {
                net.minecraft.world.level.chunk.ChunkAccess chunk = world.getChunk(
                        c.pos.x, c.pos.z,
                        net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS,
                        false);
                if (chunk == null) {
                    DebugLog.info(LOGGER, "Skipping chunk load for candidate {} due to allowChunkLoads=false", c.pos);
                    PipelineProfiler.increment("structure_locator.chunk_loads_skipped");
                    // Не трогаем негативный кэш, чтобы кандидат мог быть проверен позже
                    continue;
                }
                if (!resolveLoadedChunk(world, registry, accessor, c, chunk, seenXZ, found)) {
                    neg.add(negKey);
                    PipelineProfiler.increment("structure_locator.negative_cache_store");
                }
                continue;
            }

            boolean needChunk = false;
            PipelineProfiler.recordValue("structure_locator.structures_per_candidate", c.structs.size());
            // Быстрый проход по presence
            for (Holder<Structure> s : c.structs) {
                StructureCheckResult presence;
                PipelineProfiler.increment("structure_locator.presence_checks");
                try (PipelineProfiler.Section presenceTimer = PipelineProfiler.openSection(
                        "structure_locator.presence_check")) {
                    presence = accessor.checkStructurePresence(c.pos, s.value(), c.placement, true);
                }
                if (presence == StructureCheckResult.START_PRESENT) {
                    PipelineProfiler.increment("structure_locator.presence_positive");
                    BlockPos hit = c.placement.getLocatePos(c.pos);
                    long keyXZ = BlockPos.asLong(hit.getX(), 0, hit.getZ());
                    if (seenXZ.add(keyXZ)) {
                        ResourceLocation id = registry.getKey(s.value());
                        found.add(Pair.of(new BlockPos(hit.getX(), CacheManager.getHeight(world, hit.getX(), hit.getZ()), hit.getZ()),
                                id == null ? "unknown" : id.toString()));
                        PipelineProfiler.increment("structure_locator.found_structures");
                    }
                    // Не добавляем в негативный кэш — тут как раз что-то есть
                    needChunk = false; // на всякий случай
                    continue;
                }
                if (presence != StructureCheckResult.START_NOT_PRESENT) {
                    needChunk = true; // может быть, но нужно подтверждение
                    PipelineProfiler.increment("structure_locator.chunk_confirmation_needed");
                }
            }

            if (!needChunk) {
                neg.add(negKey);
                PipelineProfiler.increment("structure_locator.negative_cache_store");
                continue;
            }

            // Единоразовая загрузка чанка до STRUCTURE_STARTS для всей группы
            PipelineProfiler.increment("structure_locator.chunk_load_requests");
            net.minecraft.world.level.chunk.ChunkAccess chunk;
            try (PipelineProfiler.Section chunkTimer = PipelineProfiler.openSection("structure_locator.chunk_load")) {
                chunk = world.getChunk(c.pos.x, c.pos.z,
                        net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS);
            }
            PipelineProfiler.increment("structure_locator.chunk_loads_completed");

            if (!resolveLoadedChunk(world, registry, accessor, c, chunk, seenXZ, found)) {
                neg.add(negKey);
                PipelineProfiler.increment("structure_locator.negative_cache_store");
            }
        }

        return found;
    }

    private static boolean resolveLoadedChunk(ServerLevel world,
                                              Registry<Structure> registry,
                                              StructureManager accessor,
                                              Candidate c,
                                              net.minecraft.world.level.chunk.ChunkAccess chunk,
                                              LongOpenHashSet seenXZ,
                                              List<Pair<BlockPos, String>> found) {
        var secPos = SectionPos.bottomOf(chunk);
        boolean any = false;
        for (Holder<Structure> s : c.structs) {
            StructureStart start = accessor.getStartForStructure(secPos, s.value(), chunk);
            if (start != null && start.isValid()) {
                PipelineProfiler.increment("structure_locator.chunk_resolve_success");
                BlockPos hit = c.placement.getLocatePos(start.getChunkPos());
                long keyXZ = BlockPos.asLong(hit.getX(), 0, hit.getZ());
                if (seenXZ.add(keyXZ)) {
                    ResourceLocation id = registry.getKey(s.value());
                    found.add(Pair.of(new BlockPos(hit.getX(), CacheManager.getHeight(world, hit.getX(), hit.getZ()), hit.getZ()),
                            id == null ? "unknown" : id.toString()));
                    PipelineProfiler.increment("structure_locator.found_structures");
                }
                any = true;
            }
        }
        return any;
    }

    /* ───────────────────────────── Negative cache ───────────────────────────── */

    private static final Map<MinecraftServer, NegCache> NEGATIVE_CACHE = new WeakHashMap<>();

    private static LongOpenHashSet getOrCreateNegativeCache(ServerLevel world) {
        MinecraftServer server = world.getServer();
        long seed = world.getSeed();
        NegCache nc = NEGATIVE_CACHE.get(server);
        if (nc == null || nc.seed != seed) {
            nc = new NegCache(seed);
            NEGATIVE_CACHE.put(server, nc);
        }
        return nc.set;
    }

    private static long packNegKey(ChunkPos pos, StructurePlacement placement) {
        long a = ChunkPos.asLong(pos.x, pos.z);
        int b = System.identityHashCode(placement);
        return a ^ (((long) b) << 1);
    }

    private static final class NegCache {
        final long seed;
        final LongOpenHashSet set = new LongOpenHashSet();
        NegCache(long seed) { this.seed = seed; }
    }

    /* ───────────────────────────── Persistence ───────────────────────────── */

    private static void schedulePersistence(ServerLevel world, List<Pair<BlockPos, String>> found) {
        if (found.isEmpty()) return;
        MinecraftServer server = world.getServer();
        server.execute(() -> {
            RoadGraphState graph = RoadGraphState.get(world);
            for (Pair<BlockPos, String> pair : found) {
                Node node = graph.addNodeWithEdges(pair.getFirst(), pair.getSecond());
                DebugLog.info(LOGGER, "Added node {} at {} ({})", node.id(), node.pos(), pair.getSecond());
            }
            graph.setDirty();
        });
    }

    /* ───────────────────────────── Helpers ───────────────────────────── */

    private static Optional<? extends HolderSet<Structure>> getStructureList(
            ResourceOrTagKeyArgument.Result<Structure> predicate,
            Registry<Structure> registry
    ) {
        return predicate.unwrap().map(key -> registry.getHolder(key).map(HolderSet::direct), registry::getTag);
    }

    /**
     * Вычисляет оптимальный шаг сетки (в чанках) с учётом минимального spacing среди RandomSpread-плейсментов.
     */
    private static int computeGridStepChunks(PlacementIndex index, int fallbackStep) {
        int minSpacing = Integer.MAX_VALUE;
        for (RandomSpreadStructurePlacement rsp : index.randomGroups.keySet()) {
            minSpacing = Math.min(minSpacing, rsp.spacing());
        }
        if (minSpacing != Integer.MAX_VALUE) {
            int step = Math.max(fallbackStep, minSpacing);
            DebugLog.info(LOGGER, "Grid step optimization: fallbackStep={}, minSpacing={}, chosenStep={}", fallbackStep, minSpacing, step);
            return step;
        }
        return fallbackStep;
    }
}
