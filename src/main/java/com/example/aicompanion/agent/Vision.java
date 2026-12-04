package com.example.aicompanion.agent;

import com.example.aicompanion.ai.CompanionConfig;
import com.example.aicompanion.entity.CompanionEntity;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.block.BlockState;
import net.minecraft.entity.mob.Angerable;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

import java.util.*;

/**
 * Зрение компаньона — «глаза обычного игрока», работает КАЖДЫЙ тик (20 раз в секунду):
 *  - из глаз строится настоящий кадр от первого лица (перспектива, поле зрения как в настройках игры):
 *    для каждого пикселя пускается луч, цвет берётся с первого видимого блока/существа, с освещением и дымкой;
 *    сквозь стены не видно, всё что за спиной или вне поля зрения — не видно;
 *  - кадр рисуется по частям (raysPerTick лучей за тик), готовый кадр уходит в Gemini как картинка;
 *  - те же лучи наполняют текстовое описание: из чего состоит картина, какие руды/брёвна/вода видны;
 *  - каждый тик пишется лента событий: кто появился/пропал из виду, получен урон, что увидел нового;
 *  - увиденное помнится 5 секунд, дальше Gemini ведёт долгую память сам (notes).
 */
public class Vision {
    static final long MEMORY_TICKS = 100;
    private static final Vec3d UP = new Vec3d(0, 1, 0);

    private final CompanionEntity mob;
    private final EventLog log;

    // кадр
    private int W = 0, H = 0;
    private int[] buf = new int[0];
    private int[] done = null;
    private int cursor = 0;
    private long frames = 0;
    private Vec3d camEye = Vec3d.ZERO, camF = UP, camR = UP, camU = UP;
    private double tanH, tanV, range;
    private int skyRgb;
    private final List<Entity> frameEnts = new ArrayList<>();

    // сводка по кадру
    private int sweepRays = 0, sweepOpen = 0;
    private final Map<String, Integer> sweepAcc = new HashMap<>();
    private Map<String, Integer> lastSummary = new LinkedHashMap<>();
    private int lastOpenPercent = 0;
    private Set<String> lastKeys = new HashSet<>();

    private final Map<BlockPos, Long> seen = new HashMap<>();

    // что под прицелом
    private String lookName = "air";
    private BlockPos lookPos;
    private double lookDist = -1;

    private final Map<UUID, String> known = new HashMap<>();
    private float lastHealth = -1;
    private boolean threat = false;

    public Vision(CompanionEntity mob, EventLog log) {
        this.mob = mob;
        this.log = log;
    }

    // ------------------------------------------------------------ готовый кадр (для Gemini)

    public int[] frame() { return done; }
    public int frameW() { return W; }
    public int frameH() { return H; }
    public long frameCount() { return frames; }

    private double aspect() { return H == 0 ? 16.0 / 9.0 : (double) W / H; }

    // ------------------------------------------------------------ обновление каждый тик

    public void update(ServerWorld w, long tick) {
        CompanionConfig cfg = CompanionConfig.get();
        int cw = Math.max(16, Math.min(320, cfg.frameWidth));
        int ch = Math.max(9, Math.min(180, cfg.frameHeight));
        if (cw != W || ch != H) {
            W = cw;
            H = ch;
            buf = new int[W * H];
            done = null;
            cursor = 0;
        }
        range = Math.max(8, Math.min(96, cfg.viewDistance));
        Vec3d eye = mob.getEyePos();
        float pitch = mob.getPitch();
        float yaw = mob.getHeadYaw();

        // центральный луч — «на что смотрю» (прицел)
        BlockHitResult c = w.raycast(new RaycastContext(eye, eye.add(Vec3d.fromPolar(pitch, yaw).multiply(range)),
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, mob));
        if (c.getType() == HitResult.Type.BLOCK) {
            lookPos = c.getBlockPos();
            lookName = Registries.BLOCK.getId(w.getBlockState(lookPos).getBlock()).getPath();
            lookDist = eye.distanceTo(c.getPos());
        } else {
            lookPos = null;
            lookName = "air";
            lookDist = -1;
        }

        // кадр: за тик рисуем часть пикселей
        int total = W * H;
        if (cursor == 0) beginFrame(w, eye, pitch, yaw);
        int n = Math.min(Math.max(50, cfg.raysPerTick), total - cursor);
        for (int k = 0; k < n; k++) {
            int idx = cursor + k;
            buf[idx] = shade(w, idx % W, idx / W, tick);
        }
        cursor += n;
        if (cursor >= total) {
            done = Arrays.copyOf(buf, total);
            frames++;
            cursor = 0;
            flushSweep(tick, w);
        }

        // забываем старое
        if (tick % 20 == 0) {
            seen.entrySet().removeIf(e -> tick - e.getValue() > MEMORY_TICKS);
        }

        // урон
        float hp = mob.getHealth();
        if (lastHealth >= 0 && hp < lastHealth - 0.01f) {
            threat = true;
            LivingEntity at = mob.getAttacker();
            String who = at == null ? "неизвестно кто" : Registries.ENTITY_TYPE.getId(at.getType()).getPath();
            log.add(tick, "получил урон " + (Math.round((lastHealth - hp) * 10f) / 10f) + " (" + who + "), здоровье " + Math.round(hp));
        }
        lastHealth = hp;

        // кто появился / пропал из поля зрения
        if (tick % 3 == 0) trackEntities(w, tick);
    }

    private void trackEntities(ServerWorld w, long tick) {
        Map<UUID, String> now = new HashMap<>();
        List<LivingEntity> list = w.getEntitiesByClass(LivingEntity.class, mob.getBoundingBox().expand(range),
                e -> e != mob && e.isAlive());
        for (LivingEntity e : list) {
            if (!visible(e)) continue;
            String type = Registries.ENTITY_TYPE.getId(e.getType()).getPath();
            now.put(e.getUuid(), type);
            if (!known.containsKey(e.getUuid())) {
                float[] t = turnTo(e.getEyePos());
                log.add(tick, "в поле зрения появился " + type + " (" + Math.round(mob.distanceTo(e)) + " бл., чтобы навести взгляд: dyaw "
                        + Math.round(t[0]) + ", dpitch " + Math.round(t[1]) + ")");
                if (e instanceof HostileEntity) threat = true;
            }
        }
        for (Map.Entry<UUID, String> k : known.entrySet()) {
            if (!now.containsKey(k.getKey())) log.add(tick, "пропал из виду: " + k.getValue());
        }
        known.clear();
        known.putAll(now);
    }

    // ------------------------------------------------------------ рендер кадра

    private void beginFrame(ServerWorld w, Vec3d eye, float pitch, float yaw) {
        CompanionConfig cfg = CompanionConfig.get();
        camEye = eye;
        camF = Vec3d.fromPolar(pitch, yaw);
        Vec3d r = camF.crossProduct(UP);
        if (r.lengthSquared() < 1e-8) r = new Vec3d(1, 0, 0);
        camR = r.normalize();
        camU = camR.crossProduct(camF).normalize();
        tanV = Math.tan(Math.toRadians(Math.max(30, Math.min(110, cfg.fov)) / 2.0));
        tanH = tanV * aspect();

        // небо
        if (w.getRegistryKey() == World.OVERWORLD) {
            long t = w.getTimeOfDay() % 24000;
            double k;
            if (t <= 12000) k = 1;
            else if (t < 13800) k = 1 - (t - 12000) / 1800.0;
            else if (t < 22200) k = 0;
            else k = (t - 22200) / 1800.0;
            if (w.isRaining()) k *= 0.7;
            skyRgb = mix(0x070812, 0x87ceeb, k);
        } else {
            skyRgb = 0x1c0e0e;
        }

        // существа, которые могут попасть в кадр
        frameEnts.clear();
        List<Entity> list = w.getEntitiesByClass(Entity.class, mob.getBoundingBox().expand(range),
                e -> e != mob && e.isAlive() && !e.isInvisible() && (e instanceof LivingEntity || e instanceof ItemEntity));
        list.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(mob)));
        for (int i = 0; i < list.size() && i < 24; i++) frameEnts.add(list.get(i));
    }

    private int shade(ServerWorld w, int px, int py, long tick) {
        double nx = ((px + 0.5) / W) * 2.0 - 1.0;
        double ny = 1.0 - ((py + 0.5) / H) * 2.0;
        Vec3d d = camF.add(camR.multiply(nx * tanH)).add(camU.multiply(ny * tanV)).normalize();
        Vec3d end = camEye.add(d.multiply(range));
        BlockHitResult h = w.raycast(new RaycastContext(camEye, end,
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.ANY, mob));
        boolean hitBlock = h.getType() == HitResult.Type.BLOCK;
        double bd = hitBlock ? camEye.distanceTo(h.getPos()) : Double.MAX_VALUE;

        Entity he = null;
        double ed = bd;
        for (Entity e : frameEnts) {
            Optional<Vec3d> o = e.getBoundingBox().raycast(camEye, end);
            if (o.isPresent()) {
                double dd = camEye.distanceTo(o.get());
                if (dd < ed) { ed = dd; he = e; }
            }
        }
        sweepRays++;
        if (he != null) {
            return fog(entityRgb(he), ed);
        }
        if (!hitBlock) {
            sweepOpen++;
            return skyRgb;
        }
        BlockPos bp = h.getBlockPos();
        BlockState st = w.getBlockState(bp);
        sweepAcc.merge(Registries.BLOCK.getId(st.getBlock()).getPath(), 1, Integer::sum);
        if (Agent.keyFor(st) != null) seen.put(bp.toImmutable(), tick);

        int rgb = st.getMapColor(w, bp).color;
        if (rgb == 0) rgb = 0x7f7f7f;
        Direction side = h.getSide();
        double face = switch (side) {
            case UP -> 1.0;
            case DOWN -> 0.5;
            case NORTH, SOUTH -> 0.8;
            default -> 0.65;
        };
        int light = w.getLightLevel(bp.offset(side));
        double lum = face * (0.18 + 0.82 * Math.min(15, light) / 15.0);
        return fog(scale(rgb, lum), bd);
    }

    private int fog(int rgb, double dist) {
        double f = Math.min(1.0, dist / range);
        return mix(rgb, skyRgb, f * f * 0.55);
    }

    private int entityRgb(Entity e) {
        if (e instanceof ItemEntity) return 0xffd23f;
        if (e instanceof HostileEntity) return 0xd23a2e;
        if (e instanceof net.minecraft.entity.player.PlayerEntity) return 0x3a6fe0;
        int hsh = Registries.ENTITY_TYPE.getId(e.getType()).getPath().hashCode();
        return mix(0xe8e8e8, 0x8bd16a, ((hsh >>> 3) & 7) / 7.0);
    }

    private static int scale(int rgb, double k) {
        int r = (int) Math.min(255, ((rgb >> 16) & 255) * k);
        int g = (int) Math.min(255, ((rgb >> 8) & 255) * k);
        int b = (int) Math.min(255, (rgb & 255) * k);
        return (r << 16) | (g << 8) | b;
    }

    private static int mix(int a, int b, double t) {
        t = Math.max(0, Math.min(1, t));
        int r = (int) Math.round(((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int g = (int) Math.round(((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int bl = (int) Math.round((a & 255) * (1 - t) + (b & 255) * t);
        return (r << 16) | (g << 8) | bl;
    }

    private void flushSweep(long tick, ServerWorld w) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(sweepAcc.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < es.size() && i < 6; i++) {
            out.put(es.get(i).getKey(), Math.round(100f * es.get(i).getValue() / Math.max(1, sweepRays)));
        }
        lastSummary = out;
        lastOpenPercent = Math.round(100f * sweepOpen / Math.max(1, sweepRays));
        sweepAcc.clear();
        sweepRays = 0;
        sweepOpen = 0;

        // что нового заметил
        Set<String> keys = new HashSet<>();
        for (BlockPos p : seen.keySet()) {
            String k = Agent.keyFor(w.getBlockState(p));
            if (k != null) keys.add(k);
        }
        for (String k : keys) {
            if (!lastKeys.contains(k)) log.add(tick, "заметил в кадре: " + k);
        }
        lastKeys = keys;
    }

    // ------------------------------------------------------------ видимость существ

    private boolean inFov(Entity e) {
        CompanionConfig cfg = CompanionConfig.get();
        Vec3d to = e.getBoundingBox().getCenter().subtract(mob.getEyePos());
        Vec3d f = Vec3d.fromPolar(mob.getPitch(), mob.getHeadYaw());
        Vec3d r = f.crossProduct(UP);
        if (r.lengthSquared() < 1e-8) r = new Vec3d(1, 0, 0);
        r = r.normalize();
        Vec3d u = r.crossProduct(f).normalize();
        double z = to.dotProduct(f);
        if (z <= 0.01) return false;
        double tv = Math.tan(Math.toRadians(Math.max(30, Math.min(110, cfg.fov)) / 2.0));
        double th = tv * aspect();
        return Math.abs(to.dotProduct(r) / z) <= th && Math.abs(to.dotProduct(u) / z) <= tv;
    }

    /** Видит ли компаньон это существо: в поле зрения, в пределах дальности и без стен на пути. */
    public boolean visible(Entity e) {
        if (e == null || e == mob || !e.isAlive()) return false;
        double r = range <= 0 ? CompanionConfig.get().viewDistance : range;
        if (mob.distanceTo(e) > r) return false;
        return inFov(e) && mob.canSee(e);
    }

    /** Ближайшее видимое существо такого типа (для look: {entity: "zombie"}). */
    public Entity nearestVisible(ServerWorld w, String type) {
        List<LivingEntity> list = w.getEntitiesByClass(LivingEntity.class, mob.getBoundingBox().expand(range <= 0 ? 48 : range),
                e -> e != mob && e.isAlive());
        list.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(mob)));
        for (LivingEntity e : list) {
            if (Registries.ENTITY_TYPE.getId(e.getType()).getPath().equals(type) && visible(e)) return e;
        }
        return null;
    }

    /** На сколько градусов (dyaw: + вправо, dpitch: + вниз) повернуть голову, чтобы смотреть в точку. */
    public float[] turnTo(Vec3d p) {
        float[] a = mob.getBody().anglesTo(p);
        return new float[]{MathHelper.wrapDegrees(a[0] - mob.getHeadYaw()), a[1] - mob.getPitch()};
    }

    /** Короткое описание того, что под прицелом (для ленты траектории). */
    public String lookingAt() {
        return lookPos == null ? "ничего (воздух/далеко)" : lookName + " в " + Math.round(lookDist) + " бл.";
    }

    public boolean takeThreat() {
        boolean t = threat;
        threat = false;
        return t;
    }

    /** Бывают ли рядом враги, которых мы НЕ видим (слышим). */
    static boolean aggressive(LivingEntity e) {
        return e instanceof HostileEntity && !(e instanceof Angerable);
    }

    // ------------------------------------------------------------ то, что уходит в Gemini

    public JsonObject toJson(ServerWorld w, long tick) {
        JsonObject out = new JsonObject();
        BlockPos me = mob.getBlockPos();

        JsonObject head = new JsonObject();
        head.addProperty("yaw", Math.round(mob.getHeadYaw()));
        head.addProperty("pitch", Math.round(mob.getPitch()));
        out.add("head", head);

        JsonObject look = new JsonObject();
        look.addProperty("block", lookName);
        if (lookPos != null) {
            look.addProperty("x", lookPos.getX());
            look.addProperty("y", lookPos.getY());
            look.addProperty("z", lookPos.getZ());
            look.addProperty("distance", Math.round(lookDist));
        }
        out.add("looking_at", look);

        JsonObject sum = new JsonObject();
        for (Map.Entry<String, Integer> e : lastSummary.entrySet()) sum.addProperty(e.getKey(), e.getValue());
        sum.addProperty("open_air_or_far", lastOpenPercent);
        out.add("view_percent", sum);

        // интересные блоки, которые реально видны (руды, брёвна, вода/лава, верстак, печь...)
        Map<String, BlockPos> nearest = new HashMap<>();
        Map<String, Double> nd = new HashMap<>();
        Map<String, Integer> cnt = new HashMap<>();
        Iterator<Map.Entry<BlockPos, Long>> it = seen.entrySet().iterator();
        while (it.hasNext()) {
            BlockPos p = it.next().getKey();
            String key = Agent.keyFor(w.getBlockState(p));
            if (key == null) { it.remove(); continue; }
            cnt.merge(key, 1, Integer::sum);
            double d = p.getSquaredDistance(me);
            Double old = nd.get(key);
            if (old == null || d < old) { nd.put(key, d); nearest.put(key, p); }
        }
        JsonObject blocks = new JsonObject();
        for (Map.Entry<String, BlockPos> e : nearest.entrySet()) {
            BlockPos p = e.getValue();
            JsonObject o = new JsonObject();
            o.addProperty("x", p.getX());
            o.addProperty("y", p.getY());
            o.addProperty("z", p.getZ());
            o.addProperty("distance", Math.round(Math.sqrt(nd.get(e.getKey()))));
            o.addProperty("seen_blocks", cnt.get(e.getKey()));
            float[] t = turnTo(Vec3d.ofCenter(p));
            o.addProperty("turn_yaw", Math.round(t[0]));
            o.addProperty("turn_pitch", Math.round(t[1]));
            blocks.add(e.getKey(), o);
        }
        out.add("visible_blocks", blocks);

        // существа, которые видны
        List<LivingEntity> list = w.getEntitiesByClass(LivingEntity.class, mob.getBoundingBox().expand(range <= 0 ? 48 : range),
                e -> e != mob && e.isAlive());
        list.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(mob)));
        JsonArray ents = new JsonArray();
        int hiddenHostile = 0;
        for (LivingEntity e : list) {
            if (visible(e)) {
                if (ents.size() >= 12) continue;
                JsonObject eo = new JsonObject();
                eo.addProperty("type", Registries.ENTITY_TYPE.getId(e.getType()).getPath());
                eo.addProperty("distance", Math.round(e.distanceTo(mob)));
                eo.addProperty("x", e.getBlockX());
                eo.addProperty("y", e.getBlockY());
                eo.addProperty("z", e.getBlockZ());
                float[] t = turnTo(e.getEyePos());
                eo.addProperty("turn_yaw", Math.round(t[0]));
                eo.addProperty("turn_pitch", Math.round(t[1]));
                if (e instanceof HostileEntity) eo.addProperty("hostile", true);
                ents.add(eo);
            } else if (e instanceof HostileEntity && mob.distanceTo(e) <= 8) {
                hiddenHostile++;
            }
        }
        out.add("visible_entities", ents);
        // слух: рычание/шаги рядом, но ты их не видишь (позиции неизвестны)
        out.addProperty("hear_hostile_nearby_not_visible", hiddenHostile);
        return out;
    }
}
