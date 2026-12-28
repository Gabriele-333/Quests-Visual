package net.gabriele333.gabrielequests.client.entity;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.jetbrains.annotations.Nullable;

/**
 * A {@link MultiBufferSource} that draws nothing and only records where the vertices pushed
 * into it land. Rendering an entity through it measures the model the way its renderer really
 * draws it - which for a good share of modded entities has little to do with the bounding box:
 * the Atlantis submarine is a 1.6-block cube that renders a 3.6-block hull, half a block below
 * its origin. Framing on the box blew it up to twice the size of its image.
 *
 * <p>Vertices arrive already transformed by the pose stack the renderer was handed (that is
 * how both {@code ModelPart} and GeckoLib emit them), so the extent comes out in whatever
 * space the caller set up. Line geometry is left out: it is only ever the debug hitbox
 * (F3+B), which would otherwise make the framing depend on a debug toggle.</p>
 */
final class ModelBounds implements MultiBufferSource {

    private float minX = Float.POSITIVE_INFINITY;
    private float minY = Float.POSITIVE_INFINITY;
    private float minZ = Float.POSITIVE_INFINITY;
    private float maxX = Float.NEGATIVE_INFINITY;
    private float maxY = Float.NEGATIVE_INFINITY;
    private float maxZ = Float.NEGATIVE_INFINITY;

    private final VertexConsumer recorder = new Sink(true);
    private final VertexConsumer ignored = new Sink(false);

    @Override
    public VertexConsumer getBuffer(RenderType type) {
        VertexFormat.Mode mode = type.mode();
        boolean lines = mode == VertexFormat.Mode.LINES || mode == VertexFormat.Mode.LINE_STRIP
                || mode == VertexFormat.Mode.DEBUG_LINES || mode == VertexFormat.Mode.DEBUG_LINE_STRIP;
        return lines ? ignored : recorder;
    }

    /** {@code {minX, minY, minZ, maxX, maxY, maxZ}}, or {@code null} if nothing was drawn. */
    @Nullable
    float[] bounds() {
        if (minX > maxX) {
            return null;
        }
        return new float[]{minX, minY, minZ, maxX, maxY, maxZ};
    }

    private final class Sink implements VertexConsumer {

        private final boolean record;

        Sink(boolean record) {
            this.record = record;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (record && Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z)) {
                minX = Math.min(minX, x);
                minY = Math.min(minY, y);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxY = Math.max(maxY, y);
                maxZ = Math.max(maxZ, z);
            }
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float normalX, float normalY, float normalZ) {
            return this;
        }
    }
}
