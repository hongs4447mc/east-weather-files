package eastsmp.weather.server;

import eastsmp.weather.EastWeather;
import eastsmp.weather.core.WeatherType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldSavePath;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** Persistent named, dimension-scoped cuboid weather regions. */
public final class WeatherRegionManager {
    private WeatherConfig config;
    private final Path file;
    private final Map<String, Region> regions = new LinkedHashMap<>();
    private final Map<String, Selection> selections = new LinkedHashMap<>();

    public WeatherRegionManager(MinecraftServer server, WeatherConfig config) {
        this.config = config;
        this.file = server.getSavePath(WorldSavePath.ROOT).resolve("eastweather_regions.json");
        load();
    }

    public synchronized void applyConfig(WeatherConfig config) {
        this.config = config;
    }

    public synchronized boolean setPosition(String owner, String dimension, BlockPos pos, boolean first) {
        Selection old = selections.get(owner);
        if (old == null) old = new Selection(dimension);
        if (!old.dimension.equals(dimension)) old = new Selection(dimension);
        if (first) old.first = pos.toImmutable();
        else old.second = pos.toImmutable();
        selections.put(owner, old);
        return true;
    }

    public synchronized String create(String owner, String name, String dimension) {
        String key = normalizeName(name);
        if (key == null) return "Region names may contain only letters, numbers, _ and - (up to 32 characters).";
        if (regions.containsKey(key)) return "A region named '" + key + "' already exists.";
        Selection selection = selections.get(owner);
        if (selection == null || selection.first == null || selection.second == null)
            return "Set both corners first with /weatherregion pos1 and /weatherregion pos2.";
        if (!selection.dimension.equals(dimension))
            return "Both selection corners must be in the same dimension as the create command.";

        BlockPos a = selection.first;
        BlockPos b = selection.second;
        Region region = new Region();
        region.name = key;
        region.dimension = dimension;
        region.minX = Math.min(a.getX(), b.getX());
        region.minY = Math.min(a.getY(), b.getY());
        region.minZ = Math.min(a.getZ(), b.getZ());
        region.maxX = Math.max(a.getX(), b.getX());
        region.maxY = Math.max(a.getY(), b.getY());
        region.maxZ = Math.max(a.getZ(), b.getZ());
        regions.put(key, region);
        save();
        return null;
    }

    public synchronized String delete(String name) {
        String key = normalizeName(name);
        if (key == null || regions.remove(key) == null) return "No region named '" + name + "' exists.";
        save();
        return null;
    }

    public synchronized String rename(String oldName, String newName) {
        String oldKey = normalizeName(oldName);
        String newKey = normalizeName(newName);
        if (newKey == null) return "Region names may contain only letters, numbers, _ and - (up to 32 characters).";
        Region region = oldKey == null ? null : regions.get(oldKey);
        if (region == null) return "No region named '" + oldName + "' exists.";
        if (!oldKey.equals(newKey) && regions.containsKey(newKey)) return "A region named '" + newKey + "' already exists.";
        regions.remove(oldKey);
        region.name = newKey;
        regions.put(newKey, region);
        save();
        return null;
    }

    public synchronized Region get(String name) {
        String key = normalizeName(name);
        return key == null ? null : regions.get(key);
    }

    public synchronized List<String> regionNames() {
        return regions.keySet().stream().sorted().toList();
    }

    public synchronized String clear(String name) {
        Region region = get(name);
        if (region == null) return "No region named '" + name + "' exists.";
        long now = System.currentTimeMillis();
        for (Effect effect : region.weather.values()) fadeOut(effect, now);
        for (Effect effect : region.forced.values()) fadeOut(effect, now);
        save();
        return null;
    }

    public synchronized String setWeather(String name, WeatherType type, boolean enabled, boolean forced) {
        Region region = get(name);
        if (region == null) return "No region named '" + name + "' exists.";
        Map<String, Effect> target = forced ? region.forced : region.weather;
        String key = type.name();
        long now = System.currentTimeMillis();
        if (!enabled) {
            Effect current = target.get(key);
            if (current == null) return "That regional " + type.lower() + " effect is not active.";
            fadeOut(current, now);
            save();
            return null;
        }

        WeatherConfig.TypeConfig typeConfig = config.type(type);
        int intensity = region.intensitySettings.getOrDefault(key,
                (int) Math.round(typeConfig.targetIntensity * 100.0));
        long durationMs = 0L;
        if (!forced) {
            int durationSeconds = region.durationSettings.getOrDefault(key, randomDuration(typeConfig));
            durationMs = Math.max(1L, durationSeconds) * 1000L;
        }
        long rampUpMs = Math.max(0, typeConfig.rampUpSec) * 1000L;
        long rampDownMs = Math.max(0, typeConfig.rampDownSec) * 1000L;
        if (durationMs > 0 && rampUpMs + rampDownMs > durationMs) {
            double factor = (double) durationMs / (double) (rampUpMs + rampDownMs);
            rampUpMs = (long) (rampUpMs * factor);
            rampDownMs = durationMs - rampUpMs;
        }
        target.put(key, new Effect(now, durationMs == 0 ? 0 : now + durationMs,
                0.0, intensity / 100.0, rampUpMs, rampDownMs));
        save();
        return null;
    }

    public synchronized String setIntensity(String name, WeatherType type, int percent) {
        Region region = get(name);
        if (region == null) return "No region named '" + name + "' exists.";
        String key = type.name();
        region.intensitySettings.put(key, percent);
        long now = System.currentTimeMillis();
        long ramp = Math.max(0, config.transitions.durationSec) * 1000L;
        updateTarget(region.weather.get(key), percent / 100.0, now, ramp);
        updateTarget(region.forced.get(key), percent / 100.0, now, ramp);
        save();
        return null;
    }

    public synchronized String setDuration(String name, WeatherType type, int seconds) {
        Region region = get(name);
        if (region == null) return "No region named '" + name + "' exists.";
        String key = type.name();
        region.durationSettings.put(key, seconds);
        Effect effect = region.weather.get(key);
        if (effect != null) {
            long now = System.currentTimeMillis();
            effect.endAtMs = now + seconds * 1000L;
            effect.rampDownMs = Math.min(seconds * 1000L,
                    Math.max(0, config.type(type).rampDownSec) * 1000L);
        }
        save();
        return null;
    }

    /** Returns a per-player copy of the global weather intensities with all containing regions merged in. */
    public synchronized float[] merge(ServerWorld world, BlockPos pos, float[] global, long nowMs) {
        float[] result = global.clone();
        String dimension = world.getRegistryKey().getValue().toString();
        float[] forcedValues = new float[WeatherType.ALL.length];

        for (Region region : regions.values()) {
            if (!region.dimension.equals(dimension) || !region.contains(pos)) continue;
            applyEffects(region.weather, result, nowMs);
            collectForcedEffects(region.forced, forcedValues, nowMs);
        }

        // Forced effects replace the same global or normal regional weather type.
        for (WeatherType type : WeatherType.ALL) {
            float forcedValue = forcedValues[type.ordinal()];
            if (forcedValue > 0.003f) result[type.ordinal()] = forcedValue;
        }

        double forcedRain = forcedValues[WeatherType.RAIN.ordinal()];
        double forcedSnow = forcedValues[WeatherType.SNOW.ordinal()];
        double forcedBlizzard = forcedValues[WeatherType.BLIZZARD.ordinal()];
        // Forced precipitation replaces conflicting rain/snow/blizzard weather inside the region.
        double snowPrecipitation = Math.max(forcedSnow, forcedBlizzard);
        if (forcedRain > 0.003 && forcedRain >= snowPrecipitation) {
            result[WeatherType.RAIN.ordinal()] = (float) forcedRain;
            result[WeatherType.SNOW.ordinal()] = 0.0f;
            result[WeatherType.BLIZZARD.ordinal()] = 0.0f;
        } else if (snowPrecipitation > 0.003) {
            result[WeatherType.RAIN.ordinal()] = 0.0f;
            result[WeatherType.SNOW.ordinal()] = (float) forcedSnow;
            result[WeatherType.BLIZZARD.ordinal()] = (float) forcedBlizzard;
        }
        return result;
    }

    public synchronized boolean hasActiveEffects() {
        for (Region region : regions.values()) {
            if (!region.weather.isEmpty() || !region.forced.isEmpty()) return true;
        }
        return false;
    }

    public synchronized boolean hasActiveType(WeatherType type, long nowMs) {
        String key = type.name();
        for (Region region : regions.values()) {
            if (effectIntensity(region.weather.get(key), nowMs) > 0.003
                    || effectIntensity(region.forced.get(key), nowMs) > 0.003) return true;
        }
        return false;
    }

    public synchronized void tick(long nowMs) {
        boolean changed = false;
        for (Region region : regions.values()) {
            changed |= prune(region.weather, nowMs);
            changed |= prune(region.forced, nowMs);
        }
        if (changed) save();
    }

    private static void applyEffects(Map<String, Effect> effects, float[] output, long nowMs) {
        for (Map.Entry<String, Effect> entry : effects.entrySet()) {
            WeatherType type = WeatherType.parse(entry.getKey());
            if (type == null || type == WeatherType.CLEAR) continue;
            double value = effectIntensity(entry.getValue(), nowMs);
            int index = type.ordinal();
            output[index] = (float) Math.max(output[index], value);
        }
    }

    private static void collectForcedEffects(Map<String, Effect> effects, float[] forcedValues, long nowMs) {
        for (Map.Entry<String, Effect> entry : effects.entrySet()) {
            WeatherType type = WeatherType.parse(entry.getKey());
            if (type == null || type == WeatherType.CLEAR) continue;
            int index = type.ordinal();
            forcedValues[index] = (float) Math.max(forcedValues[index], effectIntensity(entry.getValue(), nowMs));
        }
    }

    private static double effectIntensity(Effect effect, long nowMs) {
        return effect == null ? 0.0 : effect.intensity(nowMs);
    }

    private void updateTarget(Effect effect, double target, long now, long rampMs) {
        if (effect == null || effect.expired(now)) return;
        double current = effect.intensity(now);
        effect.startAtMs = now;
        effect.startIntensity = current;
        effect.targetIntensity = target;
        effect.rampUpMs = rampMs;
    }

    private void fadeOut(Effect effect, long now) {
        double current = effect.intensity(now);
        long transition = Math.max(0, config.transitions.durationSec) * 1000L;
        effect.startAtMs = now;
        effect.startIntensity = current;
        effect.targetIntensity = 0.0;
        effect.rampUpMs = transition;
        effect.rampDownMs = 0L;
        effect.endAtMs = now + transition;
    }

    private static boolean prune(Map<String, Effect> effects, long nowMs) {
        int before = effects.size();
        effects.entrySet().removeIf(entry -> entry.getValue().expired(nowMs));
        return effects.size() != before;
    }

    private int randomDuration(WeatherConfig.TypeConfig typeConfig) {
        int minimum = Math.max(1, typeConfig.minDurationSec);
        int maximum = Math.max(minimum, typeConfig.maxDurationSec);
        return minimum == maximum ? minimum : ThreadLocalRandom.current().nextInt(minimum, maximum + 1);
    }

    private static String normalizeName(String name) {
        if (name == null) return null;
        String key = name.trim().toLowerCase(Locale.ROOT);
        return key.matches("[a-z0-9_-]{1,32}") ? key : null;
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            Store store = WeatherConfig.gson().fromJson(Files.readString(file), Store.class);
            if (store != null && store.regions != null) {
                regions.clear();
                for (Map.Entry<String, Region> entry : store.regions.entrySet()) {
                    Region region = entry.getValue();
                    if (region == null || normalizeName(entry.getKey()) == null) continue;
                    region.name = normalizeName(entry.getKey());
                    if (region.weather == null) region.weather = new LinkedHashMap<>();
                    if (region.forced == null) region.forced = new LinkedHashMap<>();
                    if (region.intensitySettings == null) region.intensitySettings = new LinkedHashMap<>();
                    if (region.durationSettings == null) region.durationSettings = new LinkedHashMap<>();
                    regions.put(region.name, region);
                }
            }
            EastWeather.LOG.info("Loaded {} East Weather regions", regions.size());
        } catch (Exception exception) {
            EastWeather.LOG.error("Could not load East Weather regions from {}", file, exception);
        }
    }

    private synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Store store = new Store();
            store.regions = new LinkedHashMap<>(regions);
            Files.writeString(file, WeatherConfig.gson().toJson(store));
        } catch (IOException exception) {
            EastWeather.LOG.error("Could not save East Weather regions to {}", file, exception);
        }
    }

    public static final class Region {
        public String name;
        public String dimension;
        public int minX, minY, minZ, maxX, maxY, maxZ;
        public Map<String, Effect> weather = new LinkedHashMap<>();
        public Map<String, Effect> forced = new LinkedHashMap<>();
        public Map<String, Integer> intensitySettings = new LinkedHashMap<>();
        public Map<String, Integer> durationSettings = new LinkedHashMap<>();

        public boolean contains(BlockPos pos) {
            return pos.getX() >= minX && pos.getX() <= maxX
                    && pos.getY() >= minY && pos.getY() <= maxY
                    && pos.getZ() >= minZ && pos.getZ() <= maxZ;
        }
    }

    public static final class Effect {
        public long startAtMs;
        /** 0 means indefinite. */
        public long endAtMs;
        public double startIntensity;
        public double targetIntensity;
        public long rampUpMs;
        public long rampDownMs;

        public Effect() { }

        public Effect(long startAtMs, long endAtMs, double startIntensity, double targetIntensity,
                      long rampUpMs, long rampDownMs) {
            this.startAtMs = startAtMs;
            this.endAtMs = endAtMs;
            this.startIntensity = startIntensity;
            this.targetIntensity = targetIntensity;
            this.rampUpMs = rampUpMs;
            this.rampDownMs = rampDownMs;
        }

        public double intensity(long nowMs) {
            if (expired(nowMs)) return 0.0;
            double value = rampValue(nowMs);
            if (endAtMs > 0 && targetIntensity > 0.0 && rampDownMs > 0) {
                long fadeAt = endAtMs - rampDownMs;
                if (nowMs >= fadeAt) {
                    double from = rampValue(fadeAt);
                    double progress = clamp((double) (nowMs - fadeAt) / (double) rampDownMs, 0.0, 1.0);
                    value = from * (1.0 - easeInOut(progress));
                }
            }
            return clamp(value, 0.0, 1.0);
        }

        private double rampValue(long nowMs) {
            if (rampUpMs <= 0) return targetIntensity;
            double progress = clamp((double) (nowMs - startAtMs) / (double) rampUpMs, 0.0, 1.0);
            return startIntensity + (targetIntensity - startIntensity) * easeOut(progress);
        }

        public boolean expired(long nowMs) {
            return endAtMs > 0 && nowMs >= endAtMs;
        }

        private static double easeOut(double value) { return 1.0 - (1.0 - value) * (1.0 - value); }
        private static double easeInOut(double value) {
            return value < 0.5 ? 2.0 * value * value : 1.0 - Math.pow(-2.0 * value + 2.0, 2.0) / 2.0;
        }
        private static double clamp(double value, double min, double max) { return Math.max(min, Math.min(max, value)); }
    }

    private static final class Store {
        Map<String, Region> regions = new LinkedHashMap<>();
    }

    private static final class Selection {
        final String dimension;
        BlockPos first;
        BlockPos second;
        Selection(String dimension) { this.dimension = dimension; }
    }
}