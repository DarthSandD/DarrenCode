# Styx Router extension for DarrenCode

Surfaces the Styx Router gateway this phone hosts, from the editor side bar.

- Activity bar icon with a status view. The view probes the router health
  endpoint on loopback (`127.0.0.1:20128` by default) and shows whether it
  is running or not answering. Offline degrades to a plain message, never
  an error dialog.
- `Styx Router: Open Dashboard` opens `http://127.0.0.1:20128/` in the
  browser. `Styx Router: Recheck Status` probes again.
  `Styx Router: Open Terminal` opens a terminal with a `styxrouter` hint.
- Loopback only: the host setting accepts `127.0.0.1`, `localhost`, or
  `::1` only. The server bundle itself ships at `usr/share/9router` and is
  started by DarrenCode; this extension never starts or stops it.
