//go:build !unix

package tagger

import "errors"

func availableBytes(string) (uint64, error) {
	return 0, errors.New("free space check is not supported")
}
