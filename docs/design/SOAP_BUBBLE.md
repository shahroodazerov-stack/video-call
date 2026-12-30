# Soap bubble («حباب»)

The look of پیام‌رسان in one page. Read it before adding a screen.

## The idea

A chat app is full of bubbles that are not bubbles. Here they are. Every person, call and recording is a soap film,
and every control is something soft that light falls on. Colour comes from the thickness of the film, computed with
the interference formula, so it is the colour a real bubble has and it moves when the phone tilts. There are no neon
outlines, no blurred glass panels, no gradients picked by hand and no glow.

## What a surface means

| Surface | Meaning | In code |
|---|---|---|
| Soap film | Alive: a person, a call, a recording, something unread | `Modifier.soapBubble`, `PebbleStyle.Film` |
| Pearl (the palette's own colour) | Mine, chosen, switched on | `matter.mine` |
| Smoke | Theirs, and ordinary controls | `matter.theirs`, `matter.control` |
| Clear glass | A control over a photo or live video | `matter.glass` |
| Red gel, green gel | Hang up and delete; accept | `matter.danger`, `matter.accept` |
| A hollow | Something to fill in: a field, a track, a meter | `matter.well` |

Two rules carry most of it. **What you press bulges out, what you fill in sinks in.** And **nothing decorates**: if a
surface has a film, something about it is alive.

## Touch

- `Modifier.squish` dents the surface exactly under the finger, leans it, lets it be pulled like gum and rings twice
  when released. Give the same `PressState` to `Modifier.matter` and the reflection bends there too.
- Bubbles burst for real things only: opening the lock, opening a view-once message, ending a call, a reaction to a story.
- The people on the home screen float in one pool (`BubblePool`). They can be thrown, bump into each other with a
  small tick and slosh when the phone tilts.
- A call bubble shakes with the other person's voice, from the measured level and not from a loop.

## Type and layout

- Large titles are blown up from the letters of Lalezar (`SculptedText`); everything you read is flat ink in
  Vazirmatn. Text never takes the accent colour.
- There are no header bars and no cards on cards. Content passes under floating pebbles and dissolves in mist
  (`AetherPage`, `AetherScaffold`). Space separates sections, not lines or boxes.
- The app is right-to-left Persian. Digits in lettering are Persian too (`PersianDigits`).

## How it is drawn

`MatterRenderer` lights every shape from its height field: a rounded slab with a curved edge, or for lettering the
distance to the outline (`Inflater`). The same room (a window, a softbox, a floor) is mirrored everywhere, so
surfaces agree about where the light is.

| Device | Path |
|---|---|
| Android 13 and newer | AGSL programs in `MatterShaders`, one per kind of surface |
| Android 8 to 12, emulators, Eco mode | `MatterRaster`, the same mathematics on the CPU, cached per size and colour |
| Widgets and notifications | `MatterPictures` |

`ProvideStudioLight` follows the gravity sensor while the app is on screen. With reduced motion or Eco mode the sensor
is not registered, nothing moves by itself and every surface keeps its resting reflection.

## Checklist for a new screen

1. Is anything alive? Only that gets film.
2. Can one screen title, the content and at most three pebbles do the job?
3. Does every pressable thing bulge and every input sink?
4. Would it still make sense in grey? Form and text carry the meaning, colour is the pleasure.
5. Does it hold at 200 % text size, in Eco mode and with TalkBack?
