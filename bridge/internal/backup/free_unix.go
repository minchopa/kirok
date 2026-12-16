//go:build linux || darwin

package backup

import "syscall"

// freeBytes returns the bytes available to unprivileged users, or -1.
func freeBytes(dir string) int64 {
	var st syscall.Statfs_t
	if err := syscall.Statfs(dir, &st); err != nil {
		return -1
	}
	return int64(uint64(st.Bavail) * uint64(st.Bsize))
}
