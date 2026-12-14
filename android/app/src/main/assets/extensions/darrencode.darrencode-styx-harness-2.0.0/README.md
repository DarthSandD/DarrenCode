# Styx Harness extension for DarrenCode

The visible door to the Styx coding agent CLI inside DarrenCode.

- Activity bar icon with a summary view: what the harness does and where
  its parity bar sits.
- `Styx Harness: Open Terminal` opens a terminal and runs `styx repl`
  when the CLI is on PATH. When it is not, the terminal prints the install
  hint instead of a bare command-not-found.
- `Styx Harness: Show Parity and About` opens the longer summary panel.
- The harness source is not copied into this extension. `scripts/styx-launcher.sh`
  is the minimal launcher reference for the expected install shape.
