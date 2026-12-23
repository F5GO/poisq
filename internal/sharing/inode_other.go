//go:build !unix

package sharing

import "io/fs"

func inode(fs.FileInfo) uint64 { return 0 }
