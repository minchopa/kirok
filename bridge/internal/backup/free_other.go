//go:build !linux && !darwin && !windows

package backup

// freeBytes is unknown on this platform; the min_free_gb check is skipped.
func freeBytes(string) int64 { return -1 }
