package net.warphan.iss_magicfromtheeast.spells.symmetry;

import io.redspace.ironsspellbooks.api.util.Utils;
import io.redspace.ironsspellbooks.capabilities.magic.MagicManager;
import io.redspace.ironsspellbooks.particle.BlastwaveParticleOptions;
import io.redspace.ironsspellbooks.particle.FogParticleOptions;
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
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.warphan.iss_magicfromtheeast.particle.ShrinkEarthRingParticleOptions;
import org.joml.Vector3f;

import javax.annotation.Nullable;

/**
 * Landing and path solving for Shrink the Earth, plus the server side effects. Shared by the server and the caster's
 * client (aiming preview), so it only reads the level.
 */
public class ShrinkEarthTravel {
    public static final float MIN_COST_FRACTION = 0.4f;
    public static final float RING_RADIUS = 1.8f;
    private static final double MIN_DISTANCE = 1.5;
    private static final double STEP_BACK = 0.75;
    private static final double BLOCKS_PER_TICK = 2.6;
    private static final int MIN_TICKS = 4;
    private static final int MAX_TICKS = 12;
    private static final double MAX_STEP = 8;
    private static final double PATH_STEP = 0.3;
    private static final double[] ARCS = {0, 0.75, 1.5, 2.5, 4, 6};
    private static final Vector3f WHITE = new Vector3f(1f, 1f, 1f);
    private static final Vector3f JADE = new Vector3f(0f, 0.64f, 0.42f);
    private static final Vector3f JADE_MIST = new Vector3f(0.78f, 1f, 0.9f);

    public static ShrinkEarthSpell.ShrinkEarthCastData plan(Level level, LivingEntity entity, float range) {
        Vec3 dest = findLanding(level, entity, range);
        if (dest == null) {
            return ShrinkEarthSpell.ShrinkEarthCastData.noLanding();
        }
        Vec3 start = entity.position();
        double distance = start.distanceTo(dest);
        float costFraction = MIN_COST_FRACTION + (1 - MIN_COST_FRACTION) * Mth.clamp((float) (distance / Math.max(range, 1f)), 0f, 1f);
        double arc = findArc(level, entity, start, dest);
        int ticks = glideTicks(distance + 2 * Math.max(arc, 0));
        return new ShrinkEarthSpell.ShrinkEarthCastData(start, dest, (float) Math.max(arc, 0), ticks, arc >= 0, costFraction);
    }

    /**
     * Glide duration for a path of the given length. Long glides (high spell power, deep drops) take longer, so no
     * tick moves further than the server accepts from a player.
     */
    public static int glideTicks(double length) {
        return Math.max(Mth.clamp(Mth.ceil(length / BLOCKS_PER_TICK), MIN_TICKS, MAX_TICKS), Mth.ceil(length * 2 / MAX_STEP));
    }

    /**
     * Finds safe ground along the caster's look direction, at most {@code range} blocks ahead, or null when there is none.
     * Walls are climbed when low and stopped in front of otherwise; liquids, hazards and drops past the void are
     * avoided by stepping back toward the caster.
     */
    @Nullable
    public static Vec3 findLanding(Level level, LivingEntity entity, double range) {
        Vec3 eye = entity.getEyePosition();
        Vec3 look = entity.getLookAngle();
        double flat = Math.sqrt(look.x * look.x + look.z * look.z);
        if (flat < 0.05) {
            return null;
        }
        Vec3 horizontal = new Vec3(look.x / flat, 0, look.z / flat);
        ClipContext.Fluid fluidMode = level.getFluidState(BlockPos.containing(eye)).isEmpty() ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE;
        BlockHitResult hit = level.clip(new ClipContext(eye, eye.add(look.scale(range)), ClipContext.Block.COLLIDER, fluidMode, entity));
        Vec3 reach = hit.getLocation();
        int maxDrop = Mth.ceil(range) + 8;

        Vec3 landing = null;
        if (hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = hit.getBlockPos();
            Direction face = hit.getDirection();
            if (face == Direction.UP) {
                landing = standingSpot(level, entity, pos.getX() + 0.5, pos.getZ() + 0.5, pos.getY() + 1, 2);
            } else if (face.getAxis().isHorizontal()) {
                landing = standingSpot(level, entity, pos.getX() + 0.5, pos.getZ() + 0.5, pos.getY() + 2, 2);
                if (landing == null) {
                    Vec3 front = reach.subtract(horizontal.scale(entity.getBbWidth() * 0.5 + 0.35));
                    landing = standingSpot(level, entity, front.x, front.z, front.y, maxDrop);
                }
            } else {
                Vec3 below = reach.subtract(look.scale(0.5));
                landing = standingSpot(level, entity, below.x, below.z, below.y, maxDrop);
            }
        } else {
            landing = standingSpot(level, entity, reach.x, reach.z, reach.y, maxDrop);
        }
        if (landing != null && landing.distanceTo(entity.position()) >= MIN_DISTANCE) {
            return landing;
        }

        // Walk back along the (clear) sight line until there is ground to stand on.
        double reachFlat = Math.sqrt(Math.pow(reach.x - eye.x, 2) + Math.pow(reach.z - eye.z, 2));
        long lastColumn = Long.MIN_VALUE;
        for (double d = reachFlat - STEP_BACK; d >= MIN_DISTANCE; d -= STEP_BACK) {
            Vec3 point = new Vec3(eye.x + horizontal.x * d, eye.y + look.y / flat * d, eye.z + horizontal.z * d);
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
        AABB box = standingBox(entity, feet);
        if (!level.getWorldBorder().isWithinBounds(box) || !level.noCollision(entity, box) || level.containsAnyLiquid(box)) {
            return false;
        }
        if (isHazard(level.getBlockState(support))) {
            return false;
        }
        return level.getBlockStates(box).noneMatch(ShrinkEarthTravel::isHazard);
    }

    private static AABB standingBox(LivingEntity entity, Vec3 feet) {
        return entity.getDimensions(Pose.STANDING).makeBoundingBox(feet.x, feet.y + 0.01, feet.z);
    }

    private static boolean isHazard(BlockState state) {
        return state.is(BlockTags.FIRE) || state.is(BlockTags.CAMPFIRES) || state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.CACTUS) || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.WITHER_ROSE)
                || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.COBWEB) || state.is(Blocks.POINTED_DRIPSTONE)
                || state.is(Blocks.LAVA_CAULDRON) || state.getFluidState().is(FluidTags.LAVA);
    }

    /**
     * Returns the lowest arc height that keeps the caster's body clear of blocks and hazards along the whole glide,
     * or -1 when no glide fits and the caster should be moved at once instead.
     */
    public static double findArc(Level level, LivingEntity entity, Vec3 start, Vec3 dest) {
        double distance = start.distanceTo(dest);
        EntityDimensions dimensions = entity.getDimensions(Pose.STANDING);
        for (double arc : ARCS) {
            if (arc > 0 && arc > distance * 0.5) {
                break;
            }
            if (isPathClear(level, entity, dimensions, start, dest, arc)) {
                return arc;
            }
        }
        return -1;
    }

    private static boolean isPathClear(Level level, LivingEntity entity, EntityDimensions dimensions, Vec3 start, Vec3 dest, double arc) {
        int steps = Math.max(2, Mth.ceil((start.distanceTo(dest) + arc * 2) / PATH_STEP));
        for (int i = 1; i <= steps; i++) {
            Vec3 point = pathPoint(start, dest, arc, (double) i / steps);
            // A little wider than the body, so the straight moves between ticks stay clear as well.
            AABB box = dimensions.makeBoundingBox(point.x, point.y + 0.02, point.z).inflate(0.05, 0, 0.05);
            if (!level.noCollision(entity, box) || level.getBlockStates(box).anyMatch(ShrinkEarthTravel::isHazard)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The glide path at {@code t} in [0, 1]. Height changes lead when climbing and trail when descending, so the body
     * clears a ledge before reaching it and leaves a cliff edge before dropping; {@code arc} lifts the middle.
     */
    public static Vec3 pathPoint(Vec3 start, Vec3 dest, double arc, double t) {
        double rise = dest.y > start.y ? 1 - (1 - t) * (1 - t) : (dest.y < start.y ? t * t : t);
        return new Vec3(
                Mth.lerp(t, start.x, dest.x),
                Mth.lerp(rise, start.y, dest.y) + arc * 4 * t * (1 - t),
                Mth.lerp(t, start.z, dest.z));
    }

    public static double ease(double t) {
        return t * t * (3 - 2 * t);
    }

    public static void destinationRing(ServerLevel level, Vec3 dest, int lifetime) {
        MagicManager.spawnParticles(level, new ShrinkEarthRingParticleOptions(RING_RADIUS, lifetime), dest.x, dest.y, dest.z, 0, 0, 0, 0, 0, true);
    }

    public static void departureEffects(ServerLevel level, LivingEntity entity, Vec3 start, Vec3 dest) {
        Vec3 direction = dest.subtract(start).normalize();
        for (int i = 0; i < 10; i++) {
            Vec3 from = new Vec3(entity.getRandomX(0.6), entity.getY() + Utils.random.nextDouble() * entity.getBbHeight(), entity.getRandomZ(0.6));
            Vec3 to = from.add(direction.scale(2));
            Vec3 motion = direction.scale(0.4 + Utils.random.nextDouble() * 0.4);
            level.sendParticles(new TraceParticleOptions(new Vector3f((float) to.x, (float) to.y, (float) to.z), WHITE), from.x, from.y, from.z, 0, motion.x, motion.y, motion.z, 1);
        }
        level.sendParticles(new FogParticleOptions(JADE_MIST, 0.6f), start.x, start.y + 0.2, start.z, 6, 0.4, 0.05, 0.4, 0.02);
        MagicManager.spawnParticles(level, new ShrinkEarthRingParticleOptions(RING_RADIUS * 0.8f, 8), start.x, start.y, start.z, 0, 0, 0, 0, 0, false);
    }

    public static void trail(ServerLevel level, LivingEntity entity, Vec3 motion) {
        if (motion.lengthSqr() < 0.04) {
            return;
        }
        Vec3 direction = motion.normalize();
        for (int i = 0; i < 2; i++) {
            Vec3 from = new Vec3(entity.getRandomX(0.8), entity.getY() + Utils.random.nextDouble() * entity.getBbHeight(), entity.getRandomZ(0.8));
            Vec3 to = from.add(direction.scale(2));
            level.sendParticles(new TraceParticleOptions(new Vector3f((float) to.x, (float) to.y, (float) to.z), WHITE), from.x, from.y, from.z, 0, direction.x * 0.3, direction.y * 0.3, direction.z * 0.3, 1);
        }
    }

    public static void arrivalEffects(ServerLevel level, Vec3 dest) {
        level.sendParticles(new BlastwaveParticleOptions(JADE, RING_RADIUS * 1.6f), dest.x, dest.y + 0.05, dest.z, 0, 0, 0, 0, 0);
        for (int i = 0; i < 8; i++) {
            double angle = i * Mth.TWO_PI / 8 + Utils.random.nextDouble() * 0.4;
            double radius = 0.5 + Utils.random.nextDouble() * 0.5;
            level.sendParticles(ParticleTypes.END_ROD, dest.x + Math.cos(angle) * radius, dest.y + 0.1 + Utils.random.nextDouble() * 0.5, dest.z + Math.sin(angle) * radius, 0, 0, 0.06, 0, 1);
        }
        level.playSound(null, dest.x, dest.y, dest.z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 1.2f, 1.3f);
    }
}
