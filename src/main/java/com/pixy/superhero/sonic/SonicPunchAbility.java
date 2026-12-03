package com.pixy.superhero.sonic;

import com.pixy.superhero.Ability;
import com.pixy.superhero.SonicConfig;
import com.pixy.superhero.SuperheroMod;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.MovementType;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.entity.Entity;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * TARGET_LOCK -> PUNCH_PREPARATION -> SUPERSONIC_DASH -> PUNCH_IMPACT (hit)
 *                                                      \-> MISSED_PUNCH -> TERRAIN_DESTRUCTION
 * -> RECOVERY -> IDLE.  Everything is server-authoritative; every state has a timeout and a global
 * 30 s failsafe, and cleanup() always restores AI / gravity / pose.
 */
public final class SonicPunchAbility implements Ability {

    public enum State {
        IDLE, TARGET_LOCK, PUNCH_PREPARATION, SUPERSONIC_DASH,
        PUNCH_IMPACT, MISSED_PUNCH, TERRAIN_DESTRUCTION, RECOVERY
    }

    private final Map<UUID, Run> runs = new HashMap<>();
    private final Map<UUID, Integer> cooldownUntil = new HashMap<>();

    @Override public String id() { return "sonicpunch"; }

    @Override
    public boolean tryStart(ServerWorld world, LivingEntity attacker, ServerPlayerEntity forced) {
        SonicConfig cfg = SonicConfig.get();
        UUID id = attacker.getUuid();
        if (!attacker.isAlive() || runs.containsKey(id)) return false;
        int now = world.getServer().getTicks();
        Integer cd = cooldownUntil.get(id);
        if (cd != null && cd > now) return false;

        ServerPlayerEntity target = forced != null ? forced : findTarget(world, attacker, cfg);
        if (target == null || target == attacker) return false; // never start without a lock
        Run run = new Run(world, attacker, target);
        runs.put(id, run);
        run.enter(State.TARGET_LOCK);
        return true;
    }

    private static ServerPlayerEntity findTarget(ServerWorld world, LivingEntity attacker, SonicConfig cfg) {
        ServerPlayerEntity best = null;
        double bestDist = cfg.targetingRange * cfg.targetingRange;
        for (ServerPlayerEntity p : world.getPlayers()) {
            if (p == attacker || !p.isAlive() || p.isSpectator()) continue;
            if (cfg.ignoreCreativeAndSpectator && p.isCreative()) continue;
            double d = p.squaredDistanceTo(attacker);
            if (d > bestDist) continue;
            if (cfg.requireLineOfSight && !attacker.canSee(p)) continue;
            best = p;
            bestDist = d;
        }
        return best;
    }

    @Override
    public void tick(MinecraftServer server) {
        if (runs.isEmpty() && cooldownUntil.isEmpty()) return;
        SonicConfig cfg = SonicConfig.get();
        int now = server.getTicks();
        Iterator<Map.Entry<UUID, Run>> it = runs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Run> e = it.next();
            Run r = e.getValue();
            boolean done;
            try {
                done = r.tick();
            } catch (Throwable ex) {
                SuperheroMod.LOGGER.error("Sonic punch crashed, aborting run", ex);
                r.aborted = true;
                done = true;
            }
            if (done) {
                try { r.cleanup(); } catch (Throwable ex) { SuperheroMod.LOGGER.error("cleanup failed", ex); }
                cooldownUntil.put(e.getKey(), now + (r.aborted ? 40 : cfg.cooldownTicks));
                it.remove();
            }
        }
        cooldownUntil.values().removeIf(v -> v <= now);
    }

    @Override
    public void shutdown() {
        for (Run r : runs.values()) {
            try { r.cleanup(); } catch (Throwable ignored) {}
        }
        runs.clear();
        cooldownUntil.clear();
    }

    // ======================================================================
    private static final class Run {
        final ServerWorld world;
        final LivingEntity a;
        final ServerPlayerEntity target;
        final SonicConfig cfg = SonicConfig.get();

        State state = State.IDLE;
        int t, life, budget;
        boolean done, aborted, hit, cleaned;
        boolean aiWasDisabled, gravityWasOff;
        Vec3d dir = Vec3d.ZERO;
        Vec3d impact;           // where the punch ended (null = mid-air, no ground found)
        double travelled, maxTravel;
        TerrainDestroyer destroyer;

        Run(ServerWorld world, LivingEntity a, ServerPlayerEntity target) {
            this.world = world;
            this.a = a;
            this.target = target;
            this.gravityWasOff = a.hasNoGravity();
            if (a instanceof MobEntity m) {
                aiWasDisabled = m.isAiDisabled();
                m.setAiDisabled(true); // our state machine owns movement + rotation
            }
        }

        // ---------------- state entry ----------------
        void enter(State s) {
            state = s;
            t = 0;
            Vec3d p = pos(a);
            float shake = 0f;
            Vec3d fxPos = p;
            switch (s) {
                case TARGET_LOCK -> {
                    a.setNoGravity(true);
                    sound(p, SoundEvents.BLOCK_BEACON_ACTIVATE, 1.2f, 1.9f);
                }
                case PUNCH_PREPARATION -> {
                    a.setPose(EntityPose.CROUCHING); // vanilla forward lean, synced to all clients
                    sound(p, SoundEvents.ENTITY_WARDEN_SONIC_CHARGE, 1.0f, 1.6f);
                }
                case PUNCH_IMPACT -> {
                    fxPos = impact;
                    shake = 1.0f;
                    a.swingHand(Hand.MAIN_HAND);
                    sound(impact, SoundEvents.ENTITY_WARDEN_SONIC_BOOM, 2.0f, 0.9f);
                    sound(impact, SoundEvents.ITEM_MACE_SMASH_GROUND_HEAVY, 2.0f, 0.7f);
                    fx(ParticleTypes.EXPLOSION_EMITTER, impact, 1, 0, 0, 0, 0);
                    fx(ParticleTypes.SONIC_BOOM, impact, 1, 0, 0, 0, 0);
                    fx(ParticleTypes.CLOUD, impact, 25, 0.6, 0.6, 0.6, 0.25);
                }
                case MISSED_PUNCH -> {
                    if (impact != null) fxPos = impact;
                    shake = 1.0f;
                    a.swingHand(Hand.MAIN_HAND);
                    sound(fxPos, SoundEvents.ENTITY_WARDEN_SONIC_BOOM, 2.5f, 0.8f);
                    sound(fxPos, SoundEvents.ITEM_MACE_SMASH_GROUND_HEAVY, 2.5f, 0.6f);
                    fx(ParticleTypes.SONIC_BOOM, fxPos, 1, 0, 0, 0, 0);
                    fx(ParticleTypes.EXPLOSION_EMITTER, fxPos, 1, 0, 0, 0, 0);
                    fx(ParticleTypes.CLOUD, fxPos, 30, 1.0, 0.8, 1.0, 0.3);
                }
                case TERRAIN_DESTRUCTION -> {
                    fxPos = impact;
                    shake = 1.5f;
                    Vec3d c = impact.add(dir.multiply(0.15)).add(0, -0.05, 0);
                    destroyer = new TerrainDestroyer(world, a, BlockPos.ofFloored(c));
                    sound(impact, SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, 3.0f, 0.6f);
                }
                case RECOVERY -> restorePhysics();
                default -> {}
            }
            send(s, fxPos, shake);
        }

        // ---------------- per tick ----------------
        boolean tick() {
            life++;
            if (life > 600 || a.isRemoved() || !a.isAlive()) { aborted = true; return true; }
            budget = cfg.maxParticlesPerTick;
            t++;
            switch (state) {
                case TARGET_LOCK -> tickLock();
                case PUNCH_PREPARATION -> tickPrep();
                case SUPERSONIC_DASH -> tickDash();
                case PUNCH_IMPACT -> {
                    ring(ParticleTypes.CLOUD, impact, t * 1.5, 28);
                    if (t >= 10) enter(State.RECOVERY);
                }
                case MISSED_PUNCH -> {
                    Vec3d at = impact != null ? impact : pos(a);
                    if (t == 3) ring(ParticleTypes.CLOUD, at, 2.5, 28);
                    if (t >= 6) {
                        if (cfg.terrainDestruction && impact != null) enter(State.TERRAIN_DESTRUCTION);
                        else enter(State.RECOVERY);
                    }
                }
                case TERRAIN_DESTRUCTION -> {
                    if (destroyer.tick() || t > 400) enter(State.RECOVERY);
                }
                case RECOVERY -> {
                    if (t >= (aborted ? 2 : 20)) done = true;
                }
                default -> done = true;
            }
            return done;
        }

        void tickLock() {
            if (!targetValid()) { abort(); return; }
            freeze();
            face(eye(a), center(target));
            if (t % 2 == 0) ring(ParticleTypes.ELECTRIC_SPARK, center(target), 1.2, 10);
            if (t >= cfg.lockTicks) enter(State.PUNCH_PREPARATION);
        }

        void tickPrep() {
            if (!targetValid()) { abort(); return; }
            freeze();
            Vec3d to = center(target);
            face(eye(a), to);
            Vec3d h = new Vec3d(to.x - a.getX(), 0, to.z - a.getZ()).normalize();
            if (t <= cfg.prepTicks - 3) a.move(MovementType.SELF, h.multiply(-0.07)); // lean back, then pause
            Vec3d hand = handPos();
            fx(ParticleTypes.ELECTRIC_SPARK, hand, 2, 0.08, 0.08, 0.08, 0.02);
            fx(ParticleTypes.END_ROD, hand, 1, 0.05, 0.05, 0.05, 0.01);
            if (t % 2 == 0) ring(ParticleTypes.CLOUD, pos(a).add(0, 0.3, 0), 1.3, 8);
            if (t >= cfg.prepTicks) startDash();
        }

        void startDash() {
            Vec3d c = center(a);
            Vec3d aim = center(target);          // latest known position; NOT tracked during the dash
            Vec3d d = aim.subtract(c);
            double dist = d.length();
            dir = dist < 1e-4 ? Vec3d.fromPolar(a.getPitch(), a.getYaw()) : d.normalize();
            maxTravel = dist + cfg.overshootDistance;
            travelled = 0;
            a.setPose(EntityPose.SWIMMING);      // horizontal flying pose
            a.setSwimming(true);
            sound(c, SoundEvents.ENTITY_WARDEN_SONIC_BOOM, 1.5f, 1.4f);
            enter(State.SUPERSONIC_DASH);
            face(c, c.add(dir));
        }

        void tickDash() {
            Vec3d c = center(a);
            double step = Math.min(cfg.dashSpeed, maxTravel - travelled);
            Vec3d move = dir.multiply(step);
            boolean blocked = false;
            Vec3d blockPos = null;

            // block probe from the hitbox centre, slightly ahead of the step
            Vec3d probeEnd = c.add(dir.multiply(step + 0.8));
            BlockHitResult br = world.raycast(new RaycastContext(c, probeEnd,
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, a));
            if (br.getType() != HitResult.Type.MISS) {
                blocked = true;
                blockPos = br.getPos();
                double d = Math.max(0, Math.min(step, c.distanceTo(blockPos) - 0.8));
                move = dir.multiply(d);
            }

            // swept hit test: the target must really be inside the path THIS tick (dodging works)
            Box sweep = a.getBoundingBox().stretch(move).expand(cfg.hitRadius);
            boolean hitNow = target.isAlive() && sweep.intersects(target.getBoundingBox());

            a.setVelocity(Vec3d.ZERO);
            a.move(MovementType.SELF, move);
            a.fallDistance = 0;
            travelled += move.length();
            face(center(a), center(a).add(dir));
            trail();

            if (hitNow) {
                hit = true;
                impact = center(target);
                applyHit();
                enter(State.PUNCH_IMPACT);
            } else if (blocked) {
                impact = blockPos;
                enter(State.MISSED_PUNCH);
            } else if (travelled >= maxTravel - 1e-3 || t >= cfg.maxDashTicks) {
                Vec3d end = center(a);
                BlockHitResult ground = world.raycast(new RaycastContext(end, end.add(0, -32, 0),
                        RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, a));
                impact = ground.getType() != HitResult.Type.MISS ? ground.getPos() : null;
                enter(State.MISSED_PUNCH);
            }
        }

        void applyHit() {
            target.damage(world, world.getDamageSources().mobAttack(a), cfg.damage);
            if (target.isAlive()) {
                Vec3d h = new Vec3d(dir.x, 0, dir.z);
                if (h.lengthSquared() < 1e-4) h = new Vec3d(1, 0, 0);
                h = h.normalize();
                target.setVelocity(h.multiply(cfg.knockbackHorizontal).add(0, cfg.knockbackVertical, 0));
                target.velocityModified = true;
                target.networkHandler.sendPacket(new EntityVelocityUpdateS2CPacket(target));
                target.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOWNESS, 20, 1)); // brief stagger
            }
        }

        // ---------------- helpers ----------------
        boolean targetValid() {
            if (target.isRemoved() || !target.isAlive() || target.isSpectator()) return false;
            double r = cfg.targetingRange * 1.25;
            return target.squaredDistanceTo(a) <= r * r;
        }

        void abort() { aborted = true; enter(State.RECOVERY); }

        void freeze() { a.setVelocity(Vec3d.ZERO); a.fallDistance = 0; }

        void restorePhysics() {
            a.setNoGravity(gravityWasOff);
            a.setSwimming(false);
            a.setPose(EntityPose.STANDING);
        }

        void cleanup() {
            if (cleaned) return;
            cleaned = true;
            restorePhysics();
            if (a instanceof MobEntity m) m.setAiDisabled(aiWasDisabled);
            send(State.IDLE, pos(a), 0f);
        }

        void trail() {
            Vec3d p = center(a);
            for (int i = 0; i < 3; i++) {
                Vec3d q = p.subtract(dir.multiply(1.2 * i));
                fx(ParticleTypes.CLOUD, q, 3, 0.3, 0.3, 0.3, 0.02);
                fxVel(ParticleTypes.END_ROD, q, dir.multiply(-1), 0.6);
            }
            fx(ParticleTypes.CRIT, p, 4, 0.4, 0.4, 0.4, 0.2);
            if (t % 3 == 0) fx(ParticleTypes.SONIC_BOOM, p, 1, 0, 0, 0, 0);
        }

        Vec3d handPos() {
            double yaw = Math.toRadians(a.getYaw());
            Vec3d right = new Vec3d(-Math.cos(yaw), 0, -Math.sin(yaw));
            return pos(a).add(right.multiply(0.45)).add(0, 1.1, 0);
        }

        void face(Vec3d from, Vec3d to) {
            double dx = to.x - from.x, dy = to.y - from.y, dz = to.z - from.z;
            double h = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) (MathHelper.atan2(dz, dx) * 57.2957795) - 90f;
            float pitch = (float) -(MathHelper.atan2(dy, h) * 57.2957795);
            a.setYaw(yaw);
            a.setPitch(pitch);
            a.setHeadYaw(yaw);
            a.setBodyYaw(yaw);
        }

        void ring(ParticleEffect type, Vec3d c, double r, int pts) {
            for (int i = 0; i < pts; i++) {
                double ang = Math.PI * 2 * i / pts;
                fx(type, c.add(Math.cos(ang) * r, 0, Math.sin(ang) * r), 1, 0.05, 0.1, 0.05, 0.02);
            }
        }

        void fx(ParticleEffect type, Vec3d at, int n, double dx, double dy, double dz, double speed) {
            if (budget <= 0) return;
            n = Math.min(n, budget);
            budget -= n;
            world.spawnParticles(type, at.x, at.y, at.z, n, dx, dy, dz, speed);
        }

        /** count = 0 makes the offsets a velocity vector (motion-streak look). */
        void fxVel(ParticleEffect type, Vec3d at, Vec3d vel, double speed) {
            if (budget <= 0) return;
            budget--;
            world.spawnParticles(type, at.x, at.y, at.z, 0, vel.x, vel.y, vel.z, speed);
        }

        void sound(Vec3d at, SoundEvent ev, float vol, float pitch) {
            // swap for your own SoundEvent.of(Identifier.of(..)) + sounds.json for a custom punch sound
            world.playSound(null, at.x, at.y, at.z, ev, SoundCategory.HOSTILE, vol, pitch);
        }

        void send(State s, Vec3d at, float intensity) {
            SonicFxPayload payload = new SonicFxPayload(a.getId(), s.ordinal(), at.x, at.y, at.z, intensity);
            for (ServerPlayerEntity p : PlayerLookup.around(world, at, cfg.shakeRange + 32)) {
                if (ServerPlayNetworking.canSend(p, SonicFxPayload.ID)) ServerPlayNetworking.send(p, payload);
            }
        }

        static Vec3d pos(Entity e) { return new Vec3d(e.getX(), e.getY(), e.getZ()); }
        static Vec3d eye(Entity e) { return new Vec3d(e.getX(), e.getEyeY(), e.getZ()); }
        static Vec3d center(Entity e) { return e.getBoundingBox().getCenter(); }
    }
}
