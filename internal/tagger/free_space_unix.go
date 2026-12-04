//go:build unix

package tagger

import "syscall"

// availableBytes — свободное место для непривилегированного процесса на файловой системе папки.
func availableBytes(dir string) (uint64, error) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(dir, &st); err != nil {
		return 0, err
	}
	return uint64(st.Bavail) * uint64(st.Bsize), nil
}
