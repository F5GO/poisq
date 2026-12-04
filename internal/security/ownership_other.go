//go:build !unix

package security

import "io/fs"

func chownLike(string, fs.FileInfo) {}
