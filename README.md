# SlideHop

Krunker-style slide hopping for Paper 26.4.1. Players do not need a client mod.

## How to move

1. Sprint and jump.
2. Press crouch in the air and hold it while landing. You slide where you are looking, with a speed boost. This works with any movement keys held, even when you turn around completely.
3. Jump again before the slide ends, then press crouch in the air again to keep building speed. A slide lasts about 0.3 seconds on flat ground and then stops quickly.

In the air you keep your direction, even when you look elsewhere. Movement keys only push you a little, and S brakes gently. To turn, look where you want to go and land a slide.

The defaults follow recordings of Krunker, scaled so that running is equal. Each landing slide adds about 22% plus 1.2 m/s and the air takes some of it back, so hopping levels off at roughly 5 times sprinting speed.

Stair and slab ramps speed you up on the way down, and uphill slopes slow you down. Dropping to a lower block gives no extra speed.

While crouching, slides slower than `ledge-stop-speed` stop at ledges, like normal crouching. Faster slides go over the edge.

## Permissions

| Permission | Default | Use |
|---|---|---|
| `slidehop.use` | nobody | Slide hopping |
| `slidehop.admin` | op | `/slidehop set` and `/slidehop reload` |

## Commands

- `/slidehop [on|off]`: turn it on or off for yourself
- `/slidehop debug`: show your speed, or why slide hopping is off
- `/slidehop set <key> <value>`: change a setting right away (speeds are in m/s, for example `/slidehop set ledge-stop-speed 9`)
- `/slidehop reload`: reload `config.yml`

All settings are explained in [`config.yml`](src/main/resources/config.yml). Up to 0.1.5 speeds were in blocks per tick; older config files are converted to m/s on the first start, and the old file is kept as `config-old-units.yml`.

## Limits

- Bedrock players (Floodgate) and clients older than the server (ViaVersion) are excluded.
- The plugin uses server internals, so it has to be rebuilt for each Paper version.

## Building

Needs JDK 25 and a Paper 26.4.1 server folder that has been started once. In Git Bash:

```sh
sh build.sh <Paper server folder>
```

The jar is written to `build/`.

## License

[MIT](LICENSE)
