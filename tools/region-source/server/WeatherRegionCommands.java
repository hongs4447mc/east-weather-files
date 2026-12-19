package eastsmp.weather.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import eastsmp.weather.EastWeather;
import eastsmp.weather.core.WeatherType;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.entity.Entity;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/** Admin-only command tree for WorldEdit-style named weather areas. */
public final class WeatherRegionCommands {
    private static final Predicate<ServerCommandSource> ADMIN =
            CommandManager.requirePermissionLevel(CommandManager.GAMEMASTERS_CHECK);

    private WeatherRegionCommands() { }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        LiteralArgumentBuilder<ServerCommandSource> root = CommandManager.literal("weatherregion").requires(ADMIN);
        root.then(CommandManager.literal("pos1")
                .then(CommandManager.argument("pos", BlockPosArgumentType.blockPos())
                        .executes(context -> setPosition(context, true))));
        root.then(CommandManager.literal("pos2")
                .then(CommandManager.argument("pos", BlockPosArgumentType.blockPos())
                        .executes(context -> setPosition(context, false))));
        root.then(CommandManager.literal("create")
                .then(CommandManager.argument("name", StringArgumentType.word())
                        .executes(context -> create(context))));
        root.then(CommandManager.literal("list").executes(WeatherRegionCommands::list));
        root.then(CommandManager.literal("delete")
                .then(CommandManager.argument("name", StringArgumentType.word())
                        .suggests(WeatherRegionCommands::suggestRegions)
                        .executes(context -> delete(context))));

        root.then(CommandManager.argument("region", StringArgumentType.word())
                .suggests(WeatherRegionCommands::suggestRegions)
                .then(CommandManager.literal("info").executes(WeatherRegionCommands::info))
                .then(CommandManager.literal("rename")
                        .then(CommandManager.argument("newName", StringArgumentType.word())
                                .executes(WeatherRegionCommands::rename)))
                .then(CommandManager.literal("clear").executes(WeatherRegionCommands::clear))
                .then(weatherBranch("weather", false))
                .then(weatherBranch("force", true))
                .then(CommandManager.literal("intensity")
                        .then(CommandManager.argument("type", StringArgumentType.word())
                                .then(CommandManager.argument("percent", IntegerArgumentType.integer(0, 100))
                                        .executes(WeatherRegionCommands::intensity))))
                .then(CommandManager.literal("duration")
                        .then(CommandManager.argument("type", StringArgumentType.word())
                                .then(CommandManager.argument("time", StringArgumentType.word())
                                        .executes(WeatherRegionCommands::duration)))));
        dispatcher.register(root);
    }

    private static LiteralArgumentBuilder<ServerCommandSource> weatherBranch(String command, boolean forced) {
        LiteralArgumentBuilder<ServerCommandSource> branch = CommandManager.literal(command)
                .then(CommandManager.argument("type", StringArgumentType.word())
                        .then(CommandManager.literal("on").executes(context -> setWeather(context, forced, true)))
                        .then(CommandManager.literal("off").executes(context -> setWeather(context, forced, false))));
        return branch;
    }

    private static int setPosition(CommandContext<ServerCommandSource> context, boolean first) {
        ServerCommandSource source = context.getSource();
        BlockPos pos = BlockPosArgumentType.getBlockPos(context, "pos");
        String dimension = source.getWorld().getRegistryKey().getValue().toString();
        regions().setPosition(selectionOwner(source), dimension, pos, first);
        return success(source, (first ? "Position 1" : "Position 2") + " set to "
                + pos.getX() + " " + pos.getY() + " " + pos.getZ() + " in " + dimension + ".");
    }

    private static int create(CommandContext<ServerCommandSource> context) {
        ServerCommandSource source = context.getSource();
        String name = StringArgumentType.getString(context, "name");
        String error = regions().create(selectionOwner(source), name,
                source.getWorld().getRegistryKey().getValue().toString());
        if (error != null) return error(source, error);
        WeatherRegionManager.Region region = regions().get(name);
        return success(source, "Created region '" + name.toLowerCase(Locale.ROOT) + "' covering X "
                + region.minX + ".." + region.maxX + ", Y " + region.minY + ".." + region.maxY
                + ", Z " + region.minZ + ".." + region.maxZ + " in " + region.dimension + ".");
    }

    private static int list(CommandContext<ServerCommandSource> context) {
        List<String> names = regions().regionNames();
        if (names.isEmpty()) return success(context.getSource(), "No weather regions have been created yet.");
        return success(context.getSource(), "Weather regions (" + names.size() + "): " + String.join(", ", names));
    }

    private static int delete(CommandContext<ServerCommandSource> context) {
        String name = StringArgumentType.getString(context, "name");
        String error = regions().delete(name);
        return error == null ? success(context.getSource(), "Deleted weather region '" + name + "'.")
                : error(context.getSource(), error);
    }

    private static int info(CommandContext<ServerCommandSource> context) {
        String name = StringArgumentType.getString(context, "region");
        WeatherRegionManager.Region region = regions().get(name);
        if (region == null) return error(context.getSource(), "No region named '" + name + "' exists.");
        success(context.getSource(), "Region '" + region.name + "' | dimension " + region.dimension
                + " | X " + region.minX + ".." + region.maxX
                + " | Y " + region.minY + ".." + region.maxY
                + " | Z " + region.minZ + ".." + region.maxZ);
        success(context.getSource(), "Normal effects: " + effectNames(region.weather)
                + " | Forced effects: " + effectNames(region.forced));
        return 1;
    }

    private static int rename(CommandContext<ServerCommandSource> context) {
        String oldName = StringArgumentType.getString(context, "region");
        String newName = StringArgumentType.getString(context, "newName");
        String error = regions().rename(oldName, newName);
        return error == null ? success(context.getSource(), "Renamed region '" + oldName + "' to '" + newName + "'.")
                : error(context.getSource(), error);
    }

    private static int clear(CommandContext<ServerCommandSource> context) {
        String name = StringArgumentType.getString(context, "region");
        String error = regions().clear(name);
        return error == null ? success(context.getSource(), "Cleared all weather effects in region '" + name + "'.")
                : error(context.getSource(), error);
    }

    private static int setWeather(CommandContext<ServerCommandSource> context, boolean forced, boolean enabled) {
        String name = StringArgumentType.getString(context, "region");
        WeatherType type = parseType(context);
        if (type == null || type == WeatherType.CLEAR)
            return error(context.getSource(), "Choose a weather type other than clear. Valid types: " + weatherTypes());
        String error = regions().setWeather(name, type, enabled, forced);
        if (error != null) return error(context.getSource(), error);
        return success(context.getSource(), (forced ? "Forced " : "Regional ") + type.lower()
                + (enabled ? " enabled" : " disabled") + " in region '" + name + "'.");
    }

    private static int intensity(CommandContext<ServerCommandSource> context) {
        String name = StringArgumentType.getString(context, "region");
        WeatherType type = parseType(context);
        if (type == null || type == WeatherType.CLEAR)
            return error(context.getSource(), "Choose a weather type other than clear. Valid types: " + weatherTypes());
        int percent = IntegerArgumentType.getInteger(context, "percent");
        String error = regions().setIntensity(name, type, percent);
        return error == null ? success(context.getSource(), type.lower() + " intensity for '" + name + "' set to " + percent + "%.")
                : error(context.getSource(), error);
    }

    private static int duration(CommandContext<ServerCommandSource> context) {
        String name = StringArgumentType.getString(context, "region");
        WeatherType type = parseType(context);
        if (type == null || type == WeatherType.CLEAR)
            return error(context.getSource(), "Choose a weather type other than clear. Valid types: " + weatherTypes());
        String raw = StringArgumentType.getString(context, "time");
        Integer seconds = parseDuration(raw);
        if (seconds == null) return error(context.getSource(), "Invalid duration. Use examples like 30s, 10m, 2h, or 600.");
        String error = regions().setDuration(name, type, seconds);
        return error == null ? success(context.getSource(), "Default regional " + type.lower() + " duration for '" + name + "' set to " + raw + ".")
                : error(context.getSource(), error);
    }

    private static WeatherType parseType(CommandContext<ServerCommandSource> context) {
        return WeatherType.parse(StringArgumentType.getString(context, "type"));
    }

    private static Integer parseDuration(String value) {
        try {
            String text = value.trim().toLowerCase(Locale.ROOT);
            long multiplier = 1;
            if (text.endsWith("s")) text = text.substring(0, text.length() - 1);
            else if (text.endsWith("m")) { multiplier = 60; text = text.substring(0, text.length() - 1); }
            else if (text.endsWith("h")) { multiplier = 3600; text = text.substring(0, text.length() - 1); }
            long seconds = Math.multiplyExact(Long.parseLong(text), multiplier);
            if (seconds < 1 || seconds > 604800) return null;
            return (int) seconds;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestRegions(
            CommandContext<ServerCommandSource> context, SuggestionsBuilder builder) {
        return CommandSource.suggestMatching(regions().regionNames(), builder);
    }

    private static WeatherRegionManager regions() {
        if (EastWeather.manager() == null) throw new IllegalStateException("Weather manager is not ready");
        return EastWeather.manager().regions();
    }

    private static String selectionOwner(ServerCommandSource source) {
        Entity entity = source.getEntity();
        return entity == null ? "source:" + source.getName() : "player:" + entity.getUuid();
    }

    private static String effectNames(java.util.Map<String, WeatherRegionManager.Effect> effects) {
        return effects.isEmpty() ? "none" : String.join(", ", effects.keySet());
    }

    private static String weatherTypes() {
        return String.join(", ", java.util.Arrays.stream(WeatherType.values())
                .filter(type -> type != WeatherType.CLEAR).map(WeatherType::lower).toList());
    }

    private static int success(ServerCommandSource source, String message) {
        source.sendFeedback(() -> Text.literal(message), true);
        return 1;
    }

    private static int error(ServerCommandSource source, String message) {
        source.sendError(Text.literal(message));
        return 0;
    }
}