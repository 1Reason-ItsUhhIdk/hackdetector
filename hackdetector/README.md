# Hack Detector (Fabric, MC 1.21.1)

A client-side Fabric mod that watches nearby players for a few "this looks
off" behaviors and, when it spots one, pops up a fake achievement toast:

> **Achievement Get!**
> Player Hacking: {name}

It can also print a chat line and/or play a sound. Everything is
configurable in-game — press **H** to open the settings screen.

## Important, honest caveat

This is **not** a real anti-cheat. A client can never truly prove what
another client's mod is doing — it can only notice movement/rotation that
*looks* statistically unusual (sudden speed, sustained hovering, an
instant view-snap paired with an attack). Expect occasional false positives
from lag, potion effects, or just bad ping. Treat the toast as "worth a
second look," not proof.

## What it detects

| Check | Idea |
|---|---|
| **Speed** | Horizontal distance covered in one tick exceeds a threshold (ignores elytra, swimming, vehicles, ladders). |
| **Flight / hover** | Player stays airborne far longer than a normal jump/fall allows, with no elytra/water/vehicle/ladder to explain it. |
| **KillAura (rotation snap)** | An attack (arm swing) happens in the same tick as an unnaturally large, instant yaw/pitch change. |

All three can be toggled independently, and every threshold (speed, ticks
airborne, snap angle, per-player cooldown) is a slider in the settings
screen.

## Settings screen

Press **H** (rebindable in Options → Controls → Key Binds → Hack Detector)
to open a screen where you can:

- Turn the whole mod on/off
- Toggle each action independently: show toast / print chat / play sound
- Toggle each detector independently
- Tune all four thresholds with sliders
- Save & close (also autosaves on world/screen close)

Settings are stored in `config/hackdetector.json` if you'd rather hand-edit
them.

## Building it

You'll need a JDK 21 and an internet connection (Gradle needs to pull the
Fabric/Minecraft/Yarn artifacts the first time).

```bash
cd hackdetector
./gradlew build
```

The built jar will be at `build/libs/hackdetector-1.0.0.jar`. Drop that into
your `.minecraft/mods` folder alongside the matching **Fabric API** and
**Fabric Loader** for 1.21.1.

If you're on a slightly different 1.21.x patch, open `gradle.properties`
and bump `minecraft_version` / `yarn_mappings` / `fabric_version` to match
(check https://fabricmc.net/develop/ for the current values) — everything
else in the project should keep working unchanged.

## If it doesn't compile out of the box

I wrote this against the 1.21.1 Yarn mappings from memory/training data
without a live build environment to verify against, so there's a real
chance one or two method names (especially in `HackToast.java`, which mimics
the vanilla advancement popup) drifted slightly from your exact mappings
version. If Gradle complains about a specific method:

1. Open the class it's complaining about in your IDE (IntelliJ + the
   Fabric/architectury plugin, or just let Gradle download sources).
2. Search the decompiled `Toast` interface / `AdvancementToast` class for
   the equivalent method — it's almost always a rename, not a missing
   feature.
3. The rest of the mod (`HackDetector.java`, `HackDetectorConfig.java`,
   `HackDetectorClient.java`) uses much more stable, long-lived APIs and
   should need no changes.

Feel free to paste the exact compiler error back to me and I'll patch the
file directly.

## Extending it

- Add more checks by adding a case to `HackDetector.analyze()` and a new
  `DetectionType` entry.
- Want it to also `/kick` or log to a file when you're server op? Add that
  in `HackDetectorClient.handleDetection()` — for kicking you'd send a
  command through `client.player.networkHandler.sendChatCommand(...)`
  guarded by your own permission check, since a mod can't force a kick
  through vanilla protocol on its own.
- Want a Mod Menu entry instead of the **H** key? Add `modmenu` +
  `cloth-config` as dependencies and implement `ModMenuApi
  #getModConfigScreenFactory()` returning `HackDetectorConfigScreen::new` —
  the screen class already works standalone, no changes needed.
