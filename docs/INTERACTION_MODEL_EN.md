[简体中文](INTERACTION_MODEL.md) | [English](INTERACTION_MODEL_EN.md)

# Dialog Model Studio and Font Rendering Model

This document describes ModelUI-Lab's interactive model viewer for the Minecraft 26.3 vanilla client. “Vanilla client” means that no client mod is required. A Paper/Purpur server plugin still creates the Dialog content.

## Dialog studio

The model studio is one fixed native Dialog. A large, fixed model canvas occupies its center. Four visible pixel icons made from a control font form the bottom toolbar:

- left arrow, rotate left by 15 degrees;
- zoom-out lens, select the next smaller zoom stop;
- zoom-in lens, select the next larger zoom stop;
- right arrow, rotate right by 15 degrees.

Each icon combines:

- visible pixel artwork drawn through a custom bitmap font;
- a click region derived from native text bounds;
- an Adventure `HoverEvent.showText` operation hint;
- a custom click identifier carrying a random page prefix.

Selecting an icon immediately updates camera state and replaces the studio Dialog. Dialogs use `pause(false)` and `afterAction(NONE)`, keeping a single-player world running and retaining the client pointer as far as possible. The former long ruler list, repeated small models, numeric slider, HUD mode and hotbar-wheel mapping have been removed.

The implementation is in [PreviewCamera.java](../plugin/src/lab/modelui/PreviewCamera.java), [PreviewSessions.java](../plugin/src/lab/modelui/PreviewSessions.java) and [PreviewViews.java](../plugin/src/lab/modelui/PreviewViews.java).

## State wrapping

Yaw has 24 discrete directions and each turn button changes one direction. Zoom uses a 32-phase round trip exposed as ten-percent stops from 60% through 220%. Continuing to zoom beyond the maximum wraps to the minimum.

The studio keeps one state:

- `angle` selects horizontal direction;
- `zoomPhase` selects the zoom stop;
- the title displays current degrees and percentage;
- the large studio carrier uses tag 44 and renders with that camera state.

Yaw modulo 24 and zoom phase modulo 32 allow repeated clicks to cross both ends and complete a full turn without an extra confirmation page.

## Custom fonts and hover

The resource pack provides three supporting fonts:

- `space` supplies positive and negative pixel advances for centering the studio toolbar;
- `controls` supplies existing transparent hit glyphs plus four visible rotation and zoom icons;
- `wardrobe` supplies player outfit controls.

The model enters the native items atlas as a text-component sprite. Fonts establish layout, toolbar artwork and click bounds. The server writes colour markers on the model sprite, which GLSL expands into the real-time 3D view.

Hover hints are rendered locally by the client and send neither pointer position nor hover state to the server. A custom click emitted by an actual click is the only studio input the server receives.

## Data textures and GLSL

The offline compiler stores geometry, artwork, skeleton data, animation windows, sampled poses, visibility, material policy and spatial indexes in data textures.

When interface drawing enters the text program, ModelUI shaders:

1. identify a model or camera carrier from colour markers and texture corners;
2. read the data header, current animation, time window and pose samples;
3. interpolate rigid rotations as quaternions and positions or scale continuously;
4. trace visible surfaces in the GUI path and output colour and depth;
5. use tag 44 for studio carriers so fixed player portraits cannot collide with ordinary player objects.

Core files are [scene.glsl](../pack/shaders/scene.glsl), [pose.glsl](../pack/shaders/pose.glsl), [trace.glsl](../pack/shaders/trace.glsl) and [gui_vertex.glsl](../pack/shaders/gui_vertex.glsl).

## Limits

The current implementation provides real-time 3D models, button rotation, button zoom, full 360-degree wrapping, animation selection, a model gallery and player outfit previews.

It does not expose arbitrary continuous `(x, y)` pointer coordinates, client hover position or continuous drag trajectories to the server. Free-form dragging would require a client extension or a new native submitted control. Hotbar slot changes are no longer presented as mouse-wheel interaction.
