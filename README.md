<p align="center">
  <img src="docs/images/icon.png" alt="Yume Lab: a girl in profile with lavender hair, painted in flat watercolour" width="220">
</p>

<h1 align="center">Yume Lab</h1>

<p align="center">
  <b>A painting studio for Android phones, tablets and foldables.</b><br>
  Pressure-sensitive brushes, layers, blend modes and canvases up to 16K, made for the pen.
</p>

<p align="center">
  <a href="../../releases/latest"><img alt="Download" src="https://img.shields.io/badge/download-APK-9E908A?style=for-the-badge&logo=android&logoColor=white"></a>
  <a href="../../releases/latest"><img alt="Latest version" src="https://img.shields.io/github/v/release/samncg/yume-lab?label=version&style=for-the-badge&color=CFC6B8"></a>
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B-5B5352?style=for-the-badge&logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7B6F6F?style=for-the-badge&logo=kotlin&logoColor=white">
</p>

<p align="center">
  <img src="docs/images/editor.jpg" alt="The Yume Lab editor" width="900">
</p>

---

## Why Yume Lab

Yume Lab (夢, "dream") is a drawing and painting app for a pen or a finger, on
any screen size. The canvas gets the whole display, everything else floats on frosted
glass, and every gesture, button and default can be changed in Settings.

- **Keeps up with your pen.** Ink stays at the tip even when you draw fast with a
  thick brush, and a tremor filter smooths slow lines.
- **Brushes behave like brushes.** Strokes follow pressure and tilt. Pointed
  brushes start and end in a point, flat ones touch down and leave hair by hair
  and swing round corners, and pencils catch the tooth of the paper.
- **Goes big.** Sparse, tiled layers keep memory to the painted area, so a 6K
  canvas opens and paints like a small one (12K and 16K are there too, as
  experimental sizes).
- **Phone, tablet or foldable.** On a phone the tools move to a bar at the bottom, in
  thumb reach, and the gallery, Brush Studio and every panel rearrange for a
  narrow screen.
- **Never loses work.** Everything saves as you go, recovers after a crash, and
  the full undo history comes back when you reopen an artwork.

## Features

### Brushes
<img src="docs/images/brush-studio.jpg" alt="Brush Studio" width="900">

- 108 built-in brushes in groups: sketching, inking, calligraphy, painting, real
  paint, acrylic, airbrushing, dual brushes, textures, watercolour, elements,
  erasers and blenders.
- **Real paint**: oils, acrylics and gouaches carry paint that mixes with what is
  under it and drags it along in streaks. They never run out, unless you turn
  up "Runs dry" for a brush.
- **Brush Studio** with a live stroke preview: size, opacity, flow, hardness,
  spacing, grain, jitter, pressure curves, tilt, velocity, colour dynamics,
  tapers, rough edges, bristles, wet edges, wet mix and blend mode.
- **Import** Procreate (`.brush`, `.brushset`), Photoshop (`.abr`), Clip Studio
  Paint (`.sut`, `.sutg`) and GIMP (`.gbr`) brushes, several files at once.
- The hover cursor is the exact first dab of your stroke: shape, angle, size at
  the lightest pressure and blend mode.
- **Dual brushes**: one tip paints through the pattern of a second one, from
  the built-in tips, any other brush or your own image.
- **Wet bleed** watercolour blenders that let colours run into each other.
- Favourites, recents, and any brush (imported ones too) as your default.

### Layers and colour
<img src="docs/images/layers.jpg" alt="Layers and blend modes" width="900">

- Layers with opacity, 17 blend modes, clipping masks, layer masks, alpha lock,
  groups (pass-through, like Photoshop) and drag-to-reorder.
- Colour wheel, triangle, square, sliders, palettes and a **harmony** disc
  (opposite, split, analogous, triad and square schemes); eyedropper by holding the
  pen still; **ColorDrop** fills by dragging the colour chip onto the canvas.

### Animation
- A timeline along the bottom, like Clip Studio: each **animation folder** is
  a row of cels across the frames, so a character and its background can
  move separately. Drawing on an empty frame starts a new cel; cels can be
  copied, reused, held for longer or blanked, and frames inserted or deleted.
- Drag along the frame numbers to scrub, or drag the frame counter to flip
  through the drawings. Long-press and drag a cel to retime it, or a blank to
  make a hold longer or shorter. Select a run of frames to copy, paste,
  duplicate, delete or play on its own. Folders can be hidden or locked from
  the timeline.
- Playback that loops, ping-pongs or plays once, at 4 to 30 frames per second.
- Onion skins up to five frames either way, in three colour pairs or the
  drawings' own colours, for one folder or all of them.
- A **sound track**: add any audio file, see its waveform under the frames,
  hear it with playback and a snippet as you step through frames (for lip
  sync).
- Export as an animated GIF, an MP4 video (with the sound), an animated WebP,
  an animated PNG, a sprite sheet or a zip of PNG frames, all of it or only
  the play range.

### 3D
- **Posable figures**, male and female: sculpted bodies with guide lines over
  them (down the middle, across the face, round the chest, waist, hips and
  joints), to draw from over the canvas. Drag a hand, foot, elbow, knee, the
  hips, chest or head with the pen or a finger and the rest of the body
  follows; tap a part for rings that turn just that one. Or start from a pose
  (stand, walk, run, sit, jump, reach, kneel, think) and a hand shape.
- **Simple shapes**: cubes, spheres, cylinders and cones. Everything is moved,
  turned, lifted, sized and stretched with handles on the canvas.
- **Lights**, up to eight at once: point, sun, spot and area lights, each with
  its own colour, strength, shadows, cone or size. Drag a light to place it
  and its crosshair to aim it, right on the canvas.
- A **perspective grid** on the ground and the horizon line, turning with the
  camera so they always match the scene's vanishing points.
- Place the scene on a layer when you want it in the picture.
- **Tilt a layer in 3D** with the transform tool: turn it like a card with a
  finger, or set the tip, turn, spin and perspective exactly.

### Tools
- **QuickShape**: hold still at the end of a stroke and it snaps to a clean line,
  arc, ellipse or polygon. Touch with a second finger to make it perfect: a
  circle, a square, or a line at a multiple of 15°.
- Selection (freehand, rectangle, oval, automatic) with copy, cut, paste and
  copy all layers; transform with free, distort (perspective), warp and 3D
  modes;
  a paint bucket that closes gaps in line art, follows a reference layer and
  sets its threshold as you drag; a clone tool that paints with pixels
  copied from another spot; gradient and liquify; a colour picker
  (tap the canvas to take its colour); and shapes that stay
  editable (resize, rotate, move, round the corners) until you apply them.
- **Text that stays editable**: tap a text to change its words, font, size,
  colour or outline, at any time, even after the artwork was saved. Vertical
  and curved text, letter and line spacing, and your own `.ttf` and `.otf`
  fonts.
- **190 free fonts for lettering**, 39 of them Japanese, and others for Korean,
  Chinese, Cyrillic, Greek, Arabic, Hebrew, Thai, Hindi and more. Each one
  downloads once, when you pick it, from the
  [Google Fonts collection](https://github.com/google/fonts) (all under the SIL
  Open Font License), and works offline from then on.
- **Speech balloons** that fit themselves around the words: speech, rounded,
  thought, shout, whisper, shaky and caption shapes, with up to four tails you
  drag to point and bend.
- Adjustments: hue, saturation, brightness, blur, noise, sharpen, motion blur,
  curves, levels, colour balance, gradient map, posterize and threshold, plus
  bloom, glow, glitch, halftone, chromatic aberration, mosaic, lens flare,
  clouds and anime background effects, and line
  art extraction (paper to transparent), with a
  live preview on one layer or all of them.
- Guides that strokes snap to: grids, isometric, perspective with vanishing
  points, fisheye (curvilinear, 4 or 5 points), ellipses, a French curve and
  rulers, plus mirror and radial symmetry.
- **Pattern mode**: the canvas is one tile of a seamless pattern (tile, brick
  or half drop). Strokes wrap across its edges and the repeats show around it.
- **AI tools, all on your device** (nothing is uploaded; models download once,
  on first use):
  - Background removal tuned for illustrations or photos that usually works
    first time, with settings for the edge, and marks you paint to keep or
    remove parts. It keeps the result as a mask, erases, or makes a new layer.
  - Upscaling 2× to 4×: fast, detailed (AI), smooth, or crisp pixel art.
  - The reference window removes backgrounds with the same AI.
  - On a Snapdragon 8 Gen 2 or newer they run on the NPU: a cut-out in about
    a tenth of a second, upscaling 6 to 40 times faster than on the CPU. Each
    model is prepared for the NPU once, in the background.
- One **Effects** panel with tabs: Adjust, Effects, Manga, Frames, Materials
  and AI. Everything previews live on the canvas (pan and zoom freely)
  until you apply or cancel.
- Manga focus lines (touch to aim them) and speed lines.
- Comic frames laid out on a grid: drag panels of any size into place, move
  and resize them; they snap and never overlap.
- A materials library: screentones (dots, lines, cross-hatch, gradation),
  patterns and paper, canvas, grain and wood textures, over the whole canvas
  or inside the selection.

### Made for the pen
- Two-finger tap to undo, three to redo, four to hide the interface.
- A **shortcut ring** opens under two held fingers: touch an item to run it.
  Its items are yours to pick.
- Undo and redo buttons you can hold or slide along to scrub through history,
  and a history panel to jump to (or delete) any step.
- Size and opacity sliders on the canvas edge that show an example stroke
  with your brush as you drag them.

### Yours to arrange
<img src="docs/images/settings.jpg" alt="Settings: themes, layout and defaults" width="640">

- Dark and light themes, accent colours and interface size.
- Rearrange or hide the top bar's pills and the toolbar's tools; hidden tools,
  and any that don't fit the width (a phone in portrait, split screen), stay
  one tap away under More.
- Remap every gesture, the pen's button and keyboard shortcuts.
- Starting defaults for every tool: brushes, colour, selection shape, fill,
  gradient, shape, liquify and text options.

### Files
<img src="docs/images/gallery.jpg" alt="The gallery" width="900">

- A gallery of your artworks with folders, pins, time spent and stroke counts.
  Long-press to drag artworks into any order, or drop one on another to make a
  folder, as on a phone's home screen.
- Export PNG, JPEG, WebP, PDF, Photoshop PSD (layers, groups and masks),
  OpenRaster (layers for Krita and others) or a
  **timelapse video** of the painting, with progress as it works.
- Open Photoshop PSD files as new artworks (RGB or greyscale, 8 or 16 bit).
- Save a whole project as one **`.yume` file** (every layer, mask, group,
  blend mode, the undo history, guides, symmetry and the selection) and open
  it again with Open .yume, or from a file manager, exactly as it was.
- A step-by-step, animated guide that walks through everything.

## Install

Download the APK from the [latest release](../../releases/latest) and open it on
your phone or tablet (allow installs from your browser or file manager when asked).
Yume Lab needs Android 10 or newer and works on phones, tablets and foldables:
the interface rearranges itself for the screen it is on, and a stylus adds
pressure and tilt.

A newer version installs over the one you have and keeps your artworks and
brushes. What changed in each is on the [releases page](../../releases).

> The release APK is signed with a development key, so Android may warn you
> before installing it.

## Building from source

Requirements: Android Studio (or the Android SDK with JDK 17).

```bash
git clone https://github.com/samncg/yume-lab.git
cd yume-lab
./gradlew :app:assembleRelease
```

The APK lands in `app/build/outputs/apk/release/`. For a properly signed build,
create a `keystore.properties` next to `settings.gradle.kts` (see
`app/build.gradle.kts`); it is never committed.

## Under the hood

Kotlin and Jetpack Compose for the interface; the painting engine runs on its
own render thread with a stamped brush engine, sparse 256 px tile layers, a
disk-backed tile cache, a crash-recovery journal and a disk tier for undo
history. Every engine change is checked by an on-device harness against
recorded golden hashes.

The detailed engineering notes (architecture, stages, measurements and known
limitations) are in [docs/reference](docs/reference/README.md).
