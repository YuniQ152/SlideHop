package kr.yuniq.slidehop;

import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.minecraft.network.protocol.game.ClientboundAddEntityMotionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import org.bukkit.*;
import org.bukkit.attribute.*;
import org.bukkit.command.*;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExhaustionEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/**
 * The client stays in charge of its own movement. Every client tick (one PlayerMoveEvent) we read
 * the real velocity, work out what the momentum physics wants, and send only the difference as an
 * additive impulse. Friction and drag are changed through attributes the client predicts itself.
 */
public final class SlideHop extends JavaPlugin implements Listener {
    static final double SPRINT = 0.28;
    /** Speed lost when jumping again without a slide, about what normal ground friction takes. */
    static final double MISS = 0.4;
    /** Forward speed vanilla adds when jumping while sprinting. */
    static final double JUMP_KICK = 0.2;

    static final class Pending { double x, z; long due; Pending(double x, double z, long due) { this.x = x; this.z = z; this.due = due; } }

    static final class State {
        boolean allowed, off, debug;
        boolean active, armed, sliding, jumped, grounded = true, sneak, guard;
        int slideTicks, groundTicks, popCooldown, idle;
        long tick;
        double lastDy, gx, gz, speed, climb, px, pz, rx, rz;
        long recoverUntil;
        boolean slid, fallHurt;
        final ArrayDeque<Pending> pending = new ArrayDeque<>();
    }

    private final Map<UUID, State> states = new HashMap<>();
    private NamespacedKey key;
    double maxSpeed, launch, minStart, minSlide, boostFlat, boostPct, slideKeep, airKeep, airTurn, slideTurn, airBrake, airAccel, slopeAccel, slopeLanding, slideStep, ledgePop, ledgeStop;
    int slideTicks;
    boolean fresh, jumpBoost;

    @Override public void onEnable() {
        key = new NamespacedKey(this, "momentum");
        load();
        getServer().getPluginManager().registerEvents(this, this);
        for (Player p : Bukkit.getOnlinePlayers()) state(p);
        // A player who stands still sends no move events; never leave them stuck with slide attributes.
        getServer().getScheduler().runTaskTimer(this, () -> states.forEach((id, s) -> {
            if (s.debug && !s.active) { Player p = Bukkit.getPlayer(id); if (p != null) show(p, s); }
            if (!s.active || ++s.idle <= 5) return;
            Player p = Bukkit.getPlayer(id);
            if (p != null) stop(p, s);
        }), 1, 1);
    }

    @Override public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) clearAttributes(p);
    }

    /** Settings that are written in m/s; the physics works in blocks per tick. */
    static final List<String> SPEEDS = List.of("min-start-speed", "min-slide-speed", "launch-speed", "boost-flat", "air-accel", "air-brake", "slope-accel", "ledge-pop", "ledge-stop-speed");

    private double speed(String k) { return getConfig().getDouble(k) / 20; }

    /** Up to 0.1.5 speeds were in blocks per tick: rewrite such a file in m/s, keeping the values and a copy of the old file. */
    private void migrate() {
        var old = getConfig();
        if (old.contains("config-version", true) || old.getKeys(false).isEmpty()) return; // an unreadable file loads as empty
        java.io.File f = new java.io.File(getDataFolder(), "config.yml");
        try {
            java.nio.file.Files.copy(f.toPath(), f.toPath().resolveSibling("config-old-units.yml"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("Could not back up config.yml, so it was not converted to m/s", e);
        }
        saveResource("config.yml", true);
        reloadConfig();
        for (String k : old.getKeys(false)) {
            if (!getConfig().contains(k)) continue;
            getConfig().set(k, SPEEDS.contains(k) ? (Object) (Math.round(old.getDouble(k) * 20 * 1e4) / 1e4) : old.get(k));
        }
        saveConfig();
        getLogger().info("Converted the speeds in config.yml to m/s (old file: config-old-units.yml)");
    }

    void load() {
        saveDefaultConfig();
        reloadConfig();
        migrate();
        var c = getConfig();
        maxSpeed = SPRINT * c.getDouble("max-speed-multiplier");
        launch = speed("launch-speed");
        minStart = speed("min-start-speed");
        minSlide = speed("min-slide-speed");
        slideTicks = c.getInt("slide-ticks");
        fresh = c.getBoolean("require-fresh-crouch");
        jumpBoost = c.getBoolean("cancel-jump-boost");
        boostFlat = speed("boost-flat");
        boostPct = c.getDouble("boost-percent");
        slideKeep = Math.clamp(c.getDouble("slide-keep"), 0, 1);
        airKeep = Math.clamp(c.getDouble("air-keep"), 0, 1);
        airTurn = Math.toRadians(c.getDouble("air-turn"));
        slideTurn = Math.toRadians(c.getDouble("slide-turn"));
        airBrake = speed("air-brake");
        airAccel = speed("air-accel");
        slopeAccel = speed("slope-accel");
        slopeLanding = c.getDouble("slope-landing");
        slideStep = c.getDouble("slide-step");
        ledgePop = speed("ledge-pop");
        ledgeStop = speed("ledge-stop-speed");
    }

    // ---- who can use it ------------------------------------------------------------------

    private State state(Player p) {
        return states.computeIfAbsent(p.getUniqueId(), u -> {
            State s = new State();
            s.allowed = !isBedrock(p) && !isOldClient(p);
            return s;
        });
    }

    private boolean isBedrock(Player p) {
        if (p.getUniqueId().getMostSignificantBits() == 0) return true;
        if (!getServer().getPluginManager().isPluginEnabled("floodgate")) return false;
        try {
            Class<?> c = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            return (boolean) c.getMethod("isFloodgatePlayer", UUID.class).invoke(c.getMethod("getInstance").invoke(null), p.getUniqueId());
        } catch (ReflectiveOperationException e) {
            getLogger().warning("Floodgate check failed: " + e);
            return false;
        }
    }

    /** Clients older than the server may not know the impulse packet. */
    private boolean isOldClient(Player p) {
        if (!getServer().getPluginManager().isPluginEnabled("ViaVersion")) return false;
        try {
            Object api = Class.forName("com.viaversion.viaversion.api.Via").getMethod("getAPI").invoke(null);
            int v = (int) Class.forName("com.viaversion.viaversion.api.ViaAPI").getMethod("getPlayerVersion", UUID.class).invoke(api, p.getUniqueId());
            return v > 0 && v < Bukkit.getUnsafe().getProtocolVersion();
        } catch (ReflectiveOperationException e) {
            getLogger().warning("ViaVersion check failed: " + e);
            return false;
        }
    }

    private boolean usable(Player p, State s) {
        return blocked(p, s) == null;
    }

    /** Why this player cannot slide hop right now, or null when they can. */
    private String blocked(Player p, State s) {
        if (!s.allowed) return "지원하지 않는 클라이언트 (베드록 또는 이전 버전)";
        if (!p.hasPermission("slidehop.use")) return "slidehop.use 권한 없음";
        if (s.off) return "/slidehop off 상태";
        if (p.getGameMode() == GameMode.SPECTATOR) return "관전 모드";
        if (p.isFlying()) return "비행 중";
        if (p.isGliding() || p.isInsideVehicle() || p.isSwimming() || p.isRiptiding() || p.isInWater() || p.isInLava() || p.isClimbing() || p.isDead())
            return "겉날개, 탈것, 물, 사다리 등";
        return null;
    }

    // ---- attributes ----------------------------------------------------------------------

    private void modifier(Player p, Attribute a, double amount, AttributeModifier.Operation op) {
        AttributeInstance i = p.getAttribute(a);
        if (i == null) return;
        AttributeModifier old = i.getModifier(key);
        if (old != null && old.getAmount() == amount) return;
        if (old != null) i.removeModifier(key);
        if (amount != 0) i.addTransientModifier(new AttributeModifier(key, amount, op));
    }

    private void updateAttributes(Player p, State s) {
        var mul = AttributeModifier.Operation.MULTIPLY_SCALAR_1;
        boolean slippery = s.active && (!s.grounded || s.armed || s.sliding); // set in the air already, so ping does not eat the landing
        modifier(p, Attribute.AIR_DRAG_MODIFIER, s.active ? (1 - airKeep) / 0.09 - 1 : 0, mul);
        modifier(p, Attribute.FRICTION_MODIFIER, slippery ? (1 - slideKeep) / 0.4 - 1 : 0, mul);
        modifier(p, Attribute.SNEAKING_SPEED, slippery ? -1 : 0, mul);
        modifier(p, Attribute.STEP_HEIGHT, slippery && !s.guard ? slideStep + s.climb : 0, AttributeModifier.Operation.ADD_NUMBER);
    }

    private void clearAttributes(Player p) {
        for (Attribute a : List.of(Attribute.AIR_DRAG_MODIFIER, Attribute.FRICTION_MODIFIER, Attribute.SNEAKING_SPEED, Attribute.STEP_HEIGHT)) {
            AttributeInstance i = p.getAttribute(a);
            if (i != null) i.removeModifier(key);
        }
    }

    private void stop(Player p, State s) {
        if (s.active) {
            s.active = s.armed = s.sliding = s.jumped = s.guard = false;
            clearAttributes(p);
        }
        s.pending.clear();
        s.speed = 0;
    }

    // ---- input ---------------------------------------------------------------------------

    @EventHandler public void onInput(PlayerInputEvent e) {
        Player p = e.getPlayer();
        State s = state(p);
        boolean sneak = e.getInput().isSneak();
        boolean pressed = sneak && !s.sneak;
        s.sneak = sneak;
        if (!usable(p, s)) return;
        if (pressed && !s.grounded) arm(p, s);
        else if (!sneak && s.armed) { s.armed = false; updateAttributes(p, s); }
    }

    private void arm(Player p, State s) {
        if (!s.active && s.speed < minStart) return;
        s.active = s.armed = true;
        s.groundTicks = 0;
        updateAttributes(p, s);
    }

    @EventHandler(ignoreCancelled = true) public void onJump(PlayerJumpEvent e) {
        State s = state(e.getPlayer());
        if (s.active && !s.slid && s.speed > SPRINT) push(e.getPlayer(), s, -s.px * MISS, 0, -s.pz * MISS); // hopped without sliding
        if (s.active && jumpBoost && e.getPlayer().isSprinting()) { // take back vanilla's sprint-jump kick, which would pile up on every hop
            double yaw = Math.toRadians(e.getFrom().getYaw());
            push(e.getPlayer(), s, Math.sin(yaw) * JUMP_KICK, 0, -Math.cos(yaw) * JUMP_KICK);
        }
        s.slid = false;
        s.jumped = true;
        s.sliding = false;
        s.slideTicks = 0;
        s.armed = s.active && !fresh && s.sneak;
    }

    // ---- physics -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true) public void onMove(PlayerMoveEvent e) {
        if (e instanceof PlayerTeleportEvent) return;
        Player p = e.getPlayer();
        State s = state(p);
        s.tick++;
        s.idle = 0;
        Location from = e.getFrom(), to = e.getTo();
        double dx = to.getX() - from.getX(), dy = to.getY() - from.getY(), dz = to.getZ() - from.getZ();
        double before = s.speed, bx = s.px, bz = s.pz;
        s.speed = Math.hypot(dx, dz);
        s.px = dx;
        s.pz = dz;
        if (!usable(p, s)) { stop(p, s); s.grounded = true; return; }

        boolean was = s.grounded;
        // Vanilla moves vertically first, so running down stairs touches the ground at the old x/z.
        s.grounded = onGround(p, to) && (dy <= 1e-4 || was)
            || dy <= 1e-4 && onGround(p, new Location(to.getWorld(), from.getX(), to.getY(), from.getZ()));
        double fall = s.lastDy;
        s.lastDy = dy;
        if (!s.active && !s.grounded && !fresh && s.sneak) arm(p, s);
        if (!s.active) return;
        if (was != s.grounded) updateAttributes(p, s);

        settle(s, dx - bx, dz - bz);
        double vx = dx, vz = dz;
        for (Pending q : s.pending) { vx += q.x; vz += q.z; }
        double speed = Math.hypot(vx, vz);

        // Ran into the side of a step in mid-air (vanilla only steps up from the ground): give the speed back on landing.
        if (before > 0.3 && s.speed < before * 0.5) {
            double h = height(to.getWorld(), to.getX() + bx / before * 0.8, to.getY(), to.getZ() + bz / before * 0.8, 1);
            if (h > to.getY() + 0.05 && h <= to.getY() + 1.3) { s.rx = bx * 0.9; s.rz = bz * 0.9; s.recoverUntil = s.tick + 12; }
        }
        if (s.armed || s.sliding || !s.grounded && s.sneak) {
            boolean back = s.tick < s.recoverUntil;
            double cx = back ? s.rx : vx, cz = back ? s.rz : vz, cs = Math.hypot(cx, cz);
            double c = cs > 0.2 ? climbAhead(p, to, cx, cz, cs) : 0;
            // A slow slide keeps vanilla's sneak edge guard. In the air, judge by the speed the landing will give.
            double sp = back ? cs : speed;
            if (s.jumped && !s.sliding) sp = Math.max(launch, sp * (1 + boostPct) + boostFlat);
            boolean guard = sp < ledgeStop && edgeAhead(p, to, cx, cz, cs, s.grounded);
            if (c != s.climb || guard != s.guard) { s.climb = c; s.guard = guard; updateAttributes(p, s); }
        }
        double[] wish = wish(p.getCurrentInput(), to.getYaw());
        double ix, iz, iy = 0;
        if (!s.grounded) {
            s.groundTicks = 0;
            if (s.sliding) { s.sliding = false; s.armed = s.sneak; updateAttributes(p, s); }
            double a = (p.isSprinting() ? 0.026 : 0.02) * 0.98 * (s.sneak ? 0 : 1);
            double nx = vx * airKeep + wish[0] * a, nz = vz * airKeep + wish[1] * a;
            double[] d = steer(vx, vz, wish, airTurn, p.getCurrentInput().isBackward() ? airBrake : 0);
            // Drag pulls the speed down and holding a direction adds a little, so hops settle at a top speed on their own.
            boolean drive = (wish[0] != 0 || wish[1] != 0) && !p.getCurrentInput().isBackward();
            double want = Math.hypot(d[0], d[1]), natural = Math.min(Math.hypot(nx, nz), SPRINT * 1.2);
            double target = Math.max(want * airKeep + (drive ? airAccel : 0), natural);
            if (want > 1e-6) { d[0] *= target / want; d[1] *= target / want; }
            cap(d);
            ix = d[0] - nx;
            iz = d[1] - nz;
        } else {
            slope(p, to, s);
            // Dropping to a lower block is not a slope: only real ramps speed the slide up.
            if (s.gx * vx + s.gz * vz < 0 && !rampAhead(to, vx, vz, speed)) s.gx = s.gz = 0;
            double k = 1 + s.gx * s.gx + s.gz * s.gz;
            double[] d = {vx, vz};
            boolean recover = s.tick < s.recoverUntil && s.sneak && (s.armed || s.sliding);
            if (recover) {
                s.recoverUntil = 0;
                d[0] = s.rx;
                d[1] = s.rz;
                speed = Math.hypot(s.rx, s.rz);
            }
            if (!s.sliding && s.armed && s.sneak && speed >= minSlide) {
                s.sliding = s.slid = true;
                s.armed = false;
                s.groundTicks = 0;
                if (s.jumped) {
                    s.jumped = false;
                    s.slideTicks = 0;
                    double f = Math.max(launch, speed * (1 + boostPct) + boostFlat) / speed;
                    // The slide goes where the player looks, keeping all the speed, even straight backwards.
                    double yaw = Math.toRadians(to.getYaw()) + diagonal(p.getCurrentInput(), to.getYaw(), d), out = Math.hypot(d[0], d[1]) * f;
                    d[0] = -Math.sin(yaw) * out;
                    d[1] = Math.cos(yaw) * out;
                }
                if (fall < -0.1 && s.gx * d[0] + s.gz * d[1] > 0) {
                    d[0] -= -fall * slopeLanding * s.gx / k;
                    d[1] -= -fall * slopeLanding * s.gz / k;
                }
                updateAttributes(p, s);
            }
            if (!s.sliding) {
                if (++s.groundTicks > 2) stop(p, s);
                show(p, s);
                return;
            }
            boolean downhill = speed > 1e-6 && (s.gx * d[0] + s.gz * d[1]) / speed < -0.15;
            if (!downhill) s.slideTicks++;
            if (!s.sneak || s.slideTicks > slideTicks || speed < minSlide) {
                s.sliding = false;
                updateAttributes(p, s);
                return;
            }
            d = steer(d[0], d[1], wish, slideTurn, 0);
            d[0] -= slopeAccel * s.gx / k;
            d[1] -= slopeAccel * s.gz / k;
            cap(d);
            ix = d[0] - vx;
            iz = d[1] - vz;
            if (s.popCooldown > 0) s.popCooldown--;
            else if (speed >= ledgeStop && ledgeAhead(p, to, vx, vz, speed, s.climb)) { iy = ledgePop; s.popCooldown = 5; }
        }
        if (ix * ix + iz * iz > 1e-6 || iy != 0) push(p, s, ix, iy, iz);
        show(p, s);
    }

    /**
     * Drops the impulses the client has applied by now. Ping alone is off by a tick or two, which matters
     * when a slide reverses the direction, so pick the count that best explains the observed change.
     */
    private static void settle(State s, double cx, double cz) {
        int clock = 0, late = 0, best = 0, k = 0;
        for (Pending q : s.pending) {
            if (q.due <= s.tick) clock++;
            if (q.due + 10 <= s.tick) late++;
        }
        double x = 0, z = 0, min = Math.hypot(cx, cz) + 0.05 * clock;
        for (Pending q : s.pending) {
            x += q.x;
            z += q.z;
            k++;
            double err = Math.hypot(cx - x, cz - z) + 0.05 * Math.abs(k - clock);
            if (err < min) { min = err; best = k; }
        }
        for (int i = Math.max(best, late); i > 0; i--) s.pending.pollFirst();
    }

    /** Turns the velocity towards the wished direction without losing speed; steering backwards brakes. */
    private static double[] steer(double vx, double vz, double[] w, double turn, double brake) {
        double sp = Math.hypot(vx, vz);
        if (sp < 0.03 || w[0] == 0 && w[1] == 0) return new double[]{vx, vz};
        double ang = Math.atan2(vx * w[1] - vz * w[0], vx * w[0] + vz * w[1]);
        if (Math.abs(ang) > Math.toRadians(110)) return new double[]{vx + w[0] * brake, vz + w[1] * brake};
        double r = Math.clamp(ang, -turn, turn), c = Math.cos(r), n = Math.sin(r);
        return new double[]{vx * c - vz * n, vx * n + vz * c};
    }

    /**
     * Offset from the look direction for a slide that starts with W+A or W+D held, in radians. Air steering has already
     * turned towards the diagonal, so snapping back to the look direction on every landing would zigzag.
     */
    private static double diagonal(Input in, float yaw, double[] v) {
        int side = (in.isRight() ? 1 : 0) - (in.isLeft() ? 1 : 0);
        if (side == 0 || !in.isForward() || in.isBackward()) return 0;
        double off = Math.IEEEremainder(Math.atan2(-v[0], v[1]) - Math.toRadians(yaw), 2 * Math.PI);
        if (Math.abs(off) > Math.PI / 2) return 0; // a flip goes exactly where the player looks
        return side * Math.clamp(off * side, 0, Math.PI / 4);
    }

    private static double[] wish(Input in, float yaw) {
        double f = (in.isForward() ? 1 : 0) - (in.isBackward() ? 1 : 0), l = (in.isLeft() ? 1 : 0) - (in.isRight() ? 1 : 0);
        double len = Math.hypot(f, l);
        if (len == 0) return new double[]{0, 0};
        double r = Math.toRadians(yaw), sin = Math.sin(r), cos = Math.cos(r);
        return new double[]{(l * cos - f * sin) / len, (f * cos + l * sin) / len};
    }

    private void cap(double[] d) {
        double sp = Math.hypot(d[0], d[1]);
        if (sp > maxSpeed) { d[0] *= maxSpeed / sp; d[1] *= maxSpeed / sp; }
    }

    private static int lag(Player p) { return Math.clamp(Math.round(p.getPing() / 50f) + 1, 1, 20); }

    private void push(Player p, State s, double x, double y, double z) {
        ServerPlayer h = ((CraftPlayer) p).getHandle();
        h.connection.send(new ClientboundAddEntityMotionPacket(h.getId(), new Vec3(x, y, z)));
        s.pending.addLast(new Pending(x, z, s.tick + lag(p)));
    }

    // ---- terrain -------------------------------------------------------------------------

    private static boolean onGround(Player p, Location to) {
        if (!to.isChunkLoaded()) return false;
        ServerPlayer h = ((CraftPlayer) p).getHandle();
        double w = h.getBbWidth() / 2 - 1e-5;
        var box = new net.minecraft.world.phys.AABB(to.getX() - w, to.getY() - 0.01, to.getZ() - w, to.getX() + w, to.getY() - 1e-5, to.getZ() + w);
        return !h.level().noCollision(h, box);
    }

    /** Ground height near the feet; +infinity for a wall, -infinity for a deep drop, NaN when unknown. */
    private static double height(World w, double x, double y, double z, double down) {
        if (!w.isChunkLoaded((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4)) return Double.NaN;
        double up = 2.2;
        RayTraceResult r = w.rayTraceBlocks(new Location(w, x, y + up, z), new Vector(0, -1, 0), up + down, FluidCollisionMode.NEVER, true);
        if (r == null) return Double.NEGATIVE_INFINITY;
        double h = r.getHitPosition().getY();
        return h > y + up - 1e-3 || r.getHitBlockFace() != org.bukkit.block.BlockFace.UP ? Double.POSITIVE_INFINITY : h;
    }

    private static double grade(double a, double b, double y) {
        if (!Double.isFinite(a) && !Double.isFinite(b)) return 0;
        if (!Double.isFinite(a)) return (b - y) / 1.5;
        if (!Double.isFinite(b)) return (y - a) / 1.5;
        return (b - a) / 3;
    }

    private static void slope(Player p, Location l, State s) {
        World w = l.getWorld();
        double x = l.getX(), y = l.getY(), z = l.getZ(), r = 1.5, d = 2.2;
        double gx = grade(height(w, x - r, y, z, d), height(w, x + r, y, z, d), y);
        double gz = grade(height(w, x, y, z - r, d), height(w, x, y, z + r, d), y);
        s.gx += (gx - s.gx) * 0.5;
        s.gz += (gz - s.gz) * 0.5;
    }

    /** True when the ground ahead goes down in small steps (stairs, slabs), not in whole blocks or a single step. */
    private static boolean rampAhead(Location l, double vx, double vz, double speed) {
        if (speed < 1e-6) return false;
        double last = l.getY();
        for (double q = 0.5; q <= 2; q += 0.5) {
            double h = height(l.getWorld(), l.getX() + vx / speed * q, last, l.getZ() + vz / speed * q, 1);
            if (!Double.isFinite(h) || Math.abs(h - last) > 0.55) return false;
            last = h;
        }
        return l.getY() - last > 0.9;
    }

    /** True when the path soon drops by more than a stair or slab step. */
    private static boolean edgeAhead(Player p, Location l, double vx, double vz, double speed, boolean grounded) {
        World w = l.getWorld();
        double ux = speed > 1e-6 ? vx / speed : 0, uz = speed > 1e-6 ? vz / speed : 0;
        // On the ground, start at the trailing side of the hitbox: on stairs the middle can hang two steps above the ground.
        double start = grounded ? -0.5 : 0, last = height(w, l.getX() + ux * start, l.getY(), l.getZ() + uz * start, 4);
        if (grounded) last = Double.isFinite(last) ? Math.min(last, l.getY()) : l.getY();
        if (!Double.isFinite(last)) return false;
        double dist = speed * (lag(p) + 2) + 1;
        for (double q = start; q <= dist; q += 0.25) {
            double h = height(w, l.getX() + ux * q, last, l.getZ() + uz * q, 1);
            if (h == Double.NEGATIVE_INFINITY || h < last - 0.6) return true;
            if (!Double.isFinite(h)) return false;
            last = h;
        }
        return false;
    }

    private boolean ledgeAhead(Player p, Location l, double vx, double vz, double speed, double climb) {
        double dist = speed * (lag(p) + 1.5), ux = vx / speed, uz = vz / speed;
        double step = 0.6 + slideStep + climb, last = l.getY();
        for (double t = 0.5; ; t += 0.5) {
            double q = Math.min(t, dist), h = height(l.getWorld(), l.getX() + ux * q, last, l.getZ() + uz * q, step);
            if (h == Double.NEGATIVE_INFINITY) return true;
            if (q >= dist || !Double.isFinite(h)) return false;
            last = h; // follow slopes down instead of calling them ledges
        }
    }

    /**
     * Extra step height for the terrain ahead. Uphill it lets the player run up at speed; downhill it
     * keeps vanilla's sneak edge guard, which looks one step height down, from braking on every stair.
     */
    private static double climbAhead(Player p, Location l, double vx, double vz, double speed) {
        World w = l.getWorld();
        double ux = vx / speed, uz = vz / speed, last = l.getY();
        int n = (int) Math.min(24, Math.ceil(speed * (lag(p) + 2)) + 1), run = 0;
        boolean drop = false;
        for (int i = 1; i <= n; i++) {
            double x = l.getX() + ux * i, z = l.getZ() + uz * i, h = height(w, x, last, z, 4);
            for (int side = -1; side <= 1; side += 2)
                if (height(w, x - uz * 0.45 * side, last, z + ux * 0.45 * side, 4) > Math.max(last, h) + 1.05) return 0; // wall beside the path
            if (Double.isNaN(h) || h - last > 1.05) return 0; // unknown, or a wall
            if (h - last < -0.3) drop = true;
            run = h - last > 0.3 ? run + 1 : 0;
            if (run > 0 && drop) return 0;
            if (h == Double.NEGATIVE_INFINITY) break;
            last = h;
            if (run >= 3) return Math.min(8, Math.ceil(speed * 2.2) / 2);
        }
        return drop ? Math.min(4, Math.ceil(2 + speed * 3) / 2) : 0;
    }

    // ---- housekeeping --------------------------------------------------------------------

    private void show(Player p, State s) {
        if (!s.debug) return;
        String why = blocked(p, s);
        if (why != null) p.sendActionBar(Component.text("슬라이드홉 꺼짐: " + why));
        else p.sendActionBar(Component.text(String.format("%.1f m/s (달리기의 %.1f배) %s", s.speed * 20, s.speed / SPRINT, s.sliding ? "슬라이딩" : s.grounded ? "지상" : "공중")));
    }

    @EventHandler public void onTeleport(PlayerTeleportEvent e) { stop(e.getPlayer(), state(e.getPlayer())); }
    @EventHandler public void onDeath(PlayerDeathEvent e) { stop(e.getPlayer(), state(e.getPlayer())); }
    @EventHandler public void onQuit(PlayerQuitEvent e) { clearAttributes(e.getPlayer()); states.remove(e.getPlayer().getUniqueId()); }

    /** Fall damage makes the server resend an outdated velocity, which would wipe the momentum. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true) public void onDamage(EntityDamageEvent e) {
        State s = states.get(e.getEntity().getUniqueId());
        if (s != null) s.fallHurt = s.active && e.getCause() == EntityDamageEvent.DamageCause.FALL;
    }

    @EventHandler(ignoreCancelled = true) public void onVelocity(PlayerVelocityEvent e) {
        State s = state(e.getPlayer());
        if (s.fallHurt) {
            e.setCancelled(true);
            ((CraftPlayer) e.getPlayer()).getHandle().syncVelocity = false; // otherwise it is retried next tick
        }
        s.fallHurt = false;
    }

    /** Hunger is charged per block travelled; at high speed charge it as if sprinting normally. */
    @EventHandler(ignoreCancelled = true) public void onExhaustion(EntityExhaustionEvent e) {
        State s = states.get(e.getEntity().getUniqueId());
        if (s != null && s.active && s.speed > SPRINT
            && (e.getExhaustionReason() == EntityExhaustionEvent.ExhaustionReason.SPRINT || e.getExhaustionReason() == EntityExhaustionEvent.ExhaustionReason.CROUCH))
            e.setExhaustion((float) (e.getExhaustion() * SPRINT / s.speed));
    }

    @Override public boolean onCommand(CommandSender c, Command cmd, String label, String[] a) {
        String sub = a.length == 0 ? "" : a[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload") || sub.equals("set")) {
            if (!c.hasPermission("slidehop.admin")) { c.sendMessage("권한이 없습니다."); return true; }
            if (sub.equals("set")) {
                var keys = new TreeSet<>(getConfig().getKeys(false));
                keys.remove("config-version");
                if (a.length < 3 || !keys.contains(a[1])) { c.sendMessage("설정: " + String.join(", ", keys)); return true; }
                try { getConfig().set(a[1], a[2].matches("true|false") ? (Object) Boolean.valueOf(a[2]) : (Object) Double.valueOf(a[2])); }
                catch (NumberFormatException x) { c.sendMessage("숫자를 입력해 주세요."); return true; }
                saveConfig();
            }
            load();
            for (Player p : Bukkit.getOnlinePlayers()) stop(p, state(p));
            c.sendMessage(sub.equals("set") ? a[1] + " = " + a[2] + (SPEEDS.contains(a[1]) ? " m/s" : "") : "설정을 다시 불러왔습니다.");
            return true;
        }
        if (!(c instanceof Player p)) { c.sendMessage(cmd.getUsage()); return true; }
        if (!sub.equals("debug") && !p.hasPermission("slidehop.use")) { c.sendMessage("권한이 없습니다."); return true; }
        State s = state(p);
        if (sub.equals("debug")) { s.debug = !s.debug; c.sendMessage("속도 표시: " + (s.debug ? "켜짐" : "꺼짐")); return true; }
        s.off = sub.equals("off") || !sub.equals("on") && !s.off;
        if (s.off) stop(p, s);
        c.sendMessage(!s.allowed ? "이 클라이언트에서는 슬라이딩을 쓸 수 없습니다." : "슬라이딩: " + (s.off ? "꺼짐" : "켜짐"));
        return true;
    }
}
