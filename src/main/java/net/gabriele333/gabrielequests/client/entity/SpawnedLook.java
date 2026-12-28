package net.gabriele333.gabrielequests.client.entity;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Gives a display entity the look it would have in a world. A display builds its entity on
 * the client ({@code EntityType#create}), so the entity never goes through the server code that
 * places it - and a few modded entities pick their appearance from synced data that only that
 * code fills in. Left at its defaults such an entity is drawn with the wrong texture or model.
 * Each case here sets that data the way the mod itself does when the entity is placed.
 *
 * <p>Everything is resolved by class name through reflection, so none of these mods is a
 * dependency; a mod that is missing, or that changed the members used, leaves the entity
 * untouched (logged once).</p>
 */
final class SpawnedLook {

    private static final Logger LOGGER = LoggerFactory.getLogger("GabrieleQuests/QuestsTools");

    private static final String STELLARIS_ROCKET = "com.st0x0ef.stellaris.common.entities.vehicles.RocketEntity";
    private static final String STELLARIS_ROCKET_MODEL = "com.st0x0ef.stellaris.client.renderers.entities.vehicle.rocket.RocketModel";
    private static final String STELLARIS_MODEL_UPGRADE = "com.st0x0ef.stellaris.common.vehicle_upgrade.ModelUpgrade";

    private static final String TF_HYDRA = "twilightforest.entity.boss.Hydra";
    private static final String TF_HYDRA_HEAD_CONTAINER = "twilightforest.entity.boss.HydraHeadContainer";
    private static final String TF_HYDRA_PART = "twilightforest.entity.boss.HydraPart";

    private static boolean loggedStellaris;
    private static boolean loggedHydra;
    /** Reflective handles on the Hydra's head code, resolved once; null until then or if it failed. */
    private static HydraAccess hydraAccess;
    private static boolean hydraUnavailable;

    private SpawnedLook() {
    }

    static void apply(Entity entity) {
        if (isA(entity, STELLARIS_ROCKET)) {
            stellarisRocket(entity);
        }
    }

    /**
     * Runs after every tick a display gives its entity (the warm-up ticks included), for the
     * entities whose look is kept up by the server while they live: the client only mirrors it
     * from packets, and a display entity gets none.
     */
    static void afterTick(Entity entity) {
        if (isA(entity, TF_HYDRA)) {
            hydraHeads(entity);
        }
    }

    /**
     * The Twilight Forest Hydra draws only its body, legs and tail; the heads and necks are part
     * entities with renderers of their own. Where they are is server work:
     * {@code HydraHeadContainer#tick} switches the parts of living heads on and the dead ones off
     * (three heads live at first, four are dead), places each head on its neck length and angle
     * ({@code setHeadPosition}) and turns it ({@code setHeadFacing}) only when it is not on the
     * client - the client copies the result from packets and itself only lays the necks between
     * head and body. A display entity gets no packets, so the heads stayed where the constructor
     * left them and all seven parts were switched on. This runs those same steps of the server's
     * tick, in the server's order, after each client tick (which already lays the necks again).
     * Nothing else of the server tick runs: no state changes, so the heads stay idle.
     */
    private static void hydraHeads(Entity hydra) {
        HydraAccess access = hydraAccess(hydra);
        if (access == null) {
            fakeHydraHeads(hydra);
            return;
        }
        try {
            for (Object head : (Object[]) access.heads.get(hydra)) {
                Method toggle = (boolean) access.isActive.invoke(head) ? access.activate : access.deactivate;
                toggle.invoke(access.headEntity.get(head));
                for (Object neck : (Object[]) access.necks.invoke(head)) {
                    toggle.invoke(neck);
                }
                access.setHeadPosition.invoke(head);
                access.setHeadFacing.invoke(head);
                access.setNeckPosition.invoke(head);
            }
        } catch (Throwable t) {
            hydraUnavailable = true;
            hydraAccess = null;
            logHydra(t);
            fakeHydraHeads(hydra);
        }
    }

    /**
     * Whether a display should draw this entity's part entities. Not for a Hydra whose head code
     * could not be reached: its seven heads would all be switched on and sitting where they were
     * built, so {@link #fakeHydraHeads} draws the model's own heads instead.
     */
    static boolean drawParts(Entity entity) {
        return !(hydraUnavailable && isA(entity, TF_HYDRA));
    }

    /**
     * Fallback when the head code cannot be reached: the Hydra's model has heads of its own, which
     * it draws until the entity's first tick ({@code renderFakeHeads}). Keeping that flag on gives
     * a still, three-headed Hydra instead of a headless body.
     */
    private static void fakeHydraHeads(Entity hydra) {
        try {
            hydra.getClass().getField("renderFakeHeads").setBoolean(hydra, true);
        } catch (Throwable ignored) {
            // Nothing left to try: the body alone is drawn.
        }
    }

    private static HydraAccess hydraAccess(Entity hydra) {
        if (hydraAccess != null || hydraUnavailable) {
            return hydraAccess;
        }
        try {
            ClassLoader loader = hydra.getClass().getClassLoader();
            Class<?> hydraClass = Class.forName(TF_HYDRA, false, loader);
            Class<?> container = Class.forName(TF_HYDRA_HEAD_CONTAINER, false, loader);
            Class<?> part = Class.forName(TF_HYDRA_PART, false, loader);
            hydraAccess = new HydraAccess(
                    hydraClass.getField("hc"),
                    container.getField("headEntity"),
                    container.getMethod("getNeckArray"),
                    container.getMethod("isActive"),
                    part.getMethod("activate"),
                    part.getMethod("deactivate"),
                    declared(container, "setHeadPosition"),
                    declared(container, "setHeadFacing"),
                    declared(container, "setNeckPosition"));
        } catch (Throwable t) {
            hydraUnavailable = true;
            logHydra(t);
        }
        return hydraAccess;
    }

    private static Method declared(Class<?> owner, String name) throws NoSuchMethodException {
        Method method = owner.getDeclaredMethod(name);
        method.setAccessible(true);
        return method;
    }

    private static void logHydra(Throwable t) {
        if (!loggedHydra) {
            loggedHydra = true;
            LOGGER.warn("[GabrieleQuests/QuestsTools] Could not place the Twilight Forest Hydra's heads - the display shows its body only",
                    t);
        }
    }

    private record HydraAccess(Field heads, Field headEntity, Method necks, Method isActive,
                               Method activate, Method deactivate, Method setHeadPosition,
                               Method setHeadFacing, Method setNeckPosition) {
    }

    /**
     * Stellaris rockets come in four entity types (tiny, small, normal, big) that share one
     * class, and the skin texture is chosen from the synced {@code DATA_MODEL} string, not from
     * the type: {@code RocketEntity#getFullSkinTexture} swaps the size into the skin path. That
     * string defaults to the basic model, {@code tiny}, and only the server sets it (from the
     * model upgrade in the rocket's inventory). So a normal rocket built here was drawn with
     * the tiny rocket's texture wrapped round the normal rocket's model - its UVs land on the
     * wrong parts and it comes out scrambled and full of holes. The fix is the mod's own: put
     * the size that matches the entity type in {@code MODEL_UPGRADE} and sync it with
     * {@code setModelData()}, which is what the rocket does when its model upgrade changes.
     */
    private static void stellarisRocket(Entity entity) {
        ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        String path = id.getPath();
        if (!path.endsWith("_rocket")) {
            return;
        }
        String size = path.substring(0, path.length() - "_rocket".length());
        try {
            ClassLoader loader = entity.getClass().getClassLoader();
            Class<?> modelClass = Class.forName(STELLARIS_ROCKET_MODEL, false, loader);
            Class<?> upgradeClass = Class.forName(STELLARIS_MODEL_UPGRADE, false, loader);
            Object model = modelClass.getMethod("fromString", String.class).invoke(null, size);
            Constructor<?> upgradeOf = upgradeClass.getConstructor(modelClass);
            Class<?> rocketClass = Class.forName(STELLARIS_ROCKET, false, loader);
            Field upgrade = rocketClass.getField("MODEL_UPGRADE");
            Method sync = rocketClass.getMethod("setModelData");
            upgrade.set(entity, upgradeOf.newInstance(model));
            sync.invoke(entity);
        } catch (Throwable t) {
            if (!loggedStellaris) {
                loggedStellaris = true;
                LOGGER.warn("[GabrieleQuests/QuestsTools] Could not set the model of Stellaris rocket {} - it may show the wrong skin",
                        id, t);
            }
        }
    }

    /** Whether the entity's class is, or extends, the class with this name. */
    private static boolean isA(Entity entity, String className) {
        for (Class<?> c = entity.getClass(); c != null && c != Entity.class; c = c.getSuperclass()) {
            if (c.getName().equals(className)) {
                return true;
            }
        }
        return false;
    }
}
