package it.maceindicator;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Mace Indicator - Minecraft 26.3, Fabric, SOLO CLIENT.
 *
 * Con la Mace in mano disegna nel mondo una linea 3D tra te e il player piu' vicino:
 *   ROSSA = fuori portata, VERDE = a portata (a terra o in aria non importa).
 *
 * Attivazione/disattivazione: tasto K (cambiabile in Opzioni > Controlli > Mace Indicator).
 * Impostazioni salvate in config/maceindicator.properties.
 *
 * Ottimizzazioni: la ricerca del bersaglio gira a 20 Hz (non a ogni frame) con distanze al
 * quadrato; per frame si fa solo l'interpolazione di 2 posizioni e 1 quad (8 vertici) che
 * guarda sempre la camera; nessuna allocazione nel rendering; se la mod e' spenta o non hai
 * la Mace in mano non viene fatto alcun calcolo.
 */
public class MaceIndicatorClient implements ClientModInitializer {

    private static final double LINE_HEIGHT = 0.9;  // altezza della linea dai piedi (petto)

    private static final int RED = ARGB.color(230, 255, 48, 48);
    private static final int GREEN = ARGB.color(230, 48, 255, 48);

    private static final Component MSG_ON =
            Component.literal("Mace Indicator: ATTIVO").withStyle(ChatFormatting.GREEN);
    private static final Component MSG_OFF =
            Component.literal("Mace Indicator: DISATTIVATO").withStyle(ChatFormatting.RED);

    // ---- impostazioni (caricate da config/maceindicator.properties) ----
    private static boolean enabled = true;
    private static double attackRange = 3.0;     // portata melee (blocchi)
    private static double searchRadius = 16.0;   // raggio ricerca player (blocchi)
    private static double lineWidth = 0.06;      // spessore linea (blocchi)
    private static double attackRangeSq = 9.0;
    private static double searchRadiusSq = 256.0;
    private static double halfWidth = 0.03;

    private static KeyMapping toggleKey;

    // ---- stato per-tick (thread client) ----
    private static AbstractClientPlayer target = null;
    private static boolean inRange = false;

    // ---- stato per-frame (thread client) ----
    private static boolean hasLine = false;
    private static double wx0, wy0, wz0, wx1, wy1, wz1;   // estremi della linea (mondo)
    private static int lineColor = RED;
    private static final float[] QUAD = new float[12];    // 4 vertici riutilizzati

    @Override
    public void onInitializeClient() {
        loadConfig();

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.maceindicator.toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_K,
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("maceindicator", "main"))));

        ClientTickEvents.END_CLIENT_TICK.register(MaceIndicatorClient::onTick);
        LevelExtractionEvents.END_EXTRACTION.register(MaceIndicatorClient::onExtract);
        LevelRenderEvents.BEFORE_TRANSLUCENT_TERRAIN.register(MaceIndicatorClient::onRender);
    }

    // ------------------------------------------------------------ tick (20 Hz)

    private static void onTick(Minecraft mc) {
        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            saveConfig();
            mc.gui.hud.setOverlayMessage(enabled ? MSG_ON : MSG_OFF, false);
        }

        target = null;
        inRange = false;

        LocalPlayer me = mc.player;
        if (!enabled || me == null || mc.level == null || !me.getMainHandItem().is(Items.MACE)) return;

        double ex = me.getX(), ey = me.getEyeY(), ez = me.getZ();
        double best = searchRadiusSq;
        AbstractClientPlayer found = null;

        for (AbstractClientPlayer p : mc.level.players()) {
            if (p == me || p.isSpectator() || !p.isAlive()) continue;
            AABB b = p.getBoundingBox();
            // distanza al quadrato dall'occhio al punto piu' vicino della hitbox (come il reach vanilla)
            double dx = Math.max(Math.max(b.minX - ex, ex - b.maxX), 0.0);
            double dy = Math.max(Math.max(b.minY - ey, ey - b.maxY), 0.0);
            double dz = Math.max(Math.max(b.minZ - ez, ez - b.maxZ), 0.0);
            double d = dx * dx + dy * dy + dz * dz;
            if (d <= best) {
                best = d;
                found = p;
            }
        }

        target = found;
        inRange = found != null && best <= attackRangeSq;
    }

    // ------------------------------------------------------------ frame: posizioni interpolate

    private static void onExtract(LevelExtractionContext ctx) {
        AbstractClientPlayer t = target;
        LocalPlayer me = Minecraft.getInstance().player;
        if (t == null || me == null || t.isRemoved()) {
            hasLine = false;
            return;
        }
        float pt = ctx.deltaTracker().getGameTimeDeltaPartialTick(false);
        Vec3 a = me.getPosition(pt);
        Vec3 b = t.getPosition(pt);
        wx0 = a.x; wy0 = a.y + LINE_HEIGHT; wz0 = a.z;
        wx1 = b.x; wy1 = b.y + LINE_HEIGHT; wz1 = b.z;
        lineColor = inRange ? GREEN : RED;
        hasLine = true;
    }

    // ------------------------------------------------------------ frame: linea 3D

    private static void onRender(LevelRenderContext context) {
        if (!hasLine) return;

        Vec3 cam = context.levelState().cameraRenderState.pos;
        // coordinate relative alla camera (piu' precise lontano dall'origine)
        double ax = wx0 - cam.x, ay = wy0 - cam.y, az = wz0 - cam.z;
        double bx = wx1 - cam.x, by = wy1 - cam.y, bz = wz1 - cam.z;

        double dx = bx - ax, dy = by - ay, dz = bz - az;
        double mx = (ax + bx) * 0.5, my = (ay + by) * 0.5, mz = (az + bz) * 0.5;

        // lato del nastro = direzione x vettore camera->centro: il quad guarda sempre la camera
        double sx = dy * mz - dz * my;
        double sy = dz * mx - dx * mz;
        double sz = dx * my - dy * mx;
        double len = Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (len < 1.0E-6) return;
        double k = halfWidth / len;
        sx *= k; sy *= k; sz *= k;

        float[] q = QUAD;
        q[0] = (float) (ax - sx);  q[1] = (float) (ay - sy);  q[2] = (float) (az - sz);
        q[3] = (float) (ax + sx);  q[4] = (float) (ay + sy);  q[5] = (float) (az + sz);
        q[6] = (float) (bx + sx);  q[7] = (float) (by + sy);  q[8] = (float) (bz + sz);
        q[9] = (float) (bx - sx);  q[10] = (float) (by - sy); q[11] = (float) (bz - sz);

        PoseStack ps = context.poseStack();
        ps.pushPose();
        context.submitNodeCollector().submitCustomGeometry(ps, RenderTypes.debugFilledBox(),
                MaceIndicatorClient::emitQuad);
        ps.popPose();
    }

    /** Un solo quad emesso in entrambi i versi (visibile anche se il render type fa culling). */
    private static void emitQuad(PoseStack.Pose pose, VertexConsumer buf) {
        float[] q = QUAD;
        int c = lineColor;
        for (int i = 0; i < 4; i++) {
            buf.addVertex(pose, q[i * 3], q[i * 3 + 1], q[i * 3 + 2]).setColor(c);
        }
        for (int i = 3; i >= 0; i--) {
            buf.addVertex(pose, q[i * 3], q[i * 3 + 1], q[i * 3 + 2]).setColor(c);
        }
    }

    // ------------------------------------------------------------ configurazione

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("maceindicator.properties");
    }

    private static void loadConfig() {
        Properties p = new Properties();
        Path file = configFile();
        boolean exists = Files.isRegularFile(file);
        if (exists) {
            try (Reader r = Files.newBufferedReader(file)) {
                p.load(r);
            } catch (IOException | RuntimeException ignored) {
                // file illeggibile: si usano i valori di default
            }
        }
        enabled = Boolean.parseBoolean(p.getProperty("enabled", "true").trim());
        attackRange = number(p, "attackRange", 3.0, 1.0, 8.0);
        searchRadius = number(p, "searchRadius", 16.0, 4.0, 64.0);
        lineWidth = number(p, "lineWidth", 0.06, 0.01, 0.5);
        attackRangeSq = attackRange * attackRange;
        searchRadiusSq = searchRadius * searchRadius;
        halfWidth = lineWidth * 0.5;
        if (!exists) saveConfig();
    }

    private static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("enabled", Boolean.toString(enabled));
        p.setProperty("attackRange", Double.toString(attackRange));
        p.setProperty("searchRadius", Double.toString(searchRadius));
        p.setProperty("lineWidth", Double.toString(lineWidth));
        try (Writer w = Files.newBufferedWriter(configFile())) {
            p.store(w, "Mace Indicator | enabled: true/false | attackRange, searchRadius, lineWidth: in blocchi");
        } catch (IOException ignored) {
            // non e' grave: la mod funziona lo stesso
        }
    }

    private static double number(Properties p, String key, double def, double min, double max) {
        try {
            double v = Double.parseDouble(p.getProperty(key, Double.toString(def)).trim());
            return Math.min(max, Math.max(min, v));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
