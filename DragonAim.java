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

import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.MathHelper;

import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Mod(modid = "dragonaim", name = "Dragon Aim", version = "1.1",
        clientSideOnly = true, acceptableRemoteVersions = "*")
public class DragonAim {

    /** Tam khoa toi da: 12 chunk x 16 block = 192 block. */
    private static final double LOCK_RANGE = 12 * 16.0;
    private static final double MAX_ANGLE = 45.0;
    private static final int HOMING_TICKS = 200;
    private static final float MIN_DAMAGE = 1.0F;
    /**
     * Goc be toi da moi tick (do). Vi bolt da duoc ban SAN theo huong don dau luc tha chuot,
     * nen buoc nay chi sua sai so nho -> duong bay nhin nhu thang. Nho = it lo.
     */
    private static final double TURN_DEGREES = 1.0;
    /** Lech qua goc nay (da bay qua rong) thi thoi duoi, khong quay dau. */
    private static final double GIVE_UP_DEGREES = 60.0;
    /** Gioi han so tick du doan vi tri rong. */
    private static final double MAX_LEAD_TICKS = 100.0;
    /** Toc do bolt luc ban toi thieu moi khoa (tranh khoa khi chua keo cung nỏ). */
    private static final double MIN_LAUNCH_SPEED = 0.5;
    /** Lam muot van toc rong (0..1): cang lon cang bam theo van toc moi nhat. */
    private static final double VEL_SMOOTHING = 0.3;
    /** Bat de in log goc lech / khoang cach moi tick ra console, dung de chan doan. */
    private static final boolean DEBUG_LOG = false;

    /** Do cung cua "lo xo" keo tam (cang lon cang bam nhanh). Goi y: 50-150. */
    private static final double AIM_STIFFNESS = 176.0;
    /** He so can (1.0 = muot, khong vot lo; >1 = cham hon). */
    private static final double AIM_DAMPING = 1.05;
    /** Toc do xoay toi da (do/giay) - gioi han de khong "bay" qua nhanh. */
    private static final double AIM_MAX_SPEED = 252.0;
    /** Do tre phan ung sau khi bat dau khoa (giay): giong nguoi that ngam lai. */
    private static final double AIM_REACTION = 0.15;
    /** Thoi gian tang dan luc keo tam (giay), muot kieu smoothstep. */
    private static final double AIM_RAMP = 0.35;
    /** Bien do lac tay nhe quanh dau rong (do). 0 = tat. */
    private static final double AIM_SWAY_DEG = 0.25;
    /** Neu ban tu xoay chuot nhanh hon muc nay (do/giay) thi mod nhuong tay cho ban. */
    private static final double USER_OVERRIDE_RATE = 30.0;
    /** Luc nhuong tay, luc keo con lai bao nhieu (0..1). */
    private static final double USER_MIN_BLEND = 0.2;
    /** Hien thong bao tren man hinh khi bat/tat phim (de false khi live de khong lo). */
    private static final boolean SHOW_STATUS_MESSAGES = false;
    /** Neu mod rong khong co getHeadPosition(): dau = mat + lech ve phia truoc theo be rong * he so nay. */
    private static final double HEAD_FORWARD = 0.4;

    private final KeyBinding toggleKey =
            new KeyBinding("Bat/tat Dragon Aim", Keyboard.KEY_G, "Dragon Aim");
    private final KeyBinding aimKey =
            new KeyBinding("Bat/tat khoa tam vao dau rong", Keyboard.KEY_H, "Dragon Aim");

    /** Khoa tam camera (chi client, chi hoat dong o singleplayer). */
    private boolean camLock = true;
    private EntityLivingBase camTarget;
    private long lastRenderNanos = System.nanoTime();
    // trang thai lam muot tam
    private boolean haveLast;
    private float lastYaw;
    private float lastPitch;
    private double yawVel;
    private double pitchVel;
    private double lockTime;
    private double userBlend = 1.0;
    private final Map<Class<?>, Optional<Method>> headMethods = new ConcurrentHashMap<>();

    // volatile: ghi tu luong client, doc tu luong server
    private volatile boolean enabled = true;

    /** Thong tin khoa cua mot bolt: rong bi khoa, toc do co dinh, van toc rong da lam muot. */
    private static final class Lock {
        final EntityLivingBase target;
        final double speed;
        Vec3d targetVel;

        Lock(EntityLivingBase target, double speed, Vec3d targetVel) {
            this.target = target;
            this.speed = speed;
            this.targetVel = targetVel;
        }
    }

    /** Bolt dang bay -> khoa cua no. */
    private final Map<EntityArrow, Lock> locks = new ConcurrentHashMap<>();

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        ClientRegistry.registerKeyBinding(toggleKey);
        ClientRegistry.registerKeyBinding(aimKey);
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onKey(InputEvent.KeyInputEvent event) {
        Minecraft mc = Minecraft.getMinecraft();
        if (aimKey.isPressed()) {
            camLock = !camLock;
            camTarget = null;
            haveLast = false;
            if (SHOW_STATUS_MESSAGES && mc.player != null) {
                mc.player.sendStatusMessage(
                        new TextComponentString("Khoa tam dau rong: " + (camLock ? "BAT" : "TAT")), true);
            }
        }
        if (toggleKey.isPressed()) {
            enabled = !enabled;
            if (SHOW_STATUS_MESSAGES && mc.player != null) {
                mc.player.sendStatusMessage(
                        new TextComponentString("Dragon Aim: " + (enabled ? "BAT" : "TAT")), true);
            }
        }
    }

    // ===================== KHOA TAM CAMERA VAO DAU RONG =====================

    /**
     * Moi khung hinh: khi giu chuot phai cam no/cung, tu keo tam ve phia dau rong.
     * Chi chay o singleplayer (mc.isSingleplayer()).
     */
    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        long now = System.nanoTime();
        double dt = Math.min(0.1, (now - lastRenderNanos) / 1.0E9);
        lastRenderNanos = now;
        if (event.phase != TickEvent.Phase.START) {
            return;
        }

        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer player = mc.player;
        if (!camLock || player == null || mc.world == null || mc.currentScreen != null
                || !mc.isSingleplayer() || !isAimingBow(mc, player)) {
            camTarget = null;
            haveLast = false;
            return;
        }

        if (camTarget == null || !camTarget.isEntityAlive() || camTarget.world != mc.world
                || player.getDistance(camTarget) > LOCK_RANGE || !player.canEntityBeSeen(camTarget)) {
            camTarget = findTarget(player);
            haveLast = false;
            if (camTarget == null) {
                return;
            }
        }

        float pt = event.renderTickTime;
        Vec3d eyes = player.getPositionEyes(pt);
        Vec3d aim = headPos(camTarget, pt);
        double dx = aim.x - eyes.x;
        double dy = aim.y - eyes.y;
        double dz = aim.z - eyes.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);

        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float targetPitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        // Moi lan bat dau khoa: dat lai trang thai
        if (!haveLast) {
            haveLast = true;
            lockTime = 0.0;
            yawVel = 0.0;
            pitchVel = 0.0;
            userBlend = 1.0;
            lastYaw = player.rotationYaw;
            lastPitch = player.rotationPitch;
        }
        lockTime += dt;

        // Phan xoay do tay nguoi choi (khac voi phan mod da dat o khung truoc)
        float manualYaw = MathHelper.wrapDegrees(player.rotationYaw - lastYaw);
        float manualPitch = player.rotationPitch - lastPitch;
        double manualRate = (Math.abs(manualYaw) + Math.abs(manualPitch)) / Math.max(dt, 1.0E-3);
        double blendTarget = manualRate > USER_OVERRIDE_RATE ? USER_MIN_BLEND : 1.0;
        userBlend += (blendTarget - userBlend) * (1.0 - Math.exp(-8.0 * dt));

        // Lac tay rat nhe quanh diem ngam (tan so thap, khong phai nhieu ngau nhien)
        double time = now / 1.0E9;
        float swayYaw = (float) (AIM_SWAY_DEG
                * (Math.sin(time * 1.7) + 0.5 * Math.sin(time * 3.9 + 1.3)));
        float swayPitch = (float) (AIM_SWAY_DEG
                * (Math.sin(time * 1.3 + 0.7) + 0.5 * Math.sin(time * 3.1 + 2.1)));

        float deltaYaw = MathHelper.wrapDegrees(targetYaw + swayYaw - player.rotationYaw);
        float deltaPitch = targetPitch + swayPitch - player.rotationPitch;

        // Sau do tre phan ung, keo tam bang lo xo-giam chan (tang dan, giam toc khi gan toi)
        if (lockTime > AIM_REACTION) {
            double ramp = Math.min(1.0, (lockTime - AIM_REACTION) / AIM_RAMP);
            double strength = ramp * ramp * (3.0 - 2.0 * ramp) * userBlend; // smoothstep
            double k = AIM_STIFFNESS * strength;
            double c = 2.0 * Math.sqrt(AIM_STIFFNESS) * AIM_DAMPING;
            double h = Math.min(dt, 0.03); // buoc nho cho on dinh

            yawVel += (k * deltaYaw - c * yawVel) * h;
            pitchVel += (k * deltaPitch - c * pitchVel) * h;

            double speed = Math.sqrt(yawVel * yawVel + pitchVel * pitchVel);
            if (speed > AIM_MAX_SPEED) {
                double scale = AIM_MAX_SPEED / speed;
                yawVel *= scale;
                pitchVel *= scale;
            }

            player.rotationYaw += (float) (yawVel * h);
            player.rotationPitch = MathHelper.clamp(
                    player.rotationPitch + (float) (pitchVel * h), -90.0F, 90.0F);
        }

        // dong bo gia tri truoc de camera khong noi suy gay giat
        player.prevRotationYaw = player.rotationYaw;
        player.prevRotationPitch = player.rotationPitch;
        lastYaw = player.rotationYaw;
        lastPitch = player.rotationPitch;
    }

    /** Dang giu chuot phai va cam vu khi co "bow" trong ten (bow / crossbow). */
    private boolean isAimingBow(Minecraft mc, EntityPlayer player) {
        if (!mc.gameSettings.keyBindUseItem.isKeyDown()) {
            return false;
        }
        for (EnumHand hand : EnumHand.values()) {
            ItemStack stack = player.getHeldItem(hand);
            if (!stack.isEmpty() && stack.getItem().getRegistryName() != null
                    && stack.getItem().getRegistryName().getPath().contains("bow")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Vi tri dau rong. Thu goi getHeadPosition() (Ice and Fire) bang reflection;
     * neu khong co / ket qua la thi dung xap xi: mat rong + lech ve phia truoc.
     */
    private Vec3d headPos(EntityLivingBase dragon, float partialTicks) {
        Optional<Method> method = headMethods.computeIfAbsent(dragon.getClass(), cls -> {
            try {
                return Optional.of(cls.getMethod("getHeadPosition"));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
        if (method.isPresent()) {
            try {
                Object result = method.get().invoke(dragon);
                if (result instanceof Vec3d) {
                    Vec3d v = (Vec3d) result;
                    boolean sane = !Double.isNaN(v.x) && !Double.isNaN(v.y) && !Double.isNaN(v.z)
                            && v.distanceTo(new Vec3d(dragon.posX, dragon.posY, dragon.posZ)) < 30.0;
                    if (sane) {
                        return v;
                    }
                }
            } catch (Exception ignored) {
                // roi xuong xap xi ben duoi
            }
        }
        double x = dragon.prevPosX + (dragon.posX - dragon.prevPosX) * partialTicks;
        double y = dragon.prevPosY + (dragon.posY - dragon.prevPosY) * partialTicks + dragon.getEyeHeight();
        double z = dragon.prevPosZ + (dragon.posZ - dragon.prevPosZ) * partialTicks;
        double yaw = Math.toRadians(dragon.renderYawOffset);
        Vec3d forward = new Vec3d(-Math.sin(yaw), 0.0, Math.cos(yaw)).scale(dragon.width * HEAD_FORWARD);
        return new Vec3d(x, y, z).add(forward);
    }

    // ===================== HET PHAN KHOA TAM =====================

    /**
     * Luc tha chuot (bolt xuat hien): khoa rong va BAN SAN bolt theo diem don dau,
     * de no bay thang vao rong thay vi bay thang roi quet gat.
     */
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
        double speed = Math.sqrt(bolt.motionX * bolt.motionX
                + bolt.motionY * bolt.motionY + bolt.motionZ * bolt.motionZ);
        if (speed < MIN_LAUNCH_SPEED) {
            return;
        }
        EntityLivingBase target = findTarget((EntityPlayer) bolt.shootingEntity);
        if (target == null) {
            return;
        }

        Lock lock = new Lock(target, speed, velocityOf(target));
        locks.put(bolt, lock);

        // Ban san ve phia diem don dau ngay luc roi nang
        Vec3d boltPos = new Vec3d(bolt.posX, bolt.posY, bolt.posZ);
        Vec3d aim = intercept(boltPos, center(target), lock.targetVel, speed);
        Vec3d direction = aim.subtract(boltPos).normalize();
        bolt.motionX = direction.x * speed;
        bolt.motionY = direction.y * speed;
        bolt.motionZ = direction.z * speed;
        bolt.setNoGravity(true);
        bolt.velocityChanged = true;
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

    /** Van toc rong (block/tick) uoc luong tu vi tri tick truoc. */
    private Vec3d velocityOf(Entity entity) {
        return new Vec3d(entity.posX - entity.prevPosX,
                entity.posY - entity.prevPosY,
                entity.posZ - entity.prevPosZ);
    }

    /**
     * Diem chan dau: giai |D + V*t| = speed*t de tim t nho nhat > 0,
     * tra ve vi tri rong sau t tick. Neu vo nghiem thi du doan theo khoang cach / toc do.
     */
    private Vec3d intercept(Vec3d boltPos, Vec3d targetPos, Vec3d targetVel, double speed) {
        Vec3d d = targetPos.subtract(boltPos);
        double a = targetVel.dotProduct(targetVel) - speed * speed;
        double b = 2.0 * d.dotProduct(targetVel);
        double c = d.dotProduct(d);

        double t = -1.0;
        if (Math.abs(a) < 1.0E-6) {
            if (b < 0.0) {
                t = -c / b;
            }
        } else {
            double disc = b * b - 4.0 * a * c;
            if (disc >= 0.0) {
                double sq = Math.sqrt(disc);
                double t1 = (-b - sq) / (2.0 * a);
                double t2 = (-b + sq) / (2.0 * a);
                double lo = Math.min(t1, t2);
                double hi = Math.max(t1, t2);
                t = lo > 0.0 ? lo : hi;
            }
        }
        if (t <= 0.0) {
            t = Math.sqrt(c) / speed;
        }
        t = Math.min(t, MAX_LEAD_TICKS);
        return targetPos.add(targetVel.scale(t));
    }

    @SubscribeEvent
    public void onWorldTick(TickEvent.WorldTickEvent event) {
        if (event.phase != TickEvent.Phase.START || event.world.isRemote) {
            return;
        }
        Iterator<Map.Entry<EntityArrow, Lock>> iterator = locks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<EntityArrow, Lock> entry = iterator.next();
            EntityArrow bolt = entry.getKey();
            if (bolt.world != event.world) {
                continue;
            }
            Lock lock = entry.getValue();
            EntityLivingBase target = lock.target;
            if (!enabled || bolt.isDead || !bolt.isAddedToWorld() || isStuck(bolt)
                    || bolt.ticksExisted > HOMING_TICKS
                    || !target.isEntityAlive() || target.world != bolt.world) {
                bolt.setNoGravity(false);
                iterator.remove();
                continue;
            }
            steer(bolt, lock);
        }
    }

    /** Bolt da cam vao khoi thi khong di chuyen nua. */
    private boolean isStuck(EntityArrow bolt) {
        return bolt.ticksExisted > 1
                && bolt.getDistanceSq(bolt.prevPosX, bolt.prevPosY, bolt.prevPosZ) < 1.0E-4;
    }

    /**
     * Sua nho huong bay moi tick de bu sai so du doan (rong doi huong...).
     * Giu TOC DO CO DINH = toc do luc ban (khong bi drag lam cham) nen thoi gian toi noi chinh xac.
     */
    private void steer(EntityArrow bolt, Lock lock) {
        EntityLivingBase target = lock.target;
        double speed = lock.speed;

        // Lam muot van toc rong de tranh giat
        Vec3d newVel = velocityOf(target);
        lock.targetVel = lock.targetVel.scale(1.0 - VEL_SMOOTHING).add(newVel.scale(VEL_SMOOTHING));

        Vec3d motion = new Vec3d(bolt.motionX, bolt.motionY, bolt.motionZ);
        Vec3d current = motion.lengthSquared() > 1.0E-8 ? motion.normalize() : new Vec3d(0, 0, 0);
        Vec3d boltPos = new Vec3d(bolt.posX, bolt.posY, bolt.posZ);

        Vec3d aim = intercept(boltPos, center(target), lock.targetVel, speed);
        Vec3d wanted = aim.subtract(boltPos).normalize();
        double dot = Math.max(-1.0, Math.min(1.0, current.dotProduct(wanted)));
        double angle = Math.acos(dot);

        if (DEBUG_LOG) {
            System.out.printf("[DragonAim] tick=%d angle=%.2f dist=%.2f speed=%.2f%n",
                    bolt.ticksExisted, Math.toDegrees(angle), bolt.getDistance(target), speed);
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
