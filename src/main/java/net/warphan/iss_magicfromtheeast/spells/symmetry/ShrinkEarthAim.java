package net.warphan.iss_magicfromtheeast.spells.symmetry;

import com.mojang.logging.LogUtils;
import io.redspace.ironsspellbooks.api.magic.MagicData;
import io.redspace.ironsspellbooks.api.util.Utils;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.network.ShrinkEarthPackets;
import net.warphan.iss_magicfromtheeast.registries.MFTESpellRegistries;

import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Server side of aiming Shrink the Earth. While the caster holds the cast, the crosshair's target is resolved, the
 * chunks around it are loaded in the background, and the safe landing is found; the caster's client draws the view in
 * as far as this readiness allows. Only the server thread touches a session.
 */
public class ShrinkEarthAim {
    public enum State { NONE, RESOLVING, LOADING, READY, FAILED }

    /**
     * Why an aim ended without a step when its window ran out, and the hint the caster gets for it.
     */
    public enum GiveUp {
        NOT_TAKEN("the landing was ready but no step was taken", null),
        NO_GROUND("no ground along the sight", "ui.iss_magicfromtheeast.shrink_earth_no_ground"),
        NO_SAFE_GROUND("no safe ground at the target", "ui.iss_magicfromtheeast.shrink_earth_no_landing"),
        STILL_SEARCHING("the far sight was still sampling", "ui.iss_magicfromtheeast.shrink_earth_no_ground"),
        STILL_LOADING("the chunks around the target were still loading", "ui.iss_magicfromtheeast.shrink_earth_still_loading");

        private final String reason;
        @Nullable
        private final String hint;

        GiveUp(String reason, @Nullable String hint) {
            this.reason = reason;
            this.hint = hint;
        }

        public String reason() {
            return reason;
        }

        @Nullable
        public String hint() {
            return hint;
        }
    }

    public static GiveUp giveUp(State state, boolean resolving) {
        return switch (state) {
            case READY -> GiveUp.NOT_TAKEN;
            case FAILED -> GiveUp.NO_SAFE_GROUND;
            case LOADING -> GiveUp.STILL_LOADING;
            case RESOLVING -> GiveUp.STILL_SEARCHING;
            case NONE -> resolving ? GiveUp.STILL_SEARCHING : GiveUp.NO_GROUND;
        };
    }

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final java.lang.management.ThreadMXBean CPU = java.lang.management.ManagementFactory.getThreadMXBean();

    private static final TicketType<ChunkPos> TICKET = TicketType.create(ISS_MagicFromTheEast.MOD_ID + ":shrink_earth", Comparator.comparingLong(ChunkPos::toLong), 200);
    private static final ExecutorService RESOLVER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "MFTE Shrink the Earth sight");
        thread.setDaemon(true);
        return thread;
    });
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();
    private static final double RETARGET_DEGREES = 0.1;
    private static final double STEP_DIRECTION_DEGREES = 1.5;
    private static final int STABLE_TICKS_BEFORE_LOADING = 4;
    private static final int LOAD_TIMEOUT_TICKS = 300;
    // Heavily modded generators can wait seconds for their own workers, so the far sight runs in slices: a slice that
    // runs out is continued while the caster keeps aiming, and the heights found so far are cached.
    private static final long FAR_SIGHT_BUDGET_NANOS = 4_000_000_000L;
    // A running far sight is abandoned once the crosshair has moved this far from the line it is marching.
    private static final double ABANDON_DEGREES = 2;
    private static final int HEIGHT_CACHE_LIMIT = 200_000;
    // Generator heights never change for a level, so they are kept across aims: a second look at the same range is quick.
    private static final Map<ChunkGenerator, Map<Long, Integer>> GENERATOR_HEIGHTS = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    public static final class Session {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final int spellLevel;
        private final double baseRange;
        private Vec3 dir;
        private Vec3 resolvedDir;
        private boolean resolving;
        @Nullable
        private Vec3 farDir;
        // Read by the sight thread, so it can stop marching a line the crosshair has left.
        private volatile int farGeneration;
        private boolean reported;
        private final long startedNanos = System.nanoTime();
        private int farSamples;
        private boolean noGroundLogged;
        private boolean failLogged;
        private boolean dirty;
        private int stableTicks;
        private State state = State.RESOLVING;
        @Nullable
        private Vec3 aim;
        private boolean far;
        @Nullable
        private ChunkPos ticket;
        private int loadingTicks;
        @Nullable
        private Vec3 landing;
        private float readiness;
        private boolean stepping;
        private double stepDistance;
        private int sentHash;
        private int ticksSinceSend;

        private Session(ServerPlayer player, int spellLevel, double baseRange) {
            this.player = player;
            this.level = player.serverLevel();
            this.spellLevel = spellLevel;
            this.baseRange = baseRange;
            this.dir = player.getLookAngle();
        }

        public boolean isStepping() {
            return stepping;
        }

        @Nullable
        public Vec3 landing() {
            return landing;
        }

        public double distance() {
            // Once the step is taken the caster stands on the landing, so its cooldown must use the distance from before.
            if (stepping) {
                return stepDistance;
            }
            return landing == null ? 0 : player.position().distanceTo(landing);
        }

        public int manaCost() {
            return spell().stepCost(spellLevel, distance(), baseRange);
        }

        public float cooldownFactor() {
            return ShrinkEarthTravel.cooldownFactor(distance(), baseRange);
        }
    }

    @Nullable
    public static Session get(ServerPlayer player) {
        return SESSIONS.get(player.getUUID());
    }

    public static void start(ServerPlayer player, int spellLevel, double baseRange) {
        end(player);
        Session session = new Session(player, spellLevel, baseRange);
        SESSIONS.put(player.getUUID(), session);
        resolve(session);
        send(session, true);
    }

    public static void end(ServerPlayer player) {
        Session session = SESSIONS.remove(player.getUUID());
        if (session != null) {
            // Stops a far sight still marching for this aim at its next sample.
            session.farGeneration++;
            releaseTicket(session);
        }
    }

    public static void onAim(ServerPlayer player, Vec3 dir) {
        Session session = get(player);
        if (session == null || !isValidDirection(dir)) {
            return;
        }
        Vec3 unit = dir.normalize();
        if (angleDegrees(unit, session.dir) > RETARGET_DEGREES) {
            session.dir = unit;
            session.stableTicks = 0;
            if (session.resolving && session.farDir != null && angleDegrees(unit, session.farDir) > ABANDON_DEGREES) {
                session.farGeneration++;
            }
            resolve(session);
        }
    }

    public static void onCancel(ServerPlayer player) {
        Session session = get(player);
        if (session != null && MagicData.getPlayerMagicData(player).isCasting()) {
            LOGGER.debug("Shrink the Earth: {} let go after {} ms ({})", player.getScoreboardName(), elapsedMillis(session), session.state);
            // Releasing the cast key is a cancel: no mana and no cooldown, as for any cancelled long cast.
            Utils.serverSideCancelCast(player, false);
        }
        end(player);
    }

    /**
     * The aim window ran out without a step: say why in the log and to the caster, then cancel without mana or cooldown.
     */
    public static void lapse(ServerPlayer player) {
        Session session = get(player);
        if (session != null && !session.stepping) {
            GiveUp giveUp = giveUp(session.state, session.resolving);
            LOGGER.info("Shrink the Earth: {} gave up after {} ms: {} ({} far samples)", player.getScoreboardName(), elapsedMillis(session),
                    giveUp.reason(), session.farSamples);
            if (giveUp.hint() != null) {
                player.displayClientMessage(Component.translatable(giveUp.hint()).withStyle(ChatFormatting.GOLD), true);
            }
        }
        if (MagicData.getPlayerMagicData(player).isCasting()) {
            Utils.serverSideCancelCast(player, false);
        }
        end(player);
    }

    private static long elapsedMillis(Session session) {
        return (System.nanoTime() - session.startedNanos) / 1_000_000L;
    }

    /**
     * The client asks to take the step. It happens only when the landing is ready, affordable and still the one the
     * crosshair points at; the spell then completes through Iron's normal cast path.
     */
    public static void onStep(ServerPlayer player, Vec3 dir) {
        Session session = get(player);
        if (session == null || session.state != State.READY || session.landing == null || !isValidDirection(dir)) {
            LOGGER.debug("Shrink the Earth: step refused for {}, state {}", player.getScoreboardName(), session == null ? "no session" : session.state);
            return;
        }
        if (session.resolvedDir == null || angleDegrees(dir.normalize(), session.resolvedDir) > STEP_DIRECTION_DEGREES) {
            LOGGER.debug("Shrink the Earth: step refused for {}, the crosshair moved off the landing", player.getScoreboardName());
            return;
        }
        MagicData magicData = MagicData.getPlayerMagicData(player);
        ShrinkEarthSpell spell = spell();
        if (!magicData.isCasting() || !spell.getSpellId().equals(magicData.getCastingSpellId())) {
            return;
        }
        int spellLevel = magicData.getCastingSpellLevel();
        int cost = session.manaCost();
        // Checked and charged through Iron's own cast check and cast path with the same number, so a host that moves the
        // mana to a shared pool decides both.
        if (!spell.canPay(spellLevel, cost, player, magicData)) {
            LOGGER.debug("Shrink the Earth: step refused for {}, needs {} mana", player.getScoreboardName(), cost);
            return;
        }
        session.stepDistance = session.distance();
        session.stepping = true;
        spell.priced(cost, () -> {
            spell.castSpell(player.level(), spellLevel, player, magicData.getCastSource(), true);
            return null;
        });
        spell.onServerCastComplete(player.level(), spellLevel, player, magicData, false);
    }

    public static void tick(ServerPlayer player) {
        Session session = get(player);
        if (session == null) {
            return;
        }
        if (player.serverLevel() != session.level || !player.isAlive()) {
            end(player);
            return;
        }
        session.stableTicks++;
        if (session.state == State.LOADING) {
            tickLoading(session);
        }
        if (session.ticket != null && session.player.tickCount % 100 == 0) {
            // Re-adding refreshes the ticket's lifespan while the caster keeps aiming.
            session.level.getChunkSource().addRegionTicket(TICKET, session.ticket, 1, session.ticket);
        }
        session.ticksSinceSend++;
        send(session, false);
    }

    private static void tickLoading(Session session) {
        if (session.aim == null) {
            return;
        }
        if (session.ticket == null) {
            if (session.stableTicks < STABLE_TICKS_BEFORE_LOADING) {
                return;
            }
            ChunkPos chunk = new ChunkPos(Mth.floor(session.aim.x) >> 4, Mth.floor(session.aim.z) >> 4);
            session.level.getChunkSource().addRegionTicket(TICKET, chunk, 1, chunk);
            session.ticket = chunk;
            session.loadingTicks = 0;
        }
        session.loadingTicks++;
        ChunkPos center = session.ticket;
        int full = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (session.level.getChunkSource().getChunkNow(center.x + dx, center.z + dz) != null) {
                    full++;
                }
            }
        }
        // Resolved target counts for a quarter, the 3x3 chunks for most of the rest, the found landing for the end.
        session.readiness = Math.max(session.readiness, 0.25f + 0.65f * full / 9f);
        if (full == 9) {
            Vec3 landing = ShrinkEarthTravel.landingAround(session.level, session.player, session.aim, session.player.position());
            LOGGER.debug("Shrink the Earth: chunks at {} loaded after {} ticks, landing {}", session.ticket, session.loadingTicks, landing);
            if (landing != null) {
                session.landing = landing;
                session.readiness = 1f;
                session.state = State.READY;
            } else {
                fail(session);
            }
        } else if (session.loadingTicks > LOAD_TIMEOUT_TICKS) {
            LOGGER.warn("Shrink the Earth: chunks around {} did not load within {} ticks ({} of 9 ready)", session.ticket, LOAD_TIMEOUT_TICKS, full);
            fail(session);
        }
    }

    private static void fail(Session session) {
        session.state = State.FAILED;
        releaseTicket(session);
        logNoSafeGround(session);
    }

    private static void logNoSafeGround(Session session) {
        if (!session.failLogged) {
            session.failLogged = true;
            LOGGER.info("Shrink the Earth: no safe ground around {} after {} ms", session.aim, elapsedMillis(session));
        }
    }

    private static void resolve(Session session) {
        if (session.resolving) {
            session.dirty = true;
            return;
        }
        ServerPlayer player = session.player;
        Vec3 eye = player.getEyePosition();
        Vec3 dir = session.dir;
        session.resolvedDir = dir;
        ShrinkEarthTravel.Sight sight = ShrinkEarthTravel.castSight(session.level, player, eye, dir, ShrinkEarthTravel.SEARCH_HORIZON);
        if (sight.hit() != null) {
            Vec3 landing = ShrinkEarthTravel.landingFromHit(session.level, player, eye, dir, sight.hit());
            retarget(session, sight.hit().getLocation(), false);
            session.landing = landing;
            session.readiness = landing == null ? 0.25f : 1f;
            session.state = landing == null ? State.FAILED : State.READY;
            LOGGER.debug("Shrink the Earth: near sight hit {} at {}, landing {}", sight.hit().getBlockPos(), eye.distanceTo(sight.hit().getLocation()), landing);
            if (landing == null) {
                logNoSafeGround(session);
            }
            return;
        }
        if (sight.exit() == null || !sight.exitedSideways()) {
            retarget(session, null, false);
            session.state = State.NONE;
            return;
        }
        // Past the loaded chunks: march over the generator's surface heights on a background thread.
        session.resolving = true;
        session.farDir = dir;
        int generation = ++session.farGeneration;
        AtomicInteger samples = new AtomicInteger();
        if (session.state != State.READY && session.state != State.LOADING) {
            session.state = State.RESOLVING;
        }
        ServerLevel level = session.level;
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        Map<Long, Integer> cache = GENERATOR_HEIGHTS.computeIfAbsent(generator, g -> new ConcurrentHashMap<>());
        ShrinkEarthTravel.HeightSampler sampler = (x, z) -> {
            if (session.farGeneration != generation) {
                throw new CancellationException();
            }
            long key = ChunkPos.asLong(x, z);
            Integer cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
            samples.incrementAndGet();
            int height = generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (cache.size() >= HEIGHT_CACHE_LIMIT) {
                cache.clear();
            }
            cache.put(key, height);
            return height;
        };
        double startDistance = eye.distanceTo(sight.exit());
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();
        long started = System.nanoTime();
        long deadline = started + FAR_SIGHT_BUDGET_NANOS;
        long[] cpuNanos = {0};
        CompletableFuture.supplyAsync(() -> {
            long cpuStart = CPU.getCurrentThreadCpuTime();
            try {
                return new FarResult(ShrinkEarthTravel.marchFar(sampler, eye, dir, startDistance, ShrinkEarthTravel.SEARCH_HORIZON, minY, maxY, deadline), false);
            } catch (TimeoutException e) {
                return new FarResult(null, true);
            } finally {
                cpuNanos[0] = CPU.getCurrentThreadCpuTime() - cpuStart;
            }
        }, RESOLVER).whenComplete((result, error) -> level.getServer().execute(
                () -> onFarResolved(session, dir, result, error, samples.get(), (System.nanoTime() - started) / 1_000_000L, cpuNanos[0] / 1_000_000L)));
    }

    private record FarResult(@Nullable Vec3 aim, boolean timedOut) {
    }

    private static void onFarResolved(Session session, Vec3 dir, @Nullable FarResult result, @Nullable Throwable error, int samples, long millis, long cpuMillis) {
        if (SESSIONS.get(session.player.getUUID()) != session) {
            return;
        }
        session.resolving = false;
        session.farSamples += samples;
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        boolean abandoned = cause instanceof CancellationException;
        if (abandoned || session.dirty) {
            session.dirty = false;
            // A result for a nearly unchanged aim is still worth showing while the newer one is worked out.
            boolean close = angleDegrees(dir, session.dir) < 2;
            if (!abandoned && close && result != null && result.aim() != null && cause == null) {
                applyFar(session, result.aim());
            }
            resolve(session);
            return;
        }
        if (cause == null && result != null && result.timedOut()) {
            LOGGER.debug("Shrink the Earth: far sight still marching after {} ms ({} ms CPU) and {} height samples on {}", millis, cpuMillis, samples, generatorName(session));
            resolve(session);
            return;
        }
        if (cause != null || result == null) {
            if (!session.reported) {
                session.reported = true;
                LOGGER.warn("Shrink the Earth: far sight failed after {} ms ({} ms CPU) and {} height samples on {}", millis, cpuMillis, samples, generatorName(session), cause);
            }
            retarget(session, null, true);
            session.state = State.FAILED;
            return;
        }
        LOGGER.debug("Shrink the Earth: far sight took {} ms ({} ms CPU) and {} height samples on {}, aim {}", millis, cpuMillis, samples, generatorName(session), result.aim());
        if (result.aim() == null) {
            retarget(session, null, true);
            session.state = State.NONE;
            if (!session.noGroundLogged) {
                session.noGroundLogged = true;
                LOGGER.info("Shrink the Earth: no ground along the sight within {} blocks after {} ms ({} far samples)",
                        (int) ShrinkEarthTravel.SEARCH_HORIZON, elapsedMillis(session), session.farSamples);
            }
            return;
        }
        applyFar(session, result.aim());
    }

    private static void applyFar(Session session, Vec3 aim) {
        ChunkPos chunk = new ChunkPos(Mth.floor(aim.x) >> 4, Mth.floor(aim.z) >> 4);
        boolean sameChunk = session.far && session.ticket != null && session.ticket.equals(chunk);
        State previous = session.state;
        retarget(session, aim, true);
        if (sameChunk && previous == State.READY) {
            // Fine-tuning inside chunks that are already loaded: move the landing at once.
            Vec3 landing = ShrinkEarthTravel.landingAround(session.level, session.player, aim, session.player.position());
            session.landing = landing;
            session.state = landing == null ? State.FAILED : State.READY;
            if (landing == null) {
                logNoSafeGround(session);
            }
            return;
        }
        if (sameChunk && previous == State.LOADING) {
            return;
        }
        session.state = State.LOADING;
        session.landing = null;
        session.readiness = 0.25f;
    }

    /**
     * Moves the target, keeping the loading ticket only while the new target stays in the same chunk.
     */
    private static void retarget(Session session, @Nullable Vec3 aim, boolean far) {
        ChunkPos chunk = aim == null ? null : new ChunkPos(Mth.floor(aim.x) >> 4, Mth.floor(aim.z) >> 4);
        if (session.ticket != null && (!far || !session.ticket.equals(chunk))) {
            releaseTicket(session);
        }
        session.aim = aim;
        session.far = far;
    }

    private static void releaseTicket(Session session) {
        if (session.ticket != null) {
            session.level.getChunkSource().removeRegionTicket(TICKET, session.ticket, 1, session.ticket);
            session.ticket = null;
        }
    }

    private static void send(Session session, boolean force) {
        Vec3 mark = session.landing != null ? session.landing : session.aim;
        double distance = mark == null ? 0 : session.player.position().distanceTo(mark);
        ShrinkEarthSpell spell = spell();
        int cost = spell.stepCost(session.spellLevel, distance, session.baseRange);
        MagicData magicData = MagicData.getPlayerMagicData(session.player);
        boolean affordable = spell.canPay(session.spellLevel, cost, session.player, magicData);
        int hash = java.util.Objects.hash(session.state, mark == null ? 0 : Mth.floor(mark.x * 4), mark == null ? 0 : Mth.floor(mark.y * 4),
                mark == null ? 0 : Mth.floor(mark.z * 4), Math.round(session.readiness * 50), cost, affordable);
        if (!force && hash == session.sentHash && session.ticksSinceSend < 10) {
            return;
        }
        session.sentHash = hash;
        session.ticksSinceSend = 0;
        PacketDistributor.sendToPlayer(session.player, new ShrinkEarthPackets.Target(session.state.ordinal(), mark == null ? Vec3.ZERO : mark,
                mark != null, (float) distance, session.readiness, cost, affordable));
    }

    private static ShrinkEarthSpell spell() {
        return (ShrinkEarthSpell) MFTESpellRegistries.SHRINK_EARTH_SPELL.get();
    }

    private static String generatorName(Session session) {
        return session.level.getChunkSource().getGenerator().getClass().getName();
    }

    private static boolean isValidDirection(Vec3 dir) {
        double length = dir.length();
        return Double.isFinite(length) && length > 0.5 && length < 1.5;
    }

    private static double angleDegrees(Vec3 a, Vec3 b) {
        return Math.toDegrees(Math.acos(Mth.clamp(a.dot(b), -1, 1)));
    }
}
