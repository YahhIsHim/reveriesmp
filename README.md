# ReverieSMP

Loop abilities, cycles and corruption for a Paper 1.21.x server.

## Build

Requires JDK 21 and Maven.

```
mvn package
```

The jar lands in `target/ReverieSMP.jar`. Drop it into your server's `plugins/` folder.

## Commands

| Command | Who | What |
|---|---|---|
| `/trust <player>` | everyone | Your loop ignores this player |
| `/untrust <player>` | everyone | Tab-completes only players you trusted |
| `/loopability` | everyone | Activate your loop (uses the alt automatically when its condition is met) |
| `/loop info` | everyone | What each loop does |
| `/loop remove <player>` | op | Remove their loop |
| `/loop reroll <player>` | op | Reroll (can land on no loop) |
| `/loop set <player> <loop\|none>` | op | Give a specific loop |
| `/loop corrupt <player> <amount>` | op | Add corruption % |
| `/loop uncorrupt <player> <amount>` | op | Remove corruption % |

Permission: `reverie.admin` (default op).

## How the spec was interpreted

- **Alt triggers**: Forward/Repeat/Stop alts need their charge bar full; Pause alt triggers at 2 hearts or below; Alter alt triggers when an armour slot is empty. In each case `/loopability` fires the alt instead of the main.
- **Reverse alt**: a dead player cannot type commands, so it fires automatically on fatal damage (if the loop is off cooldown): death is cancelled, you keep your inventory and position, and health/hunger/effects come from ~2s earlier.
- **Weakness 0.5** (Pause): the user's outgoing damage is halved while time is stopped.
- **Stop alt "negating damage"**: the locked player's outgoing damage is cancelled, their totems fail, and they cannot eat, drink, throw potions or place blocks.
- **Eating speed** (Forward frenzy): Minecraft cannot speed up eating server-side, so the frenzy gives Speed III + Haste V.
- **Shields**: players *with* a loop cannot raise shields (`restrict-shields-to-loopless` in config).
- **Corruption scale**: 0-400% (8 deaths to a player). Stage = every 100%. Warning at 360%. Stage 4 runs the configured ban command.
- **Cycles**: `cycle-minutes` in config (default 120). Rerolls never repeat the previous loop; "no loop" can't follow "no loop".

Everything tunable is in `config.yml`.
