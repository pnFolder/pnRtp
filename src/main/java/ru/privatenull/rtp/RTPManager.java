package ru.privatenull.rtp;

import org.bukkit.World;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.pnfolder.pnlibrary.api.tasks.spec.TaskSpec;
import ru.privatenull.pnrtpPlugin;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Random;

public class RTPManager {

    private final pnrtpPlugin plugin;
    private static final String COOLDOWN_ACTION = "rtp";
    private final Random random;
    /** Игроки, у которых уже идёт поиск точки: второй /rtp параллельно не запускаем. */
    private final Set<UUID> searching = ConcurrentHashMap.newKeySet();

    public RTPManager(pnrtpPlugin plugin) {
        this.plugin = plugin;
        this.random = new Random();
    }

    public void reloadConfig() {
        // Конфиг автоматически перезагружается через plugin.reloadConfig()
    }

    public boolean isOnCooldown(Player player) {
        return plugin.module().getCooldowns().has(player.getUniqueId(), COOLDOWN_ACTION);
    }

    public long getRemainingCooldown(Player player) {
        return plugin.module().getCooldowns().remaining(player.getUniqueId(), COOLDOWN_ACTION).toMillis() / 1000;
    }

    public void setCooldown(Player player, String mode) {
        plugin.module().getCooldowns().set(player.getUniqueId(), COOLDOWN_ACTION,
                Duration.ofSeconds(plugin.getCooldown(mode)));
    }

    public void resetCooldown(Player player) {
        plugin.module().getCooldowns().reset(player.getUniqueId(), COOLDOWN_ACTION);
    }

    public void teleportPlayer(Player player, String mode) {
        String targetWorldName = plugin.getConfig().getString("target-world", "world");
        World targetWorld = Bukkit.getWorld(targetWorldName);

        if (targetWorld == null) {
            plugin.sendMessage(player, "invalid-world");
            return;
        }

        if (!searching.add(player.getUniqueId())) return;

        // Логика поиска origin
        Location origin;
        if (mode.equalsIgnoreCase("near")) {
            int minPlayers = plugin.getConfig().getInt("modes.near.min-players", 2);
            if (Bukkit.getOnlinePlayers().size() < minPlayers) {
                searching.remove(player.getUniqueId());
                plugin.sendMessage(player, "not-enough-players");
                return;
            }

            java.util.List<Player> validTargets = new java.util.ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!p.equals(player) && p.getWorld().equals(targetWorld)) {
                    validTargets.add(p);
                }
            }

            if (validTargets.isEmpty()) {
                searching.remove(player.getUniqueId());
                plugin.sendMessage(player, "not-enough-players");
                return;
            }

            Player randomTarget = validTargets.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(validTargets.size()));
            origin = randomTarget.getLocation();
        } else {
            // Для остальных режимов (default, far) всегда ищем от спавна мира, 
            // чтобы раскидывать игроков по всему миру, а не топтаться на месте
            origin = targetWorld.getSpawnLocation();
        }

        final Location finalOrigin = origin;

        plugin.sendMessage(player, "teleporting");

        // Запоминаем стартовую позицию для эффекта
        Location startLocation = player.getLocation().clone();

        // Работа с блоками и чанками должна выполняться на серверном потоке.
        // Проверяем по одной позиции за тик, чтобы не создавать длинную задержку.
        final int maxAttempts = 1000;
        final int[] attempts = {0};
        plugin.module().getTasks().schedule(TaskSpec.builder()
                .name("pnrtp-search")
                .intervalTicks(1L)
                .action(task -> {
                    if (!player.isOnline()) {
                        searching.remove(player.getUniqueId());
                        task.cancel();
                        return;
                    }

                    Location safeLocation = findSafeLocation(finalOrigin, mode, 1);
                    attempts[0]++;

                    if (safeLocation == null) {
                        if (attempts[0] >= maxAttempts) {
                            searching.remove(player.getUniqueId());
                            task.cancel();
                            plugin.sendMessage(player, "no-safe-location");
                        }
                        return;
                    }

                    searching.remove(player.getUniqueId());
                    task.cancel();
                    completeTeleport(player, mode, startLocation, safeLocation);
                })
                .build());
    }

    private void completeTeleport(Player player, String mode, Location startLocation, Location safeLocation) {
        playStartEffects(startLocation);

        safeLocation.getChunk().load();
        boolean success = player.teleport(safeLocation);
        if (!success) {
            plugin.sendMessage(player, "error");
            return;
        }

        setCooldown(player, mode);
        plugin.sendMessage(player, "teleport-success",
            "%x%", String.valueOf(safeLocation.getBlockX()),
            "%y%", String.valueOf(safeLocation.getBlockY()),
            "%z%", String.valueOf(safeLocation.getBlockZ()));
        plugin.sendTitle(player);

        plugin.module().getTasks().schedule(TaskSpec.builder()
                .name("pnrtp-end-effects")
                .delayTicks(3L)
                .action(task -> {
                    if (player.isOnline()) {
                        playEndEffects(player.getLocation());
                    }
                })
                .build());
    }

    private void playStartEffects(Location location) {
        if (!plugin.getConfig().getBoolean("effects.enabled", true)) return;

        World world = location.getWorld();
        if (world == null) return;

        try {
            String particleName = plugin.getConfig().getString("effects.start.particle", "PORTAL");
            int count = plugin.getConfig().getInt("effects.start.count", 50);
            Particle particle = Particle.valueOf(particleName.toUpperCase(Locale.ROOT));
            world.spawnParticle(particle, location.clone().add(0, 1, 0), count, 0.5, 1.0, 0.5, 0.1);
        } catch (Exception e) { warnEffect("effects.start.particle", e); }

        try {
            String soundName = plugin.getConfig().getString("effects.start.sound", "ENTITY_ENDERMAN_TELEPORT");
            float volume = (float) plugin.getConfig().getDouble("effects.start.sound-volume", 1.0);
            float pitch = (float) plugin.getConfig().getDouble("effects.start.sound-pitch", 1.2);
            Sound sound = Sound.valueOf(soundName.toUpperCase(Locale.ROOT));
            world.playSound(location, sound, volume, pitch);
        } catch (Exception e) { warnEffect("effects.start.sound", e); }
    }

    private void playEndEffects(Location location) {
        if (!plugin.getConfig().getBoolean("effects.enabled", true)) return;

        World world = location.getWorld();
        if (world == null) return;

        try {
            String particleName = plugin.getConfig().getString("effects.end.particle", "END_ROD");
            int count = plugin.getConfig().getInt("effects.end.count", 80);
            Particle particle = Particle.valueOf(particleName.toUpperCase(Locale.ROOT));
            world.spawnParticle(particle, location.clone().add(0, 1, 0), count, 0.5, 1.0, 0.5, 0.05);
        } catch (Exception e) { warnEffect("effects.end.particle", e); }

        try {
            String soundName = plugin.getConfig().getString("effects.end.sound", "ENTITY_PLAYER_LEVELUP");
            float volume = (float) plugin.getConfig().getDouble("effects.end.sound-volume", 0.8);
            float pitch = (float) plugin.getConfig().getDouble("effects.end.sound-pitch", 1.5);
            Sound sound = Sound.valueOf(soundName.toUpperCase(Locale.ROOT));
            world.playSound(location, sound, volume, pitch);
        } catch (Exception e) { warnEffect("effects.end.sound", e); }
    }

    private void warnEffect(String path, Exception e) {
        plugin.getLogger().warning("Неверное значение в config.yml: " + path + " (" + e.getMessage() + ")");
    }

    private Location findSafeLocation(Location origin, String mode, int maxAttempts) {
        int radius = plugin.getRadius(mode);
        World world = origin.getWorld();

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            double offsetX = (random.nextDouble() * 2 - 1) * radius;
            double offsetZ = (random.nextDouble() * 2 - 1) * radius;

            double x = origin.getX() + offsetX;
            double z = origin.getZ() + offsetZ;

            Location location = findHighestSafeY(world, x, z);

            if (location != null && (!plugin.isWorldBorderCheck() || world.getWorldBorder().isInside(location)) && isLocationSafe(location)) {
                return location;
            }
        }

        return null;
    }

    private Location findHighestSafeY(World world, double x, double z) {
        int maxY = world.getEnvironment() == World.Environment.NETHER
                ? Math.min(world.getMaxHeight(), 120) : world.getMaxHeight();
        int minY = getMinWorldHeight(world);

        // Начинаем с максимальной высоты и спускаемся вниз
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        for (int y = maxY - 1; y > minY; y--) {
            Block block = world.getBlockAt(bx, y, bz);
            Material type = block.getType();

            // Ищем твердую поверхность
            if (isSolidBlock(type) && !isLeaves(type)
                    && !block.getRelative(0, 1, 0).getType().isSolid()
                    && !block.getRelative(0, 2, 0).getType().isSolid()) {
                // Опасная поверхность (кактус, магма, костёр): эту точку отбрасываем, следующий тик возьмёт другую.
                if (isHazardFloor(type)) return null;
                Location loc = new Location(world, x + 0.5, y + 1, z + 0.5);
                return loc;
            }
        }

        return null;
    }

    private int getMinWorldHeight(World world) {
        try {
            Object value = world.getClass().getMethod("getMinHeight").invoke(world);
            return ((Number) value).intValue();
        } catch (ReflectiveOperationException | ClassCastException ignored) {
            return 0;
        }
    }

    private boolean isLocationSafe(Location location) {
        World world = location.getWorld();
        double checkRadius = plugin.getSafetyCheckRadius();

        // Проверяем центральный блок
        Block centerBlock = world.getBlockAt(location);
        Material centerType = centerBlock.getType();

        // Избегаем воды и лавы
        if (plugin.avoidWater() && isWater(centerType)) {
            return false;
        }
        if (plugin.avoidLava() && isLava(centerType)) {
            return false;
        }

        // Проверяем область вокруг (чтобы не оказаться в дереве)
        int checkBlocks = (int) Math.ceil(checkRadius);

        for (int x = -checkBlocks; x <= checkBlocks; x++) {
            for (int y = 0; y <= checkBlocks + 2; y++) {
                for (int z = -checkBlocks; z <= checkBlocks; z++) {
                    Block block = world.getBlockAt(
                            location.getBlockX() + x,
                            location.getBlockY() + y,
                            location.getBlockZ() + z
                    );

                    Material type = block.getType();

                    // Проверяем опасные блоки
                    if (plugin.avoidWater() && isWater(type)) {
                        return false;
                    }
                    if (plugin.avoidLava() && isLava(type)) {
                        return false;
                    }

                    // Избегаем деревьев
                    if (plugin.avoidTrees() && (isLeaves(type) || isLog(type))) {
                        return false;
                    }
                }
            }
        }

        return true;
    }

    private boolean isHazardFloor(Material type) {
        switch (type) {
            case CACTUS: case MAGMA_BLOCK: case CAMPFIRE: case SOUL_CAMPFIRE:
            case FIRE: case SOUL_FIRE: case SWEET_BERRY_BUSH: case POWDER_SNOW:
            case WITHER_ROSE: case POINTED_DRIPSTONE:
                return true;
            default:
                return false;
        }
    }

    private boolean isSolidBlock(Material type) {
        return type.isSolid() && !type.isAir();
    }

    private boolean isWater(Material type) {
        return type == Material.WATER;
    }

    private boolean isLava(Material type) {
        return type == Material.LAVA;
    }

    private boolean isLeaves(Material type) {
        return type.name().endsWith("LEAVES") || type.name().endsWith("LEAF");
    }

    private boolean isLog(Material type) {
        return type.name().endsWith("LOG") || type.name().endsWith("WOOD");
    }

}
