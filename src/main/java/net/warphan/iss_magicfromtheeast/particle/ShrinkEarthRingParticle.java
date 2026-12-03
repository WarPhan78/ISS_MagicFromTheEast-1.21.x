package net.warphan.iss_magicfromtheeast.particle;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.*;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.jetbrains.annotations.NotNull;

/**
 * A flat, slowly turning ring of white strokes lying on the ground, used to mark where Shrink the Earth lands.
 */
public class ShrinkEarthRingParticle extends TextureSheetParticle {
    private static final int FADE_IN = 3;
    private static final int FADE_OUT = 5;
    private static final float SPIN = 0.1f;

    private float radius;
    private boolean held;

    ShrinkEarthRingParticle(ClientLevel level, double x, double y, double z, SpriteSet sprites, ShrinkEarthRingParticleOptions options) {
        super(level, x, y, z, 0, 0, 0);
        this.xd = 0;
        this.yd = 0;
        this.zd = 0;
        this.radius = options.radius;
        this.lifetime = Math.max(FADE_IN + FADE_OUT, options.lifetime);
        this.quadSize = options.radius;
        this.gravity = 0;
        this.friction = 1;
        this.hasPhysics = false;
        this.roll = this.random.nextFloat() * Mth.TWO_PI;
        this.oRoll = this.roll;
        this.rCol = 1f;
        this.gCol = 1f;
        this.bCol = 1f;
        this.pickSprite(sprites);
    }

    /**
     * Keeps the ring alive at a new position; used by the caster's aiming preview.
     */
    public void holdAt(Vec3 pos) {
        this.held = true;
        this.setPos(pos.x, pos.y, pos.z);
    }

    public void setRadius(float radius) {
        this.radius = radius;
    }

    /**
     * Lets a held ring fade out on its own.
     */
    public void release() {
        this.held = false;
        this.lifetime = this.age + FADE_OUT;
    }

    @Override
    public void tick() {
        this.xo = this.x;
        this.yo = this.y;
        this.zo = this.z;
        this.oRoll = this.roll;
        this.roll += SPIN;
        if (this.held) {
            this.age = Math.min(this.age + 1, FADE_IN);
        } else if (this.age++ >= this.lifetime) {
            this.remove();
        }
    }

    private float fade(float partialTick) {
        float age = this.age + partialTick;
        float in = Mth.clamp(age / FADE_IN, 0f, 1f);
        float out = this.held ? 1f : Mth.clamp((this.lifetime - age) / FADE_OUT, 0f, 1f);
        return Math.min(in, out);
    }

    @Override
    public float getQuadSize(float partialTick) {
        float grow = Mth.clamp((this.age + partialTick) / FADE_IN, 0f, 1f);
        return this.radius * (0.85f + 0.15f * grow);
    }

    @Override
    public void render(@NotNull VertexConsumer buffer, Camera camera, float partialTick) {
        Vec3 cam = camera.getPosition();
        float px = (float) (Mth.lerp(partialTick, this.xo, this.x) - cam.x());
        float py = (float) (Mth.lerp(partialTick, this.yo, this.y) - cam.y()) + 0.06f;
        float pz = (float) (Mth.lerp(partialTick, this.zo, this.z) - cam.z());
        float angle = Mth.lerp(partialTick, this.oRoll, this.roll);
        float size = this.getQuadSize(partialTick);
        float cos = Mth.cos(angle) * size;
        float sin = Mth.sin(angle) * size;
        this.alpha = this.fade(partialTick);

        float[] xs = new float[4];
        float[] zs = new float[4];
        float[][] corners = {{-1, -1}, {-1, 1}, {1, 1}, {1, -1}};
        for (int i = 0; i < 4; i++) {
            xs[i] = px + corners[i][0] * cos - corners[i][1] * sin;
            zs[i] = pz + corners[i][0] * sin + corners[i][1] * cos;
        }
        float u0 = this.getU0();
        float u1 = this.getU1();
        float v0 = this.getV0();
        float v1 = this.getV1();
        int light = LightTexture.FULL_BRIGHT;
        // Both faces, so the ring reads from above and below.
        vertex(buffer, xs[0], py, zs[0], u0, v0, light);
        vertex(buffer, xs[1], py, zs[1], u0, v1, light);
        vertex(buffer, xs[2], py, zs[2], u1, v1, light);
        vertex(buffer, xs[3], py, zs[3], u1, v0, light);
        vertex(buffer, xs[3], py, zs[3], u1, v0, light);
        vertex(buffer, xs[2], py, zs[2], u1, v1, light);
        vertex(buffer, xs[1], py, zs[1], u0, v1, light);
        vertex(buffer, xs[0], py, zs[0], u0, v0, light);
    }

    private void vertex(VertexConsumer buffer, float x, float y, float z, float u, float v, int light) {
        buffer.addVertex(x, y, z).setUv(u, v).setColor(this.rCol, this.gCol, this.bCol, this.alpha).setLight(light);
    }

    @Override
    public @NotNull AABB getRenderBoundingBox(float partialTicks) {
        return AABB.INFINITE;
    }

    @Override
    public @NotNull ParticleRenderType getRenderType() {
        return ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT;
    }

    @Override
    protected int getLightColor(float partialTick) {
        return LightTexture.FULL_BRIGHT;
    }

    @OnlyIn(Dist.CLIENT)
    public static class Provider implements ParticleProvider<ShrinkEarthRingParticleOptions> {
        private final SpriteSet sprites;

        public Provider(SpriteSet sprites) {
            this.sprites = sprites;
        }

        public Particle createParticle(@NotNull ShrinkEarthRingParticleOptions options, @NotNull ClientLevel level, double x, double y, double z, double dx, double dy, double dz) {
            return new ShrinkEarthRingParticle(level, x, y, z, this.sprites, options);
        }
    }
}
