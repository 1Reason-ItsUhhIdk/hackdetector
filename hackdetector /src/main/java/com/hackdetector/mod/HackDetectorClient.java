package com.hackdetector.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.OrderedText;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.CyclingButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.toast.Toast;
import net.minecraft.client.toast.ToastManager;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Hack Detector - single-file edition.
 *
 * A client-side Fabric mod that watches nearby players for a few
 * "this looks off" behaviors (speed spikes, sustained hovering, an
 * attack paired with an instant view-snap) and pops a fake achievement
 * toast reading "Player Hacking: {name}" when one fires. Press H in-game
 * to open the settings screen and tune/disable anything.
 *
 * IMPORTANT: this is NOT a real anti-cheat - a client can never prove
 * what another client is doing, it can only flag movement/rotation that
 * looks statistically unusual. Treat flags as "worth a second look."
 *
 * Everything lives in this one file as nested static classes:
 *   - Config                the persisted settings (config/hackdetector.json)
 *   - DetectionType          which check fired
 *   - PlayerData             rolling per-player state used by the heuristics
 *   - Detector               the actual heuristics
 *   - AchievementToast       the fake-achievement popup
 *   - SettingsScreen         the in-game settings UI (press H)
 */
public class HackDetectorClient implements ClientModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("hackdetector");
    public static Config CONFIG;

    private final Detector detector = new Detector();
    private KeyBinding openConfigKey;

    @Override
    public void onInitializeClient() {
        CONFIG = Config.load();

        openConfigKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.hackdetector.open_config",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                "key.categories.hackdetector"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);

        LOGGER.info("Hack Detector loaded. Press H to open settings.");
    }

    private void onTick(MinecraftClient client) {
        while (openConfigKey.wasPressed()) {
            if (client.currentScreen == null) {
                client.setScreen(new SettingsScreen(null));
            }
        }

        if (!CONFIG.enabled || client.world == null || client.player == null) {
            return;
        }

        long tick = client.world.getTime();

        for (AbstractClientPlayerEntity player : client.world.getPlayers()) {
            if (player == client.player) continue; // never flag yourself

            DetectionType type = detector.analyze(player, CONFIG, tick);
            if (type != null) {
                handleDetection(client, player.getGameProfile().getName(), type);
            }
        }
    }

    private void handleDetection(MinecraftClient client, String playerName, DetectionType type) {
        LOGGER.info("Flagged {} for {}", playerName, type.label);

        if (CONFIG.actionToast) {
            client.getToastManager().add(new AchievementToast(playerName));
        }

        if (CONFIG.actionChat && client.player != null) {
            client.player.sendMessage(
                    Text.literal("[HackDetector] ")
                            .formatted(Formatting.RED)
                            .append(Text.literal(playerName).formatted(Formatting.YELLOW))
                            .append(Text.literal(" flagged for " + type.label).formatted(Formatting.GRAY)),
                    false
            );
        }

        if (CONFIG.actionSound) {
            client.getSoundManager().play(
                    PositionedSoundInstance.master(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1.0F)
            );
        }
    }

    // ==================================================================
    //  Config
    // ==================================================================

    /** Plain settings object, persisted to config/hackdetector.json. */
    public static class Config {
        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
        private static final Path PATH = FabricLoader.getInstance()
                .getConfigDir().resolve("hackdetector.json");

        public boolean enabled = true;

        public boolean actionToast = true;
        public boolean actionChat = true;
        public boolean actionSound = true;

        public boolean detectSpeed = true;
        public boolean detectFlight = true;
        public boolean detectKillAura = true;

        public double speedThreshold = 0.65;
        public int flightTicks = 40;
        public float rotationSnapDegrees = 65.0f;
        public int cooldownSeconds = 20;

        public static Config load() {
            try {
                if (Files.exists(PATH)) {
                    String json = Files.readString(PATH);
                    Config cfg = GSON.fromJson(json, Config.class);
                    if (cfg != null) return cfg;
                }
            } catch (IOException e) {
                LOGGER.warn("Failed to load hackdetector.json, using defaults", e);
            }
            Config fresh = new Config();
            fresh.save();
            return fresh;
        }

        public void save() {
            try {
                Files.createDirectories(PATH.getParent());
                Files.writeString(PATH, GSON.toJson(this));
            } catch (IOException e) {
                LOGGER.warn("Failed to save hackdetector.json", e);
            }
        }
    }

    // ==================================================================
    //  Detection type
    // ==================================================================

    public enum DetectionType {
        SPEED("Speed"),
        FLIGHT("Flight"),
        KILLAURA("KillAura");

        public final String label;

        DetectionType(String label) {
            this.label = label;
        }
    }

    // ==================================================================
    //  Per-player rolling state
    // ==================================================================

    private static class PlayerData {
        Vec3d lastPos = null;
        float lastYaw = 0f;
        float lastPitch = 0f;
        int airborneTicks = 0;
        long lastFlagTick = -100000;
    }

    // ==================================================================
    //  Heuristics
    // ==================================================================

    private static class Detector {
        private final Map<UUID, PlayerData> tracked = new HashMap<>();

        DetectionType analyze(AbstractClientPlayerEntity player, Config cfg, long currentTick) {
            UUID id = player.getUuid();
            PlayerData data = tracked.computeIfAbsent(id, k -> new PlayerData());

            Vec3d pos = player.getPos();
            float yaw = player.getYaw();
            float pitch = player.getPitch();
            boolean swinging = player.handSwinging && player.handSwingTicks <= 1;

            DetectionType result = null;

            if (data.lastPos != null) {
                double dx = pos.x - data.lastPos.x;
                double dz = pos.z - data.lastPos.z;
                double horizontalDist = Math.sqrt(dx * dx + dz * dz);

                // Speed check
                if (cfg.detectSpeed && result == null) {
                    boolean exempt = player.isGliding() || player.isTouchingWater() || player.hasVehicle()
                            || player.isClimbing();
                    if (!exempt && horizontalDist > cfg.speedThreshold) {
                        result = DetectionType.SPEED;
                    }
                }

                // Flight / hover check
                if (cfg.detectFlight && result == null) {
                    boolean exempt = player.isGliding() || player.isTouchingWater() || player.hasVehicle()
                            || player.isClimbing() || player.isFallFlying() || player.getAbilities().flying;
                    if (!player.isOnGround() && !exempt) {
                        data.airborneTicks++;
                    } else {
                        data.airborneTicks = 0;
                    }
                    if (data.airborneTicks > cfg.flightTicks) {
                        result = DetectionType.FLIGHT;
                    }
                }

                // KillAura / rotation-snap check
                if (cfg.detectKillAura && result == null && swinging) {
                    float yawDelta = MathHelper.abs(MathHelper.wrapDegrees(yaw - data.lastYaw));
                    float pitchDelta = MathHelper.abs(pitch - data.lastPitch);
                    float totalDelta = Math.max(yawDelta, pitchDelta);
                    if (totalDelta > cfg.rotationSnapDegrees) {
                        result = DetectionType.KILLAURA;
                    }
                }
            }

            data.lastPos = pos;
            data.lastYaw = yaw;
            data.lastPitch = pitch;

            if (result != null) {
                if (currentTick - data.lastFlagTick < cfg.cooldownSeconds * 20L) {
                    return null;
                }
                data.lastFlagTick = currentTick;
                return result;
            }
            return null;
        }
    }

    // ==================================================================
    //  Fake achievement toast
    // ==================================================================

    /**
     * Draws like the vanilla "Advancement Made!" popup, re-labelled.
     * If your Yarn build renamed drawGuiTexture or the sprite id, search
     * your mappings for "toast/advancement" and adjust TEXTURE below.
     */
    public static class AchievementToast implements Toast {
        private static final Identifier TEXTURE = Identifier.ofVanilla("toast/advancement");
        private static final long DISPLAY_TIME_MS = 5000L;

        private final Text title;
        private final Text subtitle;
        private long startTime = -1;
        private boolean justUpdated = true;

        public AchievementToast(String playerName) {
            this.title = Text.translatable("hackdetector.toast.title");
            this.subtitle = Text.translatable("hackdetector.toast.subtitle", playerName);
        }

        @Override
        public Visibility draw(DrawContext context, ToastManager manager, long startTime) {
            if (this.startTime == -1 || justUpdated) {
                this.startTime = startTime;
                justUpdated = false;
            }

            context.drawGuiTexture(TEXTURE, 0, 0, this.getWidth(), this.getHeight());

            context.drawText(manager.getClient().textRenderer, this.title, 30, 7, 0xFF5555, false);
            List<OrderedText> wrapped = manager.getClient().textRenderer
                    .wrapLines(this.subtitle, this.getWidth() - 30);
            int y = wrapped.size() == 1 ? 18 : 12;
            for (OrderedText line : wrapped) {
                context.drawText(manager.getClient().textRenderer, line, 30, y, 0xDDDDDD, false);
                y += 10;
            }

            return startTime - this.startTime >= DISPLAY_TIME_MS ? Visibility.HIDE : Visibility.SHOW;
        }
    }

    // ==================================================================
    //  Settings screen (press H)
    // ==================================================================

    public static class SettingsScreen extends Screen {
        private final Screen parent;
        private final Config cfg;

        private static final int ROW_HEIGHT = 24;
        private static final int WIDGET_WIDTH = 300;

        public SettingsScreen(Screen parent) {
            super(Text.translatable("hackdetector.config.title"));
            this.parent = parent;
            this.cfg = HackDetectorClient.CONFIG;
        }

        @Override
        protected void init() {
            int x = this.width / 2 - WIDGET_WIDTH / 2;
            int y = 40;

            addToggle(x, y, "hackdetector.config.enabled", cfg.enabled, v -> cfg.enabled = v);
            y += ROW_HEIGHT;
            addToggle(x, y, "hackdetector.config.action_toast", cfg.actionToast, v -> cfg.actionToast = v);
            y += ROW_HEIGHT;
            addToggle(x, y, "hackdetector.config.action_chat", cfg.actionChat, v -> cfg.actionChat = v);
            y += ROW_HEIGHT;
            addToggle(x, y, "hackdetector.config.action_sound", cfg.actionSound, v -> cfg.actionSound = v);
            y += ROW_HEIGHT;
            addToggle(x, y, "hackdetector.config.detect_speed", cfg.detectSpeed, v -> cfg.detectSpeed = v);
            y += ROW_HEIGHT;
            addToggle(x, y, "hackdetector.config.detect_flight", cfg.detectFlight, v -> cfg.detectFlight = v);
            y += ROW_HEIGHT;
            addToggle(x, y, "hackdetector.config.detect_killaura", cfg.detectKillAura, v -> cfg.detectKillAura = v);
            y += ROW_HEIGHT;

            this.addDrawableChild(new LabeledSlider(x, y, WIDGET_WIDTH, 20,
                    "hackdetector.config.speed_threshold", cfg.speedThreshold, 0.2, 2.0,
                    v -> cfg.speedThreshold = v));
            y += ROW_HEIGHT;

            this.addDrawableChild(new LabeledSlider(x, y, WIDGET_WIDTH, 20,
                    "hackdetector.config.flight_ticks", cfg.flightTicks, 5, 200,
                    v -> cfg.flightTicks = (int) Math.round(v)));
            y += ROW_HEIGHT;

            this.addDrawableChild(new LabeledSlider(x, y, WIDGET_WIDTH, 20,
                    "hackdetector.config.rotation_snap", cfg.rotationSnapDegrees, 15, 180,
                    v -> cfg.rotationSnapDegrees = (float) v));
            y += ROW_HEIGHT;

            this.addDrawableChild(new LabeledSlider(x, y, WIDGET_WIDTH, 20,
                    "hackdetector.config.cooldown", cfg.cooldownSeconds, 1, 120,
                    v -> cfg.cooldownSeconds = (int) Math.round(v)));
            y += ROW_HEIGHT + 6;

            this.addDrawableChild(ButtonWidget.builder(Text.translatable("hackdetector.config.save_close"), b -> {
                cfg.save();
                this.close();
            }).dimensions(x, y, WIDGET_WIDTH, 20).build());
        }

        private void addToggle(int x, int y, String key, boolean initial, Consumer<Boolean> setter) {
            this.addDrawableChild(CyclingButtonWidget.onOffBuilder(initial)
                    .build(x, y, WIDGET_WIDTH, 20, Text.translatable(key), (btn, value) -> setter.accept(value)));
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            this.renderBackground(context, mouseX, mouseY, delta);
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(this.textRenderer, this.title, this.width / 2, 15, 0xFFFFFF);
        }

        @Override
        public void close() {
            cfg.save();
            if (this.client != null) this.client.setScreen(parent);
        }

        private static class LabeledSlider extends SliderWidget {
            private final String labelKey;
            private final double min;
            private final double max;
            private final Consumer<Double> onChange;

            LabeledSlider(int x, int y, int width, int height, String labelKey,
                          double initial, double min, double max, Consumer<Double> onChange) {
                super(x, y, width, height, Text.empty(), (initial - min) / (max - min));
                this.labelKey = labelKey;
                this.min = min;
                this.max = max;
                this.onChange = onChange;
                updateMessage();
            }

            private double currentValue() {
                return min + (max - min) * this.value;
            }

            @Override
            protected void updateMessage() {
                double v = currentValue();
                this.setMessage(Text.translatable(labelKey, v));
            }

            @Override
            protected void applyValue() {
                onChange.accept(currentValue());
            }
        }
    }
}
