package web

import "embed"

// Assets embeds the zero-dependency single-page Web Console.
//
//go:embed index.html styles.css app.js hero-devices.webp
var Assets embed.FS
