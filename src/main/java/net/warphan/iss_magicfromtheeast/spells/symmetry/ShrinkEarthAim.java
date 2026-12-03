package net.warphan.iss_magicfromtheeast.spells.symmetry;

import io.redspace.ironsspellbooks.api.magic.MagicData;
import io.redspace.ironsspellbooks.network.casting.CancelCastPacket;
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

import javax.annotation.Nullable;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

/**
 * Server side of aiming Shrink the Earth. While the caster holds the cast, the crosshair's target is resolved, the
 * chunks around it are loaded in the background, and the safe landing is found; the caster's client draws the view in
 * as far as this readiness allows. Only the server thread touches a session.
 */
public class ShrinkEarthAim {
    public enum State { NONE, RESOLVING, LOADING, READY, FAILED }

    private static final TicketType<ChunkPos> TICKET = TicketType.create(ISS_MagicFromTheEast.MOD_ID + ":shrink_earth", Comparator.comparingLong(ChunkPos::toLong), 200);
    private static final ExecutorService RESOLVER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "MFTE Shrink the Earth sight");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();
    private static final double RETARGET_DEGREES = 0.1;
    private static final double STEP_DIRECTION_DEGREES = 1.5;
    private static final int STABLE_TICKS_BEFORE_LOADING = 4;
    private static final int LOAD_TIMEOUT_TICKS = 200;
    private static final long FAR_SIGHT_BUDGET_NANOS = 2_000_000_000L;
    private static final int HEIGHT_CACHE_LIMIT = 50_000;

    public static final class Session {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final int listedCost;
        private final double baseRange;
        private final Map<Long, Integer> heights = new ConcurrentHashMap<>();
        private Vec3 dir;
        private Vec3 resolvedDir;
        private boolean resolving;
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

        private Session(ServerPlayer player, int listedCost, double baseRange) {
            this.player = player;
            this.level = player.serverLevel();
            this.listedCost = listedCost;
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
            return ShrinkEarthTravel.manaCost(listedCost, distance(), baseRange);
        }

        public float cooldownFactor() {
            return ShrinkEarthTravel.cooldownFactor(distance(), baseRange);
        }
    }

    @Nullable
    public static Session get(ServerPlayer player) {
        return SESSIONS.get(player.getUUID());
    }

    public static void start(ServerPlayer player, int listedCost, double baseRange) {
        end(player);
        Session session = new Session(player, listedCost, baseRange);
        SESSIONS.put(player.getUUID(), session);
        resolve(session);
        send(session, true);
    }

    public static void end(ServerPlayer player) {
        Session session = SESSIONS.remove(player.getUUID());
        if (session != null) {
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
            resolve(session);
        }
    }

    public static void onCancel(ServerPlayer player) {
        if (get(player) != null && MagicData.getPlayerMagicData(player).isCasting()) {
            // Releasing the cast key is a cancel: no mana and no cooldown, as for any cancelled long cast.
            CancelCastPacket.cancelCast(player, false);
        }
        end(player);
    }

    /**
     * The client asks to take the step. It happens only when the landing is ready, affordable and still the one the
     * crosshair points at; the spell then completes through Iron's normal cast path.
     */
    public static void onStep(ServerPlayer player, Vec3 dir) {
        Session session = get(player);
        if (session == null || session.state != State.READY || session.landing == null || !isValidDirection(dir)) {
            return;
        }
        if (session.resolvedDir == null || angleDegrees(dir.normalize(), session.resolvedDir) > STEP_DIRECTION_DEGREES) {
            return;
        }
        MagicData magicData = MagicData.getPlayerMagicData(player);
        var spell = MFTESpellRegistries.SHRINK_EARTH_SPELL.get();
        if (!magicData.isCasting() || !spell.getSpellId().equals(magicData.getCastingSpellId())) {
            return;
        }
        boolean creativeFree = player.isCreative();
        if (magicData.getCastSource().consumesMana() && !creativeFree && magicData.getMana() < session.manaCost()) {
            return;
        }
        session.stepDistance = session.distance();
        session.stepping = true;
        int spellLevel = magicData.getCastingSpellLevel();
        spell.castSpell(player.level(), spellLevel, player, magicData.getCastSource(), true);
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
            if (landing != null) {
                session.landing = landing;
                session.readiness = 1f;
                session.state = State.READY;
            } else {
                fail(session);
            }
        } else if (session.loadingTicks > LOAD_TIMEOUT_TICKS) {
            fail(session);
        }
    }

    private static void fail(Session session) {
        session.state = State.FAILED;
        releaseTicket(session);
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
            return;
        }
        if (sight.exit() == null || !sight.exitedSideways()) {
            retarget(session, null, false);
            session.state = State.NONE;
            return;
        }
        // Past the loaded chunks: march over the generator's surface heights on a background thread.
        session.resolving = true;
        if (session.state != State.READY && session.state != State.LOADING) {
            session.state = State.RESOLVING;
        }
        ServerLevel level = session.level;
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        Map<Long, Integer> cache = session.heights;
        ShrinkEarthTravel.HeightSampler sampler = (x, z) -> {
            long key = ChunkPos.asLong(x, z);
            Integer cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
            int height = generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (cache.size() < HEIGHT_CACHE_LIMIT) {
                cache.put(key, height);
            }
            return height;
        };
        double startDistance = eye.distanceTo(sight.exit());
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();
        long deadline = System.nanoTime() + FAR_SIGHT_BUDGET_NANOS;
        CompletableFuture.supplyAsync(() -> {
            try {
                return new FarResult(ShrinkEarthTravel.marchFar(sampler, eye, dir, startDistance, ShrinkEarthTravel.SEARCH_HORIZON, minY, maxY, deadline), false);
            } catch (TimeoutException e) {
                return new FarResult(null, true);
            }
        }, RESOLVER).whenComplete((result, error) -> level.getServer().execute(() -> onFarResolved(session, dir, result, error)));
    }

    private record FarResult(@Nullable Vec3 aim, boolean timedOut) {
    }

    private static void onFarResolved(Session session, Vec3 dir, @Nullable FarResult result, @Nullable Throwable error) {
        if (SESSIONS.get(session.player.getUUID()) != session) {
            return;
        }
        session.resolving = false;
        if (session.dirty) {
            session.dirty = false;
            // A result for a nearly unchanged aim is still worth showing while the newer one is worked out.
            boolean close = angleDegrees(dir, session.dir) < 2;
            if (close && result != null && result.aim() != null && error == null) {
                applyFar(session, result.aim());
            }
            resolve(session);
            return;
        }
        if (error != null || result == null || result.timedOut()) {
            retarget(session, null, true);
            session.state = State.FAILED;
            return;
        }
        if (result.aim() == null) {
            retarget(session, null, true);
            session.state = State.NONE;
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
        int cost = ShrinkEarthTravel.manaCost(session.listedCost, distance, session.baseRange);
        MagicData magicData = MagicData.getPlayerMagicData(session.player);
        boolean affordable = session.player.isCreative() || !magicData.getCastSource().consumesMana() || magicData.getMana() >= cost;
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

    private static boolean isValidDirection(Vec3 dir) {
        double length = dir.length();
        return Double.isFinite(length) && length > 0.5 && length < 1.5;
    }

    private static double angleDegrees(Vec3 a, Vec3 b) {
        return Math.toDegrees(Math.acos(Mth.clamp(a.dot(b), -1, 1)));
    }
}
