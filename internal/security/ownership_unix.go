//go:build unix

package security

import (
	"io/fs"
	"os"
	"syscall"
)

func chownLike(path string, ref fs.FileInfo) {
	if os.Geteuid() != 0 {
		return // сменить владельца может только root; без него файл и так принадлежит пользователю сервиса
	}
	if st, ok := ref.Sys().(*syscall.Stat_t); ok {
		_ = os.Lchown(path, int(st.Uid), int(st.Gid))
	}
}
