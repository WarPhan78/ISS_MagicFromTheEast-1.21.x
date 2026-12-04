package net.warphan.iss_magicfromtheeast.spells.symmetry;

import io.redspace.ironsspellbooks.api.util.Utils;
import io.redspace.ironsspellbooks.capabilities.magic.MagicManager;
import io.redspace.ironsspellbooks.particle.BlastwaveParticleOptions;
import io.redspace.ironsspellbooks.particle.TraceParticleOptions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.warphan.iss_magicfromtheeast.particle.ShrinkEarthRingParticleOptions;
import org.joml.Vector3f;

import javax.annotation.Nullable;
import java.util.concurrent.TimeoutException;

/**
 * Targeting, landing and cost rules for Shrink the Earth, plus its server side effects.
 * <p>
 * The landing is whatever block the crosshair rests on, with no range limit. Inside loaded chunks the sight line is
 * traced through real blocks; past them it is marched over the world generator's surface heights, so far terrain that
 * the server has not loaded can still be picked. Nothing here loads chunks.
 */
public class ShrinkEarthTravel {
    // Mana, in the spell's own listed units (Iron's native mana): within the base range from 30% to 80% of the listed
    // cost; past it, 80% plus MID_MANA_PER_E_FOLD for every e-fold of distance; from FAR_START_RANGES base ranges on, a
    // further FAR_MANA_PER_BLOCK for every block, so crossing far country takes most of a mid-game pool.
    public static final float NEAR_MIN_FRACTION = 0.3f;
    public static final float NEAR_MAX_FRACTION = 0.8f;
    public static final float MID_MANA_PER_E_FOLD = 40f;
    public static final double FAR_START_RANGES = 8;
    public static final double FAR_MANA_PER_BLOCK = 0.45;
    // The cooldown keeps its own curve: 40% to 100% within the base range, then one more cooldown per e-fold.
    public static final float MIN_COOLDOWN_FRACTION = 0.4f;
    public static final float RING_RADIUS = 1.8f;
    public static final double SEARCH_HORIZON = 4096;
    private static final double MIN_DISTANCE = 1.5;
    private static final double STEP_BACK = 0.75;
    private static final double FAR_LANDING_SEARCH = 12;
    // While the sight is this far above the ground it strides by half that height (up to the cap), which keeps the
    // number of generator samples low; closer to the ground it steps finely so ridges are not skipped.
    private static final double FAR_STRIDE_CLEARANCE = 48;
    private static final double FAR_STRIDE_MAX = 64;
    private static final Vector3f WHITE = new Vector3f(1f, 1f, 1f);
    private static final Vector3f JADE = new Vector3f(0f, 0.64f, 0.42f);

    // ---- Cost ----------------------------------------------------------------------------------------------------

    /**
     * Mana for a step of {@code distance} blocks, in the listed cost's units. Near and middle steps are cheap: 30% to
     * 80% of the listed cost within the base range, then a logarithmic rise; from {@link #FAR_START_RANGES} base ranges
     * on every block adds {@link #FAR_MANA_PER_BLOCK} on top, so the cost of a far step grows with its length.
     */
    public static int manaCost(int listedCost, double distance, double baseRange) {
        double range = Math.max(baseRange, 1);
        if (distance <= range) {
            float fraction = NEAR_MIN_FRACTION + (NEAR_MAX_FRACTION - NEAR_MIN_FRACTION) * Mth.clamp((float) (distance / range), 0f, 1f);
            return Math.round(listedCost * fraction);
        }
        double cost = listedCost * NEAR_MAX_FRACTION + MID_MANA_PER_E_FOLD * Math.log(distance / range)
                + FAR_MANA_PER_BLOCK * Math.max(0, distance - FAR_START_RANGES * range);
        return (int) Math.round(cost);
    }

    /**
     * Factor on the spell's cooldown for a step of {@code distance} blocks: 40% to 100% up to the base range, then one
     * more cooldown for every e-fold of distance.
     */
    public static float cooldownFactor(double distance, double baseRange) {
        double range = Math.max(baseRange, 1);
        if (distance <= range) {
            return nearFraction(distance, range);
        }
        return (float) (1 + Math.log(distance / range));
    }

    private static float nearFraction(double distance, double range) {
        return MIN_COOLDOWN_FRACTION + (1 - MIN_COOLDOWN_FRACTION) * Mth.clamp((float) (distance / range), 0f, 1f);
    }

    // ---- Near sight: real blocks in loaded chunks --------------------------------------------------------------------

    /**
     * Result of tracing the sight line through loaded chunks: the block or fluid it hit, or the point where it left the
     * loaded area (or the world's height range) without hitting anything.
     */
    public record Sight(@Nullable BlockHitResult hit, @Nullable Vec3 exit, boolean exitedSideways) {
    }

    public static Sight castSight(Level level, Entity entity, Vec3 eye, Vec3 dir, double maxDistance) {
        Vec3 end = eye.add(dir.scale(maxDistance));
        ClipContext.Fluid fluidMode = level.getFluidState(BlockPos.containing(eye)).isEmpty() ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE;
        CollisionContext collision = CollisionContext.of(entity);
        Sight result = BlockGetter.traverseBlocks(eye, end, level, (lvl, pos) -> {
            if (lvl.isOutsideBuildHeight(pos)) {
                return new Sight(null, exitPoint(eye, dir, pos), false);
            }
            if (!lvl.isLoaded(pos)) {
                return new Sight(null, exitPoint(eye, dir, pos), true);
            }
            BlockState state = lvl.getBlockState(pos);
            BlockHitResult blockHit = lvl.clipWithInteractionOverride(eye, end, pos, state.getCollisionShape(lvl, pos, collision), state);
            BlockHitResult fluidHit = null;
            if (fluidMode == ClipContext.Fluid.ANY) {
                FluidState fluid = lvl.getFluidState(pos);
                if (!fluid.isEmpty()) {
                    fluidHit = fluid.getShape(lvl, pos).clip(eye, end, pos);
                }
            }
            BlockHitResult nearest = nearest(eye, blockHit, fluidHit);
            return nearest == null ? null : new Sight(nearest, null, false);
        }, lvl -> new Sight(null, null, false));
        return result;
    }

    private static Vec3 exitPoint(Vec3 eye, Vec3 dir, BlockPos pos) {
        // Distance along the sight line to this block's centre is close enough to mark where the known world ends.
        double t = Math.max(0, pos.getCenter().subtract(eye).dot(dir));
        return eye.add(dir.scale(t));
    }

    @Nullable
    private static BlockHitResult nearest(Vec3 eye, @Nullable BlockHitResult a, @Nullable BlockHitResult b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.getLocation().distanceToSqr(eye) <= b.getLocation().distanceToSqr(eye) ? a : b;
    }

    /**
     * The landing for a step aimed at {@code hit} in loaded chunks. Walls are climbed when low and stopped in front of
     * otherwise; liquids and hazards are avoided by walking back along the sight line toward the caster.
     */
    @Nullable
    public static Vec3 landingFromHit(Level level, LivingEntity entity, Vec3 eye, Vec3 dir, BlockHitResult hit) {
        double flat = Math.sqrt(dir.x * dir.x + dir.z * dir.z);
        Vec3 reach = hit.getLocation();
        int maxDrop = 24;
        BlockPos pos = hit.getBlockPos();
        Direction face = hit.getDirection();
        Vec3 landing;
        if (face == Direction.UP) {
            landing = standingSpot(level, entity, pos.getX() + 0.5, pos.getZ() + 0.5, pos.getY() + 1, 2);
        } else if (face.getAxis().isHorizontal()) {
            landing = standingSpot(level, entity, pos.getX() + 0.5, pos.getZ() + 0.5, pos.getY() + 2, 2);
            if (landing == null && flat > 1.0E-3) {
                Vec3 front = reach.subtract(new Vec3(dir.x / flat, 0, dir.z / flat).scale(entity.getBbWidth() * 0.5 + 0.35));
                landing = standingSpot(level, entity, front.x, front.z, front.y, maxDrop);
            }
        } else {
            Vec3 below = reach.subtract(dir.scale(0.5));
            landing = standingSpot(level, entity, below.x, below.z, below.y, maxDrop);
        }
        if (landing != null && landing.distanceTo(entity.position()) >= MIN_DISTANCE) {
            return landing;
        }
        if (flat < 0.05) {
            return null;
        }
        // Walk back along the (clear) sight line until there is ground to stand on.
        Vec3 horizontal = new Vec3(dir.x / flat, 0, dir.z / flat);
        double reachFlat = Math.sqrt(Math.pow(reach.x - eye.x, 2) + Math.pow(reach.z - eye.z, 2));
        long lastColumn = Long.MIN_VALUE;
        for (double d = reachFlat - STEP_BACK; d >= MIN_DISTANCE; d -= STEP_BACK) {
            Vec3 point = new Vec3(eye.x + horizontal.x * d, eye.y + dir.y / flat * d, eye.z + horizontal.z * d);
            long column = BlockPos.asLong(Mth.floor(point.x), 0, Mth.floor(point.z));
            if (column == lastColumn) {
                continue;
            }
            lastColumn = column;
            Vec3 spot = standingSpot(level, entity, point.x, point.z, point.y, maxDrop);
            if (spot != null && spot.distanceTo(entity.position()) >= MIN_DISTANCE) {
                return spot;
            }
        }
        return null;
    }

    /**
     * Near-only landing along the entity's look: used by mob casters and by the local tests. Returns null when the
     * crosshair rests on nothing inside loaded chunks.
     */
    @Nullable
    public static Vec3 findLanding(Level level, LivingEntity entity, double maxDistance) {
        Vec3 eye = entity.getEyePosition();
        Vec3 dir = entity.getLookAngle();
        Sight sight = castSight(level, entity, eye, dir, maxDistance);
        return sight.hit() == null ? null : landingFromHit(level, entity, eye, dir, sight.hit());
    }

    // ---- Far sight: generator heights past the loaded chunks ---------------------------------------------------------

    /**
     * Surface height (the first free block above the terrain or water) of a column that need not be loaded.
     */
    public interface HeightSampler {
        int surface(int x, int z);
    }

    /**
     * Marches the sight line from {@code startDistance} until it dips under the sampled surface and returns that point
     * on the surface, or null when it leaves the world or the horizon first. Steps grow with the distance, and the
     * crossing is refined by bisection so the mark sits where the crosshair is.
     */
    @Nullable
    public static Vec3 marchFar(HeightSampler heights, Vec3 eye, Vec3 dir, double startDistance, double maxDistance,
                                int minY, int maxY, long deadlineNanos) throws TimeoutException {
        double previous = startDistance;
        double t = startDistance;
        double clearance = 0;
        while (t < maxDistance) {
            double step = Mth.clamp(t * 0.03, 3, 32);
            if (clearance > FAR_STRIDE_CLEARANCE) {
                step = Math.max(step, Math.min(clearance * 0.5, FAR_STRIDE_MAX));
            }
            t = Math.min(maxDistance, t + step);
            Vec3 point = eye.add(dir.scale(t));
            if (point.y < minY || (point.y > maxY + 64 && dir.y >= 0)) {
                return null;
            }
            int surface = heights.surface(Mth.floor(point.x), Mth.floor(point.z));
            clearance = point.y - surface;
            if (point.y <= surface) {
                double low = previous;
                double high = t;
                for (int i = 0; i < 10; i++) {
                    double mid = (low + high) * 0.5;
                    Vec3 p = eye.add(dir.scale(mid));
                    if (p.y <= heights.surface(Mth.floor(p.x), Mth.floor(p.z))) {
                        high = mid;
                    } else {
                        low = mid;
                    }
                }
                Vec3 hit = eye.add(dir.scale(high));
                return new Vec3(hit.x, heights.surface(Mth.floor(hit.x), Mth.floor(hit.z)), hit.z);
            }
            if (System.nanoTime() > deadlineNanos) {
                throw new TimeoutException();
            }
            previous = t;
        }
        return null;
    }

    /**
     * The landing near a far aim point once its chunks are loaded: the surface of the aimed column, or of the nearest
     * safe column walking back toward the caster.
     */
    @Nullable
    public static Vec3 landingAround(Level level, LivingEntity entity, Vec3 aim, Vec3 casterPos) {
        Vec3 back = casterPos.subtract(aim).multiply(1, 0, 1);
        Vec3 toward = back.lengthSqr() < 1.0E-6 ? Vec3.ZERO : back.normalize();
        long lastColumn = Long.MIN_VALUE;
        for (double d = 0; d <= FAR_LANDING_SEARCH; d += 0.5) {
            Vec3 p = aim.add(toward.scale(d));
            int x = Mth.floor(p.x);
            int z = Mth.floor(p.z);
            long column = BlockPos.asLong(x, 0, z);
            if (column == lastColumn) {
                continue;
            }
            lastColumn = column;
            if (!level.isLoaded(new BlockPos(x, level.getMinBuildHeight(), z))) {
                continue;
            }
            int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
            Vec3 spot = standingSpot(level, entity, x + 0.5, z + 0.5, top, 32);
            if (spot != null) {
                return spot;
            }
        }
        return null;
    }

    // ---- Standing checks ------------------------------------------------------------------------------------------

    /**
     * Scans down the block column at (x, z) from {@code topY} for the first surface the caster can stand on, and
     * returns the feet position on it if standing there is safe.
     */
    @Nullable
    private static Vec3 standingSpot(Level level, LivingEntity entity, double x, double z, double topY, int maxDrop) {
        double cx = Mth.floor(x) + 0.5;
        double cz = Mth.floor(z) + 0.5;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(Mth.floor(x), Mth.floor(topY), Mth.floor(z));
        CollisionContext context = CollisionContext.of(entity);
        for (int i = 0; i <= maxDrop; i++, cursor.move(Direction.DOWN)) {
            if (cursor.getY() < level.getMinBuildHeight() || !level.isLoaded(cursor)) {
                return null;
            }
            BlockState state = level.getBlockState(cursor);
            if (!state.getFluidState().isEmpty()) {
                return null;
            }
            VoxelShape shape = state.getCollisionShape(level, cursor, context);
            if (shape.isEmpty()) {
                continue;
            }
            Vec3 feet = new Vec3(cx, cursor.getY() + shape.max(Direction.Axis.Y), cz);
            return isSafeToStand(level, entity, feet, cursor.immutable()) ? feet : null;
        }
        return null;
    }

    private static boolean isSafeToStand(Level level, LivingEntity entity, Vec3 feet, BlockPos support) {
        AABB box = entity.getDimensions(Pose.STANDING).makeBoundingBox(feet.x, feet.y + 0.01, feet.z);
        if (!level.getWorldBorder().isWithinBounds(box) || !level.noCollision(entity, box) || level.containsAnyLiquid(box)) {
            return false;
        }
        if (isHazard(level.getBlockState(support))) {
            return false;
        }
        return level.getBlockStates(box).noneMatch(ShrinkEarthTravel::isHazard);
    }

    private static boolean isHazard(BlockState state) {
        return state.is(BlockTags.FIRE) || state.is(BlockTags.CAMPFIRES) || state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.CACTUS) || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.WITHER_ROSE)
                || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.COBWEB) || state.is(Blocks.POINTED_DRIPSTONE)
                || state.is(Blocks.LAVA_CAULDRON) || state.getFluidState().is(FluidTags.LAVA);
    }

    // ---- Effects --------------------------------------------------------------------------------------------------

    public static void departureEffects(ServerLevel level, LivingEntity entity, Vec3 start, Vec3 dest) {
        Vec3 direction = dest.subtract(start).normalize();
        for (int i = 0; i < 14; i++) {
            Vec3 from = new Vec3(entity.getRandomX(0.6), entity.getY() + Utils.random.nextDouble() * entity.getBbHeight(), entity.getRandomZ(0.6));
            Vec3 to = from.add(direction.scale(2));
            Vec3 motion = direction.scale(0.5 + Utils.random.nextDouble() * 0.5);
            level.sendParticles(new TraceParticleOptions(new Vector3f((float) to.x, (float) to.y, (float) to.z), WHITE), from.x, from.y, from.z, 0, motion.x, motion.y, motion.z, 1);
        }
        MagicManager.spawnParticles(level, new ShrinkEarthRingParticleOptions(RING_RADIUS * 0.8f, 10), start.x, start.y, start.z, 0, 0, 0, 0, 0, false);
        level.sendParticles(ParticleTypes.FLASH, start.x, start.y + 1, start.z, 1, 0, 0, 0, 0);
    }

    public static void arrivalEffects(ServerLevel level, Vec3 dest) {
        MagicManager.spawnParticles(level, new ShrinkEarthRingParticleOptions(RING_RADIUS, 16), dest.x, dest.y, dest.z, 0, 0, 0, 0, 0, true);
        level.sendParticles(new BlastwaveParticleOptions(JADE, RING_RADIUS * 1.6f), dest.x, dest.y + 0.05, dest.z, 0, 0, 0, 0, 0);
        for (int i = 0; i < 8; i++) {
            double angle = i * Mth.TWO_PI / 8 + Utils.random.nextDouble() * 0.4;
            double radius = 0.5 + Utils.random.nextDouble() * 0.5;
            level.sendParticles(ParticleTypes.END_ROD, dest.x + Math.cos(angle) * radius, dest.y + 0.1 + Utils.random.nextDouble() * 0.5, dest.z + Math.sin(angle) * radius, 0, 0, 0.06, 0, 1);
        }
        level.playSound(null, dest.x, dest.y, dest.z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 1.2f, 1.3f);
    }
}
