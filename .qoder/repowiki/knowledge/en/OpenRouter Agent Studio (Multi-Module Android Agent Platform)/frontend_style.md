## What system/approach is used

The repository has two distinct frontend styling systems, one per UI layer:

- **Android application** (`app/`) is styled via **Jetpack Compose with Material 3**. There are no Android XML layouts being themed beyond a couple of legacy `Theme.SandboxAgent` / `Theme.SandboxAgent.Translucent` styles in `res/values/styles.xml`; all real visual design lives in Kotlin.
- **Swarm Run Replay Player** (`replay-player/`) is a self-contained HTML/CSS app using a single flat `src/styles.css` driven by `:root` custom properties, with no preprocessors, no CSS-in-JS, and no component library (no Tailwind, SCSS, PostCSS — see `package.json`).

## Key files and packages

- `app/src/main/java/com/example/openrouteragent/StudioTheme.kt` — shared color schemes, typography, shapes, terminal palette, and reusable status-dot helper for the whole app.
- `replay-player/src/styles.css` — design tokens as CSS variables plus global rules and component-class styling for the replay player.
- `app/src/main/res/values/styles.xml` — only holds two lightweight Material `NoActionBar` theme extensions; not the main style source.
- `app/build.gradle.kts` and root `build.gradle.kts` — declare AGP 9.5.3 / Kotlin 2.4.21; Compose compiler is provided by the Kotlin plugin (no separate compose compiler plugin block).
- `replay-player/package.json` — declares `"type":"module"` and a `node build.mjs` script; no CSS build tooling at all.

## Architecture and conventions

### Android side (Compose Material3)

- All colors are defined explicitly via Material 3 `darkColorScheme()` and `lightColorScheme()` blocks inside `StudioTheme.kt`, keyed to semantic tokens (`primary`, `secondary`, `tertiary`, `background`, `surface*`, `outline*`). The same token names map both dark and light palettes, so there is exactly one design-system file rather than per-screen themes.
- Primary is a blue tone (`0xFF38BDF8` dark / `0xFF0284C7` light), secondary green (`0xFF10B981` / `0xFF059669`), tertiary amber (`0xFFF59E0B` / `0xFFD97706`).
- Typography is fully hand-authored via a `StudioTypography` object overriding `headlineSmall`, `titleLarge..titleSmall`, `bodyLarge..bodySmall`, `labelLarge..labelSmall` — each entry hard-codes `fontFamily = FontFamily.SansSerif`, explicit `fontSize`, `lineHeight`, and occasionally negative `letterSpacing`. This is applied through a `MaterialTheme` wrapper built off these values (see imports and usage in screens).
- Shapes are centralized in `StudioShapes` (`RoundedCornerShape(8.dp..24.dp)` mapped to `extraSmall`..`extraLarge`).
- A dedicated terminal palette lives in `object StudioTerminalColors` (`background = #07090E`, `border = #232A38`, `text = #E6EDF3`, etc.), suggesting code/output surfaces intentionally diverge from general app colors.
- A hairline thickness is declared once as `internal val StudioHairlineWidth = 0.75.dp` and reused across components.
- Components exposed from the theme include `StudioStatusDot` (a colored circle with translucent background).

### Replay player side (plain CSS + CSS variables)

- Design tokens live exclusively in `:root` custom properties: background/card/container hierarchy (`--bg`, `--card`, `--container`, `--high`, `--highest`, `--lowest`), text/muted/outlines/hairlines, and full primary/secondary/tertiary/error sets including container variants (`--*c`) and on-*contrast colors (`--on-*c`) and alpha tints (`--*-a12`, `--*-a35`).
- Dark palette is the default; light palette is swapped via a single `@media (prefers-color-scheme: light)` block that redeclares the same variables. There is no JavaScript runtime theming.
- Semantic typography tokens are `--sans` and `--mono`, radius tokens `--r-s` / `--r-m` / `--r-l`, and a `--hair` (0.75px) for fine borders. These mirror the exact same semantic token names found in the Material3 color scheme (primary/secondary/tertiary with container/contrast/alpha variants), making the replay player's look visually consistent with the app's swarm screens.
- Component classes use a BEM-ish naming scheme grounded in domain terms: `.runbar`, `.summary`, `.tabs`, `.chat`, `.graph-card`, `.agent-row`, `.inspect`, `.pill`, `.icon-btn`, `.btn`, `.tonal-btn`, `.text-btn`. Stateful appearance is achieved by adding modifier classes (e.g. `.tab.on`, `.chip.on`, `.run-running`, `.run-done`, `.banner.unfinished`, `.st-THINKING`, `.st-DONE`, `.st-ERROR`).
- Agent state chips are rendered purely via CSS attribute selectors on a class like `.st-TOOL_CALL`: each state variant overrides the local `--sc`, `--sc-bg`, `--sc-line` custom properties so the generic `.pill` styling picks up the right color. Status classes include `STHINKING`, `STOOL_CALL`, `SWAITING_HUMAN`, `SWAITING_PEER`, `DSUSPENDED`, `DDONE`, `DERROR`, `SPAUSED`, `SIDLE`.
- Motion is minimal: an explicit `transition: width .2s ease-out` on budget bars, `transition: stroke-opacity .25s` on edges, and `transition: filter brightness(.1)` equivalent on tonal buttons. The CSS header comment states the intent — no autoplay loops, only transitions on real value changes.
- Responsive strategy is layout-based rather than token-based: the app frame caps at `max-width: 1440px`, rows are flexbox, and vertical scrolling uses `height: 100vh` plus `height: 100dvh` for the viewport. No media queries appear besides the color-scheme swap.

## Conventions and constraints observed

- Colors and spacing are never chosen inline in screen composables or JS templates — they come from `StudioDarkColorScheme` / `StudioLightColorScheme` (Compose) or `:root` variables (CSS). This is enforced structurally: the theme file is the only place those palettes are constructed.
- Both layers define the *same* semantic palette under identical names (primary/secondary/tertiary + `*c`/`on-*c`/`*-a12`/`*-a35`), keeping the replay player aligned with the app's swarm screens without sharing code between languages.
- Hairline thickness is uniform: `0.75.dp` via `StudioHairlineWidth` in Compose, `var(--hair)` (= `.75px`) in CSS.
- Corner radii are quantized to four sizes (`extraSmall`..`extraLarge` in Compose, `--r-s` / `--r-m` / `--r-l` in CSS); components pick one rather than inventing ad-hoc values.
- Typography is font-family-agnostic (`FontFamily.SansSerif` / `--sans`, monospace only for code via `StudioTerminalColors.text` and `--mono`) with explicit line-heights; there is no reliance on platform defaults for type scales.
- Accessibility surface: `--focus-visible` outlines use `--primary` in both layers, and icon buttons enforce `min-width/min-height: 44px` in the replay player.
- The app avoids XML styles beyond two tiny parent-theme wrappers; XML resources in `res/` hold strings/icons only.
- The replay player ships zero CSS-toolchain dependencies: no `tailwind.config.*`, no `.scss`, no postcss config; `package.json` only contains test, build, and smoke scripts against Node.

## Scope note

This category covers only the two UI layers actually present. Backend modules (`agent-runtime/`, `.agents/skills/`, `scripts/`) carry no frontend style concerns.