[简体中文](COMMANDS.md) | [English](COMMANDS_EN.md)

# ModelUI Commands

Independent modules route the root command. `/modelui` without arguments opens the chest preview.

## Preview

Preview commands require `modelui.preview`, granted to all players by default.

| Command | Purpose |
| --- | --- |
| `/modelui menu [model-id]` | Model center |
| `/modelui grid [model-id]` | Multi-model gallery |
| `/modelui chest [model-id] [animation]` | Chest preview |
| `/modelui dialog [model-id] [animation]` | Single-model Dialog preview |
| `/modelui camera [model-id]` | Fixed large-model studio with four font buttons |
| `/modelui player [outfit-id]` | Player and outfit preview |
| `/modelui wardrobe [outfit-id]` | Player wardrobe |
| `/modelui list` | List model, animation and outfit IDs |
| `/modelui stop` | Close the current preview |

The console can name an online target after the mode:

```text
/modelui camera <online-player> [model-id]
```

## World preview

```text
/modelui world <model-id> [animation] [speed] [scale]
/modelui world clear
/modelui world clear all
```

Placing and clearing personal previews requires `modelui.world`. Clearing every player's preview requires `modelui.world.clearall`.

## Administration

| Command | Purpose |
| --- | --- |
| `/modelui reload` | Reload the current catalog, or build and hot-reload when the converter is enabled |
| `/modelui convert` | Run the configured offline builder, validate and hot-reload new artifacts |
| `/modelui help` | Show the grouped command summary |
| `/modelui help preview` | Complete preview command help |
| `/modelui help world` | World-preview help |
| `/modelui help admin` | Administration and conversion help |

Administrative commands require `modelui.reload`. The root command no longer requires preview permission globally, so an administrator responsible only for reload or world preview can use that module. Tab completion hides groups and commands the sender cannot use.

## Plugin modules

- `ModelUILab` handles only Bukkit enable/disable and event delegation.
- `ModelUICommand` is the root router for module dispatch, grouped help and permission-aware completion.
- `PreviewCommand` owns catalog, animation, Dialog, studio, gallery and player previews.
- `WorldCommand` owns placement, limits, animation, speed and scale arguments.
- `AdminCommand` owns reload, convert, staged artifact installation, hot reload and resource-pack publishing.
- `ModelUIRuntime` owns the hot-replaceable catalog, preview sessions, world displays, external API and event lifecycle.
- `ModelUIStorage` centralizes data-folder, active-catalog and generated-output resolution.
