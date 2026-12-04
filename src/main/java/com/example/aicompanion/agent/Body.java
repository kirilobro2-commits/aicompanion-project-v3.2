package com.example.aicompanion.agent;

import com.example.aicompanion.ai.CompanionConfig;
import com.example.aicompanion.entity.CompanionEntity;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.List;
import java.util.Optional;

/**
 * «Руки и голова» компаньона. Ему не дают готовых «пойти туда / посмотреть сюда» от ИИ-целей NPC:
 * тело управляется как у игрока — мышью (куда повёрнута голова, ЛКМ) и клавишами (W A S D, пробел,
 * бег, приседание). Всё, что задал Gemini, выполняется каждый тик, а поворот головы плавный и
 * ограничен по скорости, как у человека с мышкой.
 */
public class Body {
    private final CompanionEntity mob;
    private long now;

    // ---- мышь: куда смотрим
    private boolean hasLook;
    private long lookExpire;
    private float tYaw, tPitch;
    private Entity lookEntity;

    // ---- клавиатура
    private boolean fwd, back, left, right, jump, sprint, sneak;
    private long keysUntil;
    private boolean autoSprint;   // бег автопилота (ставит Agent каждый тик)

    // ---- ЛКМ
    private long attackUntil;
    private long nextSwing;

    public Body(CompanionEntity mob) { this.mob = mob; }

    // ================================================================ команды

    /** Куда смотреть, абсолютные углы (yaw: 0 юг, 90 запад, 180 север, -90 восток; pitch: -90 вверх, +90 вниз). */
    public void lookAngles(float yaw, float pitch) {
        lookEntity = null;
        hasLook = true;
        lookExpire = Long.MAX_VALUE;
        tYaw = MathHelper.wrapDegrees(yaw);
        tPitch = MathHelper.clamp(pitch, -90f, 90f);
    }

    public void lookAt(double x, double y, double z) {
        float[] a = anglesTo(new Vec3d(x, y, z));
        lookAngles(a[0], a[1]);
    }

    /** Голова сама следит за существом, пока оно живо. */
    public void lookAtEntity(Entity e) {
        lookEntity = e;
        hasLook = true;
        lookExpire = Long.MAX_VALUE;
    }

    public void clearLook() {
        hasLook = false;
        lookEntity = null;
    }

    /** Короткий «взгляд по делу» для готовых действий (добыча, стройка): сам гаснет через полсекунды. */
    public void aim(double x, double y, double z) {
        float[] a = anglesTo(new Vec3d(x, y, z));
        lookEntity = null;
        hasLook = true;
        lookExpire = now + 10;
        tYaw = a[0];
        tPitch = a[1];
    }

    public void aimEntity(Entity e) {
        lookEntity = e;
        hasLook = true;
        lookExpire = now + 10;
    }

    public void setKeys(boolean f, boolean b, boolean l, boolean r, boolean j, boolean sp, boolean sn, int ticks) {
        fwd = f; back = b; left = l; right = r; jump = j; sprint = sp; sneak = sn;
        keysUntil = now + Math.max(1, ticks);
    }

    public void setAutoSprint(boolean v) { autoSprint = v; }

    public void releaseKeys() {
        fwd = back = left = right = jump = sprint = sneak = false;
        keysUntil = 0;
    }

    public void attackFor(int ticks) { attackUntil = now + Math.max(1, ticks); }
    public void stopAttack() { attackUntil = 0; }
    public boolean attackHeld() { return now < attackUntil; }

    public void releaseAll() {
        releaseKeys();
        stopAttack();
        clearLook();
        mob.setSneaking(false);
        mob.setSprinting(false);
    }

    // ================================================================ состояние

    public boolean manualMove() { return now < keysUntil && (fwd || back || left || right); }

    public Vec3d lookVec() { return Vec3d.fromPolar(mob.getPitch(), mob.getHeadYaw()); }

    /** Углы (yaw, pitch), на которые надо повернуть голову, чтобы смотреть в точку. */
    public float[] anglesTo(Vec3d p) {
        Vec3d to = p.subtract(mob.getEyePos());
        double hor = Math.sqrt(to.x * to.x + to.z * to.z);
        float yaw = (float) (Math.atan2(to.z, to.x) * 57.29577951308232) - 90f;
        float pitch = (float) (-(Math.atan2(to.y, hor) * 57.29577951308232));
        return new float[]{MathHelper.wrapDegrees(yaw), pitch};
    }

    public JsonObject describe() {
        JsonObject o = new JsonObject();
        JsonArray keys = new JsonArray();
        if (now < keysUntil) {
            if (fwd) keys.add("forward");
            if (back) keys.add("back");
            if (left) keys.add("left");
            if (right) keys.add("right");
            if (jump) keys.add("jump");
            if (sprint) keys.add("sprint");
            if (sneak) keys.add("sneak");
        }
        o.add("keys_held", keys);
        o.addProperty("attack_held", attackHeld());
        o.addProperty("head_yaw", Math.round(mob.getHeadYaw()));
        o.addProperty("head_pitch", Math.round(mob.getPitch()));
        if (hasLook) {
            if (lookEntity != null) {
                o.addProperty("tracking", net.minecraft.registry.Registries.ENTITY_TYPE.getId(lookEntity.getType()).getPath());
            } else {
                o.addProperty("look_target_yaw", Math.round(tYaw));
                o.addProperty("look_target_pitch", Math.round(tPitch));
            }
        }
        return o;
    }

    // ================================================================ тик

    public void tick(long tick) {
        now = tick;
        tickLook();
        boolean keysOn = now < keysUntil;
        mob.setSneaking(keysOn && sneak);
        if (!manualMove() && !autoSprint && mob.isSprinting()) mob.setSprinting(false);
        if (keysOn && jump && (mob.isOnGround() || mob.isTouchingWater() || mob.isInLava())) {
            mob.getJumpControl().setActive();
        }
        if (!keysOn && (fwd || back || left || right || jump || sprint || sneak)) {
            fwd = back = left = right = jump = sprint = sneak = false;
        }
    }

    /** Вызывается из MoveControl сущности: клавиши W A S D вместо автопилота. */
    public void applyManual() {
        float f = (fwd ? 1f : 0f) - (back ? 1f : 0f);
        float s = (left ? 1f : 0f) - (right ? 1f : 0f);
        boolean spr = sprint && f > 0 && !sneak;
        mob.setSprinting(spr);
        float mul = sneak ? 0.3f : (spr ? 1.3f : 1.0f);
        mob.setMovementSpeed((float) mob.getAttributeValue(EntityAttributes.GENERIC_MOVEMENT_SPEED) * mul);
        mob.setForwardSpeed(f);
        mob.setSidewaysSpeed(s);
    }

    private void tickLook() {
        if (hasLook && now > lookExpire) { hasLook = false; lookEntity = null; }
        if (lookEntity != null) {
            if (!lookEntity.isAlive() || lookEntity.isRemoved()) {
                lookEntity = null;
                hasLook = false;
            } else {
                Vec3d p = lookEntity instanceof LivingEntity le ? le.getEyePos() : lookEntity.getBoundingBox().getCenter();
                float[] a = anglesTo(p);
                tYaw = a[0];
                tPitch = a[1];
            }
        }
        float maxStep = Math.max(2f, CompanionConfig.get().maxTurnPerTick);
        float head = mob.getHeadYaw();
        if (!hasLook) {
            // как у игрока: взгляд идёт вслед за корпусом
            if (Math.abs(MathHelper.wrapDegrees(mob.getYaw() - head)) > 0.5f) {
                mob.setHeadYaw(stepAngle(head, mob.getYaw(), 12f));
            }
            return;
        }
        mob.setPitch(MathHelper.clamp(stepAngle(mob.getPitch(), tPitch, maxStep), -90f, 90f));
        boolean autopilot = !manualMove() && !mob.getNavigation().isIdle();
        if (autopilot) {
            // корпус ведёт автопилот (идёт по маршруту), голова может смотреть в сторону
            float body = mob.getYaw();
            float want = body + MathHelper.clamp(MathHelper.wrapDegrees(tYaw - body), -70f, 70f);
            mob.setHeadYaw(stepAngle(head, want, maxStep));
        } else {
            float ny = stepAngle(head, tYaw, maxStep);
            mob.setYaw(ny);
            mob.setHeadYaw(ny);
            mob.setBodyYaw(ny);
        }
    }

    private static float stepAngle(float cur, float target, float max) {
        float d = MathHelper.wrapDegrees(target - cur);
        float ad = Math.abs(d);
        float step = Math.max(Math.min(ad * 0.5f, max), Math.min(ad, 2f));
        return cur + Math.signum(d) * step;
    }

    // ================================================================ прицел

    /** Живое существо под прицелом в пределах досягаемости (игроков не бьёт), стены учитываются. */
    public Entity entityAtCrosshair(double reach) {
        Vec3d eye = mob.getEyePos();
        Vec3d end = eye.add(lookVec().multiply(reach));
        Entity best = null;
        double bd = reach + 1;
        List<Entity> list = mob.getWorld().getOtherEntities(mob, new Box(eye, end).expand(1.0),
                x -> x instanceof LivingEntity && !(x instanceof PlayerEntity) && x.isAlive());
        for (Entity e : list) {
            Box b = e.getBoundingBox().expand(e.getTargetingMargin());
            Optional<Vec3d> o = b.raycast(eye, end);
            double d;
            if (o.isPresent()) d = eye.distanceTo(o.get());
            else if (b.contains(eye)) d = 0;
            else continue;
            if (d < bd) { bd = d; best = e; }
        }
        if (best == null) return null;
        BlockHitResult bh = mob.getWorld().raycast(new RaycastContext(eye, end,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mob));
        if (bh.getType() == HitResult.Type.BLOCK && eye.distanceTo(bh.getPos()) < bd) return null;
        return best;
    }

    /** Блок под прицелом в пределах досягаемости рук или null. */
    public BlockHitResult blockAtCrosshair(double reach) {
        Vec3d eye = mob.getEyePos();
        Vec3d end = eye.add(lookVec().multiply(reach));
        BlockHitResult bh = mob.getWorld().raycast(new RaycastContext(eye, end,
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, mob));
        return bh.getType() == HitResult.Type.BLOCK ? bh : null;
    }

    /** Удар по существу, как ЛКМ: с задержкой между ударами, лучшее оружие берёт в руку. */
    public boolean swing(Entity target) {
        if (now < nextSwing) return false;
        mob.equipBestWeapon();
        mob.swingHand(Hand.MAIN_HAND);
        boolean ok = mob.tryAttack(target);
        nextSwing = now + 10;
        return ok;
    }
}
