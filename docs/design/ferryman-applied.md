# Ferryman, applied to the Styx panels

Darren chose Direction 1 (Ferryman) on 2026-12-12, then asked for a dark
mode the same day. This note records what shipped in the shared dashboard
shell (`media/dashboard.css` and `media/dashboard.js`, identical across
the five Styx extensions and their bundled asset copies).

## Identity

The crossing ledger: masthead with wordmark, date, tally marks for inbox
items waiting, and a double rule. Serif display and prose (Newsreader),
Barlow labels, mono figures. Ruled entries with margin labels, entry
numbers only where sequence is real (inbox, journey). State is a plain
word with a square marker. The composer is a hairline bottom sheet.
Motion is a 160ms ease-out fade and a 0.98 press scale, both off under
reduced motion. No pills, badges, icon tiles, gradients, or dark navy.

Colour has jobs: rust acts, olive is live, ochre waits on a decision,
brick destroys or reports down.

## Light palette, contrast on bone paper #F4EFE6

| Role | Token | Ratio |
| --- | --- | --- |
| Warm ink text | #1C1917 | 15.27:1 |
| Ink soft | #44403C | 8.97:1 |
| Muted umber | #6B6259 | 5.21:1 |
| Rust action | #9A451F | 5.65:1 |
| Olive live | #5A6B3A | 5.09:1 |
| Ochre decision | #8A5A12 | 5.16:1 |
| Brick destructive | #9E2B25 | 6.49:1 |

Sheet #FBF8F1 ratios are higher (ink 16.49:1, rust 6.10:1). Sheet text
on rust is 6.10:1. Ink on diff tints: 13.97:1 added, 13.22:1 removed.

## Dark palette, contrast on warm ink paper #1B1712

The dark counterpart is the same ledger after dark: warm brown-black
paper, lamplight ink, no navy and no naive inversion.

| Role | Token | Ratio on paper | Ratio on sheet #241E17 |
| --- | --- | --- | --- |
| Lamplight ink | #F0E7D8 | 14.54:1 | 13.45:1 |
| Ink soft | #D8CBB6 | 11.15:1 | 10.32:1 |
| Muted | #B3A48D | 7.31:1 | 6.76:1 |
| Rust action | #E08A5A | 6.75:1 | 6.25:1 |
| Olive live | #A9BC7A | 8.63:1 | 7.98:1 |
| Ochre decision | #D9A84E | 8.20:1 | 7.59:1 |
| Brick destructive | #E88A7D | 7.10:1 | 6.57:1 |

Dark text #241105 on rust is 6.87:1. Ink on diff tints: 10.29:1 added,
11.44:1 removed. Every text role passes WCAG AA in both modes.

## Theme behaviour

Every colour role is a VS Code theme variable (`--vscode-*`), which the
editor injects into each webview and re-injects when the theme changes.
The panels therefore follow every DarrenCode theme, Dark Modern, light,
high contrast and any installed theme, and repaint live with no reload.
Paper is the sidebar background, sheet the editor background, ink the
foreground, the acting colour the theme link and button colours, live
the chart green, decision the warning colour, destructive the error
colour, rules the sidebar and panel borders, focus the focus border,
diff tints the diff editor backgrounds. High contrast themes use their
contrast border for rules. Body and mono type follow the editor font
settings; Newsreader stays the display face. The Ferryman hex values
above survive only as fallbacks inside the variable calls, for a page
VS Code never themed, and `scripts/test-styx-panels.js` refuses hex
anywhere else. There is no manual theme toggle: the editor theme is
the one source. The layout, ledger identity and colour jobs are
unchanged; the colours themselves are now the theme's own.

## Fonts

Newsreader (variable, roman and italic) and Barlow (400, 500, 600, 700)
are bundled as latin-subset woff2 under `media/fonts/`, with the SIL
Open Font License 1.1 texts beside them (`OFL-Newsreader.txt`,
`OFL-Barlow.txt`). The webview CSP gained `font-src` for the extension
media origin so the bundled faces load. Georgia and system sans remain
the fallbacks. Mono figures use the system mono stack.


## Native match, 2026-12-24

Darren asked that Styx look like part of DarrenCode under its default
theme rather than a different kind of thing. The serif display face,
ledger masthead and editorial density are retired: panels use the
editor UI font at VS Code density, single hairline rules, and theme
colours throughout (Dark Modern by default, every other theme still
followed live). A panel test refuses a serif display face returning.
