package io.shantek;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.core.Holder;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.io.*;
import java.util.*;
import java.util.stream.Collectors;

public class EffectMonitor implements ClientModInitializer {

    enum DisplayMode {
        TITLE, ACTION_BAR, CHAT
    }

    enum EffectFilter {
        ALL, POSITIVE, NEGATIVE
    }

    enum HudPosition {
        OFF, TOP_LEFT, TOP_RIGHT, BOTTOM_RIGHT
    }

    private static final List<Integer> DEFAULT_THRESHOLDS = List.of(60, 30, 5);
    private static final int TICKS_PER_SECOND = 20;
    private static final int HUD_ICON_SIZE = 18;
    private static final int HUD_MARGIN = 4;
    // Leaves room for the two rows of vanilla effect icons
    private static final int HUD_TOP_RIGHT_OFFSET = 54;

    private DisplayMode currentMode = DisplayMode.ACTION_BAR;
    private EffectFilter effectFilter = EffectFilter.ALL;
    private HudPosition hudPosition = HudPosition.TOP_LEFT;
    private boolean soundEnabled = true;
    private boolean notificationsEnabled = true;

    // Remaining ticks of each active effect, as of the previous client tick
    private final Map<Holder<MobEffect>, Integer> lastDurations = new HashMap<>();
    private final List<Integer> thresholds = new ArrayList<>(DEFAULT_THRESHOLDS);

    private KeyMapping openConfigKey;
    private KeyMapping toggleNotificationsKey;

    private final File configFile = new File("config/effectmonitor.properties");

    @Override
    public void onInitializeClient() {
        loadSettings();

        KeyMapping.Category keyCategory = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath("effectmonitor", "main")
        );

        openConfigKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.effectmonitor.config",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                keyCategory
        ));

        toggleNotificationsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.effectmonitor.toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                keyCategory
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfigKey.consumeClick()) {
                client.gui.setScreen(new ConfigScreen());
            }

            while (toggleNotificationsKey.consumeClick()) {
                notificationsEnabled = !notificationsEnabled;
                saveSettings();
                if (client.player != null) {
                    client.player.sendSystemMessage(Component.literal("Effect Monitor notifications: " + (notificationsEnabled ? "Enabled" : "Disabled")));
                }
            }

            if (client.player == null) {
                lastDurations.clear();
                return;
            }

            checkEffects(client, client.player);
        });

        HudElementRegistry.attachElementAfter(
                VanillaHudElements.MOB_EFFECTS,
                Identifier.fromNamespaceAndPath("effectmonitor", "expiring_effects"),
                this::drawHud
        );
    }

    private void checkEffects(Minecraft client, LocalPlayer player) {
        Map<Holder<MobEffect>, Integer> durations = new HashMap<>();
        // Effects to announce this tick, grouped by time left so they share one message
        Map<Integer, List<String>> expiring = new TreeMap<>();

        for (MobEffectInstance effect : player.getActiveEffects()) {
            if (effect.isInfiniteDuration()) continue;

            int duration = effect.getDuration();
            durations.put(effect.getEffect(), duration);

            // Only alert when counting down past a threshold. Effects that are new, refreshed, or
            // that started at or below the threshold never cross it.
            Integer previous = lastDurations.get(effect.getEffect());
            if (previous == null || !isMonitored(effect)) continue;

            boolean crossed = thresholds.stream()
                    .map(threshold -> threshold * TICKS_PER_SECOND)
                    .anyMatch(ticks -> previous > ticks && duration <= ticks);
            if (crossed) {
                expiring.computeIfAbsent(secondsLeft(duration), k -> new ArrayList<>())
                        .add(formatEffectName(effect.getEffect().value()));
            }
        }

        lastDurations.clear();
        lastDurations.putAll(durations);

        if (notificationsEnabled && !expiring.isEmpty()) {
            sendAlert(client, player, expiring);
        }
    }

    private void sendAlert(Minecraft client, LocalPlayer player, Map<Integer, List<String>> expiring) {
        String message = expiring.entrySet().stream()
                .map(entry -> String.join(", ", entry.getValue())
                        + (entry.getValue().size() == 1 ? " ends in " : " end in ")
                        + formatTime(entry.getKey()))
                .collect(Collectors.joining(" | "));

        switch (currentMode) {
            case TITLE -> {
                client.gui.hud.setTitle(Component.literal("⏳ Effect Fading"));
                client.gui.hud.setSubtitle(Component.literal(message));
                client.gui.hud.setTimes(10, 40, 10);
            }
            case ACTION_BAR -> player.sendOverlayMessage(Component.literal("⏳ " + message));
            case CHAT -> player.sendSystemMessage(Component.literal("⏳ " + message));
        }

        if (soundEnabled) {
            player.playSound(SoundEvents.NOTE_BLOCK_BASEDRUM.value(), 4.0F, 1.0F);
        }
    }

    private void drawHud(GuiGraphicsExtractor graphics) {
        Minecraft client = Minecraft.getInstance();
        if (hudPosition == HudPosition.OFF || client.player == null
                || client.gui.hud.getDebugOverlay().showDebugScreen()) return;

        int showBelow = Collections.max(thresholds) * TICKS_PER_SECOND;
        int urgentBelow = Collections.min(thresholds) * TICKS_PER_SECOND;

        List<MobEffectInstance> effects = client.player.getActiveEffects().stream()
                .filter(effect -> !effect.isInfiniteDuration() && effect.getDuration() <= showBelow)
                .filter(this::isMonitored)
                .sorted(Comparator.comparingInt(MobEffectInstance::getDuration))
                .toList();
        if (effects.isEmpty()) return;

        Font font = client.gui.hud.getFont();
        int rowHeight = HUD_ICON_SIZE + 2;
        boolean alignRight = hudPosition != HudPosition.TOP_LEFT;
        int x = alignRight ? graphics.guiWidth() - HUD_MARGIN - HUD_ICON_SIZE : HUD_MARGIN;
        int y = switch (hudPosition) {
            case TOP_RIGHT -> HUD_TOP_RIGHT_OFFSET;
            case BOTTOM_RIGHT -> graphics.guiHeight() - HUD_MARGIN - effects.size() * rowHeight;
            default -> HUD_MARGIN;
        };

        for (MobEffectInstance effect : effects) {
            boolean urgent = effect.getDuration() <= urgentBelow;
            boolean dimmed = urgent && effect.getDuration() / 5 % 2 == 0;
            String time = formatTime(secondsLeft(effect.getDuration()));

            graphics.blitSprite(GuiPipeline.TEXTURED, Hud.getMobEffectSprite(effect.getEffect()),
                    x, y, HUD_ICON_SIZE, HUD_ICON_SIZE, dimmed ? 0x60FFFFFF : 0xFFFFFFFF);
            graphics.text(font, time, alignRight ? x - 4 - font.width(time) : x + HUD_ICON_SIZE + 4,
                    y + 5, urgent ? 0xFFFF5555 : 0xFFFFFFFF);
            y += rowHeight;
        }
    }

    private boolean isMonitored(MobEffectInstance effect) {
        // Beacons and conduits constantly refresh their effects, so they are never really expiring
        if (effect.isAmbient()) return false;

        MobEffectCategory category = effect.getEffect().value().getCategory();
        return switch (effectFilter) {
            case ALL -> true;
            case POSITIVE -> category == MobEffectCategory.BENEFICIAL;
            case NEGATIVE -> category == MobEffectCategory.HARMFUL;
        };
    }

    private static int secondsLeft(int ticks) {
        return (ticks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND;
    }

    private static String formatTime(int seconds) {
        return seconds >= 60
                ? (seconds / 60) + "m" + (seconds % 60 > 0 ? " " + (seconds % 60) + "s" : "")
                : seconds + "s";
    }

    private static String formatEffectName(MobEffect effect) {
        return titleCase(effect.getDescriptionId().replace("effect.minecraft.", ""));
    }

    private static String titleCase(String name) {
        return Arrays.stream(name.split("_"))
                .filter(w -> !w.isEmpty())
                .map(w -> Character.toUpperCase(w.charAt(0)) + w.substring(1))
                .collect(Collectors.joining(" "));
    }

    private static String label(Enum<?> value) {
        return titleCase(value.name().toLowerCase(Locale.ROOT));
    }

    private static <E extends Enum<E>> E next(E value) {
        E[] values = value.getDeclaringClass().getEnumConstants();
        return values[(value.ordinal() + 1) % values.length];
    }

    private static <E extends Enum<E>> E readEnum(Properties props, String key, E fallback) {
        try {
            return Enum.valueOf(fallback.getDeclaringClass(), props.getProperty(key, fallback.name()).trim());
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private void loadSettings() {
        if (configFile.exists()) {
            try (FileReader reader = new FileReader(configFile)) {
                Properties props = new Properties();
                props.load(reader);
                // Versions up to 1.0.9 stored this mode as "ACTIONBAR", which falls back to ACTION_BAR
                currentMode = readEnum(props, "mode", DisplayMode.ACTION_BAR);
                soundEnabled = Boolean.parseBoolean(props.getProperty("sound", "true"));
                notificationsEnabled = Boolean.parseBoolean(props.getProperty("enabled", "true"));
                effectFilter = readEnum(props, "effectFilter", EffectFilter.ALL);
                hudPosition = readEnum(props, "hud", HudPosition.TOP_LEFT);

                String thresholdStr = props.getProperty("thresholds", "60,30,5");
                thresholds.clear();
                for (String s : thresholdStr.split(",")) {
                    try {
                        int val = Integer.parseInt(s.trim());
                        if (val > 0 && !thresholds.contains(val)) thresholds.add(val);
                    } catch (NumberFormatException ignored) {}
                }
                if (thresholds.isEmpty()) thresholds.addAll(DEFAULT_THRESHOLDS);
                thresholds.sort(Collections.reverseOrder());
            } catch (IOException | IllegalArgumentException ignored) {}
        }
    }

    private void saveSettings() {
        try {
            configFile.getParentFile().mkdirs();
            Properties props = new Properties();
            props.setProperty("mode", currentMode.name());
            props.setProperty("sound", Boolean.toString(soundEnabled));
            props.setProperty("enabled", Boolean.toString(notificationsEnabled));
            props.setProperty("effectFilter", effectFilter.name());
            props.setProperty("hud", hudPosition.name());
            props.setProperty("thresholds", thresholds.stream().map(Object::toString).collect(Collectors.joining(",")));
            try (FileWriter writer = new FileWriter(configFile)) {
                props.store(writer, "Effect Monitor Config");
            }
        } catch (IOException ignored) {}
    }

    private class ConfigScreen extends Screen {
        protected ConfigScreen() {
            super(Component.literal("Effect Monitor Config"));
        }

        @Override
        protected void init() {
            int centerX = this.width / 2;
            int buttonHeight = 20;
            int lineSpacing = 24;
            int columnWidth = 150;
            int leftX = centerX - columnWidth - 2;
            int rightX = centerX + 2;
            // Everything has to fit in 240 GUI pixels, the smallest height Minecraft scales to
            int sectionY = 30;

            this.addRenderableWidget(Button.builder(Component.literal("Mode: " + label(currentMode)), button -> {
                currentMode = next(currentMode);
                saveSettings();
                button.setMessage(Component.literal("Mode: " + label(currentMode)));
            }).bounds(leftX, sectionY, columnWidth, buttonHeight).build());

            this.addRenderableWidget(Button.builder(Component.literal("Sound: " + (soundEnabled ? "On" : "Off")), button -> {
                soundEnabled = !soundEnabled;
                saveSettings();
                button.setMessage(Component.literal("Sound: " + (soundEnabled ? "On" : "Off")));
            }).bounds(rightX, sectionY, columnWidth, buttonHeight).build());
            sectionY += lineSpacing;

            this.addRenderableWidget(Button.builder(Component.literal("Notifications: " + (notificationsEnabled ? "Enabled" : "Disabled")), button -> {
                notificationsEnabled = !notificationsEnabled;
                saveSettings();
                button.setMessage(Component.literal("Notifications: " + (notificationsEnabled ? "Enabled" : "Disabled")));
            }).bounds(leftX, sectionY, columnWidth, buttonHeight).build());

            this.addRenderableWidget(Button.builder(Component.literal("Effects Shown: " + label(effectFilter)), button -> {
                effectFilter = next(effectFilter);
                saveSettings();
                button.setMessage(Component.literal("Effects Shown: " + label(effectFilter)));
            }).bounds(rightX, sectionY, columnWidth, buttonHeight).build());
            sectionY += lineSpacing;

            this.addRenderableWidget(Button.builder(Component.literal("HUD: " + label(hudPosition)), button -> {
                hudPosition = next(hudPosition);
                saveSettings();
                button.setMessage(Component.literal("HUD: " + label(hudPosition)));
            }).bounds(leftX, sectionY, columnWidth * 2 + 4, buttonHeight).build());
            sectionY += lineSpacing + 6;

            for (int i = 0; i < thresholds.size(); i++) {
                final int index = i;
                int threshold = thresholds.get(index);
                int posY = sectionY + i * lineSpacing;

                this.addRenderableWidget(Button.builder(Component.literal("-"), b -> {
                    int newVal = threshold - 5;
                    if (newVal >= 5 && !thresholds.contains(newVal)) {
                        thresholds.set(index, newVal);
                        thresholds.sort(Collections.reverseOrder());
                        saveSettings();
                        Minecraft.getInstance().gui.setScreen(new ConfigScreen());
                    }
                }).bounds(centerX - 70, posY, 20, 20).tooltip(Tooltip.create(Component.literal("Decrease by 5s"))).build());

                this.addRenderableWidget(Button.builder(Component.literal(formatTime(threshold)), b -> {})
                        .bounds(centerX - 45, posY, 90, 20).build());

                this.addRenderableWidget(Button.builder(Component.literal("+"), b -> {
                    int newVal = threshold + 5;
                    if (newVal <= 240 && !thresholds.contains(newVal)) {
                        thresholds.set(index, newVal);
                        thresholds.sort(Collections.reverseOrder());
                        saveSettings();
                        Minecraft.getInstance().gui.setScreen(new ConfigScreen());
                    }
                }).bounds(centerX + 50, posY, 20, 20).tooltip(Tooltip.create(Component.literal("Increase by 5s"))).build());

                if (thresholds.size() > 1) {
                    this.addRenderableWidget(Button.builder(Component.literal("✕"), b -> {
                        thresholds.remove(index);
                        thresholds.sort(Collections.reverseOrder());
                        saveSettings();
                        Minecraft.getInstance().gui.setScreen(new ConfigScreen());
                    }).bounds(centerX + 75, posY, 20, 20).tooltip(Tooltip.create(Component.literal("Remove this threshold"))).build());
                }
            }

            if (thresholds.size() < 3) {
                this.addRenderableWidget(Button.builder(Component.literal("+ Add Threshold"), b -> {
                            int candidate = 5;
                            while (thresholds.contains(candidate)) candidate += 5;
                            if (candidate <= 240) {
                                thresholds.add(candidate);
                                thresholds.sort(Collections.reverseOrder());
                                saveSettings();
                                Minecraft.getInstance().gui.setScreen(new ConfigScreen());
                            }
                        }).bounds(centerX - 100, sectionY + thresholds.size() * lineSpacing, 200, 20)
                        .tooltip(Tooltip.create(Component.literal("Add a new threshold (max 3)"))).build());
            }

            this.addRenderableWidget(Button.builder(Component.literal("Close"), button -> this.onClose())
                    .bounds(centerX - 100, sectionY + Math.max(3, thresholds.size()) * lineSpacing + 6, 200, 20).build());
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics) {
            super.extractRenderState(graphics);
            graphics.centeredText(this.font, this.title, this.width / 2, 12, 0xFFFFFFFF);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }
}