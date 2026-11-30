package com.example.dragonaim;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.IEntityOwnable;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityArrow;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraftforge.event.entity.living.LivingAttackEvent;
import net.minecraftforge.event.entity.living.LivingDamageEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mod(modid = "dragonaim", name = "Dragon Aim", version = "1.0",
        clientSideOnly = true, acceptableRemoteVersions = "*")
public class DragonAim {

    /** Tam khoa toi da: 12 chunk x 16 block = 192 block. */
    private static final double LOCK_RANGE = 12 * 16.0;
    private static final double MAX_ANGLE = 45.0;
    private static final int HOMING_TICKS = 200;
    private static final double MIN_SPEED = 1.5;
    private static final float MIN_DAMAGE = 1.0F;
    /** Goc be toi da moi tick (do). Nho = cong nhe, de hut hon. */
    private static final double TURN_DEGREES = 2.0;
    /** Lech qua goc nay (da bay qua rong) thi thoi duoi, khong quay dau. */
    private static final double GIVE_UP_DEGREES = 60.0;
    /** Gioi han so tick du doan vi tri rong (tranh don dau qua xa khi rong doi huong). */
    private static final double MAX_LEAD_TICKS = 40.0;
    /** Bat de in log goc lech / khoang cach moi tick ra console, dung de chan doan. */
    private static final boolean DEBUG_LOG = false;

    private final KeyBinding toggleKey =
            new KeyBinding("Bat/tat Dragon Aim", Keyboard.KEY_G, "Dragon Aim");

    // volatile: ghi tu luong client, doc tu luong server
    private volatile boolean enabled = true;

    /** Bolt dang bay -> con rong no da khoa. */
    private final Map<EntityArrow, EntityLivingBase> locks = new ConcurrentHashMap<>();

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        ClientRegistry.registerKeyBinding(toggleKey);
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onKey(InputEvent.KeyInputEvent event) {
        if (!toggleKey.isPressed()) {
            return;
        }
        enabled = !enabled;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player != null) {
            mc.player.sendStatusMessage(
                    new TextComponentString("Dragon Aim: " + (enabled ? "BAT" : "TAT")), true);
        }
    }

    /** Khoa muc tieu ngay luc bolt xuat hien tren server noi bo. */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onJoinWorld(EntityJoinWorldEvent event) {
        if (!enabled || event.getWorld().isRemote || !(event.getEntity() instanceof EntityArrow)) {
            return;
        }
        EntityArrow bolt = (EntityArrow) event.getEntity();
        if (bolt.ticksExisted > 0 || !bolt.getClass().getSimpleName().contains("Bolt")
                || !(bolt.shootingEntity instanceof EntityPlayer)) {
            return;
        }
        EntityLivingBase target = findTarget((EntityPlayer) bolt.shootingEntity);
        if (target != null) {
            locks.put(bolt, target);
        }
    }

    /** Rong gan tam ngam nhat, trong tam va khong bi che. */
    private EntityLivingBase findTarget(EntityPlayer player) {
        Vec3d eyes = player.getPositionEyes(1.0F);
        Vec3d look = player.getLook(1.0F);
        EntityLivingBase best = null;
        double bestDot = Math.cos(Math.toRadians(MAX_ANGLE));

        for (Entity entity : player.world.loadedEntityList) {
            if (!isTargetDragon(entity, player)
                    || player.getDistance(entity) > LOCK_RANGE) {
                continue;
            }
            // dot cang lon thi goc lech cang nho
            double dot = look.dotProduct(center(entity).subtract(eyes).normalize());
            if (dot >= bestDot && player.canEntityBeSeen(entity)) {
                best = (EntityLivingBase) entity;
                bestDot = dot;
            }
        }
        return best;
    }

    /** Rong con song (ID ket thuc bang "dragon"), khong phai rong cua nguoi ban. */
    private boolean isTargetDragon(Entity entity, Entity shooter) {
        if (!(entity instanceof EntityLivingBase) || !entity.isEntityAlive()) {
            return false;
        }
        if (entity instanceof IEntityOwnable && shooter != null
                && shooter.getUniqueID().equals(((IEntityOwnable) entity).getOwnerId())) {
            return false;
        }
        return String.valueOf(EntityList.getKey(entity)).endsWith("dragon");
    }

    private Vec3d center(Entity entity) {
        AxisAlignedBB box = entity.getEntityBoundingBox();
        return new Vec3d((box.minX + box.maxX) / 2.0,
                (box.minY + box.maxY) / 2.0,
                (box.minZ + box.maxZ) / 2.0);
    }

    @SubscribeEvent
    public void onWorldTick(TickEvent.WorldTickEvent event) {
        if (event.phase != TickEvent.Phase.START || event.world.isRemote) {
            return;
        }
        Iterator<Map.Entry<EntityArrow, EntityLivingBase>> iterator =
                locks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<EntityArrow, EntityLivingBase> entry = iterator.next();
            EntityArrow bolt = entry.getKey();
            if (bolt.world != event.world) {
                continue;
            }
            EntityLivingBase target = entry.getValue();
            if (!enabled || bolt.isDead || !bolt.isAddedToWorld() || isStuck(bolt)
                    || bolt.ticksExisted > HOMING_TICKS
                    || !target.isEntityAlive() || target.world != bolt.world) {
                bolt.setNoGravity(false);
                iterator.remove();
                continue;
            }
            steer(bolt, target);
        }
    }

    /** Bolt da cam vao khoi thi khong di chuyen nua. */
    private boolean isStuck(EntityArrow bolt) {
        return bolt.ticksExisted > 1
                && bolt.getDistanceSq(bolt.prevPosX, bolt.prevPosY, bolt.prevPosZ) < 1.0E-4;
    }

    /**
     * Xoay huong bay ve phia rong, moi tick toi da TURN_DEGREES.
     * Nham DON DAU (lead prediction) thay vi nham thang vao vi tri hien tai cua rong,
     * de duong bay cong deu tu som, khong quet gat o doan cuoi.
     */
    private void steer(EntityArrow bolt, EntityLivingBase target) {
        Vec3d motion = new Vec3d(bolt.motionX, bolt.motionY, bolt.motionZ);
        Vec3d current = motion.normalize();
        double speed = Math.max(MIN_SPEED, Math.sqrt(motion.dotProduct(motion)));

        Vec3d boltPos = new Vec3d(bolt.posX, bolt.posY, bolt.posZ);
        Vec3d targetPos = center(target);

        // Van toc rong theo tick (block/tick), uoc luong tu vi tri tick truoc
        Vec3d targetVel = new Vec3d(
                target.posX - target.prevPosX,
                target.posY - target.prevPosY,
                target.posZ - target.prevPosZ);

        // Thoi gian du kien toi noi (tick), co gioi han de khong don dau qua xa
        double dist = boltPos.distanceTo(targetPos);
        double timeToHit = Math.min(dist / speed, MAX_LEAD_TICKS);
        Vec3d predicted = targetPos.add(targetVel.scale(timeToHit));

        Vec3d wanted = predicted.subtract(boltPos).normalize();
        double dot = Math.max(-1.0, Math.min(1.0, current.dotProduct(wanted)));
        double angle = Math.acos(dot);

        if (DEBUG_LOG) {
            System.out.printf("[DragonAim] tick=%d angle=%.2f dist=%.2f speed=%.2f%n",
                    bolt.ticksExisted, Math.toDegrees(angle), dist, speed);
        }

        if (angle > Math.toRadians(GIVE_UP_DEGREES)) {
            bolt.setNoGravity(false);
            return;
        }

        Vec3d direction = wanted;
        double maxTurn = Math.toRadians(TURN_DEGREES);
        if (angle > maxTurn) {
            double t = maxTurn / angle;
            direction = current.scale(Math.sin((1.0 - t) * angle))
                    .add(wanted.scale(Math.sin(t * angle)))
                    .normalize();
        }
        bolt.motionX = direction.x * speed;
        bolt.motionY = direction.y * speed;
        bolt.motionZ = direction.z * speed;
        bolt.setNoGravity(true);
        bolt.velocityChanged = true;
    }

    /** Don nay co phai bolt dang khoa trung vao rong khong. */
    private boolean isBoltHit(EntityLivingBase victim, Entity source) {
        if (victim.world.isRemote || !(source instanceof EntityArrow)
                || !locks.containsKey(source)) {
            return false;
        }
        return isTargetDragon(victim, ((EntityArrow) source).shootingEntity);
    }

    // LOWEST + receiveCanceled: chay sau cac mod khac va go lenh huy cua chung

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void onAttack(LivingAttackEvent event) {
        if (isBoltHit(event.getEntityLiving(), event.getSource().getImmediateSource())) {
            event.setCanceled(false);
            event.getEntityLiving().hurtResistantTime = 0;
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void onHurt(LivingHurtEvent event) {
        if (isBoltHit(event.getEntityLiving(), event.getSource().getImmediateSource())) {
            event.setCanceled(false);
            event.setAmount(Math.max(MIN_DAMAGE, event.getAmount()));
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void onDamage(LivingDamageEvent event) {
        if (isBoltHit(event.getEntityLiving(), event.getSource().getImmediateSource())) {
            event.setCanceled(false);
            event.setAmount(Math.max(MIN_DAMAGE, event.getAmount()));
        }
    }
}
