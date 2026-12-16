//go:build windows || darwin

package config

// Windows and default macOS volumes compare paths case-insensitively.
const filepathCaseInsensitive = true
