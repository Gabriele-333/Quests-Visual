package net.gabriele333.gabrielequests.client.entity;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import dev.ftb.mods.ftblibrary.icon.Color4I;
import net.gabriele333.gabrielequests.client.DisplayNameTags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.neoforge.entity.PartEntity;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Draws an {@link EntitySpec} as a live 3D entity model in the GUI. The entity is built once
 * from its registered {@link EntityType} in the client level and cached (rebuilt only when
 * the chosen type, speed or the level changes), then rendered every frame with the vanilla
 * {@link EntityRenderDispatcher} - the same path the survival inventory uses for the player,
 * generalised to any entity.
 *
 * <p><b>Animation.</b> So that animated entities actually move (the ender dragon flapping,
 * flying mobs beating their wings, idle breathing, ...), a cached <em>living</em> entity is
 * ticked on a wall-clock schedule before each render, scaled by the spec's speed multiplier
 * (1.0 = real-time, 0 = paused), catch-up capped; the render uses the matching partial tick
 * for smoothness. Ticking runs on the client level, so mob AI ({@code isEffectiveAi} is
 * server-only) and ambient sounds ({@code !isClientSide}) never fire; the entity is pinned at
 * the origin with gravity off each tick so it cannot drift. Non-living entities are not ticked
 * (many self-discard - TNT, arrows, falling blocks); only their age ({@code tickCount}) is
 * advanced, which is the clock GeckoLib and most age-driven renderers animate from - that is
 * what spins the Atlantis submarine's propellers. A living entity whose tick throws falls back
 * to the same age-only animation.</p>
 *
 * <p>Everything is wrapped so that a renderer that throws (some entities need world state a
 * GUI cannot provide) logs once and falls back to a placeholder box instead of breaking the
 * quest screen; an entity type that cannot be created (e.g. the player) degrades the same
 * way.</p>
 *
 * <p><b>Rotation</b> is a rigid yaw/pitch turntable, exactly like the display multiblock and
 * mannequin: body and head share one angle ({@code 180 - yaw}, the 180 turning the front to
 * the camera and the negation matching the multiblock's spin direction) so the model turns as
 * one piece, and the pitch tilts the whole view through the pose quaternion. The angle goes
 * into the current <em>and</em> previous-tick rotation fields and into the dispatcher's yaw
 * argument: living renderers read the body fields, but everything else (boats, minecarts,
 * GeckoLib vehicles) turns by the yaw argument or by {@code lerp(yRotO, yRot)} - and with
 * {@code yRotO} left at 0 the submarine was drawn somewhere between 0 and the wanted angle,
 * a different place every frame as the partial tick moved.</p>
 *
 * <p><b>Framing</b> fits the model as it is actually drawn: at each view angle the entity is
 * rendered once into a {@link ModelBounds} (nothing reaches the screen), and the measured
 * extent is centred and scaled to fill the icon - the same tight per-angle framing the
 * multiblock and structure displays use. The bounding box is no guide for a lot of modded
 * entities (a vehicle's hull can be twice its hitbox), so it is only the fallback for a
 * renderer that draws nothing measurable. The centre of the measured extent is also the
 * pivot of the tilt, so a tilted entity turns in place.</p>
 */
public final class EntityDisplayRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger("GabrieleQuests/QuestsTools");

    /** Fraction of the icon-box height the largest bounding-box axis should span. */
    private static final float TARGET_FILL = 0.82F;
    /** Real-time epoch the animation clock counts ticks from (20 ticks/s at speed 1.0). */
    private static final long START_MS = System.currentTimeMillis();
    /** Cap on ticks advanced per frame, so a long-idle screen never triggers a tick spiral. */
    private static final int MAX_CATCHUP = 8;
    /** Measured view angles kept per entity; more than a page shows, few enough to stay small. */
    private static final int MAX_VIEWS = 32;
    /** Smallest extent framed (one pixel of a block), so an edge-on painting cannot zoom to infinity. */
    private static final float MIN_SPAN = 0.0625F;
    /**
     * Ticks a multipart entity is run for before its first draw, paused displays included: its
     * parts are placed by its tick (and some only switched on by it), so before any tick they all
     * sit in a heap at the origin. A Naga held in place straightens its body only slowly - its
     * tail is still curled into a hook after 60 ticks and lies straight from about 250 (measured
     * with the Twilight Forest's own segment code) - so a shorter warm-up would show it uncurling
     * in front of the reader instead of at rest.
     */
    private static final int MULTIPART_WARMUP_TICKS = 300;
    /**
     * The heading a multipart entity keeps whatever the view angle; the view yaw turns the pose
     * instead (see {@link #draw}). Its parts trail it by physics or follow it through its tick, so
     * turning the entity itself would set its body swinging round after every drag. 180 is the
     * heading a plain display has at yaw 0, so the two kinds of display agree on every angle.
     */
    private static final float MULTIPART_HEADING = 180F;

    /**
     * One display per (entity id, speed) pair - so several icons of the same entity share one
     * instance, but two speeds get their own so each animates at its own rate. Cleared
     * wholesale when the client level changes, because every cached entity holds a reference
     * to the old level.
     */
    private static final Map<String, Display> CACHE = new HashMap<>();

    private static ClientLevel cacheLevel;
    private static boolean loggedRenderError;
    private static boolean loggedTickError;
    private static boolean loggedMeasureError;

    private EntityDisplayRenderer() {
    }

    /** A cached entity plus its animation bookkeeping and its measured extents. */
    private static final class Display {
        @Nullable
        final Entity entity;
        final double speed;
        /** Made of part entities drawn by renderers of their own (Twilight Forest bosses). */
        final boolean multipart;
        boolean warmedUp;
        boolean tick;   // animate by ticking this entity (living only); otherwise just age it
        long animTick;  // (speed-scaled) wall-clock tick the entity has been advanced to
        /**
         * View-space extent per (yaw, pitch), measured once per angle so a still display keeps
         * a still frame while its animation plays (LRU, see {@link #MAX_VIEWS}).
         */
        final Map<Integer, float[]> bounds = new LinkedHashMap<>(16, 0.75F, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, float[]> eldest) {
                return size() > MAX_VIEWS;
            }
        };

        Display(@Nullable Entity entity, double speed) {
            this.entity = entity;
            this.speed = speed;
            this.multipart = entity != null && entity.isMultipartEntity() && entity.getParts() != null;
            this.tick = entity instanceof LivingEntity;
            this.animTick = targetTicks(speed);
        }
    }

    public static void render(GuiGraphics graphics, int x, int y, int w, int h,
                              EntitySpec spec, int yaw, int pitch) {
        Minecraft mc = Minecraft.getInstance();
        Display display = mc.level != null ? display(mc, spec.entityId(), spec.speed()) : null;
        Entity entity = display != null ? display.entity : null;
        if (entity == null) {
            placeholder(graphics, x, y, w, h);
            return;
        }
        try {
            if (display.multipart && !display.warmedUp) {
                warmUp(display);
            }
            // Advance the animation to the current wall-clock time before drawing this frame.
            animate(display);

            // Rigid turntable: body and head aligned so the whole model turns together. Yaw is
            // negated (facing = 180 - yaw) so a drag spins it the same way as the multiblock.
            // A multipart entity keeps one heading and the pose turns instead (spin): the same
            // picture for the entity itself, and its parts turn with it.
            float facing = display.multipart ? MULTIPART_HEADING : 180F - yaw;
            float spin = display.multipart ? yaw : 0F;
            face(entity, facing);

            Quaternionf pose = new Quaternionf().rotateZ((float) Math.PI);
            Quaternionf tilt = new Quaternionf().rotateX((float) Math.toRadians(pitch));
            pose.mul(tilt);
            float partialTick = animPartialTick(display.speed);

            float[] bounds = display.bounds.get(viewKey(yaw, pitch));
            if (bounds == null) {
                bounds = measure(mc, entity, facing, spin, pose, tilt, partialTick);
                display.bounds.put(viewKey(yaw, pitch), bounds);
            }
            renderEntity(graphics, mc, entity, facing, spin, x, y, w, h, bounds, pose, tilt, partialTick);
        } catch (Throwable t) {
            if (!loggedRenderError) {
                loggedRenderError = true;
                LOGGER.error("[GabrieleQuests/QuestsTools] Failed to render display entity {} - using placeholder",
                        spec.serialize(), t);
            }
            placeholder(graphics, x, y, w, h);
        }
    }

    /**
     * Ticks the entity forward to the current (speed-scaled) wall-clock time (idempotent within
     * a frame, so the same entity shown by several icons only advances once). Pins it at the
     * origin with gravity off before each tick so it animates in place instead of falling, and
     * disables ticking for good if it ever throws.
     */
    private static void animate(Display display) {
        Entity entity = display.entity;
        if (entity == null || display.speed <= 0D) {
            return;
        }
        long target = targetTicks(display.speed);
        long steps = Math.min(target - display.animTick, MAX_CATCHUP);
        display.animTick = target;
        if (steps <= 0) {
            return;
        }
        if (display.tick) {
            try {
                for (long i = 0; i < steps; i++) {
                    tickOnce(entity);
                }
                pinAtOrigin(entity);
                return;
            } catch (Throwable t) {
                display.tick = false;
                if (!loggedTickError) {
                    loggedTickError = true;
                    LOGGER.warn("[GabrieleQuests/QuestsTools] Display entity {} cannot be ticked - animating its age only",
                            entity.getType(), t);
                }
            }
        }
        // Not ticked: advance only the age, which is what GeckoLib's animations and most
        // age-driven renderers run on. Calling tick() on these is what would not be safe.
        entity.tickCount += (int) steps;
    }

    /**
     * Runs a multipart entity for {@link #MULTIPART_WARMUP_TICKS} ticks before its first draw,
     * at the heading it keeps, whatever the display's speed. Its parts get placed (and switched
     * on) only by its tick: a Naga's segments activate on the first tick and then straighten out
     * behind the head one tick at a time, and a paused display would otherwise never tick at all
     * and show the head alone. Non-living entities are not ticked here either (see
     * {@link #animate}).
     */
    private static void warmUp(Display display) {
        display.warmedUp = true;
        Entity entity = display.entity;
        if (entity == null || !display.tick) {
            return;
        }
        try {
            face(entity, MULTIPART_HEADING);
            for (int i = 0; i < MULTIPART_WARMUP_TICKS; i++) {
                tickOnce(entity);
            }
            pinAtOrigin(entity);
        } catch (Throwable t) {
            display.tick = false;
            if (!loggedTickError) {
                loggedTickError = true;
                LOGGER.warn("[GabrieleQuests/QuestsTools] Display entity {} cannot be ticked - animating its age only",
                        entity.getType(), t);
            }
        }
    }

    /**
     * One game tick of a living display entity, the way the client level runs one
     * ({@code ClientLevel#tickNonPassenger}): the age goes up first, then {@code tick()}. The age
     * is the level's to advance, not the entity's - calling {@code tick()} alone left it at 0 for
     * good, which froze everything animated from it: the renderer's {@code ageInTicks} (idle
     * swaying, wings, tentacles) and the Hydra's head swing.
     */
    private static void tickOnce(Entity entity) {
        pinAtOrigin(entity);
        entity.tickCount++;
        entity.tick();
        SpawnedLook.afterTick(entity);
    }

    /**
     * Points the entity at {@code facing} in every field a renderer may read it from: the
     * current and previous-tick rotation (so any {@code lerp(yRotO, yRot)} lands exactly on
     * it) and, for a living entity, the body and head too.
     */
    private static void face(Entity entity, float facing) {
        entity.setYRot(facing);
        entity.yRotO = facing;
        entity.setXRot(0F);
        entity.xRotO = 0F;
        if (entity instanceof LivingEntity living) {
            living.yBodyRot = facing;
            living.yBodyRotO = facing;
            living.yHeadRot = facing;
            living.yHeadRotO = facing;
        }
    }

    /** Resets the entity's position, motion and fall state so a tick animates it in place. */
    private static void pinAtOrigin(Entity entity) {
        entity.setDeltaMovement(0D, 0D, 0D);
        entity.setPos(0D, 0D, 0D);
        entity.setOldPosAndRot();
        entity.fallDistance = 0F;
    }

    /**
     * The model's extent in view space - after the turntable tilt, before any GUI scaling, in
     * blocks - as {@code {minX, minY, minZ, maxX, maxY, maxZ}}. Found by drawing the entity
     * once into a {@link ModelBounds} through the same dispatcher call the real draw makes, so
     * it covers whatever the renderer adds on top of the bounding box (oversized models, render
     * offsets, held items, armour). Falls back to the bounding box when nothing measurable was
     * drawn, or when the renderer refuses a buffer source that is not the game's own.
     */
    private static float[] measure(Minecraft mc, Entity entity, float facing, float spin, Quaternionf pose,
                                   Quaternionf cameraTilt, float partialTick) {
        ModelBounds capture = new ModelBounds();
        PoseStack poseStack = new PoseStack();
        poseStack.mulPose(pose);
        try {
            draw(mc.getEntityRenderDispatcher(), entity, facing, spin, poseStack, capture, cameraTilt,
                    partialTick);
        } catch (Throwable t) {
            if (!loggedMeasureError) {
                loggedMeasureError = true;
                LOGGER.warn("[GabrieleQuests/QuestsTools] Could not measure display entity {} - framing on its bounding box",
                        entity.getType(), t);
            }
        }
        float[] measured = capture.bounds();
        return measured != null ? measured : boxBounds(entity, pose);
    }

    /**
     * The old framing, kept as the fallback: a cube of the bounding box's largest side around
     * its centre, seen through the same tilt.
     */
    private static float[] boxBounds(Entity entity, Quaternionf pose) {
        float size = Math.max(entity.getBbHeight(), entity.getBbWidth());
        if (size < 0.1F) {
            size = 1F;
        }
        Vector3f centre = pose.transform(new Vector3f(0F, entity.getBbHeight() / 2F, 0F));
        float r = size / 2F;
        return new float[]{centre.x - r, centre.y - r, centre.z - r,
                centre.x + r, centre.y + r, centre.z + r};
    }

    /**
     * Mirrors {@code InventoryScreen#renderEntityInInventory} (the same path the mannequin
     * uses) but for a generic entity, wrapping the pose / dispatcher state in try/finally so a
     * renderer that throws mid-render cannot leave the GUI pose stack unbalanced, and
     * cancelling FTB's non-uniform icon scaling so the model stays undistorted. The framing is
     * the measured {@code bounds}: their centre goes to the centre of the box, and whichever of
     * their two screen spans is the tighter fit fills {@link #TARGET_FILL} of it.
     */
    private static void renderEntity(GuiGraphics graphics, Minecraft mc, Entity entity, float facing,
                                     float spin, int x, int y, int w, int h, float[] bounds,
                                     Quaternionf pose, Quaternionf cameraTilt, float partialTick) {
        PoseStack poseStack = graphics.pose();
        poseStack.pushPose();
        try {
            // FTB scaled the 1x1 icon box to the image's width x height (non-uniformly for a
            // non-square image), which would squash the 3D model. Read those axis scales back
            // off the pose and cancel them (p/sx, p/sy) so the render is undistorted whatever
            // the image shape; p is the size of one block in GUI pixels. Z uses -p directly
            // because FTB's Z scale is 1 (it only scaled x/y).
            Matrix4f m = poseStack.last().pose();
            float sx = (float) Math.sqrt(m.m00() * m.m00() + m.m01() * m.m01() + m.m02() * m.m02());
            float sy = (float) Math.sqrt(m.m10() * m.m10() + m.m11() * m.m11() + m.m12() * m.m12());
            if (sx < 1e-4F) {
                sx = 1F;
            }
            if (sy < 1e-4F) {
                sy = 1F;
            }
            float spanX = Math.max(bounds[3] - bounds[0], MIN_SPAN);
            float spanY = Math.max(bounds[4] - bounds[1], MIN_SPAN);
            float p = TARGET_FILL * Math.min(w * sx / spanX, h * sy / spanY);
            poseStack.translate(x + w / 2F, y + h / 2F, 50F);
            poseStack.scale(p / sx, p / sy, -p);
            // Move the measured centre onto the box centre in view space, then tilt: the centre
            // of what is drawn is the fixed point, not the entity's origin (its feet), so a
            // tilted model turns in place and a model drawn off its origin (a hull pushed below
            // it) still sits in the middle of the image.
            poseStack.translate(-(bounds[0] + bounds[3]) / 2F, -(bounds[1] + bounds[4]) / 2F,
                    -(bounds[2] + bounds[5]) / 2F);
            poseStack.mulPose(pose);
            Lighting.setupForEntityInInventory();
            draw(mc.getEntityRenderDispatcher(), entity, facing, spin, poseStack, graphics.bufferSource(),
                    cameraTilt, partialTick);
            graphics.flush();
        } finally {
            Lighting.setupFor3DItems();
            poseStack.popPose();
        }
    }

    /**
     * One dispatcher draw of the entity at the origin with the display's camera, no shadow and
     * no name plate - shared by the measuring pass and the real one, so the two see the same
     * thing. {@code facing} is passed as the yaw argument because that is where boats,
     * minecarts and other non-living renderers take their heading from. {@code spin} (degrees)
     * turns the whole drawing about the vertical axis: it carries the view yaw of a multipart
     * entity, whose own heading stays put (see {@link #MULTIPART_HEADING}).
     */
    private static void draw(EntityRenderDispatcher dispatcher, Entity entity, float facing, float spin,
                             PoseStack poseStack, MultiBufferSource buffers,
                             Quaternionf cameraTilt, float partialTick) {
        dispatcher.overrideCameraOrientation(
                cameraTilt.conjugate(new Quaternionf()).rotateY((float) Math.PI));
        dispatcher.setRenderShadow(false);
        poseStack.pushPose();
        try {
            if (spin != 0F) {
                poseStack.mulPose(Axis.YP.rotationDegrees(spin));
            }
            DisplayNameTags.begin(entity);
            RenderSystem.runAsFancy(() -> dispatcher.render(entity, 0D, 0D, 0D, facing, partialTick,
                    poseStack, buffers, LightTexture.FULL_BRIGHT));
            if (entity.isMultipartEntity() && SpawnedLook.drawParts(entity)) {
                drawParts(dispatcher, entity, poseStack, buffers, partialTick);
            }
        } finally {
            poseStack.popPose();
            DisplayNameTags.end();
            dispatcher.setRenderShadow(true);
            dispatcher.overrideCameraOrientation((Quaternionf) null);
        }
    }

    /**
     * Draws the part entities of a multipart entity, each with its own renderer at its place
     * relative to the parent - what the world does for them. Some mods (the Twilight Forest:
     * Hydra heads and necks, Naga segments, the Snow Queen's shield) render parts as entities of
     * their own and add them to the world's render loop themselves; the parent's renderer draws
     * only its own piece, so a display of the parent alone was a headless Hydra and a Naga with
     * no body. Parts are skipped the way the world skips them: an empty box (how those mods switch
     * a part off; the world's range check scales with the box size) or no renderer of their own -
     * a part resolves to its parent's renderer when it has none, and then it is a hitbox the
     * parent already drew, like the ender dragon's.
     */
    private static void drawParts(EntityRenderDispatcher dispatcher, Entity entity, PoseStack poseStack,
                                  MultiBufferSource buffers, float partialTick) {
        PartEntity<?>[] parts = entity.getParts();
        if (parts == null) {
            return;
        }
        EntityRenderer<?> own = dispatcher.getRenderer(entity);
        double ox = Mth.lerp(partialTick, entity.xo, entity.getX());
        double oy = Mth.lerp(partialTick, entity.yo, entity.getY());
        double oz = Mth.lerp(partialTick, entity.zo, entity.getZ());
        for (PartEntity<?> part : parts) {
            if (part == null || part.isRemoved() || part.getBoundingBox().getSize() <= 0D) {
                continue;
            }
            EntityRenderer<?> renderer = dispatcher.getRenderer(part);
            if (renderer == null || renderer == own) {
                continue;
            }
            double dx = Mth.lerp(partialTick, part.xo, part.getX()) - ox;
            double dy = Mth.lerp(partialTick, part.yo, part.getY()) - oy;
            double dz = Mth.lerp(partialTick, part.zo, part.getZ()) - oz;
            float yaw = Mth.lerp(partialTick, part.yRotO, part.getYRot());
            DisplayNameTags.begin(part);
            RenderSystem.runAsFancy(() -> dispatcher.render(part, dx, dy, dz, yaw, partialTick,
                    poseStack, buffers, LightTexture.FULL_BRIGHT));
        }
    }

    /** Cache key of a view angle (yaw 0..359, pitch -89..89). */
    private static int viewKey(int yaw, int pitch) {
        return yaw * 256 + (pitch + 128);
    }

    /** The cached display for this (id, speed), (re)built if absent, removed, or level changed. */
    private static Display display(Minecraft mc, String id, float speed) {
        ClientLevel level = mc.level;
        if (cacheLevel != level) {
            CACHE.clear();
            cacheLevel = level;
        }
        String key = id + "@" + speed;
        Display display = CACHE.get(key);
        if (display == null || (display.entity != null && display.entity.isRemoved())) {
            display = new Display(create(level, id), speed);
            CACHE.put(key, display);
        }
        return display;
    }

    /** Creates a fresh entity of the given type in the level, or {@code null} if it cannot be. */
    @Nullable
    private static Entity create(ClientLevel level, String id) {
        EntityType<?> type = type(id);
        if (type == null) {
            return null;
        }
        try {
            Entity entity = type.create(level);
            if (entity != null) {
                entity.setPos(0D, 0D, 0D);
                entity.setNoGravity(true);
                SpawnedLook.apply(entity);
            }
            return entity;
        } catch (Throwable t) {
            LOGGER.error("[GabrieleQuests/QuestsTools] Could not create display entity {}", id, t);
            return null;
        }
    }

    /** The display name of an entity type ("Allay", ...), or the raw id if unknown. */
    public static Component displayName(String id) {
        EntityType<?> type = type(id);
        return type != null ? type.getDescription() : Component.literal(id);
    }

    /** The entity type's translation key ("entity.minecraft.allay"), or the raw id if unknown. */
    public static String descriptionKey(String id) {
        EntityType<?> type = type(id);
        return type != null ? type.getDescriptionId() : id;
    }

    @Nullable
    private static EntityType<?> type(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        ResourceLocation rl = ResourceLocation.tryParse(id);
        return rl != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(rl).orElse(null) : null;
    }

    /** Whole animation ticks elapsed, scaled by the speed multiplier. */
    private static long targetTicks(double speed) {
        return (long) ((System.currentTimeMillis() - START_MS) * speed / 50.0D);
    }

    /** Fractional part of the current (speed-scaled) tick, for smooth interpolation. */
    private static float animPartialTick(double speed) {
        double ticks = (System.currentTimeMillis() - START_MS) * speed / 50.0D;
        return (float) (ticks - Math.floor(ticks));
    }

    private static void placeholder(GuiGraphics graphics, int x, int y, int w, int h) {
        Color4I.rgb(0x20_20_20).withAlpha(140).draw(graphics, x, y, w, h);
    }
}
