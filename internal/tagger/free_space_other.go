//go:build !unix

package tagger

import "errors"

// AvailableBytes — свободное место; на этой системе неизвестно.
func AvailableBytes(string) (uint64, error) {
	return 0, errors.New("free space check is not supported")
}
