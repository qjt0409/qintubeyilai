# EJS solver assets

`yt.solver.lib.min.js` and `yt.solver.core.min.js` are vendored
unchanged from PipePipeClient `app/src/main/assets/ejs/` (PipePipe,
GPL-3.0), which in turn bundles yt-dlp's EJS challenge solver.
They run in plain Node via `../decoder/decoder.mjs`; no browser needed.
