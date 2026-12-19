#!/usr/bin/env python3
from pathlib import Path
import re
import shutil
import sys

root = Path(sys.argv[1]).resolve()
manager_path = root / "server/src/main/java/eastsmp/weather/server/WeatherManager.java"
commands_path = root / "server/src/main/java/eastsmp/weather/server/WeatherCommands.java"
template_root = Path(__file__).resolve().parents[1]
region_source = template_root / "tools/region-source/server/WeatherRegionManager.java"
region_commands_source = template_root / "tools/region-source/server/WeatherRegionCommands.java"

for path in (manager_path, commands_path):
    if not path.exists():
        raise SystemExit(f"Expected recovered source file not found: {path}")

manager = manager_path.read_text()
commands = commands_path.read_text()

field_anchor = "    private final MinecraftServer server;"
if "private final WeatherRegionManager regions;" not in manager:
    if field_anchor not in manager:
        raise SystemExit("Could not find WeatherManager server field for region integration")
    manager = manager.replace(field_anchor, field_anchor + "\n    private final WeatherRegionManager regions;\n"
        "    private final Map<UUID, float[]> lastSentByPlayer = new HashMap<>();\n"
        "    private final Map<UUID, Atmosphere> lastAtmoByPlayer = new HashMap<>();\n"
        "    private final Map<UUID, Long> lastSyncByPlayer = new HashMap<>();", 1)

if "this.regions = new WeatherRegionManager(server, cfg);" not in manager:
    constructor_anchor = "        this.server = server;"
    if constructor_anchor not in manager:
        raise SystemExit("Could not find WeatherManager server assignment for region initialization")
    manager = manager.replace(constructor_anchor,
        constructor_anchor + "\n        this.regions = new WeatherRegionManager(server, cfg);", 1)

accessor_anchor = "    public WeatherConfig config() {"
if "public WeatherRegionManager regions()" not in manager:
    if accessor_anchor not in manager:
        raise SystemExit("Could not find WeatherManager config accessor")
    manager = manager.replace(accessor_anchor,
        "    public WeatherRegionManager regions() {\n        return this.regions;\n    }\n\n" + accessor_anchor, 1)

tick_anchor = "        long now = System.nanoTime();\n        Arrays.fill(this.cur, 0.0f);"
if "this.regions.tick(System.currentTimeMillis());" not in manager:
    if tick_anchor not in manager:
        raise SystemExit("Could not find WeatherManager tick anchor")
    manager = manager.replace(tick_anchor,
        "        long now = System.nanoTime();\n        this.regions.tick(System.currentTimeMillis());\n        Arrays.fill(this.cur, 0.0f);", 1)

if "this.regions.applyConfig(c);" not in manager:
    manager = manager.replace("        this.cfg = c;", "        this.cfg = c;\n        if (this.regions != null) this.regions.applyConfig(c);", 1)

manager = manager.replace("this.atmo = this.computeAtmosphere();", "this.atmo = this.computeAtmosphere(this.cur);", 1)
manager = manager.replace("    private Atmosphere computeAtmosphere() {", "    private Atmosphere computeAtmosphere(float[] intensities) {", 1)
start = manager.find("    private Atmosphere computeAtmosphere(float[] intensities) {")
end = manager.find("    private static int parseRgb", start)
if start < 0 or end < 0:
    raise SystemExit("Could not isolate computeAtmosphere")
block = manager[start:end].replace("this.cur[t.ordinal()]", "intensities[t.ordinal()]")
manager = manager[:start] + block + manager[end:]

old_payload = re.search(r"    private WeatherSyncPayload payload\(\) \{.*?\n    }\n", manager, re.S)
if old_payload:
    manager = manager[:old_payload.start()] + """    private WeatherSyncPayload payload(float[] intensities, Atmosphere atmosphere) {
        return new WeatherSyncPayload(intensities.clone(), atmosphere.visibility(), atmosphere.tint(),
                atmosphere.tintStrength(), atmosphere.darken());
    }

    private boolean syncNeeded(UUID playerId, float[] intensities, Atmosphere atmosphere, long now) {
        float[] previous = this.lastSentByPlayer.get(playerId);
        boolean changed = previous == null;
        if (!changed) {
            for (int i = 0; i < intensities.length; i++) {
                if (Math.abs(intensities[i] - previous[i]) > 0.004f) {
                    changed = true;
                    break;
                }
            }
        }
        Atmosphere previousAtmo = this.lastAtmoByPlayer.get(playerId);
        if (!changed && previousAtmo != null) {
            changed = Math.abs(atmosphere.visibility() - previousAtmo.visibility()) > 1.0f
                    || Math.abs(atmosphere.tintStrength() - previousAtmo.tintStrength()) > 0.01f
                    || Math.abs(atmosphere.darken() - previousAtmo.darken()) > 0.01f
                    || atmosphere.tint() != previousAtmo.tint();
        }
        long last = this.lastSyncByPlayer.getOrDefault(playerId, 0L);
        return changed || now - last >= 2_000_000_000L;
    }

    private static boolean hasActiveIntensity(float[] intensities) {
        for (float intensity : intensities) if (intensity > 0.003f) return true;
        return false;
    }

""" + manager[old_payload.end():]
else:
    raise SystemExit("Could not find original payload() method")

broadcast_start = manager.find("    private void broadcast(long now) {")
broadcast_end = manager.find("    private double exposure(", broadcast_start)
if broadcast_start < 0 or broadcast_end < 0:
    raise SystemExit("Could not isolate broadcast method")
new_broadcast = """    private void broadcast(long now) {
        boolean globalActive = hasActiveIntensity(this.cur);
        if (!globalActive && !this.regions.hasActiveEffects() && !this.wasActive) return;

        int stagger = Math.max(1, this.cfg.particles.playerStagger);
        int slot = this.tick / Math.max(1, this.cfg.particles.updateIntervalTicks);
        boolean[] fire = this.cfg.audio.enabled ? this.soundsDue(now) : null;

        for (ServerWorld world : this.server.getWorlds()) {
            boolean globalDimension = this.dimOn(world);
            float[] baseIntensities = globalDimension ? this.cur : new float[this.cur.length];
            for (ServerPlayerEntity player : world.getPlayers()) {
                boolean moddedClient = ServerPlayNetworking.canSend(player, WeatherSyncPayload.ID);
                float[] playerIntensities = this.regions.merge(world, player.getBlockPos(), baseIntensities,
                        System.currentTimeMillis());
                boolean playerActive = hasActiveIntensity(playerIntensities);
                Atmosphere playerAtmosphere = this.computeAtmosphere(playerIntensities);
                UUID playerId = player.getUuid();

                if (moddedClient && this.syncNeeded(playerId, playerIntensities, playerAtmosphere, now)) {
                    ServerPlayNetworking.send(player, this.payload(playerIntensities, playerAtmosphere));
                    this.lastSentByPlayer.put(playerId, playerIntensities.clone());
                    this.lastAtmoByPlayer.put(playerId, playerAtmosphere);
                    this.lastSyncByPlayer.put(playerId, now);
                }
                if (playerActive && (moddedClient || (player.getId() + slot) % stagger == 0)) {
                    this.spawnWeatherParticles(world, player, moddedClient ? 1 : stagger, moddedClient,
                            playerIntensities);
                }
                if (world.getRegistryKey() == World.OVERWORLD) {
                    this.updateRain(world, player, moddedClient, playerIntensities);
                }

                if (fire != null) {
                    for (int i = 0; i < fire.length; i++) {
                        if (!fire[i] || playerIntensities[i] <= 0.003f || this.exposure(world, player) <= 0.25
                                || i == WeatherType.RAIN.ordinal() && (moddedClient
                                || this.precipAt(world, player) != Biome.Precipitation.NONE)) continue;
                        this.playAmbient(player, i, playerIntensities[i]);
                    }
                }
            }
        }
        this.wasActive = globalActive || this.regions.hasActiveEffects();
    }

"""
manager = manager[:broadcast_start] + new_broadcast + manager[broadcast_end:]

manager = manager.replace("private void updateRain(ServerWorld w, ServerPlayerEntity p, boolean mod)",
                          "private void updateRain(ServerWorld w, ServerPlayerEntity p, boolean mod, float[] intensities)")
manager = manager.replace("private void updateRain(class_3218 w, class_3222 p, boolean mod)",
                          "private void updateRain(class_3218 w, class_3222 p, boolean mod, float[] intensities)")
update_start = manager.find("    private void updateRain(")
update_end = manager.find("    private boolean[] soundsDue", update_start)
if update_start < 0 or update_end < 0:
    raise SystemExit("Could not isolate updateRain method")
update_block = manager[update_start:update_end].replace("this.cur[WeatherType.RAIN.ordinal()]", "intensities[WeatherType.RAIN.ordinal()]")
update_block = update_block.replace("this.cur[WeatherType.SNOW.ordinal()]", "intensities[WeatherType.SNOW.ordinal()]")
update_block = update_block.replace("this.cur[WeatherType.BLIZZARD.ordinal()]", "intensities[WeatherType.BLIZZARD.ordinal()]")
manager = manager[:update_start] + update_block + manager[update_end:]

manager = manager.replace(
    "if (this.sounds[i] == null || this.cur[i] < 0.05f || now - this.nextSound[i] < 0L) continue;",
    "if (this.sounds[i] == null || (this.cur[i] < 0.05f\n"
    "                    && !this.regions.hasActiveType(t, System.currentTimeMillis()))\n"
    "                    || now - this.nextSound[i] < 0L) continue;"
)

manager = manager.replace(
    "private void playAmbient(ServerPlayerEntity p, int i)",
    "private void playAmbient(ServerPlayerEntity p, int i, float intensity)"
)
manager = manager.replace(
    "private void playAmbient(class_3222 p, int i)",
    "private void playAmbient(class_3222 p, int i, float intensity)"
)
manager = manager.replace(
    "(0.3 + 0.7 * (double)this.cur[i])",
    "(0.3 + 0.7 * (double)intensity)"
)

# CFR can widen the generic sound-event argument to Object; restore its mapped type.
manager = manager.replace(
    "Registries.SOUND_EVENT.getEntry((Object)this.sounds[i])",
    "Registries.SOUND_EVENT.getEntry(this.sounds[i])"
)

manager = manager.replace("private void spawnWeatherParticles(ServerWorld w, ServerPlayerEntity p, int stagger, boolean clientAddon)",
                          "private void spawnWeatherParticles(ServerWorld w, ServerPlayerEntity p, int stagger, boolean clientAddon, float[] intensities)")
manager = manager.replace("private void spawnWeatherParticles(class_3218 w, class_3222 p, int stagger, boolean clientAddon)",
                          "private void spawnWeatherParticles(class_3218 w, class_3222 p, int stagger, boolean clientAddon, float[] intensities)")
particle_start = manager.find("    private void spawnWeatherParticles(")
particle_end = manager.find("    private void haze(", particle_start)
if particle_start < 0 or particle_end < 0:
    raise SystemExit("Could not isolate spawnWeatherParticles method")
particle_block = manager[particle_start:particle_end].replace("this.cur[t.ordinal()]", "intensities[t.ordinal()]")
manager = manager[:particle_start] + particle_block + manager[particle_end:]

join_start = manager.find("    public void onJoin(")
leave_end = manager.find("    private static String fmt", join_start)
if join_start < 0 or leave_end < 0:
    raise SystemExit("Could not isolate join/leave callbacks")
manager = manager[:join_start] + """    public void onJoin(ServerPlayerEntity player) {
        UUID playerId = player.getUuid();
        boolean globalDimension = this.dimOn(player.getEntityWorld());
        float[] baseIntensities = globalDimension ? this.cur : new float[this.cur.length];
        float[] local = this.regions.merge(player.getEntityWorld(), player.getBlockPos(), baseIntensities,
                System.currentTimeMillis());
        Atmosphere localAtmosphere = this.computeAtmosphere(local);
        if (ServerPlayNetworking.canSend(player, WeatherSyncPayload.ID)) {
            ServerPlayNetworking.send(player, this.payload(local, localAtmosphere));
            this.lastSentByPlayer.put(playerId, local.clone());
            this.lastAtmoByPlayer.put(playerId, localAtmosphere);
            this.lastSyncByPlayer.put(playerId, System.nanoTime());
        }
        this.lastGradient.remove(playerId);
    }

    public void onLeave(ServerPlayerEntity player) {
        UUID playerId = player.getUuid();
        this.lastGradient.remove(playerId);
        this.lastSentByPlayer.remove(playerId);
        this.lastAtmoByPlayer.remove(playerId);
        this.lastSyncByPlayer.remove(playerId);
    }

""" + manager[leave_end:]

manager_path.write_text(manager)

if "WeatherRegionCommands.register(d);" not in commands:
    anchor = "        d.register(f);\n    }\n\n    private static LiteralArgumentBuilder<"
    if anchor not in commands:
        anchor = "        d.register(f);\n    }\n\n    private static LiteralArgumentBuilder<class_2168>"
    if anchor not in commands:
        raise SystemExit("Could not find end of WeatherCommands.register()")
    commands = commands.replace(anchor, "        d.register(f);\n        WeatherRegionCommands.register(d);\n    }\n\n    private static LiteralArgumentBuilder<" + anchor.split("LiteralArgumentBuilder<", 1)[1], 1)
commands_path.write_text(commands)

# Restore generic payload and precipitation types lost by decompilation.
client_path = root / "client/src/main/java/eastsmp/weather/client/EastWeatherClient.java"
mixin_path = root / "client/src/main/java/eastsmp/weather/client/mixin/WeatherRenderingMixin.java"
client_source = client_path.read_text()
client_source = client_source.replace(
    "ClientWeatherState.apply(payload)",
    "ClientWeatherState.apply((WeatherSyncPayload) payload)"
)
if "import eastsmp.weather.net.WeatherSyncPayload;" not in client_source:
    client_source = client_source.replace(
        "import eastsmp.weather.client.ClientWeatherState;",
        "import eastsmp.weather.client.ClientWeatherState;\\nimport eastsmp.weather.net.WeatherSyncPayload;"
    )
client_path.write_text(client_source)

mixin_source = mixin_path.read_text()
mixin_source = mixin_source.replace(
    "cir.setReturnValue((Object)Biome.Precipitation.SNOW)",
    "cir.setReturnValue(Biome.Precipitation.SNOW)"
)
mixin_source = mixin_source.replace(
    "cir.setReturnValue((Object)Biome.Precipitation.RAIN)",
    "cir.setReturnValue(Biome.Precipitation.RAIN)"
)
mixin_path.write_text(mixin_source)

shutil.copy2(region_source, manager_path.parent / "WeatherRegionManager.java")
shutil.copy2(region_commands_source, manager_path.parent / "WeatherRegionCommands.java")
print("Patched mapped East Weather sources with named weather regions and per-player regional weather.")

# Build workflow trigger: regional weather source is ready for compilation.
