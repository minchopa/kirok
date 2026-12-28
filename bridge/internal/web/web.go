// Package web holds the files of the web viewer.
package web

import "embed"

// Assets holds index.html, viewer.js and viewer.css below assets/.
//
//go:embed assets
var Assets embed.FS
